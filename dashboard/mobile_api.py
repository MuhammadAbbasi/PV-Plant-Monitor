"""
dashboard/mobile_api.py — routes for the phone app (/api/mobile/*), both plants.

Missing values are null, never 0, and `state` is "ok" only for fresh data of today.
A plant whose data cannot be read is answered as "nodata"; it never fails the whole response.
"""
import asyncio
import base64
import json
import logging
import sqlite3
import threading
import re
import shutil
import uuid
from collections import Counter
from datetime import date as Date
from datetime import datetime, timedelta
from pathlib import Path
from typing import Optional

from fastapi import APIRouter, Depends, HTTPException, Request
from fastapi.responses import FileResponse, JSONResponse, Response

from dashboard.mobile_logic import (SLOT_TIMES, TtlCache, alert_class, alert_key, day_slots, handled, inverter_totals, planned_trackers, string_history, tracker_stop, dedupe_alerts, heat_row, logger_source,
                                    keep_strings, merge_power, minute_of, newest_slot, normalize_alert, num, plant_state,
                                    power_limit_alerts, string_verdicts, to_iso, unless_missing)
from dashboard import contract, users, work_report, work_setup
from plants import plant_name

logger = logging.getLogger(__name__)

ROOT = Path(__file__).resolve().parent.parent
POWER_LIMIT_FILE = ROOT / "db" / "power_limit.json"
LIVE_FILE = ROOT / "db" / "plant_live.json"                 # the Logger4000's last reading of every inverter
LIVE_LAST_FILE = ROOT / "db" / "plant_live_last.json"       # each inverter's newest reading that answered
MAPPING_FILE = ROOT / "configuration" / "mppt_string_mapping.json"
STRING_HISTORY_DB = ROOT / "db" / "string_history.db"         # Logger4000 string currents, one row per inverter and 5 minutes
LIMIT_HISTORY_DB = ROOT / "db" / "power_limit_history.db"   # Logger4000 readings per inverter, about every 5 minutes
ISO_ALARM_KOHM = 50                                         # the watchdog's insulation alarm threshold
MARKS_FILE = ROOT / "db" / "alert_marks.json"                # what people did with an alert: shared by every phone
MARK_KEEP_DAYS = 14
ACTIONS_FILE = ROOT / "db" / "planned_actions.json"          # work people planned themselves: shared by every phone
PHOTO_DIR = ROOT / "db" / "action_photos"                    # one folder per action, JPEG files
MAX_PHOTO = 3 * 1024 * 1024    # the app shrinks a photo to well under this
MAX_PHOTOS = 30                # per action
MAX_COMMENTS = 300
MAX_TASKS = 60                 # contract tasks one piece of work can cover
ACTION_KEEP_DAYS = 365         # finished work stays a year: it is the record of what was done
PLANT1_BUSY = ROOT / ".extraction_busy"         # written by vcom_monitor.py while it extracts
REFETCH_ETA_S = {"plant1": 120, "plant2": 30}
HEATMAP_MARGIN_MIN = 90      # calculate_sunrise is up to 1 h late in March and late October (summer time)
MAX_ENERGY_DAYS = 62
MAX_HISTORY = 100
MAX_TOKEN = 4096
LIVE_CACHE, TODAY_CACHE, ENERGY_CACHE, PAST_CACHE = TtlCache(20), TtlCache(60), TtlCache(300), TtlCache(600)
# Plant 2: used only if its config cannot be read
PLANTS = {
    "plant1": {"name": plant_name("plant1", "Plant 1"), "capacity_kwp": 12625.0, "inverters": 36},
    "plant2": {"name": plant_name("plant2", "Plant 2"), "capacity_kwp": 7295.96, "inverters": 20},
}


async def _auth(request: Request) -> None:
    from dashboard.app import require_auth      # late: dashboard.app imports this module
    require_auth(request)


router = APIRouter(prefix="/api/mobile", tags=["mobile"], dependencies=[Depends(_auth)])


# ── who is asking, and what they may do ──────────────────────────────────────
def _login_name(request: Request) -> str:
    header = request.headers.get("Authorization") or ""
    try:
        return base64.b64decode(header[6:]).decode("utf-8").split(":", 1)[0].strip().lower() if header.startswith("Basic ") else ""
    except ValueError:
        return ""


def _who(request: Request) -> dict:
    """The person behind a request that already passed _auth. Without an account of their own (the shared
    login, the dashboard's cookie, the local network) it is a full admin, as before accounts existed."""
    name = _login_name(request)
    account = users.get(name) if users.USERNAME.fullmatch(name) else None
    return account or {"username": name or "admin", "name": name or "Admin", "role": "admin", "perms": [], "disabled": False}


def _can(user: dict, perm: str) -> bool:
    return user["role"] == "admin" or perm in user["perms"]


def _need(request: Request, perm: Optional[str] = None) -> dict:
    """The person, or 403 when they lack `perm` (None: admins only)."""
    user = _who(request)
    if not (_can(user, perm) if perm else user["role"] == "admin"):
        raise HTTPException(status_code=403, detail="Your account is not allowed to do this")
    return user


def _shared_login() -> str:
    import os
    from processor_watchdog_final import load_config
    return str(load_config().get("DASHBOARD_USER") or os.environ.get("DASHBOARD_USER", "admin")).strip().lower()


@router.get("/me")
async def me(request: Request):
    user = _who(request)
    admin = user["role"] == "admin"
    return _reply({**user, "perms": list(users.PERMS) if admin else user["perms"]})


@router.get("/users")
async def list_users(request: Request):
    """Admins: every account. With 'plan': the names work can be assigned to."""
    user = _need(request, "plan")
    everyone = await asyncio.to_thread(users.listing)
    if user["role"] != "admin":
        everyone = [{"username": u["username"], "name": u["name"]} for u in everyone if not u["disabled"]]
    return _reply({"users": everyone})


@router.post("/users")
async def save_user(request: Request):
    """Admins only. JSON: username, and any of name, password, role, perms, disabled. A new account needs a password."""
    _need(request)
    try:
        body = await request.json()
    except Exception:
        body = None
    if not isinstance(body, dict):
        raise HTTPException(status_code=400, detail="Nothing to save")
    username = str(body.get("username") or "").strip().lower()
    if username == _shared_login():
        raise HTTPException(status_code=400, detail="That name is the shared login")
    text = lambda key: body[key] if isinstance(body.get(key), str) else None
    try:
        await asyncio.to_thread(users.save, username, text("name"), text("password"), text("role"),
                                body["perms"] if isinstance(body.get("perms"), list) else None,
                                body["disabled"] if isinstance(body.get("disabled"), bool) else None)
    except ValueError as e:
        raise HTTPException(status_code=400, detail=str(e))
    return _reply({"users": await asyncio.to_thread(users.listing)})


# ── helpers ──────────────────────────────────────────────────────────────────
def _reply(body: dict) -> JSONResponse:
    return JSONResponse({"generated_at": _now_iso(), **body}, headers={"Cache-Control": "no-store"})


def _now_iso() -> str:
    return datetime.now().isoformat(timespec="seconds")


class _Degraded(Exception):
    """Carries an answer built while a source could not be read: sent to the clients, never cached."""


_request = threading.local()


def _cached(cache: TtlCache, key: tuple, fn, *args) -> dict:
    """fn(*args) through the cache. generated_at is the time of the reading, not of the cached reply."""
    def compute() -> dict:
        _request.degraded = False
        body = {**fn(*args), "generated_at": _now_iso()}
        if _request.degraded:
            raise _Degraded(body)
        return body
    try:
        return cache.get_or_compute(key, compute)
    except _Degraded as e:
        return e.args[0]


def _cached_day(route: str, fn, plant: Optional[str], value: Optional[str]) -> dict:
    pid, day = _plant_id(plant), _day(value).isoformat()
    return _cached(PAST_CACHE if day < _today() else TODAY_CACHE, (route, pid, day), fn, pid, day)


def _plant_id(plant: Optional[str]) -> str:
    if plant not in PLANTS:
        raise HTTPException(status_code=400, detail="Unknown plant")
    return plant


def _day(value: Optional[str]) -> Date:
    if value is None:
        return Date.today()
    try:
        return Date.fromisoformat(value)
    except ValueError:
        raise HTTPException(status_code=400, detail="Invalid date, expected YYYY-MM-DD")


def _today() -> str:
    return Date.today().isoformat()


def _try(what: str, default, fn, *args):
    """fn(*args), or default with a log line: one unreadable source must not fail the response."""
    try:
        return fn(*args)
    except Exception as e:
        logger.warning(f"[MOBILE] {what}: {type(e).__name__}: {e}")
        _request.degraded = True
        return default


def _round(value: Optional[float], digits: int = 1) -> Optional[float]:
    return None if value is None else round(value, digits)


def _int(value) -> Optional[int]:
    value = num(value)
    return None if value is None else int(value)


def _age_s(iso: Optional[str]) -> Optional[int]:
    return None if iso is None else max(0, int((datetime.now() - datetime.fromisoformat(iso)).total_seconds()))


def _sun(day: str) -> tuple:
    """(sunrise, sunset) as H.MM numbers. ponytail: one sun table for both plants (both in the same region)."""
    from processor_watchdog_final import calculate_sunrise
    return calculate_sunrise(day)


def _hhmm(ora) -> Optional[str]:
    from processor_watchdog_final import format_ora
    text = format_ora(ora)
    return None if text == "Unknown" else text


def _is_daylight() -> bool:
    sunrise, sunset = _sun(_today())
    now = datetime.now()
    return bool(sunrise <= now.hour + now.minute / 100 <= sunset)


def _has_ac(inverters) -> bool:
    """True if at least one inverter of a snapshot reports an AC power."""
    return any(num(i.get("ac_v")) is not None for i in (inverters or {}).values() if isinstance(i, dict))


def _capacity(pid: str) -> float:
    if pid == "plant2":
        return float(_plant2_config()["capacity_kwp"])
    return PLANTS[pid]["capacity_kwp"]


def _plant2_config() -> dict:
    def load() -> dict:
        from plants.plant2.db import load_config
        return load_config()
    cfg = {**PLANTS["plant2"], **_try("plant2 config", {}, load)}
    return {**cfg, "name": plant_name("plant2", cfg["name"])}


