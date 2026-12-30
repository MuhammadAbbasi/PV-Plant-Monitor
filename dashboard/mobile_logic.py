"""Pure functions for the mobile API. Standard library only."""
import copy
import ipaddress
import json
import math
import os
import re
import threading
import time
from concurrent.futures import Future
from datetime import datetime, timedelta
from pathlib import Path

MASK = "***"
_SECRET_KEYS = ("token", "password", "secret", "api_key")
_SEVERITY_RANK = {"red": 0, "yellow": 1, "grey": 2}


def plant_state(age_s: int | None, is_daylight: bool, has_data_today: bool, stale_after_s: int = 2700) -> str:
    if not has_data_today:
        return "nodata"
    if not is_daylight:
        return "night"
    if age_s is None or age_s > stale_after_s:
        return "stale"
    return "ok"


def inverter_totals(rows: list, bridge_s: int = 7200) -> tuple[str, float, float] | None:
    """(time, kW, kWh) from (ISO time, inverter, kW) rows in time order. Energy: each inverter's own readings
    joined by straight lines and added up. Power: the sum at the newest time at which all of them answered.
    A single inverter often misses readings for an hour or more while it produces, so up to bridge_s is joined.
    # ponytail: a longer silence counts as no energy; estimate it from the other inverters if that matters."""
    last, energy, at = {}, 0.0, {}
    for ts, inv, kw in rows:
        t = datetime.fromisoformat(ts[:19])
        if inv in last and 0 < (t - last[inv][0]).total_seconds() <= bridge_s:
            energy += (last[inv][1] + kw) / 2 * (t - last[inv][0]).total_seconds() / 3600
        last[inv] = (t, kw)
        at.setdefault(ts[:19], []).append(kw)
    whole = [ts for ts, values in at.items() if len(values) == len(last)]
    return (max(whole), round(sum(at[max(whole)]), 1), round(energy, 1)) if whole else None


def to_iso(ts: str | None, date_str: str | None = None) -> str | None:
    """ISO 'YYYY-MM-DDTHH:MM:SS' from a full timestamp, or from 'HH:MM' plus date_str; None if unparsable."""
    if not isinstance(ts, str):
        return None
    for candidate in (ts, f"{date_str} {ts}" if date_str else None):
        try:
            return datetime.fromisoformat(candidate).strftime("%Y-%m-%dT%H:%M:%S")
        except (TypeError, ValueError):
            pass
    return None


def _text(value) -> str:
    """The app declares these fields as strings: a number must not reach it as a number."""
    return "" if value is None else str(value)


def normalize_alert(raw: dict, plant: str, origin: str, date_str: str | None = None) -> dict:
    if not isinstance(raw, dict):
        raw = {}
    severity = raw.get("severity")
    return {
        "id": _text(raw.get("id")),
        "plant": plant,
        "origin": origin,
        "inverter": _text(raw.get("inverter")),
        "type": _text(raw.get("type")),
        "severity": severity if severity in ("red", "yellow", "grey") else "grey",
        "trip_time": to_iso(raw.get("trip_time"), date_str),
        "recovery_time": to_iso(raw.get("recovery_time"), date_str),
        "message": _text(raw.get("message")),
    }


# Alarm classes, after ISA-18.2: an alarm is what needs someone to act; the rest is information.
_NOW = ("INVERTER SCATTATO", "POTENZA AC CRITICA", "DC CRITICO", "CORRENTE DC STRINGA", "TRACKER", "PLANT OUTAGE")
_PLAN = ("GUASTO ISOLAMENTO", "AVVISO DC", "CORRENTE DC", "SENSORE IRRAGGIAMENTO", "POST-PRODUCTION DROP")
_COMMS = ("COMUNICAZIONE PERSA", "CABINA OFFLINE", "DATI CABINA ASSENTI", "COLLEGAMENTO INSTABILE", "LINK MQTT PERSO", "PORTALE VCOM DOWN",
          "INTERNAL GAP")
COMMS_NOW_S = 3600              # energy data silent this long needs someone
TRACKER_COMMS_NOW_S = 7200      # trackers report less often
PERSISTENT_S = 86400            # a low PR or low power that lasts a day is worth planning a check