# ── snapshots ────────────────────────────────────────────────────────────────
def _snapshot(pid: str) -> tuple[dict, Optional[str]]:
    """(latest snapshot, its date). The date can be older than today.
    Raises without a snapshot: "nothing known" must not read as "no alerts"."""
    if pid == "plant2":
        from plants.plant2.db import load_snapshot
        snap = load_snapshot(_today()) or load_snapshot(None)
        if not snap:
            raise LookupError("no snapshot")
        return snap, snap.get("date")
    from db.db_manager import get_latest_snapshot_date, load_latest_valid_snapshot
    # The snapshot has no date field. load_latest_valid_snapshot only falls back to another day when the
    # latest date is not today; reading the date first can only err towards "not today".
    latest = get_latest_snapshot_date()
    snap = load_latest_valid_snapshot(_today())
    if not snap:
        raise LookupError("no snapshot")
    return snap, latest


def _alerts(pid: str, snap: dict, day: Optional[str]) -> tuple[list[dict], list[dict]]:
    origin = "watchdog" if pid == "plant1" else "plant2"
    active = [normalize_alert(a, pid, origin, day) for a in snap.get("active_anomalies") or []]
    history = [normalize_alert(a, pid, origin, day) for a in snap.get("historical_trail") or []]
    return active, history


def _limit_alerts(pid: str) -> tuple[list[dict], list[dict]]:
    """Power-limit alerts (Plant 1 only). They come from their own file and do not need a snapshot."""
    if pid != "plant1" or not POWER_LIMIT_FILE.exists():
        return [], []
    return _try("power_limit.json", ([], []),
                lambda: power_limit_alerts(json.loads(POWER_LIMIT_FILE.read_text(encoding="utf-8"))))


# ── /plants ──────────────────────────────────────────────────────────────────
def _empty_plant(pid: str) -> dict:
    p = PLANTS[pid]
    return {"id": pid, "name": p["name"], "capacity_kwp": p["capacity_kwp"], "power_kw": None,
            "energy_today_kwh": None, "poa_wm2": None, "pr": None, "inverters_online": None,
            "inverters_total": p["inverters"], "alerts": None, "data_time": None, "age_s": None,
            "state": "nodata", "source": "none", "logger_since": None, "sky_variable": False}


def _reporting(snap: dict) -> list[dict]:
    """Plant 1 inverters with an AC power in the snapshot."""
    return [i for i in (snap.get("inverter_health") or {}).values()
            if isinstance(i, dict) and num(i.get("ac_v")) is not None]


def _reading_time(pid: str, snap: dict) -> Optional[str]:
    """'HH:MM' of the readings behind power_kw. Not last_sync / updated_at: those say when the analysis ran."""
    if pid == "plant1":
        return max((i["data_time"] for i in _reporting(snap) if minute_of(i.get("data_time")) is not None), default=None)
    newest = newest_slot(_plant2_power(snap))
    return (snap.get("macro_health") or {}).get("latest_time") if newest is None else SLOT_TIMES[newest]


def _filled(day: str) -> dict:
    from db import logger_fill
    return logger_fill.filled_minutes(day)


def _recent_poa(minute: Optional[int]) -> Optional[float]:
    """Newest POA in today's irradiance table, for when the snapshot carries none (seen live: the card had
    no POA while the chart did). None when that value is more than 30 minutes older than the reading."""
    columns = _plant1_columns("irraggiamento", _today())
    series = next((v for c, v in columns.items() if "POA" in c and newest_slot(v) is not None), None)
    if series is None or minute is None:
        return None
    slot = newest_slot(series)
    return _round(series[slot]) if 0 <= minute // 5 - slot <= 6 else None


def _plant1_live(snap: dict) -> dict:
    mh, reporting = snap.get("macro_health") or {}, _reporting(snap)
    has_ac = bool(reporting)
    mw, mwh = unless_missing(mh.get("total_ac_power_mw"), has_ac), unless_missing(mh.get("total_energy_mwh"), has_ac)
    pr = num(mh.get("avg_pr"))                                             # percent; 0 = no inverter has a PR
    has_poa = any("POA" in k for k in snap.get("sensor_data") or {})       # macro_health.poa is 0 without a sensor
    # power_kw sums potenza_ac, whose empty cells are filled from the Logger4000
    minute = minute_of(_reading_time("plant1", snap))
    source, since = logger_source(_try("logger provenance", {}, _filled, _today()), minute, len(reporting))
    return {
        "power_kw": None if mw is None else round(mw * 1000, 1),
        "energy_today_kwh": None if mwh is None else round(mwh * 1000, 1),
        "poa_wm2": _round(num(mh.get("poa"))) if has_poa else _try("plant1 POA", None, _recent_poa, minute),
        "pr": round(pr / 100, 3) if pr else None,
        "inverters_online": _int(mh.get("online")) if has_ac else None,
        "source": source,
        "logger_since": since,
        "sky_variable": bool(mh.get("sky_variable")),      # passing clouds: PR / below-median alarms on hold
    }


def _plant2_live(snap: dict) -> dict:
    mh, power = snap.get("macro_health") or {}, _plant2_power(snap)
    newest = newest_slot(power)         # the irradiance can arrive one slot before the power
    return {
        "power_kw": None if newest is None else power[newest],
        "energy_today_kwh": _round(unless_missing(mh.get("daily_energy_kwh"), newest is not None)),
        "poa_wm2": _round(num(mh.get("poa_wm2"))),
        "inverters_online": _int(mh.get("online")) if _has_ac(snap.get("inverters")) else None,
        "source": "none" if newest is None else "vcom",
    }


def _logger_power(day: str) -> Optional[tuple[str, float, float]]:
    """(ISO time, kW, kWh of the day) added up from every inverter's own Logger4000 readings.
    Power: the newest reading in which every inverter seen that day answered."""
    if not LIMIT_HISTORY_DB.exists():
        return None
    conn = sqlite3.connect(LIMIT_HISTORY_DB, timeout=5)     # only ever read here
    try:
        rows = conn.execute("SELECT ts, inverter_id, kw FROM power_limit_history WHERE ts >= ? AND ts < ? "
                            "AND kw IS NOT NULL ORDER BY ts", (day, day + "T99")).fetchall()
    finally:
        conn.close()
    totals = inverter_totals(rows)
    live = _try("live reading", None, _live_power, day)      # the history is only written with the limit readings
    if live and (totals is None or live[0] > totals[0]):
        return live[0], live[1], totals[2] if totals else 0.0
    return totals


def _live_power(day: str) -> Optional[tuple[str, float]]:
    """(ISO time, kW) of the Logger4000's last reading, when it is of `day` and every inverter answered."""
    live = json.loads(LIVE_FILE.read_text(encoding="utf-8"))
    cabins = live.get("transformers") or []
    inverters = [i for t in (cabins.values() if isinstance(cabins, dict) else cabins) for i in t.get("inverters") or []]
    ts = str(live.get("timestamp") or "")[:19]
    if not ts.startswith(day) or not inverters or not all(i.get("answered") and num(i.get("kw")) is not None for i in inverters):
        return None
    return ts, round(sum(num(i["kw"]) for i in inverters), 1)


def _plant(pid: str) -> dict:
    out = _empty_plant(pid)
    snap, day = _snapshot(pid)
    if pid == "plant2":
        cfg = _plant2_config()
        out.update(name=cfg["name"], capacity_kwp=float(cfg["capacity_kwp"]),
                   inverters_total=int(cfg.get("total_inverters") or cfg["inverters"]))
    else:
        out["inverters_total"] = _int((snap.get("macro_health") or {}).get("total_inverters")) or out["inverters_total"]
    out["data_time"] = to_iso(_reading_time(pid, snap), day)
    out["age_s"] = _age_s(out["data_time"])

    active, _ = dedupe_alerts(_alerts(pid, snap, day)[0] + _limit_alerts(pid)[0], [])
    marks = _marks()                    # counted by class, without what someone already dealt with
    open_ = [alert_class(a) for a in active if not handled(a, marks)]
    out["alerts"] = {s: open_.count(c) for s, c in (("red", "now"), ("yellow", "plan"), ("grey", "info"))}

    if day != _today():
        return out                      # values of an older day are never shown as current
    live = (_plant1_live if pid == "plant1" else _plant2_live)(snap)
    if pid == "plant1":                 # a measured reading newer than the analysis has, never an invented value
        newer = _try("logger power", None, _logger_power, day)
        if newer and (out["data_time"] is None or newer[0] > out["data_time"]):
            out["data_time"], out["age_s"] = newer[0], _age_s(newer[0])
            minute = minute_of(newer[0][11:16])
            live.update(power_kw=newer[1], source="logger", logger_since=live.get("logger_since") or newer[0][11:16],
                        pr=None, poa_wm2=_try("plant1 POA", None, _recent_poa, minute))
        if newer and live["energy_today_kwh"] is not None:      # either count can only miss energy, so the larger is nearer
            live["energy_today_kwh"] = max(live["energy_today_kwh"], newer[2])
    age = None if live["power_kw"] is None else out["age_s"]
    return {**out, **live, "state": plant_state(age, _is_daylight(), True)}


def _plants() -> dict:
    return {"plants": [_try(f"plant {pid}", None, _plant, pid) or _empty_plant(pid) for pid in PLANTS]}


@router.get("/plants")
async def get_plants():
    return _reply(await asyncio.to_thread(_cached, LIVE_CACHE, ("plants", _today()), _plants))


# ── /alerts ──────────────────────────────────────────────────────────────────
def _all_alerts(plants: list[str]) -> dict:
    read = [r for pid in plants if (r := _try(f"alerts {pid}", None, lambda: _alerts(pid, *_snapshot(pid))))]
    limits = [_limit_alerts(pid) for pid in plants]
    active = [a for act, _ in read + limits for a in act]
    if not read and not active:         # an empty list would read as "all OK"
        raise HTTPException(status_code=503, detail="Alerts unavailable")
    history = [a for _, h in read + limits for a in h]
    history.sort(key=lambda a: (a["recovery_time"] or a["trip_time"] or "", a["trip_time"] or ""), reverse=True)
    active, history = dedupe_alerts(active, history)
    return {"active": active, "history": history[:MAX_HISTORY]}


def _marks() -> dict:
    try:
        marks = json.loads(MARKS_FILE.read_text(encoding="utf-8"))
        return marks if isinstance(marks, dict) else {}
    except (OSError, ValueError):
        return {}


def _classed(alerts: dict) -> dict:
    """The cached list plus each active alert's class and mark; both change without the alerts changing."""
    marks = _marks()
    return {**alerts, "active": [{**a, "class": alert_class(a), "handled": handled(a, marks)} for a in alerts["active"]]}