def alert_class(alert: dict, now: datetime | None = None) -> str:
    """"now" (act at once), "plan" (act in time) or "info" (read only). `alert` has type, severity, origin, trip_time."""
    kind = str(alert.get("type") or "").upper()
    try:
        age = ((now or datetime.now()) - datetime.fromisoformat(str(alert.get("trip_time"))[:19])).total_seconds()
    except ValueError:
        age = None                                  # unknown start: never old enough
    if kind == "TRACKER OFFLINE DI MASSA":
        return "now" if age is not None and age >= TRACKER_COMMS_NOW_S else "info"
    if kind in _COMMS:
        return "now" if age is not None and age >= COMMS_NOW_S else "info"
    if alert.get("origin") == "power_limit":
        return "now" if alert.get("severity") == "red" else "plan"
    if kind in _NOW:
        return "now" if alert.get("severity") == "red" else "plan"
    if kind in _PLAN:
        return "plan"
    return "plan" if age is not None and age >= PERSISTENT_S else "info"      # PR, power below the median, the rest


def alert_key(alert: dict) -> str:
    return "|".join((alert.get("plant") or "", alert.get("origin") or "", alert.get("id") or ""))


def handled(alert: dict, marks: dict, now: datetime | None = None) -> dict | None:
    """The mark someone put on this alert (done, read, or later until a time), while it still applies:
    a new trip of the same alert, or a postponement that has run out, opens it again."""
    mark = marks.get(alert_key(alert))
    if not isinstance(mark, dict) or mark.get("trip") != alert.get("trip_time"):
        return None
    if mark.get("until") and mark["until"] <= (now or datetime.now()).strftime("%Y-%m-%dT%H:%M:%S"):
        return None
    return {k: mark.get(k) for k in ("do", "until", "at")}


STILL_DEG = 1.0         # a tracker that turned less than this between two readings did not move


def tracker_stop(actual, target, before: tuple | None, limit: float) -> str:
    """"none", "suspected" or "confirmed" for one tracker. `before` is its previous reading (actual, target).
    Off its target once is only a suspicion: the next reading confirms it when the tracker is still off and has
    not turned. One that is off but turning is catching up, so it stays a suspicion."""
    if actual is None or target is None or abs(actual - target) <= limit:
        return "none"
    if not before or before[0] is None or before[1] is None:
        return "suspected"
    was_off = abs(before[0] - before[1]) > limit
    return "confirmed" if was_off and abs(actual - before[0]) <= STILL_DEG else "suspected"


def power_limit_alerts(state: dict) -> tuple[list[dict], list[dict]]:
    """(active, history) from the content of db/power_limit.json (Plant 1 only)."""
    state = state if isinstance(state, dict) else {}
    latest = state.get("latest")
    latest = latest if isinstance(latest, dict) else {}
    active = [normalize_alert({
        "id": f"PL_{p.get('tx')}-{p.get('inverter')}"      # one inverter can have several kinds of problem
              + (f"_{p['kind']}" if p.get("kind") not in (None, "", "limit") else ""),
        "inverter": f"{p.get('tx')}-{p.get('inverter')}",
        "type": p.get("status"),
        "severity": "red" if p.get("level") == "critical" else "yellow",
        "trip_time": p.get("since"),
        "message": p.get("detail"),
    }, "plant1", "power_limit") for p in latest.get("problems") or [] if isinstance(p, dict)]
    history = [normalize_alert({
        "id": f"PL_EVT_{e.get('time')}_{i}",   # one payload stamps all its events with the same time
        "type": e.get("type"),
        "severity": "red" if e.get("level") == "critical" else "grey",
        "trip_time": e.get("time"),
        "message": e.get("text"),
    }, "plant1", "power_limit") for i, e in enumerate(state.get("events") or [])
        if isinstance(e, dict) and e.get("type") != "reminder"]
    return active, history


def sort_alerts(alerts: list[dict]) -> list[dict]:
    """Red, yellow, grey; newest trip_time first inside a severity, None last."""
    newest_first = sorted(alerts, key=lambda a: a.get("trip_time") or "", reverse=True)
    return sorted(newest_first, key=lambda a: _SEVERITY_RANK.get(a.get("severity"), 2))


def _inverter_key(name: str) -> str:
    """'INV TX3-01', 'TX3-INV01' and 'TX3-01' are the same inverter."""
    m = re.search(r"TX(\d+)\D+(\d+)", name.upper())
    return f"TX{m[1]}-{int(m[2]):02d}" if m else name.strip().upper()


def _is_opening(event: dict, problem: dict) -> bool:
    """True if a power-limit history event announced `problem`. The event is stamped some readings after the
    start of the problem and names it in its text: "TX3: ... 3 letture consecutive, dalle 08:10"."""
    start, time_, text = problem["trip_time"], event["trip_time"], event["message"]
    if event["origin"] != "power_limit" or event["type"] not in ("problem", "not_following_ppc") or not start or not time_:
        return False
    inverter = _inverter_key(problem["inverter"])
    named = {_inverter_key(name) for name in re.findall(r"TX\d+-INV\d+", text)}
    if inverter not in named and f"{inverter.partition('-')[0]}: tutti" not in text:
        return False
    return time_ == start or (time_[:10] == start[:10] and time_ > start and f"dalle {start[11:16]}" in text)


def dedupe_alerts(active: list[dict], history: list[dict]) -> tuple[list[dict], list[dict]]:
    """(active sorted by sort_alerts, history in the given order) without repeats; the first one is kept.
    Also dropped: history entries that are still active, the opening events of open power-limit problems, and
    active power-limit problems that another origin already lists for the same inverter and type."""
    def key(a: dict, with_time: bool) -> tuple:
        if a["id"] and not a["id"].startswith("PL_EVT_"):       # those ids hold a list index: not stable
            return a["plant"], a["origin"], a["id"], a["trip_time"] if with_time else None
        return a["plant"], a["origin"], _inverter_key(a["inverter"]), a["type"], a["trip_time"], a["message"]

    def problem(a: dict) -> tuple:
        return a["plant"], _inverter_key(a["inverter"]), a["type"].casefold()

    def unique(alerts: list[dict], with_time: bool, seen: set) -> list[dict]:
        out = []
        for a in alerts:
            if key(a, with_time) not in seen:
                seen.add(key(a, with_time))
                out.append(a)
        return out

    listed = {problem(a) for a in active if a["origin"] != "power_limit" and a["inverter"]}
    active = unique([a for a in sort_alerts(active) if a["origin"] != "power_limit" or problem(a) not in listed],
                    False, set())
    limits = [a for a in active if a["origin"] == "power_limit"]
    history = [h for h in history if not any(_is_opening(h, p) for p in limits)]
    return active, unique(history, True, {key(a, True) for a in active})