@router.get("/alerts")
async def get_alerts(plant: Optional[str] = None):
    plants = list(PLANTS) if plant is None else [_plant_id(plant)]
    return _reply(_classed(await asyncio.to_thread(_cached, LIVE_CACHE, ("alerts", *plants), _all_alerts, plants)))


_marks_lock = threading.Lock()
MARK_DO = ("done", "read", "later", "reopen")


def _mark(plant: str, ids: list[str], do: str, hours: Optional[float]) -> dict:
    """Mark active alerts of one plant, for every phone. Unknown ids are ignored: only what is active can be marked."""
    active = {a["id"]: a for a in _cached(LIVE_CACHE, ("alerts", plant), _all_alerts, [plant])["active"] if a["id"]}
    now = datetime.now()
    stamp = lambda t: t.strftime("%Y-%m-%dT%H:%M:%S")
    with _marks_lock:
        marks = {k: v for k, v in _marks().items()
                 if isinstance(v, dict) and str(v.get("at", "")) >= stamp(now - timedelta(days=MARK_KEEP_DAYS))}
        for i in ids:
            if i not in active:
                continue
            if do == "reopen":
                marks.pop(alert_key(active[i]), None)
            else:
                marks[alert_key(active[i])] = {"do": do, "at": stamp(now), "trip": active[i]["trip_time"],
                                               "until": stamp(now + timedelta(hours=hours)) if do == "later" else None}
        tmp = MARKS_FILE.with_suffix(".tmp")
        tmp.write_text(json.dumps(marks, separators=(",", ":")), encoding="utf-8")
        tmp.replace(MARKS_FILE)
    LIVE_CACHE.clear()                  # the plant cards count open alerts
    return {"marked": [i for i in ids if i in active]}


@router.post("/alerts/mark")
async def mark_alerts(request: Request, plant: Optional[str] = None, ids: Optional[str] = None, do: Optional[str] = None,
                      hours: Optional[float] = None):
    """do: done | read | later (with hours, up to a week) | reopen. ids: alert ids of that plant, comma separated."""
    _need(request, "alerts")
    listed = [i for i in (ids or "").split(",") if i][:200]
    if do not in MARK_DO or not listed or (do == "later" and not (hours and 0 < hours <= 168)):
        raise HTTPException(status_code=400, detail="Unknown action")
    return _reply(await asyncio.to_thread(_mark, _plant_id(plant), listed, do, hours))


# ── /chart ───────────────────────────────────────────────────────────────────
def _plant1_power(day: str) -> tuple[list, str]:
    """(288 kW values, source string): VCOM plant meter, gaps from the Logger4000."""
    from db.db_manager import get_active_power_history
    data = get_active_power_history("plant", day, day)
    if data.get("error"):
        raise RuntimeError(data["error"])
    times = [t[11:16] for t in data["timestamps"]]

    def series(prefix: str) -> list:    # by unit too: "Logger4000 inverter diverso [%]" is a limit, not a power
        values = next((s["data"] for s in data["series"] if s["name"].startswith(prefix) and s.get("unit") == "kW"), [])
        return day_slots(times, values)

    return merge_power(series("Impianto"), series("Logger4000"))


def _wide(table: str, day: str):
    """One day of a wide table, or None. None also hides a database error: only a day that really has
    no rows may be cached. The probe raises on that error, and the caller's _try marks it."""
    from db.db_manager import _load_wide_metric, get_data_conn
    df = _load_wide_metric(table, day)
    if df is None and get_data_conn().execute(f'SELECT 1 FROM "{table}" WHERE _date = ? LIMIT 1', (day,)).fetchone():
        _request.degraded = True            # rows are there, so the read failed
    return df


def _plant1_columns(table: str, day: str) -> dict[str, list]:
    """{column: 288 slots}. Reads the table itself: get_metric_history turns missing values into 0,
    and load_metric caches past days for the life of the process."""
    df = _wide(table, day)
    if df is None or "Ora" not in df.columns:
        return {}
    oras = df["Ora"].tolist()
    return {c: day_slots(oras, df[c].tolist()) for c in df.columns if table in c.lower()}


def _plant2_metered(day: str) -> set[str]:
    """Times at which the plant meter itself gave a reading, 0 included (the analyzer's own test for it)."""
    from plants.plant2.analyzer import _find_col
    from plants.plant2.db import get_metric_table
    return {ora for ora, row in get_metric_table(day, "Potenza attiva").items()
            if _find_col(row, "potenza", "[kw]") is not None}


def _plant2_power(snap: dict) -> list:
    """intraday.plant_kw is 0 both for a meter reading of 0 and where only the irradiance arrived.
    With no inverter value either, the meter table tells the outage from the missing data."""
    intraday = snap.get("intraday") or {}
    ora, kw = intraday.get("ora") or [], intraday.get("plant_kw") or []
    inv = intraday.get("inv_sum_kw") or [None] * len(kw)
    metered = set()
    if any(i is None and num(k) == 0 for k, i in zip(kw, inv)):
        metered = _try("plant2 plant meter", set(), _plant2_metered, snap.get("date"))
    return day_slots(ora, [unless_missing(k, i is not None or o in metered) for o, k, i in zip(ora, kw, inv)])


def _plant2_poa(snap: dict) -> list:
    intraday = snap.get("intraday") or {}
    return day_slots(intraday.get("ora") or [], intraday.get("poa_wm2") or [])


def _plant2_day(day: str) -> dict:
    from plants.plant2.db import load_snapshot
    return load_snapshot(day) or {}


def _day_state(newest: Optional[int], day: str) -> str:
    """State of a day whose newest value is in 5-minute slot `newest`."""
    if newest is None:
        return "nodata"
    if day != _today():
        return "ok"
    return plant_state(_age_s(to_iso(SLOT_TIMES[newest], day)), _try("daylight", True, _is_daylight), True)


def _chart(pid: str, day: str) -> dict:
    empty = [None] * 288
    if pid == "plant1":
        power, source = _try("plant1 chart", (empty, "-" * 288), _plant1_power, day)
        columns = _try("plant1 irradiance", {}, _plant1_columns, "irraggiamento", day)
        poa = next((v for c, v in columns.items() if "POA" in c and newest_slot(v) is not None), empty)
    else:
        snap = _try("plant2 chart", {}, _plant2_day, day)
        power, poa = _try("plant2 chart", (empty, empty), lambda: (_plant2_power(snap), _plant2_poa(snap)))
        source = "".join("-" if v is None else "v" for v in power)

    newest = newest_slot(power)
    sunrise, sunset = _try("sun", (None, None), lambda: tuple(_hhmm(x) for x in _sun(day)))
    return {"plant": pid, "date": day, "capacity_kwp": _capacity(pid), "time": SLOT_TIMES,
            "power_kw": power, "poa_wm2": poa, "source": source,
            "energy_kwh": None if newest is None else round(sum(v for v in power if v is not None) * 5 / 60, 1),
            "sunrise": sunrise, "sunset": sunset, "state": _day_state(newest, day)}


@router.get("/chart")
async def get_chart(plant: Optional[str] = None, date: Optional[str] = None):
    return _reply(await asyncio.to_thread(_cached_day, "chart", _chart, plant, date))


# ── /heatmap ─────────────────────────────────────────────────────────────────
def _plant1_strings() -> dict[str, int]:
    """{"TX1-01": number of strings} from the surveyed layout (its ids are "TX1-INV01")."""
    from db.surveyed_map_helpers import load_surveyed_layout
    return dict(Counter(s["inverter"].replace("-INV", "-") for s in load_surveyed_layout()["strings"]))


def _inverters(pid: str) -> list[dict]:
    """[{id, kwp}]. Plant 1's layout has no kWp, only strings: each inverter's share of all strings."""
    if pid == "plant2":
        cfg = _plant2_config()
        found = [i for tx in cfg.get("transformers") or [] for i in tx.get("inverters") or []]
        ids, kwp = [i["id"] for i in found], {i["id"]: num(i.get("dc_kwp")) for i in found}
    else:
        from db.db_manager import get_available_inverters
        ids = get_available_inverters()
        strings = _try("plant1 layout", {}, _plant1_strings)
        total = sum(strings.values())
        # all or none: a partial layout would give wrong shares; then every inverter gets the equal one
        kwp = {i: round(_capacity(pid) * strings[i] / total, 2) for i in ids} if set(strings) == set(ids) else {}
    return [{"id": i, "kwp": kwp.get(i) or round(_capacity(pid) / len(ids), 1)} for i in ids]


def _plant1_minutes(day: str) -> dict[str, tuple[dict, set]]:
    """{inverter: ({minute: kW}, minutes from the Logger4000)}. Not load_metric: see _plant1_columns."""
    from db.logger_fill import FILL_TAG
    df, prefix = _wide("potenza_ac", day), "Potenza AC (INV "
    if df is None or "Ora" not in df.columns:
        return {}
    minutes = [minute_of(o) for o in df["Ora"].tolist()]
    fetched = df["Timestamp Fetch"].tolist() if "Timestamp Fetch" in df.columns else []
    created = {m for m, tag in zip(minutes, fetched) if tag == FILL_TAG}    # whole row written by the logger
    filled = _try("logger provenance", {}, _filled, day)
    out = {}
    for c in df.columns:
        if c.startswith(prefix) and ")" in c:
            inv = c[len(prefix):c.index(")")]
            watts = {m: w for m, v in zip(minutes, df[c].tolist()) if m is not None and (w := num(v)) is not None}
            out[inv] = {m: w / 1000 for m, w in watts.items()}, created | filled.get(inv, set())
    return out


def _plant2_minutes(day: str) -> dict[str, tuple[dict, set]]:
    """As _plant1_minutes. Already 5-minute kW, VCOM only."""
    from plants.plant2.db import get_metric_table
    out = {}
    for ora, row in get_metric_table(day, "Potenza AC").items():
        if (minute := minute_of(ora)) is not None:
            for inv, kw in row.items():
                out.setdefault(inv, ({}, set()))[0][minute] = num(kw)
    return out