def bucket_5min(minute_values: dict[int, float | None]) -> list[float | None]:
    """288 slots, each the mean of its non-null minutes. Keys are minutes of day 0..1439."""
    slots = [[] for _ in range(288)]
    for minute, value in minute_values.items():
        if value is not None:
            slots[minute // 5].append(value)
    return [sum(s) / len(s) if s else None for s in slots]


SLOT_TIMES = [f"{s // 12:02d}:{s % 12 * 5:02d}" for s in range(288)]


def num(value) -> float | None:
    """Finite float, or None for anything else ('x', '', NaN, infinity, None, bool)."""
    if value is None or isinstance(value, bool):
        return None
    try:
        out = float(value.replace(",", ".") if isinstance(value, str) else value)
    except (TypeError, ValueError):
        return None
    return out if math.isfinite(out) else None


def unless_missing(value, has_ac: bool) -> float | None:
    """The analyzers sum missing inverters to 0: a 0 with no inverter reporting is no data, not zero."""
    value = num(value)
    return None if value == 0 and not has_ac else value


def minute_of(ora) -> int | None:
    """Minute of the day from 'HH:MM[:SS]' or VCOM's H.MM (12.05 = 12:05, text or number)."""
    try:
        if isinstance(ora, str) and ":" in ora:
            hours, minutes = (int(x) for x in ora.split(":")[:2])
        else:
            value = float(ora)
            hours, minutes = int(value), round((value - int(value)) * 100)
    except (TypeError, ValueError, OverflowError):
        return None
    total = hours * 60 + minutes
    return total if 0 <= total < 1440 else None


def day_slots(oras: list, values: list) -> list[float | None]:
    """288 five-minute slots from parallel lists of times and raw values."""
    minutes = {minute_of(o): num(v) for o, v in zip(oras, values)}
    minutes.pop(None, None)
    return [None if v is None else round(v, 1) for v in bucket_5min(minutes)]


def newest_slot(values: list) -> int | None:
    return next((i for i in reversed(range(len(values))) if values[i] is not None), None)


def logger_source(filled: dict[str, set[int]], minute: int | None, reporting: int) -> tuple[str, str | None]:
    """(vcom|logger|none, 'HH:MM' since when it is logger) of the reading at `minute` with `reporting` inverters.
    `filled` is logger_fill.filled_minutes(): the minutes of each inverter that came from the Logger4000."""
    if minute is None or not reporting:
        return "none", None

    def mostly_logger(m: int) -> bool:
        return sum(m in minutes for minutes in filled.values()) * 2 > reporting

    if not mostly_logger(minute):
        return "vcom", None
    while mostly_logger(minute - 1):
        minute -= 1
    return "logger", f"{minute // 60:02d}:{minute % 60:02d}"


def merge_power(vcom: list, logger: list) -> tuple[list, str]:
    """VCOM value, else logger value; source string marks each slot v / l / -."""
    power, source = [], []
    for v, lg in zip(vcom, logger, strict=True):
        power.append(v if v is not None else lg)
        source.append("v" if v is not None else "l" if lg is not None else "-")
    return power, "".join(source)


def source_string(vcom_minutes: set[int], logger_minutes: set[int], slots: list[int]) -> str:
    out = []
    for s in slots:
        minutes = range(s * 5, s * 5 + 5)
        v = sum(m in vcom_minutes for m in minutes)
        lg = sum(m in logger_minutes for m in minutes)
        out.append("-" if not (v or lg) else "l" if lg > v else "v")
    return "".join(out)


def heat_row(values: dict[int, float], logger_minutes: set[int], slots: list[int]) -> tuple[list, str]:
    """(kW per slot, source per slot) of one inverter from {minute: kW}; null kW and '-' always go together."""
    buckets = bucket_5min(values)
    minutes = {m for m, v in values.items() if v is not None}
    return ([None if buckets[s] is None else round(buckets[s], 1) for s in slots],
            source_string(minutes - logger_minutes, minutes & logger_minutes, slots))


def mask_settings(settings: dict) -> dict:
    """Deep copy with every secret-looking string value replaced by '***'."""
    def walk(node):
        items = node.items() if isinstance(node, dict) else enumerate(node) if isinstance(node, list) else ()
        for key, value in items:
            if isinstance(value, str) and any(k in str(key).lower() for k in _SECRET_KEYS):
                node[key] = MASK
            else:
                walk(value)
        return node
    return walk(copy.deepcopy(settings))


def strip_masked(patch: dict) -> dict:
    """Copy of patch without '***' values and blank secrets, so saving it keeps the stored secrets."""
    def blank_secret(key, value):
        blank = value is None or (isinstance(value, str) and not value.strip())
        return blank and any(k in str(key).lower() for k in _SECRET_KEYS)

    def walk(node):
        if isinstance(node, dict):
            return {k: walk(v) for k, v in node.items() if v != MASK and not blank_secret(k, v)}
        if isinstance(node, list):
            return [walk(v) for v in node]
        return node
    return walk(patch)


def read_settings(path: Path) -> dict:
    """The stored settings. Raises when the file cannot be read or is not a JSON object: saving on top
    of the defaults instead would wipe the stored secrets."""
    settings = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(settings, dict):
        raise ValueError("not a JSON object")
    return settings


def write_settings(path: Path, settings: dict) -> None:
    """Replace the file in one step, so no other process ever reads half of it."""
    tmp = path.with_name(path.name + ".tmp")
    try:
        tmp.write_text(json.dumps(settings, indent=4), encoding="utf-8")
        for attempt in range(5):
            try:
                os.replace(tmp, path)
                return
            except PermissionError:         # Windows: another process has the file open for a moment
                if attempt == 4:
                    raise
                time.sleep(0.05)
    finally:
        tmp.unlink(missing_ok=True)


def client_key(addr: str) -> str:
    """Limiter key: IPv6 by /64 (one subscriber owns the whole block), anything else as-is."""
    try:
        ip = ipaddress.ip_address(addr)
        if ip.version == 4:
            return addr
        if ip.ipv4_mapped:
            return str(ip.ipv4_mapped)
        return str(ipaddress.ip_network(addr + "/64", strict=False))
    except ValueError:
        return addr


class TtlCache:
    """Values kept for ttl_s seconds, at most max_entries (oldest dropped first). Thread-safe.
    Concurrent calls for one key run fn once and share its result, or its exception. Exceptions are not kept."""

    def __init__(self, ttl_s: float, max_entries: int = 64) -> None:
        self.ttl_s = ttl_s
        self.max_entries = max_entries
        self._lock = threading.Lock()
        self._done: dict = {}       # key -> (expiry, value)
        self._running: dict = {}    # key -> Future

    def get_or_compute(self, key, fn, now: float | None = None):
        with self._lock:
            hit = self._done.get(key)
            if hit and (time.monotonic() if now is None else now) < hit[0]:
                return hit[1]
            future = self._running.get(key)
            first = future is None
            if first:
                future = self._running[key] = Future()
        if not first:
            return future.result()
        try:
            value = fn()
        except BaseException as e:
            with self._lock:
                if self._running.get(key) is future:
                    del self._running[key]
            future.set_exception(e)
            raise
        with self._lock:
            if self._running.get(key) is future:        # else cleared meanwhile: the value may be old
                del self._running[key]
                self._done.pop(key, None)
                while len(self._done) >= self.max_entries:
                    del self._done[next(iter(self._done))]
                self._done[key] = ((time.monotonic() if now is None else now) + self.ttl_s, value)
        future.set_result(value)
        return value

    def clear(self) -> None:
        with self._lock:
            self._done.clear()
            self._running.clear()


class LoginLimiter:
    """Locks a client for lock_s seconds after max_fails failed logins."""

    MAX_CLIENTS = 10_000

    def __init__(self, max_fails: int = 5, lock_s: int = 300) -> None:
        self.max_fails = max_fails
        self.lock_s = lock_s
        # ponytail: in-memory, per-process, not thread-safe; old entries go only above MAX_CLIENTS (full scan per fail there)
        self._fails: dict[str, tuple[int, float]] = {}   # client -> (count, last fail time)

    def allowed(self, client: str, now: float) -> bool:
        count, last = self._fails.get(client, (0, 0.0))
        if count < self.max_fails:
            return True
        if now - last < self.lock_s:
            return False
        self._fails.pop(client, None)   # a parallel request may have removed it already
        return True

    def fail(self, client: str, now: float) -> None:
        count, last = self._fails.get(client, (0, now))
        self._fails[client] = (1 if now - last > self.lock_s else count + 1, now)
        if len(self._fails) > self.MAX_CLIENTS:
            for old in [c for c, (_, t) in list(self._fails.items()) if now - t > self.lock_s]:
                self._fails.pop(old, None)

    def ok(self, client: str) -> None:
        self._fails.pop(client, None)


def keep_strings(last: dict, payload: dict) -> dict:
    """{inverter: {ts, a, run}}: `last` with every inverter that answered in this Logger4000 reading replaced.
    The logger often fails to connect for some minutes; the strings then keep their newest real reading."""
    out = dict(last)
    for tx in payload.get("transformers") or []:
        if tx.get("error"):
            continue
        for i in tx.get("inverters") or []:
            if i.get("online") and i.get("answered", True) and i.get("a"):
                out[f"{tx['tx']}-{int(i['num']):02d}"] = {"ts": payload.get("timestamp"), "a": i["a"], "run": bool(i.get("run"))}
    return out


def string_verdicts(amps: list, reserve: list[bool], running: bool) -> list[dict]:
    """The 24 inputs of an inverter judged by the plant's string rules (db_manager.get_latest_string_telemetry):
    against the average of the strings above 0.5 A, and only when that average is above 2 A, under 0.2 A is
    disconnected and under 75 % is under observation. An inverter that is not running has no verdict."""
    values = [num(a) for a in amps]
    producing = [a for a, r in zip(values, reserve) if not r and a is not None and a > 0.5]
    mean = sum(producing) / len(producing) if producing else 0.0
    out = []
    for k, (a, r) in enumerate(zip(values, reserve)):
        ratio = round(a / mean, 3) if a is not None and mean > 0 else None
        if r:
            status = "reserve"
        elif a is None or not running:
            status = "offline"
        elif mean > 2.0 and a < 0.2:
            status = "disconnected"
        elif mean > 2.0 and ratio < 0.75:
            status = "under_observation"
        else:
            status = "normal"
        out.append({"mppt": k // 2 + 1, "input_letter": "AB"[k % 2], "current": a, "status": status,
                    "is_reserve": r, "ratio": ratio, "inverter_avg": round(mean, 2)})
    return out


# Shared instance: app.py is loaded twice (__main__ and dashboard.app), this module only once.
login_limiter = LoginLimiter()


def _planned_span(action: dict) -> tuple[datetime, datetime] | None:
    """Start and end of planned work; without an end it lasts to the end of its day. None without a usable start."""
    try:
        start = datetime.fromisoformat(action["start"])
        end = datetime.fromisoformat(action["end"]) if action.get("end") else datetime.combine(start.date(), datetime.max.time())
        return start, end
    except (KeyError, TypeError, ValueError):
        return None


def planned_trackers(actions: list[dict], now: datetime | None = None) -> dict[int, str]:
    """Tracker number -> title of the open planned work it is under right now. Such a tracker is where someone
    put it: it is not reported as stopped. Work with no start silences nothing."""
    now = now or datetime.now()
    under: dict[int, str] = {}
    for a in actions:
        span, numbers = _planned_span(a), a.get("trackers")
        if a.get("done_at") or not span or not numbers or not span[0] <= now <= span[1]:
            continue
        try:
            for n in range(int(numbers[0]), int(numbers[1]) + 1):
                under.setdefault(n, str(a.get("title") or ""))
        except (TypeError, ValueError, IndexError):
            continue
    return under


REMIND_BEFORE_S = 1800      # the phones are told half an hour before planned work starts
REMIND_LATE_S = 7200        # ... and not at all once it started this long ago (the server was off)


def planned_due(actions: list[dict], told: set[str], now: datetime | None = None) -> list[dict]:
    """Open planned work about to start that the phones were not told about yet."""
    now = now or datetime.now()
    due = []
    for a in actions:
        span = _planned_span(a)
        if a.get("done_at") or not span or a.get("id") in told:
            continue
        if -REMIND_LATE_S <= (span[0] - now).total_seconds() <= REMIND_BEFORE_S:
            due.append(a)
    return due


def string_slot_rows(payload: dict) -> list[tuple[str, str, list]]:
    """[(5-minute slot 'YYYY-MM-DDTHH:MM', inverter, its string currents)] of one Logger4000 reading, for the
    inverters that answered. One row per inverter and slot is kept, so a day is about 10 000 rows."""
    ts = str(payload.get("timestamp") or "")
    if len(ts) < 16 or not ts[14:16].isdigit():
        return []
    slot = ts[:14] + f"{int(ts[14:16]) // 5 * 5:02d}"
    return [(slot, inv, r["a"]) for inv, r in keep_strings({}, payload).items()]


def string_history(vcom: list, logged: list, reserve: set = frozenset()) -> dict:
    """One inverter's strings through one day: {source, time, rows: [{label, reserve, a}]}.
    vcom: (HH:MM, mppt, letter, is_reserve, amps); logged: (HH:MM, [amps of inputs 1A, 1B, 2A, ...]).
    VCOM where it measured anything that day, else the Logger4000. Only the hours with current are kept."""
    series: dict[tuple, dict[int, float]] = {}
    spare = set(reserve)
    if any(v[4] is not None for v in vcom):
        source = "vcom"
        for ora, mppt, letter, is_reserve, amps in vcom:
            key, minute = (int(mppt), str(letter)), minute_of(ora)
            series.setdefault(key, {})
            if is_reserve:
                spare.add(key)
            if amps is not None and minute is not None:
                series[key][minute // 5] = amps
    else:
        source = "logger" if logged else "none"
        for ora, amps in logged:
            minute = minute_of(ora)
            for k, a in enumerate(amps or []):
                series.setdefault((k // 2 + 1, "AB"[k % 2]), {})
                if a is not None and minute is not None:
                    series[(k // 2 + 1, "AB"[k % 2])][minute // 5] = a
    live = sorted({s for values in series.values() for s, a in values.items() if a > 0})
    slots = list(range(live[0], live[-1] + 1)) if live else []
    return {"source": source if slots else "none", "time": [SLOT_TIMES[s] for s in slots],
            "rows": [{"label": f"{m}{letter}", "reserve": (m, letter) in spare,
                      "a": [None if values.get(s) is None else round(values[s], 2) for s in slots]}
                     for (m, letter), values in sorted(series.items())] if slots else []}