def _heatmap(pid: str, day: str) -> dict:
    inverters = _try(f"{pid} inverters", [], _inverters, pid)
    cells = _try(f"{pid} heatmap", {}, _plant1_minutes if pid == "plant1" else _plant2_minutes, day)
    sunrise, sunset = (minute_of(x) for x in _try("sun", (6.30, 19.30), _sun, day))
    window = range(max(0, sunrise - HEATMAP_MARGIN_MIN) // 5, min(1439, sunset + HEATMAP_MARGIN_MIN) // 5 + 1)
    daylight = range(sunrise // 5, sunset // 5 + 1)
    values = [(m // 5, kw) for i in inverters for m, kw in cells.get(i["id"], ({}, set()))[0].items() if kw is not None]
    producing, reported = {s for s, kw in values if kw > 0 and s in window}, {s for s, _ in values if s in daylight}
    if producing:           # night zeros are trimmed; daylight zeros stay, or an outage would drop off the end
        used = producing | reported
        slots = list(range(min(used), max(used) + 1))
    else:                   # down all day: the whole daylight window
        used, slots = reported, list(daylight) if reported else []
    rows = {i["id"]: heat_row(*cells.get(i["id"], ({}, set())), slots) for i in inverters}
    return {"plant": pid, "date": day, "time": [SLOT_TIMES[s] for s in slots], "inverters": inverters,
            "kw": {inv: kw for inv, (kw, _) in rows.items()},
            "source": {inv: source for inv, (_, source) in rows.items()},
            "state": _day_state(max(used, default=None), day)}


@router.get("/heatmap")
async def get_heatmap(plant: Optional[str] = None, date: Optional[str] = None):
    return _reply(await asyncio.to_thread(_cached_day, "heatmap", _heatmap, plant, date))


# ── /inverters ───────────────────────────────────────────────────────────────
def _logger_day(day: str) -> tuple[dict[str, dict[str, list]], dict[str, str]]:
    """({limit|temp|iso: {inverter: 288 slots}}, {inverter: last device status}) from the Logger4000 history.
    The limit ratio of an inverter that is not running is not applied, so it is no value."""
    out, status = {"limit": {}, "temp": {}, "iso": {}}, {}
    if not LIMIT_HISTORY_DB.exists():
        return out, status
    conn = sqlite3.connect(LIMIT_HISTORY_DB, timeout=5)     # only ever read here
    try:
        rows = conn.execute(
            "SELECT ts, inverter_id, ratio_pct, kw, running, temperature_c, insulation_kohm, device_status "
            "FROM power_limit_history WHERE ts >= ? AND ts < ? ORDER BY ts", (day, day + "T99")).fetchall()
    finally:
        conn.close()
    for ts, inv, ratio, kw, running, temp, iso, state in rows:
        if (minute := minute_of(ts[11:16])) is None:
            continue
        on = bool(running) if running is not None else (num(kw) or 0) > 0
        for key, value in (("limit", ratio if on else None), ("temp", temp), ("iso", iso)):
            if (v := num(value)) is not None:
                out[key].setdefault(inv, [None] * 288)[minute // 5] = round(v, 1)
        if state:
            status[inv] = state
    return out, status


def _vcom_inverter_columns(table: str, day: str) -> dict[str, list]:
    """{inverter: 288 slots} of a VCOM table whose columns name the inverter as "(INV TX1-01)"."""
    df = _wide(table, day)
    if df is None or "Ora" not in df.columns:
        return {}
    oras = df["Ora"].tolist()
    return {c[c.index("(INV ") + 5:c.index(")", c.index("(INV "))]: day_slots(oras, df[c].tolist())
            for c in df.columns if "(INV " in c and ")" in c[c.index("(INV "):]}


def _plant2_dc(day: str) -> dict[str, list]:
    """{inverter: 288 slots of the summed MPPT currents}; the table's columns are "inverter:mppt"."""
    from plants.plant2.db import get_metric_table
    table = get_metric_table(day, "Corrente DC")
    sums: dict[str, dict] = {}
    for ora, row in table.items():
        for col, amps in row.items():
            if ":" in col and (a := num(amps)) is not None:
                day_row = sums.setdefault(col.split(":")[0], {})
                day_row[ora] = day_row.get(ora, 0) + a
    return {inv: day_slots(list(v), list(v.values())) for inv, v in sums.items()}


def _inverter_metrics(pid: str, day: str) -> dict:
    """Every per-inverter series of the day on one time axis. A metric nobody has a value for is left out."""
    heat = _heatmap(pid, day)
    at = {t: i for i, t in enumerate(SLOT_TIMES)}
    power = {}
    for inv, values in heat["kw"].items():
        row = power[inv] = [None] * 288
        for t, v in zip(heat["time"], values):
            row[at[t]] = v
    logged, status = {"limit": {}, "temp": {}, "iso": {}}, {}
    if pid == "plant1":
        logged, status = _try("logger history", (logged, status), _logger_day, day)
        for key, table in (("temp", "temperatura"), ("iso", "resistenza_isolamento")):
            if not logged[key]:             # days before the logger history: what VCOM has
                logged[key] = _try(f"vcom {table}", {}, _vcom_inverter_columns, table, day)
    dc = _try("plant2 dc", {}, _plant2_dc, day) if pid == "plant2" else {}
    limit = None
    if pid == "plant1" and day == _today():
        limit = _try("limit", None, lambda: num(json.loads(POWER_LIMIT_FILE.read_text("utf-8"))["latest"].get("ppc_limit_pct")))
    # worst: which side of the others is the bad one. reference: a line to read the values against.
    metrics = [
        {"key": "power", "name": "AC power", "unit": "kW", "worst": "low", "values": power},
        {"key": "limit", "name": "Power limit", "unit": "%", "worst": "differs", "reference": limit, "values": logged["limit"]},
        {"key": "temp", "name": "Temperature", "unit": "°C", "worst": "high", "values": logged["temp"]},
        {"key": "iso", "name": "Insulation", "unit": "kΩ", "worst": "low", "log": True, "reference": ISO_ALARM_KOHM,
         "values": logged["iso"]},
        {"key": "dc", "name": "DC current", "unit": "A", "worst": "low", "values": dc},
    ]
    ids = {i["id"] for i in heat["inverters"]}
    for m in metrics:
        m["values"] = {inv: row for inv, row in m["values"].items() if inv in ids and newest_slot(row) is not None}
    metrics = [m for m in metrics if m["values"]]
    used = [s for m in metrics for row in m["values"].values() for s, v in enumerate(row) if v is not None]
    first, last = (min(used), max(used)) if used else (0, -1)
    for m in metrics:
        m["values"] = {inv: row[first:last + 1] for inv, row in m["values"].items()}
    return {"plant": pid, "date": day, "time": SLOT_TIMES[first:last + 1], "inverters": heat["inverters"],
            "metrics": metrics, "status": {i: s for i, s in status.items() if i in ids}, "state": heat["state"]}


@router.get("/inverters")
async def get_inverters(plant: Optional[str] = None, date: Optional[str] = None):
    return _reply(await asyncio.to_thread(_cached_day, "inverters", _inverter_metrics, plant, date))


# ── /map ─────────────────────────────────────────────────────────────────────
MAP_PAD_M = 10
_SEVERITY = {"green": "ok", "yellow": "warning", "red": "critical"}     # anything else has no reading: "none"
_RANK = {"none": 0, "ok": 1, "warning": 2, "critical": 3}


def _sev(status) -> str:
    return _SEVERITY.get(status, "none")


def _worst(severities) -> str:
    return max(severities, key=_RANK.get, default="none")


def _line(text: str, severity: str = "none", category: str = "") -> dict:
    """category: "e" for a production (electrical) fact, "t" for a tracker one."""
    return {"t": text, "s": severity, "c": category}


def _row_state(lines: list) -> dict:
    """A structure's severity for each category and overall."""
    e, t = (_worst(x["s"] for x in lines if x["c"] == c) for c in "et")
    return {"s": _worst((e, t)), "se": e, "st": t}


def _plant1_map() -> dict:
    """Trackers as rectangles, each with the strings on it; inverters and cabins as points. Metres, y down."""
    from db.surveyed_map_helpers import get_surveyed_state, load_surveyed_layout
    layout = load_surveyed_layout()
    state = _try("map state", {}, get_surveyed_state)
    trackers, inverters = layout["trackers"], layout.get("inverters") or []
    xs = [t["x"] for t in trackers] + [i["x"] for i in inverters]
    ys = [y for t in trackers for y in (t["y0"], t["y1"])] + [i["y"] for i in inverters]
    left, top = min(xs) - MAP_PAD_M, max(ys) + MAP_PAD_M
    strings, tracker_state = state.get("strings") or {}, state.get("trackers") or {}
    problems = [p for p in state.get("problems") or [] if p.get("scope") != "plant" and p.get("message")]
    # An inverter's own fault (its power, PR, temperature, insulation, or an alarm that names it). Not the state's
    # overall status: that one is also the worst of its MPPTs, which the structures already show.
    own = {}
    for iid, st in (state.get("inverters") or {}).items():
        named = [_sev(p.get("severity")) for p in problems
                 if p.get("scope") == "inverter" and p.get("key") != "CORRENTE DC" and iid in (p.get("inverters") or [])]
        own[iid] = _worst([_sev(st.get(k)) for k in ("pr", "temp", "ac", "iso")] + named)
    down = {iid for iid, sev in own.items() if sev in ("warning", "critical")}
    rows = []
    under = planned_trackers(_planned())
    for t in trackers:
        ts = tracker_state.get(t["id"]) or {}
        lines = [_line(f"NCU {t['ncu']} · TCU {t['tcu']}")]
        actual, target = num(ts.get("actual_angle")), num(ts.get("target_angle"))
        if actual is not None and target is not None:
            lines.append(_line(f"Angle {actual:.1f}°, target {target:.1f}°"))
        work = under.get(int(num(t.get("n")) or 0))
        if work is not None:            # someone put it there: no mark on the map
            lines.append(_line(f"Planned work · {work}", "none", "t"))
        else:
            lines.append(_line(str(ts.get("reason") or "Tracker"), _sev(ts.get("status")), "t"))
        for sid, mppt in zip(t.get("strings") or [], t.get("mppts") or []):
            st = strings.get(sid) or {}
            sev, amps = _sev(st.get("status")), num(st.get("per_string_a"))
            text = f"{sid.replace('-INV', '-')} · MPPT {mppt[-2:]}" + ("" if amps is None else f" · {amps:.1f} A")
            if sid.rsplit("-", 1)[0] in down:       # the inverter is the fault: one mark on the map, not one per string
                sev, text = "none", text + " · see its inverter"
            elif sev in ("warning", "critical") and st.get("note"):
                text += f" · {st['note']}"
            lines.append(_line(text, sev, "e"))
        rows.append({"id": t["id"], "t": f"Tracker {t['n']}", "x": round(t["x"] - t["w"] / 2 - left, 1),
                     "y": round(top - t["y0"], 1), "w": t["w"], "h": round(t["y0"] - t["y1"], 1),
                     **_row_state(lines), "lines": lines})
    points = []
    for i in inverters:
        st = (state.get("inverters") or {}).get(i["id"]) or {}
        lines = [_line(f"{name} {v:g} {unit}", _sev(st.get(key)), "e")
                 for name, key, unit in (("PR", "pr", "%"), ("Temperature", "temp", "°C"), ("Insulation", "iso", "kΩ"))
                 if (v := num(st.get(key + "_v"))) is not None]
        if st.get("comms_lost"):
            lines.append(_line("No communication"))
        lines += [_line(str(p["message"]), _sev(p.get("severity")), "e") for p in problems
                  if p.get("scope") == "inverter" and i["id"] in (p.get("inverters") or [])]
        sev = own.get(i["id"], "none")
        if sev == "none" and st.get("status") in _SEVERITY:
            sev = "ok"                              # it reports; its string faults are on the structures
        points.append({"id": i["id"], "t": i["id"].replace("-INV", "-"), "x": round(i["x"] - left, 1),
                       "y": round(top - i["y"], 1), "s": sev, "se": sev, "st": "none", "lines": lines})
    return {"w": round(max(xs) + MAP_PAD_M - left, 1), "h": round(top - min(ys) + MAP_PAD_M, 1), "rows": rows,
            "inverters": points, "updated": state.get("generated"), "trackers": True,
            "transformers": [{"id": x["id"], "x": round(x["cx"] - left, 1), "y": round(top - x["cy"], 1)}
                             for x in layout.get("transformers") or []]}


def _plant2_map() -> dict:
    """Tables as rectangles, each with its strings and the health of their MPPT (VCOM has no string currents)."""
    from plants.plant2.db import load_snapshot
    layout = json.loads((ROOT / "plants" / "plant2" / "layout.json").read_text("utf-8"))
    snap = _try("map state", {}, lambda: load_snapshot() or {})
    mppts, health, height = snap.get("mppts") or {}, snap.get("inverters") or {}, layout["h"]
    rows = []
    for t in layout["tables"]:
        lines = []
        for sid in t["s"]:
            s = layout["strings"][sid]
            inv, mp = health.get(s["inv"]) or {}, mppts.get(f"{s['inv']}:{s['mppt']}") or {}
            down = inv.get("status") in ("red", "offline", "grey")
            text = f"Inverter {s['inv']} · MPPT {s['mppt']} · string {s['n']}"
            if not down and num(mp.get("per_string_a")) is not None:
                text += f" · {mp['per_string_a']:.1f} A"
                if num(mp.get("ratio_pct")) is not None:
                    text += f", {mp['ratio_pct']:.0f} % of the median"
            # a stopped inverter is the fault, shown once on the inverter: its strings carry none of their own
            lines.append(_line(text + (" · see its inverter" if down else ""), "none" if down else _sev(mp.get("status")), "e"))
        rows.append({"id": str(t["i"]), "t": f"Table {t['i'] + 1}", "x": t["x"], "y": round(height - t["y"] - t["h"], 1),
                     "w": t["w"], "h": t["h"], **_row_state(lines), "lines": lines})
    points = []
    for i in layout["inverters"]:
        st = health.get(i["id"]) or {}
        lines = []
        if (kw := num(st.get("ac_v"))) is not None:
            ratio = num(st.get("ac_ratio_pct"))
            lines.append(_line(f"AC {kw:.1f} kW" + ("" if ratio is None else f", {ratio:.0f} % of the others"), _sev(st.get("ac")), "e"))
        if st.get("comms_lost"):
            lines.append(_line("No communication"))
        lines += [_line(str(r), _sev(st.get("status")), "e") for r in st.get("reasons") or []]
        sev = "critical" if st.get("status") == "offline" else _sev(st.get("status"))
        points.append({"id": i["id"], "t": f"Inverter {i['id']}", "x": i["x"], "y": round(height - i["y"], 1),
                       "s": sev, "se": sev, "st": "none", "lines": lines})
    return {"w": layout["w"], "h": height, "rows": rows, "inverters": points, "trackers": False,
            "updated": snap.get("timestamp") or snap.get("data_time"),
            "transformers": [{"id": x["id"], "x": round(x["x"] + x["w"] / 2, 1), "y": round(height - x["y"] - x["h"] / 2, 1)}
                             for x in layout.get("transformers") or []]}


def _map(pid: str) -> dict:
    return {"plant": pid, **(_plant1_map() if pid == "plant1" else _plant2_map())}


@router.get("/map")
async def get_map(plant: Optional[str] = None):
    pid = _plant_id(plant)
    return _reply(await asyncio.to_thread(_cached, TODAY_CACHE, ("map", pid, _today()), _map, pid))


# ── /energy ──────────────────────────────────────────────────────────────────
def _day_energy(pid: str, day: str) -> Optional[float]:
    if pid == "plant2":
        snap = _plant2_day(day)
        kwh, inverters = num((snap.get("macro_health") or {}).get("daily_energy_kwh")), snap.get("inverters")
    else:
        from db.db_manager import load_latest_snapshot
        snap = load_latest_snapshot(day) or {}
        mwh, inverters = num((snap.get("macro_health") or {}).get("total_energy_mwh")), snap.get("inverter_health")
        kwh = None if mwh is None else mwh * 1000
    return _round(unless_missing(kwh, _has_ac(inverters)))


def _energy(pid: str, days: list[str]) -> dict:
    return {"plant": pid, "days": [
        {"date": d, "energy_kwh": _try(f"{pid} energy {d}", None, _day_energy, pid, d)} for d in days]}


@router.get("/energy")
async def get_energy(plant: Optional[str] = None, start: Optional[str] = None, end: Optional[str] = None):
    pid = _plant_id(plant)
    if start is None or end is None:
        raise HTTPException(status_code=400, detail="start and end are required")
    first, last = _day(start), _day(end)
    count = (last - first).days + 1
    if not 1 <= count <= MAX_ENERGY_DAYS:
        raise HTTPException(status_code=400, detail=f"Range must be 1 to {MAX_ENERGY_DAYS} days")
    days = [(first + timedelta(days=i)).isoformat() for i in range(count)]
    return _reply(await asyncio.to_thread(_cached, ENERGY_CACHE, ("energy", pid, days[0], days[-1]), _energy, pid, days))


# ── /sensors ─────────────────────────────────────────────────────────────────
def _channel(column: str) -> str:
    """'Irraggiamento (JB1_POA-1) [W/m²]' -> 'JB1_POA-1'"""
    return column.partition("(")[2].partition(")")[0].strip() or column


def _plant2_sensors(day: str) -> dict[str, list]:
    from plants.plant2.db import get_metric_table
    table = get_metric_table(day, "Irraggiamento")
    names = sorted({c for row in table.values() for c in row})
    return {n: day_slots(list(table), [row.get(n) for row in table.values()]) for n in names}


def _sensors(pid: str, day: str) -> dict:
    if pid == "plant1":
        irradiance = {_channel(c): v for c, v in
                      _try("plant1 irradiance", {}, _plant1_columns, "irraggiamento", day).items()}
        temperature = {_channel(c): v for c, v in
                       _try("plant1 temperature", {}, _plant1_columns, "temperatura", day).items() if "(INV " not in c}
    else:
        irradiance = _try("plant2 sensors", {}, _plant2_sensors, day)
        poa = _try("plant2 POA", [], lambda: _plant2_poa(_plant2_day(day)))
        if newest_slot(poa) is not None:
            irradiance = {"POA": poa, **irradiance}
        temperature = {}
    return {"plant": pid, "date": day, "time": SLOT_TIMES, "series": [
        {"name": name, "unit": unit, "values": values}
        for unit, group in (("W/m²", irradiance), ("°C", temperature)) for name, values in group.items()]}


@router.get("/sensors")
async def get_sensors(plant: Optional[str] = None, date: Optional[str] = None):
    return _reply(await asyncio.to_thread(_cached_day, "sensors", _sensors, plant, date))


# ── /strings ─────────────────────────────────────────────────────────────────
STRING_FIELDS = ("mppt", "input_letter", "current", "status", "is_reserve", "ratio", "inverter_avg")


def _strings(pid: str, day: str) -> dict:
    """Every string input of the plant at its newest reading, with the verdict the web map shows. Plant 1 only."""
    if pid != "plant1":
        time, inverters = _try("plant2 mppts", (None, {}), _plant2_mppts, day)
        return {"plant": pid, "date": day, "time": time, "inverters": inverters, "source": "vcom", "per": "mppt"}
    from db.db_manager import get_latest_string_telemetry
    t = _try("vcom strings", {}, get_latest_string_telemetry, day)
    out = {"plant": pid, "date": day, "time": t.get("latest_ora") or None, "source": "vcom", "per": "string",
           "inverters": {inv: [{k: s.get(k) for k in STRING_FIELDS} for s in rows]
                         for inv, rows in (t.get("inverters") or {}).items()}}
    if day == _today():        # inverters VCOM has nothing for: the Logger4000's own string currents
        time, logged = _try("logger strings", (None, {}), _live_strings, day)
        missing = {inv: rows for inv, rows in logged.items() if inv not in out["inverters"]}
        if missing:
            out.update(time=out["time"] or time, inverters={**out["inverters"], **missing}, source="logger")
    return out


def _live_strings(day: str) -> tuple[Optional[str], dict]:
    """(HH:MM of the newest reading, {inverter: inputs}) from the Logger4000: each inverter's newest reading of
    the day that answered (kept by the receiver), judged by the plant's string rules."""
    def load(path: Path) -> dict:
        try:
            return json.loads(path.read_text("utf-8"))
        except (OSError, ValueError):
            return {}
    readings = keep_strings(load(LIVE_LAST_FILE), load(LIVE_FILE))      # the file alone until the receiver is restarted
    readings = {inv: r for inv, r in readings.items() if str(r.get("ts") or "")[:10] == day}
    reserve = {(v["inverter_id"], int(v["mppt"]), int(v["input_number"]))
               for v in load(MAPPING_FILE).get("col_to_info", {}).values() if v.get("is_reserve")}
    out = {inv: string_verdicts(r["a"], [(inv, k // 2 + 1, k % 2 + 1) in reserve for k in range(len(r["a"]))], r.get("run"))
           for inv, r in readings.items()}
    return max((r["ts"][11:16] for r in readings.values()), default=None), out


_MPPT_STATUS = {"green": "normal", "yellow": "under_observation", "red": "disconnected"}


def _plant2_mppts(day: str) -> tuple[Optional[str], dict]:
    """(HH:MM, {inverter: one entry per MPPT}): VCOM gives this plant the current of an MPPT, not of a string.
    `current` is per connected string, so MPPTs with 3 and 4 strings compare."""
    mppts = _plant2_day(day).get("mppts") or {}
    out, time = {}, None
    for key, m in sorted(mppts.items(), key=lambda kv: (kv[0].split(":")[0], int(kv[0].split(":")[1]))):
        inv, n = key.split(":")
        ratio = num(m.get("ratio_pct"))
        out.setdefault(inv, []).append({
            "mppt": int(n), "input_letter": "", "current": num(m.get("per_string_a")),
            "status": _MPPT_STATUS.get(m.get("status"), "offline"), "is_reserve": False,
            "ratio": None if ratio is None else round(ratio / 100, 3), "inverter_avg": num(m.get("median_a"))})
        time = m.get("ora") or time
    return time, out


@router.get("/strings")
async def get_strings(plant: Optional[str] = None, date: Optional[str] = None):
    return _reply(await asyncio.to_thread(_cached_day, "strings", _strings, plant, date))


def _string_history(pid: str, day: str, inverter: str) -> dict:
    """Every string of one inverter through the day. Plant 1 only: VCOM gives Plant 2 no string currents."""
    out = {"plant": pid, "date": day, "inverter": inverter}
    if pid != "plant1":
        return {**out, **string_history([], [])}

    def vcom() -> list:
        from db.db_manager import get_data_conn
        return [tuple(r) for r in get_data_conn().execute(
            "SELECT ora, mppt_number, input_letter, is_reserve, value FROM corrente_dc_stringhe "
            "WHERE date = ? AND inverter_id = ?", (day, inverter)).fetchall()]

    def logged() -> list:
        if not STRING_HISTORY_DB.exists():
            return []
        conn = sqlite3.connect(STRING_HISTORY_DB, timeout=5)        # only ever read here
        try:
            return [(ts[11:16], json.loads(amps)) for ts, amps in conn.execute(
                "SELECT ts, amps FROM logger_strings WHERE inverter_id = ? AND ts >= ? AND ts < ?", (inverter, day, day + "T99"))]
        finally:
            conn.close()

    def reserve() -> set:
        mapping = json.loads(MAPPING_FILE.read_text("utf-8")).get("col_to_info", {})
        return {(int(v["mppt"]), "AB"[int(v["input_number"]) - 1]) for v in mapping.values()
                if v.get("is_reserve") and v.get("inverter_id") == inverter}
    return {**out, **string_history(_try("vcom string history", [], vcom), _try("logger string history", [], logged),
                                    _try("reserve inputs", set(), reserve))}


@router.get("/strings/history")
async def get_string_history(plant: Optional[str] = None, inverter: Optional[str] = None, date: Optional[str] = None):
    if not inverter or not re.fullmatch(r"[\w.\-]{1,20}", inverter):
        raise HTTPException(status_code=400, detail="Unknown inverter")
    pid, day = _plant_id(plant), _day(date).isoformat()
    cache = PAST_CACHE if day < _today() else TODAY_CACHE
    return _reply(await asyncio.to_thread(_cached, cache, ("string history", pid, day, inverter), _string_history, pid, day, inverter))


# ── /refetch (on-demand VCOM extraction) ─────────────────────────────────────
def _planned() -> list[dict]:
    try:
        actions = json.loads(ACTIONS_FILE.read_text(encoding="utf-8"))
        return [a for a in actions if isinstance(a, dict)] if isinstance(actions, list) else []
    except (OSError, ValueError):
        return []


def _when(value: Optional[str]) -> Optional[str]:
    """'YYYY-MM-DDTHH:MM' or None; anything else is refused."""
    if not value:
        return None
    try:
        return datetime.fromisoformat(value).strftime("%Y-%m-%dT%H:%M")
    except ValueError:
        raise HTTPException(status_code=400, detail="Time not understood")


def _change_planned(change) -> dict:
    """Apply `change(actions, now)` to the list and save it. Done work older than ACTION_KEEP_DAYS is dropped."""
    now = datetime.now().strftime("%Y-%m-%dT%H:%M:%S")
    oldest = (datetime.now() - timedelta(days=ACTION_KEEP_DAYS)).strftime("%Y-%m-%dT%H:%M:%S")
    with _marks_lock:
        actions = [a for a in _planned() if not a.get("done_at") or a["done_at"] >= oldest or a.get("report")]   # a report is kept
        change(actions, now)
        tmp = ACTIONS_FILE.with_suffix(".tmp")
        tmp.write_text(json.dumps(actions, ensure_ascii=False, separators=(",", ":")), encoding="utf-8")
        tmp.replace(ACTIONS_FILE)
    return {"actions": actions}


def _add_planned(title: str, detail: str, plant: str, start: Optional[str], end: Optional[str], alert_id: Optional[str],
                 trackers: Optional[list[int]] = None, kinds: Optional[list[str]] = None, on: Optional[dict] = None,
                 by: Optional[dict] = None, assignee: Optional[dict] = None, more: Optional[dict] = None) -> dict:
    alert = None
    if alert_id:                        # the alert's own words are copied: the entry outlives the alert
        active = _cached(LIVE_CACHE, ("alerts", plant), _all_alerts, [plant])["active"]
        alert = next(({k: a[k] for k in ("origin", "id", "inverter", "type", "trip_time", "message")}
                      for a in active if a["id"] == alert_id), None)
    entry = {"id": uuid.uuid4().hex[:12], "title": title, "detail": detail, "plant": plant, "start": start, "end": end,
             "alert": alert, "trackers": trackers, "kinds": kinds or [], "on": on or {}, "done_at": None,
             "by": (by or {}).get("username"), "by_name": (by or {}).get("name"),
             "assignee": (assignee or {}).get("username"), "assignee_name": (assignee or {}).get("name"), "comments": [], **(more or {})}
    saved = _change_planned(lambda actions, now: actions.append({**entry, "created_at": now}))
    _tell(entry, by or {}, "assigned")
    return saved


def _seen(body: dict, user: dict) -> dict:
    """Without 'plan' a person gets the work assigned to them, nothing else."""
    if _can(user, "plan"):
        return body
    return {**body, "actions": [a for a in body["actions"] if a.get("assignee") == user["username"]]}


def _action_for(action_id: Optional[str], user: dict) -> dict:
    """That action when this person may see it; 404 otherwise (also for one that is someone else's)."""
    found = next((a for a in _seen({"actions": _planned()}, user)["actions"] if a.get("id") == action_id), None)
    if not found:
        raise HTTPException(status_code=404, detail="No such work")
    return found


def _assignee(username: Optional[str]) -> Optional[dict]:
    if not username:
        return None
    account = users.get(username.strip().lower())
    if not account or account["disabled"]:
        raise HTTPException(status_code=400, detail="No such person")
    return account


def _tell(action: dict, by: dict, what: str, text: str = "") -> None:
    """Push to the people of this work other than the one who acted: the assignee, and whoever planned it."""
    words = {"assigned": "Assigned to you", "comment": f"{by.get('name')}: {text}", "photo": f"{by.get('name')} added a photo",
             "done": f"Done by {by.get('name')}", "reopen": f"Reopened by {by.get('name')}"}[what]
    people = {action.get("assignee")} if what == "assigned" else {action.get("assignee"), action.get("by")}

    def send() -> None:
        import push
        for person in people - {None, by.get("username")}:
            push.notify_user(person, str(action.get("plant") or ""), f"task-{action.get('id')}", str(action.get("title") or "Work"), words)
    threading.Thread(target=send, daemon=True).start()


@router.get("/actions")
async def get_actions(request: Request):
    return _reply(_seen({"actions": await asyncio.to_thread(_planned)}, _who(request)))


@router.post("/actions")
async def add_action(request: Request, assignee: Optional[str] = None, title: Optional[str] = None, detail: Optional[str] = None, plant: Optional[str] = None,
                     start: Optional[str] = None, end: Optional[str] = None, alert: Optional[str] = None,
                     tfrom: Optional[int] = None, tto: Optional[int] = None, kinds: Optional[str] = None,
                     inverters: Optional[str] = None, strings: Optional[str] = None, panels: Optional[str] = None,
                     tasks: Optional[str] = None, priority: Optional[str] = None, parts: Optional[str] = None,
                     tools: Optional[str] = None):
    """Plan work, or keep an alert as something to do. start and end are plant time, 'YYYY-MM-DDTHH:MM'.
    tfrom..tto: the tracker numbers the work is on; while it lasts they are not reported as stopped.
    kinds: what is done, comma separated (cleaning, thermography, ...); inverters, strings, panels: what it is on,
    as the person wrote it. Without a title the kinds are the title. assignee: the user name of who does it.
    tasks: ids of the contract tasks this work covers, comma separated. priority: critical | high | medium | low, the
    contract's class of a fault; the times to answer and to be on site count from now.
    parts: a JSON object of the plant parts the work is on (meteo, cabins, cables, ...) with which ones, or "" for all.
    tools: a JSON list of the equipment taken along."""
    user = _need(request, "plan")
    person = _assignee(assignee)
    kind_list = [k.strip()[:30] for k in (kinds or "").split(",") if k.strip()][:8]
    on = {k: v.strip()[:200] for k, v in (("inverters", inverters), ("strings", strings), ("panels", panels)) if v and v.strip()}
    if parts:
        try:
            more_parts = json.loads(parts)
        except ValueError:
            more_parts = None
        if not isinstance(more_parts, dict):
            raise HTTPException(status_code=400, detail="Parts not understood")
        on.update({str(k).strip()[:30]: str(v or "").strip()[:200] for k, v in list(more_parts.items())[:20] if str(k).strip()})
    title = ((title or "").strip() or ", ".join(kind_list))[:120]
    if not title:
        raise HTTPException(status_code=400, detail="A title is needed")
    start, end = _when(start), _when(end)
    if start and end and end < start:
        raise HTTPException(status_code=400, detail="The end is before the start")
    trackers = None
    if tfrom is not None or tto is not None:
        trackers = [tfrom or tto, tto or tfrom]
        if not 1 <= trackers[0] <= trackers[1] <= 9999:
            raise HTTPException(status_code=400, detail="Tracker numbers not understood")
    pid = _plant_id(plant)
    known = {t["id"] for t in contract.load(pid)["tasks"]}
    more: dict = {"tasks": [t for t in dict.fromkeys(x.strip() for x in (tasks or "").split(",")) if t in known][:MAX_TASKS]}
    if tools:
        try:
            names = json.loads(tools)
        except ValueError:
            names = None
        if not isinstance(names, list):
            raise HTTPException(status_code=400, detail="Equipment not understood")
        more["tools"] = [str(t).strip()[:80] for t in names if str(t).strip()][:20]
        taken = work_setup.clash(more["tools"], start, end, _planned())      # equipment is booked by the work that takes it
        if taken:
            raise HTTPException(status_code=400, detail=taken)
    if priority:
        if priority not in contract.SLA:
            raise HTTPException(status_code=400, detail="Unknown priority")
        remote, site = contract.SLA[priority]
        more.update(priority=priority, remote_by=(datetime.now() + timedelta(hours=remote)).strftime("%Y-%m-%dT%H:%M"),
                    site_by=(datetime.now() + timedelta(hours=site)).strftime("%Y-%m-%dT%H:%M"))
    return _reply(await asyncio.to_thread(_add_planned, title, (detail or "").strip()[:1000], pid, start, end, alert, trackers,
                                          kind_list, on, user, person, more))


@router.get("/actions/safety")
async def get_safety(request: Request, id: Optional[str] = None):
    """The safety sheet of planned work as a PDF: its rules, PPE, equipment and the checklist of its tasks."""
    action = _action_for(id, _who(request))
    plant = str(action.get("plant"))
    tasks = {t["id"]: t for t in contract.load(plant)["tasks"]}
    setup = work_setup.load()
    try:
        data = await asyncio.to_thread(work_report.build_safety, action, tasks, plant_name(plant, plant.title()), setup,
                                       work_setup.topics_for(action, setup))
    except ImportError:
        raise HTTPException(status_code=400, detail="The server cannot write PDF files yet: reportlab is not installed on it")
    day = (action.get("start") or action.get("created_at") or "")[:10].replace("-", ".")
    return Response(data, media_type="application/pdf",
                    headers={"Content-Disposition": f'attachment; filename="{day} {plant.upper()} - Scheda di sicurezza.pdf"'})


@router.get("/setup")
async def get_setup(request: Request):
    """Who signs the documents, the equipment to choose from, the emergency numbers and the safety topics."""
    _who(request)
    return _reply({**await asyncio.to_thread(work_setup.load), "bookings": work_setup.bookings(_planned())})


@router.post("/setup")
async def save_setup(request: Request):
    """Admins: replaces the whole setup with the JSON sent."""
    if _who(request)["role"] != "admin":
        raise HTTPException(status_code=403, detail="Only an admin changes the setup")
    try:
        return _reply(await asyncio.to_thread(work_setup.save, await request.json()))
    except ValueError as e:
        raise HTTPException(status_code=400, detail=f"Setup not understood: {e}")


@router.post("/actions/mark")
async def mark_action(request: Request, id: Optional[str] = None, do: Optional[str] = None):
    """do: done | reopen | delete. Deleting needs 'plan'; the assignee can finish and reopen their own work."""
    if do not in ("done", "reopen", "delete") or not id:
        raise HTTPException(status_code=400, detail="Unknown action")
    user = _need(request, "plan") if do == "delete" else _who(request)
    action = _action_for(id, user)

    def change(actions: list, now: str) -> None:
        for a in [a for a in actions if a.get("id") == id]:
            if do == "delete":
                actions.remove(a)
                shutil.rmtree(PHOTO_DIR / id, ignore_errors=True)
            else:
                a["done_at"], a["done_by"] = (now, user["name"]) if do == "done" else (None, None)
    saved = await asyncio.to_thread(_change_planned, change)
    if do == "reopen":
        await asyncio.to_thread(contract.drop_log, str(action.get("plant")), id)
    if do != "delete":
        _tell(action, user, do)
    return _reply(_seen(saved, user))


@router.get("/contract")
async def get_contract(plant: Optional[str] = None):
    """The contract's tasks with when each was last done and is next due. state: late | soon | ok | never (not done
    yet) | daily (checked from remote every day) | none (not scheduled). Empty for a plant without a contract file."""
    return _reply(await asyncio.to_thread(contract.schedule, _plant_id(plant), datetime.now().date()))


@router.post("/actions/close")
async def close_action(request: Request, id: Optional[str] = None):
    """Finishes work with its closing report. JSON, every field optional: found (what was found and done), cause,
    type (ordinary | extraordinary), origin (preventive | predictive | fault), down_from and down_to (plant time, the
    out-of-service period), down_what, cost (EUR), cost_extra (not included in the contract), who (the people on
    site), tasks: [{id, status, note}] for the contract tasks of this work. Each task is written to the contract's
    log; the ones done move their next due date."""
    user = _who(request)
    action = _action_for(id, user)
    try:
        body = await request.json()
    except Exception:
        body = None
    body = body if isinstance(body, dict) else {}

    def words(key: str, size: int) -> str:
        return str(body.get(key) or "").strip()[:size]
    down_from, down_to = _when(words("down_from", 16)), _when(words("down_to", 16))
    if bool(down_from) != bool(down_to) or (down_from and down_to < down_from):
        raise HTTPException(status_code=400, detail="Give the out-of-service start and end, the end after the start")
    try:
        cost = round(float(body["cost"]), 2) if body.get("cost") not in (None, "") else None
    except (TypeError, ValueError):
        raise HTTPException(status_code=400, detail="The expense is not a number")
    if cost is not None and not 0 <= cost < 1e7:
        raise HTTPException(status_code=400, detail="The expense is not a number")
    given = {t.get("id"): t for t in body.get("tasks") or [] if isinstance(t, dict)} if isinstance(body.get("tasks"), list) else {}
    tasks = [{"id": t, "status": given.get(t, {}).get("status") if given.get(t, {}).get("status") in contract.STATUSES else contract.DONE,
              "note": str(given.get(t, {}).get("note") or "").strip()[:300]} for t in action.get("tasks") or []]
    report = {"found": words("found", 2000), "cause": words("cause", 2000),
              "type": words("type", 20) if words("type", 20) in work_report.TYPES else "",
              "origin": words("origin", 20) if words("origin", 20) in work_report.ORIGINS else "",
              "down_from": down_from, "down_to": down_to, "down_what": words("down_what", 200), "cost": cost,
              "cost_extra": bool(body.get("cost_extra")), "who": words("who", 120) or user["name"], "by": user["name"], "tasks": tasks}

    def change(actions: list, now: str) -> None:
        for a in [a for a in actions if a.get("id") == id]:
            a["done_at"], a["done_by"], a["report"] = now, user["name"], report
    saved = await asyncio.to_thread(_change_planned, change)
    plant, today = str(action.get("plant")), _today()
    day = min((action.get("start") or today)[:10], today)          # the day it was planned for, never a day still to come
    company = {t["id"]: t.get("company", "") for t in contract.load(plant)["tasks"]}

    def log() -> None:
        contract.drop_log(plant, id)                                # closed twice: the newer report counts
        contract.add_log(plant, [{"date": day, "task": t["id"], "company": company.get(t["id"], ""), "who": report["who"],
                                  "status": t["status"], "found": t["note"] or report["found"][:300], "part": "", "ref": "app",
                                  "action": id} for t in tasks])
    await asyncio.to_thread(log)
    _tell(action, user, "done")
    return _reply(_seen(saved, user))


@router.get("/actions/report")
async def get_report(request: Request, id: Optional[str] = None):
    """The Word report of finished work, in the layout of the reports sent to the client."""
    action = _action_for(id, _who(request))
    if not action.get("done_at"):
        raise HTTPException(status_code=400, detail="The work is not finished yet")
    plant = str(action.get("plant"))
    tasks = {t["id"]: t for t in contract.load(plant)["tasks"]}
    try:
        data = await asyncio.to_thread(work_report.build, action, tasks, plant_name(plant, plant.title()),
                                       ROOT / "db" / f"report_template_{plant}.docx", PHOTO_DIR / action["id"],
                                       work_setup.load()["author"], work_setup.load()["equipment_info"])
    except ImportError:
        raise HTTPException(status_code=400, detail="The server cannot write Word files yet: python-docx is not installed on it")
    name = f"{action['done_at'][:10].replace('-', '.')} {plant.upper()} - Report intervento.docx"
    return Response(data, media_type="application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                    headers={"Content-Disposition": f'attachment; filename="{name}"'})


@router.post("/actions/assign")
async def assign_action(request: Request, id: Optional[str] = None, user: Optional[str] = None):
    """user: the user name of who does it; empty takes the work back from whoever had it."""
    me_ = _need(request, "plan")
    person = _assignee(user)
    action = _action_for(id, me_)

    def change(actions: list, now: str) -> None:
        for a in [a for a in actions if a.get("id") == id]:
            a["assignee"], a["assignee_name"] = (person["username"], person["name"]) if person else (None, None)
    saved = await asyncio.to_thread(_change_planned, change)
    if person and person["username"] != action.get("assignee"):
        _tell({**action, "assignee": person["username"]}, me_, "assigned")
    return _reply(saved)


def _comment(action_id: str, user: dict, text: str, photo: Optional[str] = None) -> dict:
    def change(actions: list, now: str) -> None:
        for a in [a for a in actions if a.get("id") == action_id]:
            a.setdefault("comments", []).append({"id": uuid.uuid4().hex[:12], "by": user["username"], "name": user["name"],
                                                 "at": now, "text": text, "photo": photo})
    return _change_planned(change)


@router.post("/actions/comment")
async def comment_action(request: Request, id: Optional[str] = None):
    """JSON: text. Anyone who can see the work can write on it."""
    user = _who(request)
    action = _action_for(id, user)
    try:
        text = str((await request.json()).get("text") or "").strip()[:1000]
    except Exception:
        text = ""
    if not text or len(action.get("comments") or []) >= MAX_COMMENTS:
        raise HTTPException(status_code=400, detail="Nothing to add" if not text else "This work has too many comments")
    saved = await asyncio.to_thread(_comment, id, user, text)
    _tell(action, user, "comment", text[:120])
    return _reply(_seen(saved, user))


PHOTO_NAME = re.compile(r"[0-9a-f]{12}\.jpg")


@router.post("/actions/photo")
async def add_photo(request: Request, id: Optional[str] = None, text: Optional[str] = None):
    """The body is one JPEG; it becomes a comment with a photo. text: a caption."""
    user = _who(request)
    action = _action_for(id, user)
    if int(request.headers.get("content-length") or 0) > MAX_PHOTO:
        raise HTTPException(status_code=413, detail="The photo is too large")
    data = await request.body()
    if len(data) > MAX_PHOTO or not data.startswith(b"\xff\xd8\xff"):
        raise HTTPException(status_code=400, detail="Not a JPEG photo")
    if sum(1 for c in action.get("comments") or [] if c.get("photo")) >= MAX_PHOTOS:
        raise HTTPException(status_code=400, detail="This work has too many photos")
    name = uuid.uuid4().hex[:12] + ".jpg"

    def store() -> dict:
        folder = PHOTO_DIR / action["id"]
        folder.mkdir(parents=True, exist_ok=True)
        (folder / name).write_bytes(data)
        return _comment(action["id"], user, (text or "").strip()[:1000], name)
    saved = await asyncio.to_thread(store)
    _tell(action, user, "photo")
    return _reply(_seen(saved, user))


@router.get("/actions/photo")
async def get_photo(request: Request, id: Optional[str] = None, name: Optional[str] = None):
    action = _action_for(id, _who(request))
    path = PHOTO_DIR / action["id"] / (name or "")
    if not PHOTO_NAME.fullmatch(name or "") or not path.is_file():
        raise HTTPException(status_code=404, detail="No such photo")
    return FileResponse(path, media_type="image/jpeg", headers={"Cache-Control": "private, max-age=31536000"})


def _trackers() -> list[dict]:
    """Every tracker's latest reading, as /api/trackers gives it, plus "stop" (see tracker_stop) and the limit used."""
    from db.db_manager import get_all_tracker_status, get_data_conn
    from processor_watchdog_final import load_user_settings
    limit = float(_try("tracker limit", {}, lambda: load_user_settings().get("thresholds") or {}).get("tracker_deviation") or 6.0)
    rows = get_all_tracker_status()
    since = (datetime.now() - timedelta(hours=6)).isoformat()
    history = get_data_conn().execute(
        "SELECT ncu_id, tcu_id, timestamp, actual_angle, target_angle FROM tracker_history "
        "WHERE timestamp >= ? ORDER BY timestamp DESC", (since,)).fetchall()
    before: dict[tuple, tuple] = {}
    newest = {(r.get("ncu_id"), r.get("tcu_id")): str(r.get("last_update") or "") for r in rows}
    for ncu, tcu, ts, actual, target in history:        # newest first: the first one older than the latest reading
        if (ncu, tcu) not in before and str(ts) < newest.get((ncu, tcu), ""):
            before[(ncu, tcu)] = (actual, target)
    under = planned_trackers(_planned())
    return [{**r, "stop": tracker_stop(num(r.get("actual_angle")), num(r.get("target_angle")),
                                       before.get((r.get("ncu_id"), r.get("tcu_id"))), limit), "limit_deg": limit,
             "planned": under.get(int(num(r.get("tracker_no")) or 0))}
            for r in rows]


@router.get("/trackers")
async def get_trackers():
    return JSONResponse(await asyncio.to_thread(_cached, LIVE_CACHE, ("trackers",), lambda: {"rows": _trackers()}))


@router.post("/refetch")
async def start_refetch(request: Request, plant: Optional[str] = None):
    """Runs the web dashboard's own trigger routes. Both answer 400 when an extraction is already running."""
    _need(request, "read")
    pid = _plant_id(plant)
    try:
        if pid == "plant1":
            from dashboard.app import trigger_extraction
            response = await trigger_extraction(None)
        else:
            from dashboard.plant2_routes import api_plant2_extract
            response = await api_plant2_extract(request, date=None)    # its default is a Query object, not None
    except HTTPException:
        raise
    except Exception as e:
        logger.warning(f"[MOBILE] refetch {pid}: {type(e).__name__}: {e}")
        raise HTTPException(status_code=503, detail="Extraction could not be started")
    busy = response.status_code == 400
    return _reply({"started": not busy, "busy": busy, "eta_s": REFETCH_ETA_S[pid]})


_refetch_seen: dict[str, tuple] = {}     # plant -> (last sync, extracting) of the previous GET


def _refetch_status(pid: str) -> dict:
    def last_sync() -> Optional[str]:
        if pid == "plant1":
            # not macro_health.last_sync: the analysis also runs on Logger4000 readings
            from db.db_manager import get_extraction_status
            return max((s["timestamp"] for s in get_extraction_status(_today()).values()
                        if s["status"] == "success" and s["timestamp"]), default=None)
        from plants.plant2.db import get_last_sync_timestamp
        return get_last_sync_timestamp()

    if pid == "plant1":
        busy = PLANT1_BUSY
    else:
        from dashboard.plant2_routes import BUSY_FLAG as busy
    extracting = busy.exists()          # before last_sync: "finished" must never come with an older time
    synced = to_iso(_try(f"{pid} last sync", None, last_sync))
    if _refetch_seen.get(pid) != (synced, extracting):      # new data: the phone refreshes right after this
        _refetch_seen[pid] = synced, extracting
        LIVE_CACHE.clear()
        TODAY_CACHE.clear()
    return {"is_extracting": extracting, "last_sync": synced, "step": _try(f"{pid} step", None, lambda: _refetch_step(pid, busy)) if extracting else None}


def _refetch_step(pid: str, busy: Path) -> str:
    """What the running extraction is doing, in a few words for the phone."""
    if pid != "plant1":
        return "Reading the portal"
    from db.db_manager import get_extraction_status
    began = datetime.fromtimestamp(busy.stat().st_mtime) - timedelta(seconds=5)
    saved = sum(1 for s in get_extraction_status(_today()).values()
                if s["status"] == "success" and s["timestamp"] and datetime.fromisoformat(str(s["timestamp"])) >= began)
    return f"Downloading from VCOM · {saved} reports saved" if saved else "Logging in to VCOM"


@router.get("/refetch")
async def get_refetch(plant: Optional[str] = None):
    return _reply(await asyncio.to_thread(_refetch_status, _plant_id(plant)))


# ── /read (ask the Plant 1 plant PC for a reading now; db/remote_commands.py) ──
READS = {"tracker": "tracker_read_now", "logger": "logger_read_now"}
AGENT_ONLINE_S = 180        # same limit as the web dashboard (remote_commands.js)


def _reads() -> dict:
    from db import remote_commands
    state = remote_commands.status(50)
    agent = state["agent"]
    online = agent.get("status") == "online" and bool(agent.get("received")) and \
        (datetime.now() - datetime.fromisoformat(agent["received"])).total_seconds() < AGENT_ONLINE_S
    newest = {}
    for c in state["commands"]:                 # newest first
        newest.setdefault(c["action"], {k: c[k] for k in ("status", "message", "updated")})
    return {"agent_online": online, "agent_seen": agent.get("received"), **{source: newest.get(action) for source, action in READS.items()}}


@router.get("/read")
async def get_reads():
    return _reply(await asyncio.to_thread(_reads))


@router.post("/read")
async def start_read(request: Request, source: Optional[str] = None):
    """Only the two 'read now' commands: the correction commands stay on the web dashboard."""
    _need(request, "read")
    if source not in READS:
        raise HTTPException(status_code=400, detail="Unknown source")
    from db import remote_commands
    try:
        await asyncio.to_thread(remote_commands.send, READS[source], {}, "app")
    except ValueError:
        pass                                    # the same read is already running: its state is the answer
    except Exception as e:                      # no key file, broker down
        logger.warning(f"[MOBILE] read {source}: {type(e).__name__}: {e}")
        raise HTTPException(status_code=503, detail="The command could not be sent")
    return _reply(await asyncio.to_thread(_reads))


# ── /app (in-app update) ─────────────────────────────────────────────────────
APK_DIR = ROOT / "android-app" / "release"


def latest_apk(folder: Path = None) -> Optional[tuple[Path, str, int]]:
    """(file, version name, version code) of the newest release, from names like PV-Monitor-1.1.0-2.apk.
    ponytail: the version is read from the file name (release.ps1 writes it), not from inside the APK."""
    import re
    found = []
    for path in (folder or APK_DIR).glob("*.apk"):
        m = re.fullmatch(r".+-(\d+(?:\.\d+)*)-(\d+)\.apk", path.name)
        if m:
            found.append((int(m.group(2)), m.group(1), path))
    if not found:
        return None
    code, name, path = max(found)
    return path, name, code


@router.get("/app")
async def get_app():
    apk = latest_apk()
    if not apk:
        return {"version_code": None, "version_name": None, "size": None}
    return {"version_code": apk[2], "version_name": apk[1], "size": apk[0].stat().st_size}


@router.get("/app/apk")
async def get_app_apk():
    from fastapi.responses import FileResponse
    apk = latest_apk()
    if not apk:
        raise HTTPException(status_code=404, detail="No release on the server")
    return FileResponse(apk[0], media_type="application/vnd.android.package-archive", filename=apk[0].name)


# ── /devices (push tokens) ───────────────────────────────────────────────────
async def _device(request: Request, action: str) -> JSONResponse:
    try:
        body = await request.json()
    except Exception:
        body = None
    token = body.get("token") if isinstance(body, dict) else None
    if not isinstance(token, str) or not token.strip() or len(token) > MAX_TOKEN:
        raise HTTPException(status_code=400, detail="Invalid token")

    def run() -> None:
        import push
        if action == "register_device":
            push.register_device(token.strip(), _login_name(request) or None)
        else:
            getattr(push, action)(token.strip())

    try:
        await asyncio.to_thread(run)
    except Exception as e:              # type only: never log the token
        logger.warning(f"[MOBILE] {action}: {type(e).__name__}")
        raise HTTPException(status_code=503, detail="Push notifications unavailable")
    return _reply({"ok": True})


@router.post("/devices")
async def add_device(request: Request):
    return await _device(request, "register_device")


@router.delete("/devices")
async def remove_device(request: Request):
    return await _device(request, "unregister_device")
