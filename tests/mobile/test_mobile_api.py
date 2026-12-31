"""Runs the /api/mobile builders against stubbed FastAPI, databases and watchdog (standard library only)."""
import asyncio
import json
import os
import sys
import sqlite3
import tempfile
from datetime import datetime, timedelta
from pathlib import Path
from types import ModuleType, SimpleNamespace

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))


def module(name, **attrs):
    m = sys.modules[name] = ModuleType(name)
    m.__dict__.update(attrs)
    return m


class HTTPException(Exception):
    def __init__(self, status_code, detail=""):
        self.status_code, self.detail = status_code, detail


ADMIN = SimpleNamespace(headers={})          # no login name: the shared login, a full admin


class Router:
    def __init__(self, **kw):
        self.kw = kw

    def _route(self, path):
        return lambda fn: fn
    get = post = delete = _route


class Frame(dict):
    """The two things mobile_api needs from a DataFrame: .columns and df[col].tolist()."""
    columns = property(lambda self: list(self))

    def __getitem__(self, key):
        return SimpleNamespace(tolist=lambda: dict.__getitem__(self, key))


module("fastapi", APIRouter=Router, Depends=lambda f: f, HTTPException=HTTPException, Request=object)
module("fastapi.responses", FileResponse=lambda path, **kw: Path(path).read_bytes(), Response=lambda data, **kw: data, JSONResponse=lambda body, headers=None: json.loads(json.dumps(body, allow_nan=False)))
DB = module("db.db_manager")
FILL = module("db.logger_fill", FILL_TAG="Logger4000")
module("db", db_manager=DB, logger_fill=FILL)
LAYOUT = module("db.surveyed_map_helpers")
MAM = module("plants.plant2.db")
module("plants", plant_name=lambda pid, default: default)
module("plants.plant2", db=MAM)
module("plants.plant2.analyzer", _find_col=lambda row, *kws: next(      # same rule as the real one
    (float(v) for k, v in row.items() if v is not None and all(w.lower() in k.lower() for w in kws)), None))
SUN = [0.0, 23.59]                                      # always day unless a test says otherwise
module("processor_watchdog_final", calculate_sunrise=lambda d: tuple(SUN),
       format_ora=lambda v: f"{int(v):02d}:{round(v % 1 * 100):02d}")
PUSH = module("push")

import dashboard.mobile_api as api

NOW = datetime.now()
TODAY = NOW.strftime("%Y-%m-%d")
api.POWER_LIMIT_FILE = Path(tempfile.gettempdir()) / "no-such-power-limit.json"


def ago(**kw):
    return NOW - timedelta(**kw)


def slot(t):
    return (t.hour * 60 + t.minute) // 5


def plant1(read_at=NOW, ac=50000.0, **mh):
    return {"macro_health": {"total_inverters": 36, "online": 35, "total_ac_power_mw": 1.8, "total_energy_mwh": 31.2,
                             "avg_pr": 81.0, "poa": 712.0, "last_sync": NOW.isoformat(timespec="seconds"), **mh},
            "inverter_health": {"INV TX1-01": {"ac_v": ac, "data_time": read_at.strftime("%H:%M")}},
            "sensor_data": {"Irraggiamento (JB1_POA-1) [W/m]": 712.0},
            "active_anomalies": [{"id": "G", "type": "INVERTER SCATTATO", "severity": "red", "trip_time": "09:40"}], "historical_trail": []}


def plant2(kw, inv, ora, ac=None):
    return {"date": TODAY, "eval_ora": "00:00",         # not the reading time on a re-analysed day
            "macro_health": {"total_ac_power_kw": kw[-1], "daily_energy_kwh": 10.0, "online": 20, "poa_wm2": 500.0,
                             "latest_time": ora[-1]},
            "inverters": {"1.1": {"ac_v": ac}}, "active_anomalies": [], "historical_trail": [],
            "intraday": {"ora": ora, "plant_kw": kw, "inv_sum_kw": inv, "poa_wm2": [500.0] * len(ora)}}


def power_history(vcom, logger):
    """series given as {slot: kW} for the whole day, like get_active_power_history."""
    return {"timestamps": [f"{TODAY}T{t}:00" for t in api.SLOT_TIMES], "series": [
        {"name": "Impianto (VCOM)", "unit": "kW", "data": [vcom.get(i) for i in range(288)]},
        {"name": "Logger4000 inverter diverso [%]", "unit": "%", "data": [99.0] * 288},
        {"name": "Logger4000 (36 inv.)", "unit": "kW", "data": [logger.get(i) for i in range(288)]}]}


def probe(row):
    """A connection whose every query answers `row`: None is a day without rows."""
    return SimpleNamespace(execute=lambda *a: SimpleNamespace(fetchone=lambda: row))


def setup(snap=None, latest=TODAY, history=None, mam=None):
    for cache in (api.LIVE_CACHE, api.TODAY_CACHE, api.ENERGY_CACHE, api.PAST_CACHE):
        cache.clear()
    SUN[:] = [0.0, 23.59]
    api.LIMIT_HISTORY_DB = Path("no-logger-history.db")       # never the live one
    api.MARKS_FILE = Path("no-alert-marks.json")
    api.ACTIONS_FILE = Path("no-planned-actions.json")
    api.LIVE_FILE = Path("no-live-reading.json")
    DB.get_latest_snapshot_date = lambda: latest
    DB.load_latest_valid_snapshot = lambda d: snap
    DB.load_latest_snapshot = lambda d: snap if d == latest else None
    DB.get_active_power_history = lambda *a: history or {"timestamps": [], "series": []}
    DB._load_wide_metric = lambda table, day: None
    DB.get_data_conn = lambda: probe(None)
    MAM.load_snapshot = lambda d=None: mam if d in (None, TODAY) else None
    MAM.get_last_sync_timestamp = lambda: NOW.isoformat(timespec="seconds")
    FILL.filled_minutes = lambda day: {}
    MAM.load_config = lambda: {"name": "Plant 2", "capacity_kwp": 7295.96, "total_inverters": 20}
    MAM.get_metric_table = lambda d, m: {}
    DB.get_extraction_status = lambda d: {}
    DB.get_available_inverters = lambda: ["TX1-01", "TX1-02"]
    LAYOUT.load_surveyed_layout = lambda: {"strings": [{"inverter": f"TX1-INV0{n}"} for n in (1, 1, 1, 2)]}


def fails(status, fn, *args):
    try:
        fn(*args)
    except HTTPException as e:
        assert e.status_code == status, e.status_code
    else:
        raise AssertionError("no HTTPException")


def plant(pid):
    return next(p for p in api._plants()["plants"] if p["id"] == pid)


def test_plants_ok():
    minute = NOW.hour * 60 + NOW.minute
    setup(plant1())
    assert (plant("plant1")["source"], plant("plant1")["logger_since"]) == ("vcom", None)
    DB.get_active_power_history = None                              # too heavy for a 60 s poll
    FILL.filled_minutes = lambda day: {"TX1-01": {minute}}
    p = plant("plant1")
    assert (p["state"], p["power_kw"], p["energy_today_kwh"], p["pr"]) == ("ok", 1800.0, 31200.0, 0.81), p
    assert p["source"] == "logger" and p["logger_since"] == NOW.strftime("%H:%M")
    assert p["data_time"] == NOW.strftime("%Y-%m-%dT%H:%M:00") and 0 <= p["age_s"] < 120
    assert type(p["age_s"]) is int and type(p["inverters_online"]) is int
    assert p["alerts"] == {"red": 1, "yellow": 0, "grey": 0}
    del FILL.filled_minutes                                         # provenance unreadable
    assert (plant("plant1")["source"], plant("plant1")["state"]) == ("vcom", "ok")
    SUN[:] = [25.0, 26.0]
    assert (plant("plant1")["state"], plant("plant1")["power_kw"]) == ("night", 1800.0)   # the reading itself, never a zero
    if NOW.hour >= 1:                                               # the logger read later than the analysis did
        with tempfile.TemporaryDirectory() as tmp:
            setup(plant1(read_at=ago(minutes=50)))
            api.LIMIT_HISTORY_DB = Path(tmp) / "h.db"
            conn = sqlite3.connect(api.LIMIT_HISTORY_DB)
            conn.execute("CREATE TABLE power_limit_history (ts TEXT, inverter_id TEXT, kw REAL)")
            at = lambda m: ago(minutes=m).strftime("%Y-%m-%dT%H:%M:%S")
            conn.executemany("INSERT INTO power_limit_history VALUES (?,?,?)", [     # the newest reading lacks one inverter
                (at(55), "TX1-01", 400.0), (at(55), "TX1-02", 300.0), (at(20), "TX1-01", 20.0), (at(20), "TX1-02", 11.5), (at(5), "TX1-01", 9.0)])
            conn.commit(); conn.close()
            p = plant("plant1")
            assert (p["power_kw"], p["source"], p["pr"], p["data_time"]) == (31.5, "logger", None, at(20)), p
            assert 1140 <= p["age_s"] < 1320 and p["energy_today_kwh"] == 31200.0    # the analysis counted more: kept
            live, real = Path(tmp) / "live.json", api.LIVE_FILE                      # a night reading: 0 W, measured
            reading = lambda answered: live.write_text(json.dumps({"timestamp": at(2), "transformers": {"TX1": {"inverters": [
                {"answered": True, "kw": 0.0}, {"answered": answered, "kw": 0.0 if answered else None}]}}}), encoding="utf-8")
            try:
                api.LIVE_FILE = live
                reading(False); api.LIVE_CACHE.clear()
                assert plant("plant1")["power_kw"] == 31.5                           # one inverter silent: not a plant total
                reading(True); api.LIVE_CACHE.clear()
                p = plant("plant1")
                assert (p["power_kw"], p["data_time"], p["energy_today_kwh"]) == (0.0, at(2), 31200.0), p
            finally:
                api.LIVE_FILE = real

def test_alert_marks_are_shared_and_reopen():
    with tempfile.TemporaryDirectory() as tmp:
        setup(plant1())
        api.MARKS_FILE = Path(tmp) / "marks.json"
        listed = lambda: api._classed(api._all_alerts(["plant1"]))["active"][0]
        assert (listed()["class"], listed()["handled"], plant("plant1")["alerts"]["red"]) == ("now", None, 1)
        assert api._mark("plant1", ["G", "not-active"], "later", 2)["marked"] == ["G"]
        assert listed()["handled"]["do"] == "later" and listed()["handled"]["until"] > listed()["handled"]["at"]
        assert plant("plant1")["alerts"] == {"red": 0, "yellow": 0, "grey": 0}       # dealt with: not counted as open
        api._mark("plant1", ["G"], "reopen", None)
        assert listed()["handled"] is None and plant("plant1")["alerts"]["red"] == 1


def test_planned_actions():
    with tempfile.TemporaryDirectory() as tmp:
        setup(plant1())
        api.ACTIONS_FILE = Path(tmp) / "actions.json"
        api._add_planned("Sfalcio, trackers 32-69", "Manual, target 90°", "plant1", "2026-12-30T05:30", "2026-12-30T12:00", None)
        kept = api._add_planned("Check inverter", "", "plant1", None, None, "G")["actions"]
        assert [a["title"] for a in kept] == ["Sfalcio, trackers 32-69", "Check inverter"] and kept[0]["end"] == "2026-12-30T12:00"
        assert kept[1]["alert"]["type"] == "INVERTER SCATTATO" and kept[0]["alert"] is None      # the alert's words are copied
        assert api._add_planned("Mow", "", "plant1", None, None, None, [32, 69])["actions"][2]["trackers"] == [32, 69]
        last = api._add_planned("Cleaning", "", "plant1", None, None, None, None, ["Cleaning"], {"inverters": "TX1-01"})["actions"][-1]
        assert last["kinds"] == ["Cleaning"] and last["on"] == {"inverters": "TX1-01"} and kept[0]["kinds"] == []
        done = lambda do: (lambda actions, now: [a.update(done_at=now if do else None) for a in actions if a["id"] == kept[0]["id"]])
        assert api._change_planned(done(True))["actions"][0]["done_at"] and api._planned()[1]["done_at"] is None
        assert api._when("2026-12-30T05:30:00") == "2026-12-30T05:30" and api._when("") is None
        try:
            api._when("tomorrow morning"); raise AssertionError("accepted")
        except api.HTTPException as e:
            assert e.status_code == 400


def test_people_and_their_work():
    import base64
    from dashboard import users

    class Req:
        def __init__(self, name, body=None, data=b""):
            self.headers = {"Authorization": "Basic " + base64.b64encode(f"{name}:x".encode()).decode()} if name else {}
            self._body, self._data = body, data
        async def json(self): return self._body
        async def body(self): return self._data
    run = lambda call: asyncio.run(call)
    def refused(call, code):
        try:
            run(call)
        except api.HTTPException as e:
            return e.status_code == code
        return False

    with tempfile.TemporaryDirectory() as tmp:
        setup(plant1())
        api.ACTIONS_FILE, api.PHOTO_DIR, users.DB = Path(tmp) / "actions.json", Path(tmp) / "photos", Path(tmp) / "users.db"
        told = []
        api._tell = lambda action, by, what, text="": told.append((action.get("assignee"), by["username"], what))
        api._shared_login = lambda: "boss"
        boss, anna, luca = Req("boss"), Req("anna"), Req("luca")
        assert run(api.me(boss))["role"] == "admin" and run(api.me(Req("")))["perms"] == list(users.PERMS)   # shared login, LAN
        assert refused(api.save_user(Req("boss", {"username": "boss", "password": "12345678"})), 400)
        assert refused(api.save_user(Req("boss", {"username": "anna", "password": "short"})), 400)
        run(api.save_user(Req("boss", {"username": "anna", "name": "Anna B", "password": "12345678"})))
        run(api.save_user(Req("boss", {"username": "luca", "password": "12345678", "perms": ["plan", "nonsense"]})))
        assert users.check("anna", "12345678")["role"] == "technician" and users.check("anna", "1234567x") is None
        assert users.check("nobody", "12345678") is None and run(api.me(luca))["perms"] == ["plan"]
        assert refused(api.save_user(Req("anna", {"username": "anna", "role": "admin"})), 403)                 # no self-promotion
        assert refused(api.list_users(anna), 403) and "role" not in run(api.list_users(luca))["users"][0]

        # anna only looks and works on what is hers
        assert refused(api.add_action(anna, title="Mine"), 403) and refused(api.mark_alerts(anna, "plant1", "G", "done"), 403)
        assert refused(api.start_read(anna, "tracker"), 403) and refused(api.start_refetch(anna, "plant1"), 403)
        one = run(api.add_action(luca, assignee="anna", title="Clean TX1", plant="plant1"))["actions"][0]
        two = run(api.add_action(boss, title="Not hers", plant="plant1"))["actions"][1]
        assert one["assignee_name"] == "Anna B" and one["by"] == "luca" and told == [("anna", "luca", "assigned"), (None, "boss", "assigned")]
        assert [a["title"] for a in run(api.get_actions(anna))["actions"]] == ["Clean TX1"] and len(run(api.get_actions(boss))["actions"]) == 2
        assert refused(api.mark_action(anna, two["id"], "done"), 404) and refused(api.mark_action(anna, one["id"], "delete"), 403)
        assert refused(api.comment_action(Req("anna", {"text": "hi"}), two["id"]), 404)
        assert run(api.comment_action(Req("anna", {"text": " on site "}), one["id"]))["actions"][0]["comments"][0]["text"] == "on site"
        assert refused(api.add_photo(Req("anna", data=b"GIF89a"), one["id"]), 400)
        shot = run(api.add_photo(Req("anna", data=b"\xff\xd8\xff\xe0jpeg"), one["id"], "before"))["actions"][0]["comments"][1]
        assert shot["text"] == "before" and run(api.get_photo(boss, one["id"], shot["photo"])) == b"\xff\xd8\xff\xe0jpeg"
        assert refused(api.get_photo(boss, two["id"], shot["photo"]), 404) and refused(api.get_photo(boss, one["id"], "../users.db"), 404)
        assert run(api.mark_action(anna, one["id"], "done"))["actions"][0]["done_by"] == "Anna B"

        # taking the work away, switching the account off, deleting
        assert refused(api.assign_action(anna, one["id"], "anna"), 403) and refused(api.assign_action(boss, one["id"], "ghost"), 400)
        assert run(api.assign_action(boss, one["id"], ""))["actions"][0]["assignee"] is None and run(api.get_actions(anna))["actions"] == []
        run(api.save_user(Req("boss", {"username": "anna", "disabled": True})))
        assert users.check("anna", "12345678") is None and refused(api.assign_action(boss, one["id"], "anna"), 400)
        run(api.mark_action(boss, one["id"], "delete"))
        assert not (api.PHOTO_DIR / one["id"]).exists() and len(api._planned()) == 1


def test_contract_work_and_its_closing_report():
    import zipfile, io
    from datetime import date
    from dashboard import contract, users

    class Req:
        headers = {}
        def __init__(self, body=None): self._body = body
        async def json(self): return self._body
    run = lambda call: asyncio.run(call)
    def refused(call, code):
        try:
            run(call)
        except api.HTTPException as e:
            return e.status_code == code
        return False

    # due dates: 90 days after the last time it was logged as done
    assert contract.state(90, "2026-07-08", date(2026, 12, 30)) == ("2026-10-06", -85, "late")
    assert contract.state(30, "2026-12-29", date(2026, 12, 30))[2] == "ok" and contract.state(30, "2026-12-10", date(2026, 12, 30))[2] == "soon"
    assert contract.state(1, "2026-12-29", date(2026, 12, 30))[2] == "daily" and contract.state(None, None, date(2026, 12, 30))[2] == "none"
    assert contract.state(180, None, date(2026, 12, 30))[2] == "never"

    with tempfile.TemporaryDirectory() as tmp:
        setup(plant1())
        (Path(tmp) / "db").mkdir()
        api.ACTIONS_FILE, api.PHOTO_DIR, users.DB, contract.ROOT = Path(tmp) / "actions.json", Path(tmp) / "photos", Path(tmp) / "users.db", Path(tmp)
        api._tell = lambda *a, **k: None
        contract.path("plant1").write_text(json.dumps({"every_visit": ["TSK-01"], "tasks": [
            {"id": "TSK-01", "text": "Ispezione visiva", "freq": "Q", "days": 90, "company": "PHOTON", "tool": "DRONE"},
            {"id": "TSK-02", "text": "Pulizia", "freq": "S", "days": 180, "company": "GET", "tool": ""}],
            "log": [{"date": "2020-01-01", "task": "TSK-01", "status": "Completato"}]}), encoding="utf-8")
        assert [t["state"] for t in run(api.get_contract("plant1"))["tasks"]] == ["late", "never"]
        assert run(api.get_contract("plant2"))["tasks"] == []                                      # no contract file
        assert refused(api.add_action(ADMIN, title="x", plant="plant1", priority="urgent"), 400)
        work = run(api.add_action(ADMIN, title="Visit", plant="plant1", tasks="TSK-01,TSK-99,TSK-02,TSK-01", priority="high"))["actions"][0]
        assert work["tasks"] == ["TSK-01", "TSK-02"] and work["site_by"] > work["remote_by"]
        assert refused(api.add_action(ADMIN, title="x", plant="plant1", parts="[1]"), 400)
        parts = run(api.add_action(ADMIN, title="Meteo", plant="plant1", inverters="TX1-01", parts='{"meteo": "", "cabins": "TX2"}'))["actions"][-1]
        assert parts["on"] == {"inverters": "TX1-01", "meteo": "", "cabins": "TX2"}
        assert ("Componenti", "Inverter: TX1-01; Stazione meteo; Cabine: TX2") in api.work_report.rows(parts, {})
        api.work_setup.FILE = Path(tmp) / "setup.json"
        api.work_setup.FILE.write_text('{"author": "Mario Rossi"}', encoding="utf-8")       # the rest stays the default
        assert refused(api.add_action(ADMIN, title="x", plant="plant1", tools="{}"), 400)
        flight = run(api.add_action(ADMIN, title="Volo", plant="plant1", kinds="Thermography", tools='["FLIR termocamera"]', tasks="TSK-02"))["actions"][-1]
        assert dict(api.work_report.rows(flight, {"TSK-02": {"tool": "DRONE"}}))["Strumenti"] == "FLIR termocamera, DRONE"
        assert run(api.get_safety(ADMIN, flight["id"])).startswith(b"%PDF")
        topics = [t["key"] for t in api.work_setup.topics_for(flight, api.work_setup.load())]
        assert topics == ["general", "thermography"] and api.work_setup.load()["author"] == "Mario Rossi"   # only the topics of this work
        assert refused(api.save_setup(Req({"author": "x"})), 400)
        kept = run(api.save_setup(Req({"author": " Anna ", "equipment": ["Drone", " "], "safety": [{"title": "Volo", "for": ["Thermography"], "rules": ["a"]}]})))
        assert kept["author"] == "Anna" and kept["equipment"] == ["Drone"] and kept["safety"][0]["for"] == ["thermography"]
        assert [t["title"] for t in api.work_setup.topics_for(flight, run(api.get_setup(ADMIN)))] == ["Volo"]
        info = {"Drone": {"serial": " DJ-1 ", "cal_due": "2027-06-30"}, "Gone": {"serial": "x"}}
        kept = run(api.save_setup(Req({"equipment": ["Drone"], "equipment_info": info, "safety": []})))
        assert kept["equipment_info"] == {"Drone": {"serial": "DJ-1", "cal_due": "2027-06-30"}}      # only of what is listed
        assert run(api.save_setup(Req({"equipment": ["Drone"], "safety": []})))["equipment_info"] == kept["equipment_info"]   # an older app
        assert refused(api.save_setup(Req({"equipment": ["Drone"], "equipment_info": {"Drone": {"cal_due": "soon"}}, "safety": []})), 400)
        book = lambda **when: api.add_action(ADMIN, title="Volo 2", plant="plant1", tools='["Drone"]', **when)
        first = run(book(start="2027-01-10T08:00", end="2027-01-10T12:00"))["actions"][-1]
        assert refused(book(start="2027-01-10T11:00", end="2027-01-10T13:00"), 400) and refused(book(start="2027-01-10T00:00"), 400)
        run(book(start="2027-01-10T12:00", end="2027-01-10T14:00")); run(book())                     # after it, and without a time
        held = run(api.get_setup(ADMIN))["bookings"]["Drone"]
        assert [b["start"][11:] for b in held] == ["08:00", "12:00"] and held[0]["id"] == first["id"]
        assert dict(api.work_report.rows(first, {}, kept["equipment_info"]))["Strumenti"] == "Drone (S/N DJ-1)"
        api.work_setup.FILE = Path(tmp) / "none.json"
        assert refused(api.close_action(Req({"down_from": "2026-12-30T10:00"}), work["id"]), 400)
        assert refused(api.close_action(Req({"cost": "a lot"}), work["id"]), 400)
        body = {"found": "Tutto regolare", "type": "ordinary", "origin": "nonsense", "down_from": "2026-12-30T10:00", "down_to": "2026-12-30T11:30",
                "cost": "120.5", "cost_extra": True, "tasks": [{"id": "TSK-02", "status": "In attesa", "note": "manca acqua"}]}
        done = run(api.close_action(Req(body), work["id"]))["actions"][0]
        assert done["done_at"] and done["report"]["origin"] == "" and done["report"]["cost"] == 120.5
        assert [t["status"] for t in done["report"]["tasks"]] == ["Completato", "In attesa"]
        states = {t["id"]: t["state"] for t in run(api.get_contract("plant1"))["tasks"]}
        assert states == {"TSK-01": "ok", "TSK-02": "never"}                                       # only what was done moves
        run(api.close_action(Req(body), work["id"]))
        assert len(contract.load("plant1")["log"]) == 3                                            # closed twice, logged once
        lines = dict(api.work_report.rows(done, {t["id"]: t for t in contract.load("plant1")["tasks"]}))
        assert lines["Fuori servizio"].endswith("(1 h 30 min)") and lines["Spese"] == "120.50 EUR - extra contratto" and lines["Strumenti"] == "DRONE"
        data = run(api.get_report(ADMIN, work["id"]))
        text = zipfile.ZipFile(io.BytesIO(data)).read("word/document.xml").decode("utf-8")
        assert "Tutto regolare" in text and "manca acqua" in text and "REPORT UMIDIT" not in text
        run(api.mark_action(ADMIN, work["id"], "reopen"))
        assert len(contract.load("plant1")["log"]) == 1 and refused(api.get_report(ADMIN, work["id"]), 400)
        contract.ROOT = api.ROOT


def test_plant_poa_from_the_table_when_the_snapshot_has_none():
    minute = NOW.hour * 60 + NOW.minute
    setup(plant1())
    ora = lambda m: f"{m // 60:02d}.{m % 60 // 5 * 5:02d}"
    frame = lambda m: Frame({"Ora": [ora(m)], "Timestamp Fetch": ["x"], "Irraggiamento (JB1_POA-1) [W/m²]": [412.4]})
    DB._load_wide_metric = lambda table, day: frame(max(minute - 10, 0))
    assert minute < 10 or api._recent_poa(minute) == api._round(412.4)
    DB._load_wide_metric = lambda table, day: frame(max(minute - 120, 0))
    assert minute < 120 or api._recent_poa(minute) is None          # too old to stand for "now"
    assert api._recent_poa(None) is None


def test_plants_never_ok_from_old_or_missing_data():
    setup(plant1(), latest="2026-01-01")                            # fallback to an older day
    p = plant("plant1")
    assert p["state"] == "nodata" and p["power_kw"] is None and p["energy_today_kwh"] is None
    assert p["data_time"] == NOW.strftime("2026-01-01T%H:%M:00") and p["age_s"] > 86400
    if NOW.hour >= 1:                                               # fresh analysis of old readings
        setup(plant1(read_at=ago(minutes=50)))
        p = plant("plant1")
        assert p["state"] == "stale" and 3000 <= p["age_s"] < 3120
    setup(plant1(ac=None, total_ac_power_mw=0.0, total_energy_mwh=0.0, avg_pr=0.0, online=0, poa=0) | {"sensor_data": {}})
    p = plant("plant1")
    assert (p["state"], p["source"], p["data_time"], p["age_s"]) == ("stale", "none", None, None)
    assert all(p[k] is None for k in ("power_kw", "energy_today_kwh", "poa_wm2", "pr", "inverters_online")), p

def test_no_snapshot_is_not_all_ok():
    setup()
    for p in api._plants()["plants"]:
        assert p["state"] == "nodata" and p["alerts"] is None, p
    fails(503, api._all_alerts, ["plant1", "plant2"])
    fails(503, api._all_alerts, ["plant1"])
    setup(plant1())
    assert len(api._all_alerts(["plant1", "plant2"])["active"]) == 1

def test_one_plant_failing():
    setup(plant1())
    def broken(*a): raise OSError("no db")
    MAM.load_snapshot = MAM.load_config = broken
    assert plant("plant1")["state"] == "ok"
    p = plant("plant2")
    assert p["state"] == "nodata" and p["alerts"] is None and set(p) == set(plant("plant1"))
    assert [a["plant"] for a in api._all_alerts(["plant1", "plant2"])["active"]] == ["plant1"]
    fails(503, api._all_alerts, ["plant2"])                        # never an empty "all OK"
    c = api._chart("plant2", TODAY)
    assert c["state"] == "nodata" and c["capacity_kwp"] == 7295.96
    assert api._energy("plant2", [TODAY])["days"] == [{"date": TODAY, "energy_kwh": None}]
    assert api._sensors("plant2", TODAY)["series"] == []

def test_plant2():
    ora = [api.SLOT_TIMES[slot(NOW)]]
    setup(mam=plant2([0.0], [None], ora))                          # only the irradiance arrived
    p = plant("plant2")
    assert (p["power_kw"], p["inverters_online"], p["state"], p["source"]) == (None, None, "stale", "none")
    setup(mam=plant2([0.0], [0.0], ora, ac=0.0))                   # a real blackout is a real zero
    p = plant("plant2")
    assert (p["power_kw"], p["state"], p["source"], p["pr"]) == (0.0, "ok", "vcom", None)
    assert api._chart("plant2", TODAY)["source"].count("v") == 1
    assert api._sensors("plant2", TODAY)["series"][0]["name"] == "POA"

def test_plant2_irradiance_one_slot_early():
    if NOW.hour < 1:
        return
    ora = [ago(minutes=m).strftime("%H:%M") for m in (10, 5)]
    setup(mam=plant2([900.0, 0.0], [890.0, None], ora))
    p = plant("plant2")
    assert (p["power_kw"], p["state"], p["source"]) == (900.0, "ok", "vcom"), p
    assert p["data_time"][11:16] == api.SLOT_TIMES[slot(ago(minutes=10))]

def test_plant2_meter_zero_is_an_outage():
    ora = [api.SLOT_TIMES[slot(NOW)]]
    def table(row):
        MAM.get_metric_table = lambda d, m: {ora[0]: row} if (d, m) == (TODAY, "Potenza attiva") else {}
    setup(mam=plant2([0.0], [None], ora))
    table({"Potenza [kW]": 0.0, "POA [W/m2]": 500.0})
    p, c = plant("plant2"), api._chart("plant2", TODAY)
    assert (p["power_kw"], p["state"], p["source"]) == (0.0, "ok", "vcom"), p
    assert c["power_kw"][slot(NOW)] == 0.0 and c["source"].count("v") == 1 and c["energy_kwh"] == 0.0
    for row in ({"Potenza [kW]": None}, {"POA [W/m2]": 500.0, "Potenza attiva [%]": 0.0}):
        table(row)
        assert plant("plant2")["power_kw"] is None and api._chart("plant2", TODAY)["state"] == "nodata"

def test_limit_alerts_without_snapshot():
    keep = api.POWER_LIMIT_FILE
    with tempfile.TemporaryDirectory() as folder:
        api.POWER_LIMIT_FILE = Path(folder) / "power_limit.json"
        def limits(problems):
            api.POWER_LIMIT_FILE.write_text(json.dumps({"latest": {"problems": problems}, "events": [
                {"time": "2026-01-01T08:00:00", "type": "resolved", "level": "ok"}]}), encoding="utf-8")
        try:
            limits([{"tx": "TX3", "inverter": "INV01", "level": "critical"}])
            setup()
            out = api._all_alerts(["plant1"])
            assert [a["id"] for a in out["active"]] == ["PL_TX3-INV01"] and len(out["history"]) == 1
            fails(503, api._all_alerts, ["plant2"])
            setup(plant1())
            assert len(api._all_alerts(["plant1"])["active"]) == 2 and plant("plant1")["alerts"]["red"] == 2
            limits([{"tx": "TX3", "inverter": "INV01", "level": "critical", "kind": k} for k in ("limit", "iso_mismatch")])
            assert len(api._all_alerts(["plant1"])["active"]) == 3 and plant("plant1")["alerts"]["red"] == 3
            setup()
            limits([])
            fails(503, api._all_alerts, ["plant1"])         # inverter alerts unknown: not an "all OK"
            api.POWER_LIMIT_FILE.write_text("{broken", encoding="utf-8")
            fails(503, api._all_alerts, ["plant1"])
        finally:
            api.POWER_LIMIT_FILE = keep

def check_shape(h):
    ids = [i["id"] for i in h["inverters"]]
    assert ids == list(h["kw"]) == list(h["source"]) and all(i["kwp"] > 0 for i in h["inverters"])
    for i in ids:
        assert len(h["kw"][i]) == len(h["source"][i]) == len(h["time"])
        assert all((v is None) == (s == "-") for v, s in zip(h["kw"][i], h["source"][i])), i

def test_heatmap_plant1():
    setup()
    SUN[:] = [7.12, 16.48]
    asked = []
    def load(table, day):
        asked.append((table, day))
        return Frame({
            "Ora": [3.0, 10.0, 10.01, 10.05, 10.06, "10.10", 23.0], "Timestamp Fetch": ["t"] * 5 + ["Logger4000", "t"],
            "Potenza AC (INV TX1-01) [W]": [5.0, 10000.0, 20000.0, 30000.0, float("nan"), 40000.0, 7.0],
            "Potenza AC totale [W]": [1.0] * 7})
    DB._load_wide_metric = load
    FILL.filled_minutes = lambda day: {"TX1-01": {605}} if day == "2026-01-02" else {}
    h = api._heatmap("plant1", "2026-01-02")
    check_shape(h)
    assert asked == [("potenza_ac", "2026-01-02")]                  # one read, the requested day only
    assert h["time"] == ["10:00", "10:05", "10:10"] and h["state"] == "ok"      # 03:00 and 23:00 are outside
    assert h["kw"]["TX1-01"] == [15.0, 30.0, 40.0] and h["source"]["TX1-01"] == "vll"
    assert set(h["source"]["TX1-02"]) == {"-"} and [i["kwp"] for i in h["inverters"]] == [9468.75, 3156.25]
    for layout in ({}, {"strings": [{"inverter": "TX1-INV01"}]}):   # unreadable, incomplete: equal share
        LAYOUT.load_surveyed_layout = lambda: layout
        assert [i["kwp"] for i in api._inverters("plant1")] == [6312.5, 6312.5]
    del FILL.filled_minutes                                         # provenance unreadable: values stay
    assert api._heatmap("plant1", "2026-01-02")["source"]["TX1-01"] == "vvl"
    def broken(*a): raise OSError("no db")
    for loader in (broken, lambda *a: None, lambda *a: Frame({"Ora": [3.0], "Potenza AC (INV TX1-01) [W]": [5.0]})):
        DB._load_wide_metric = loader                               # unreadable, empty, night values only
        h = api._heatmap("plant1", "2099-01-01")
        check_shape(h)
        assert h["time"] == [] and h["state"] == "nodata" and h["source"]["TX1-01"] == ""

def test_inverter_metrics():
    setup()
    SUN[:] = [7.12, 16.48]
    DB._load_wide_metric = lambda table, day: Frame({
        "Ora": [10.0, 10.05], "Potenza AC (INV TX1-01) [W]": [10000.0, 30000.0]}) if table == "potenza_ac" else Frame({
        "Ora": [10.0], "Temperatura inverter (INV TX1-01) [°C]": [41.0], "Temperatura ambiente [°C]": [9.0]})
    import sqlite3
    with tempfile.TemporaryDirectory() as tmp:
        api.LIMIT_HISTORY_DB = Path(tmp) / "h.db"
        m = {x["key"]: x for x in api._inverter_metrics("plant1", "2026-01-02")["metrics"]}
        assert m["temp"]["values"] == {"TX1-01": [41.0, None]} and "limit" not in m     # no logger history: VCOM
        conn = sqlite3.connect(api.LIMIT_HISTORY_DB)
        conn.execute("CREATE TABLE power_limit_history (ts, inverter_id, ratio_pct, enabled, kw, running, "
                     "device_status, insulation_kohm, temperature_c)")
        conn.executemany("INSERT INTO power_limit_history VALUES (?,?,?,1,?,?,?,?,?)", [
            ("2026-01-02T09:55:10", "TX1-01", 100.0, 0.0, 0, "Standby", 20000.0, 12.0),
            ("2026-01-02T10:05:10", "TX1-01", 87.6, 30.0, 1, "On-grid Operation", 53.0, 35.0),
            ("2026-01-02T10:05:10", "TX9-99", 87.6, 30.0, 1, "x", 53.0, 35.0),         # not an inverter of the plant
            ("2026-01-03T10:05:10", "TX1-01", 50.0, 30.0, 1, "x", 1.0, 1.0)])           # another day
        conn.commit(); conn.close()
        r = api._inverter_metrics("plant1", "2026-01-02")
        m = {x["key"]: x for x in r["metrics"]}
        assert r["time"] == ["09:55", "10:00", "10:05"] and r["status"] == {"TX1-01": "On-grid Operation"}
        assert m["power"]["values"]["TX1-01"] == [None, 10.0, 30.0]
        assert m["limit"]["values"] == {"TX1-01": [None, None, 87.6]}                   # standby ratio is no value
        assert m["temp"]["values"]["TX1-01"] == [12.0, None, 35.0] and m["iso"]["values"]["TX1-01"] == [20000.0, None, 53.0]
        assert m["iso"]["reference"] == 50 and "dc" not in m
    MAM.load_config = lambda: {"capacity_kwp": 700.0, "transformers": [{"inverters": [{"id": "1.1", "dc_kwp": 350.0}]}]}
    MAM.get_metric_table = lambda day, metric: (
        {"10:00": {"1.1:1": 3.0, "1.1:2": 4.5, "1.1": 99.0}} if metric == "Corrente DC" else {"10:00": {"1.1": 100.0}})
    m = {x["key"]: x for x in api._inverter_metrics("plant2", "2026-01-02")["metrics"]}
    assert m["dc"]["values"] == {"1.1": [7.5]} and set(m) == {"power", "dc"}


def test_map():
    setup()
    LAYOUT.load_surveyed_layout = lambda: {
        "trackers": [{"id": "TRACKER 1", "n": 1, "ncu": 1, "tcu": "53", "x": 100.0, "y0": 260.0, "y1": 200.0, "w": 2.0,
                      "strings": ["TX1-INV07-STR21", "TX1-INV07-STR22"], "mppts": ["TX1-INV07-MPPT08", "TX1-INV07-MPPT08"]},
                     {"id": "TRACKER 2", "n": 2, "ncu": 1, "tcu": "54", "x": 110.0, "y0": 260.0, "y1": 200.0, "w": 2.0}],
        "inverters": [{"id": "TX1-INV07", "x": 130.0, "y": 250.0}],
        "transformers": [{"id": "TX1", "cx": 120.0, "cy": 240.0}]}
    LAYOUT.get_surveyed_state = lambda: {
        "generated": "2026-01-02T10:00:00",
        "trackers": {"TRACKER 1": {"status": "green", "actual_angle": -12.34, "target_angle": -12.0},
                     "TRACKER 2": {"status": "red", "reason": "allarme tracker"}},
        "strings": {"TX1-INV07-STR21": {"status": "red", "per_string_a": 0.0, "note": "0 A"},
                    "TX1-INV07-STR22": {"status": "green", "per_string_a": 8.75, "note": "fine"}},
        "inverters": {"TX1-INV07": {"status": "yellow", "temp": "yellow", "temp_v": 71.5, "iso_v": "x"}},
        "problems": [{"scope": "inverter", "severity": "yellow", "message": "hot", "inverters": ["TX1-INV07"]},
                     {"scope": "plant", "severity": "yellow", "message": "everyone", "inverters": ["TX1-INV07"]}]}
    m = api._map("plant1")
    one, two = m["rows"]
    assert (m["w"], m["h"]) == (50.0, 80.0) and (one["x"], one["y"], one["w"], one["h"]) == (9.0, 10.0, 2.0, 60.0)
    # The inverter itself is at fault (temperature): it is the one mark; its strings carry no fault of their own.
    assert (one["s"], one["se"], one["st"]) == ("ok", "none", "ok") and [x["t"] for x in one["lines"]] == [
        "NCU 1 · TCU 53", "Angle -12.3°, target -12.0°", "Tracker",
        "TX1-07-STR21 · MPPT 08 · 0.0 A · see its inverter", "TX1-07-STR22 · MPPT 08 · 8.8 A · see its inverter"]
    assert (two["s"], two["se"], two["st"]) == ("critical", "none", "critical")
    assert two["lines"][-1] == {"t": "allarme tracker", "s": "critical", "c": "t"}
    inv = m["inverters"][0]
    assert (inv["t"], inv["x"], inv["y"], inv["s"]) == ("TX1-07", 40.0, 20.0, "warning")
    assert inv["lines"] == [{"t": "Temperature 71.5 °C", "s": "warning", "c": "e"}, {"t": "hot", "s": "warning", "c": "e"}]
    state = LAYOUT.get_surveyed_state()
    state["inverters"]["TX1-INV07"] = {"status": "red"}             # red only through its string: the string shows it
    state["problems"] = []
    LAYOUT.get_surveyed_state = lambda: state
    m2 = api._map("plant1")
    assert (m2["rows"][0]["se"], m2["rows"][0]["lines"][3]["t"]) == ("critical", "TX1-07-STR21 · MPPT 08 · 0.0 A · 0 A")
    assert m2["inverters"][0]["s"] == "ok"
    assert m["transformers"] == [{"id": "TX1", "x": 30.0, "y": 30.0}] and m["updated"] == "2026-01-02T10:00:00"
    def broken(): raise OSError("no snapshot")
    LAYOUT.get_surveyed_state = broken                              # no state: the map is still drawn, all "none"
    assert {r["s"] for r in api._map("plant1")["rows"]} == {"none"}
    if not (api.ROOT / "plants" / "plant2" / "layout.json").exists():
        return                                                      # a copy without the surveyed layout
    MAM.load_snapshot = lambda d=None: {
        "timestamp": "t", "mppts": {"1.1:6": {"status": "yellow", "per_string_a": 5.0, "ratio_pct": 70.2}},
        "inverters": {"1.1": {"status": "green", "ac": "green", "ac_v": 100.0, "ac_ratio_pct": 99.6},
                      "1.2": {"status": "offline", "comms_lost": True, "reasons": ["offline"]}}}
    m = api._map("plant2")                                         # the real layout file
    assert len(m["rows"]) == 495 and len(m["inverters"]) == 20 and len(m["transformers"]) == 4
    assert all(0 <= r["x"] <= m["w"] and 0 <= r["y"] <= m["h"] for r in m["rows"] + m["inverters"])
    lines = [x for r in m["rows"] for x in r["lines"]]
    assert sum(len(r["lines"]) for r in m["rows"]) >= 367 and {x["s"] for x in lines} == {"warning", "none"}
    assert any(x["t"].endswith("MPPT 6 · string 17 · 5.0 A, 70 % of the median") for x in lines)
    by = {i["id"]: i for i in m["inverters"]}
    assert by["1.1"]["lines"] == [{"t": "AC 100.0 kW, 100 % of the others", "s": "ok", "c": "e"}] and by["1.2"]["s"] == "critical"
    assert asyncio.run(api.get_map("plant2"))["plant"] == "plant2"
    fails(400, lambda: asyncio.run(api.get_map("nope")))


def test_strings():
    setup()
    DB.get_latest_string_telemetry = lambda day: {"latest_ora": "11:40", "inverters": {"TX1-01": [
        {"inverter_id": "TX1-01", "mppt": 1, "input_letter": "A", "current": 9.1, "status": "normal",
         "is_reserve": False, "ratio": 1.0, "inverter_avg": 9.1, "diagnosis": "long text the phone does not need"}]}}
    s = api._strings("plant1", "2026-01-02")
    assert s["time"] == "11:40" and s["inverters"]["TX1-01"] == [
        {"mppt": 1, "input_letter": "A", "current": 9.1, "status": "normal", "is_reserve": False, "ratio": 1.0, "inverter_avg": 9.1}]
    assert api._strings("plant2", "2026-01-02")["inverters"] == {}
    MAM.load_snapshot = lambda d=None: {"mppts": {
        "1.1:10": {"status": "green", "per_string_a": 8.0, "ratio_pct": 101.0, "median_a": 7.9, "ora": "10:00"},
        "1.1:2": {"status": "yellow", "per_string_a": 5.5, "ratio_pct": 70.0, "median_a": 7.9, "ora": "10:00"}}}
    m = api._strings("plant2", "2026-01-02")
    assert (m["time"], m["per"], [x["mppt"] for x in m["inverters"]["1.1"]]) == ("10:00", "mppt", [2, 10])
    assert m["inverters"]["1.1"][0] == {"mppt": 2, "input_letter": "", "current": 5.5, "status": "under_observation",
                                        "is_reserve": False, "ratio": 0.7, "inverter_avg": 7.9}
    DB.get_latest_string_telemetry = lambda day: {"latest_ora": "", "inverters": {}}     # VCOM has nothing
    with tempfile.TemporaryDirectory() as tmp:
        api.LIVE_FILE, api.MAPPING_FILE, api.LIVE_LAST_FILE = Path(tmp) / "live.json", Path(tmp) / "map.json", Path(tmp) / "last.json"
        api.MAPPING_FILE.write_text(json.dumps({"col_to_info": {"c": {
            "inverter_id": "TX1-01", "mppt": 2, "input_number": 2, "is_reserve": True}}}))
        def live(day, **inv):
            api.TODAY_CACHE.clear()
            api.LIVE_FILE.write_text(json.dumps({"timestamp": f"{day}T08:05:00", "transformers": [{"tx": "TX1", "inverters": [
                {"num": 1, "online": True, "run": True, "a": [8.0, 0.0, 6.0, 0.0], **inv}]}]}))
            return api._strings("plant1", api._today())
        s = live(api._today())
        assert (s["source"], s["time"]) == ("logger", "08:05")
        assert [(x["mppt"], x["input_letter"], x["current"], x["status"]) for x in s["inverters"]["TX1-01"]] == [
            (1, "A", 8.0, "normal"), (1, "B", 0.0, "disconnected"), (2, "A", 6.0, "normal"), (2, "B", 0.0, "reserve")]
        assert s["inverters"]["TX1-01"][0]["inverter_avg"] == 7.0 and s["inverters"]["TX1-01"][0]["ratio"] == 1.143
        assert {x["status"] for x in live(api._today(), run=False)["inverters"]["TX1-01"]} == {"offline", "reserve"}
        assert live("2020-01-01")["inverters"] == {}                                    # an old reading is not today's
        # The logger cannot connect now: the reading the receiver kept is shown, and VCOM's inverters win over it.
        api.LIVE_LAST_FILE.write_text(json.dumps({"TX1-02": {"ts": f"{api._today()}T07:59:00", "a": [9.0, 3.0], "run": True}}))
        api.LIVE_FILE.write_text(json.dumps({"timestamp": f"{api._today()}T08:10:00", "transformers": [{"tx": "TX1", "error": "x"}]}))
        api.TODAY_CACHE.clear()
        s = api._strings("plant1", api._today())
        assert s["time"] == "07:59" and [x["status"] for x in s["inverters"]["TX1-02"]] == ["normal", "under_observation"]
        DB.get_latest_string_telemetry = lambda day: {"latest_ora": "08:00", "inverters": {"TX1-02": [{"mppt": 1}]}}
        api.TODAY_CACHE.clear()
        assert api._strings("plant1", api._today())["source"] == "vcom"
        DB.get_latest_string_telemetry = lambda day: {"latest_ora": "", "inverters": {}}
        assert api._strings("plant1", "2026-01-02")["source"] == "vcom"                 # past days: VCOM only

def test_heatmap_window():
    setup()
    SUN[:] = [7.12, 16.48]
    DB._load_wide_metric = lambda *a: Frame({"Ora": [5.39, 5.45, 12.0, 18.15, 18.25],     # sunrise/sunset -/+ 90 min
                                             "Potenza AC (INV TX1-02) [W]": [1000.0] * 5})
    h = api._heatmap("plant1", "2026-03-02")
    check_shape(h)
    assert (h["time"][0], h["time"][-1]) == ("05:45", "18:15") and len(h["time"]) == 151
    assert h["source"]["TX1-02"].count("v") == 3 and set(h["source"]["TX1-01"]) == {"-"}

def heat(*rows):
    setup()
    SUN[:] = [7.12, 16.48]
    DB._load_wide_metric = lambda *a: Frame({"Ora": [r[0] for r in rows], "Potenza AC (INV TX1-01) [W]": [r[1] for r in rows]})
    h = api._heatmap("plant1", "2026-01-02")
    check_shape(h)
    return h

def test_heatmap_zeros():
    h = heat((6.0, 0.0), (6.30, 900.0), (12.0, 5000.0), (16.0, 0.0), (17.30, 0.0))
    assert (h["time"][0], h["time"][-1]) == ("06:30", "16:00")      # night zeros go, an afternoon outage stays
    h = heat((6.0, 0.0), (10.0, 0.0), (17.30, 0.0))                 # down all day: visible, not "nodata"
    assert (h["time"][0], h["time"][-1], h["state"]) == ("07:10", "16:45", "ok")
    assert h["kw"]["TX1-01"][h["time"].index("10:00")] == 0.0
    assert heat((6.0, 0.0), (17.30, 0.0))["state"] == "nodata"      # night zeros only

def test_heatmap_plant2():
    setup()
    SUN[:] = [7.12, 16.48]
    MAM.load_config = lambda: {"name": "M", "capacity_kwp": 700.0, "transformers": [
        {"inverters": [{"id": "1.1", "dc_kwp": 377.72}, {"id": "1.2"}]}]}
    MAM.get_metric_table = lambda d, m: {"10:00": {"1.1": 0.0}, "10:05": {"1.1": 250.04, "1.2": None}} \
        if m == "Potenza AC" else {}
    h = api._heatmap("plant2", "2026-01-02")
    check_shape(h)
    assert h["kw"]["1.1"]== [0.0, 250.0] and h["source"]["1.1"] == "vv" and h["time"] == ["10:00", "10:05"]
    assert h["inverters"] == [{"id": "1.1", "kwp": 377.72}, {"id": "1.2", "kwp": 350.0}] and h["state"] == "ok"
    MAM.get_metric_table = lambda d, m: {}
    h = api._heatmap("plant2", "2099-01-01")
    check_shape(h)
    assert h["time"] == [] and h["state"] == "nodata"

def test_refetch():
    calls, answer, run = [], [200], asyncio.run
    async def trigger(_):
        calls.append("plant1")
        return SimpleNamespace(status_code=answer[0])
    async def extract(request, date="a Query object"):
        calls.append(("plant2", request, date))
        return SimpleNamespace(status_code=answer[0])
    with tempfile.TemporaryDirectory() as folder:
        flag, keep = Path(folder) / "busy", api.PLANT1_BUSY
        app = module("dashboard.app", trigger_extraction=trigger)
        module("dashboard.plant2_routes", api_plant2_extract=extract, BUSY_FLAG=flag)
        api.PLANT1_BUSY = flag
        try:
            setup(plant1(last_sync="2099-01-01T00:00:00"))          # analysis time: not the extraction
            stamp = NOW.isoformat(timespec="seconds")
            DB.get_extraction_status = lambda d: {
                "PR": {"status": "success", "timestamp": "2026-01-01T00:00:00"},
                "Potenza_AC": {"status": "success", "timestamp": stamp},
                "Irraggiamento": {"status": "error", "timestamp": "2098-01-01T00:00:00"}} if d == TODAY else {}
            for pid, eta in (("plant1", 120), ("plant2", 30)):
                answer[0] = 200
                r = run(api.start_refetch(ADMIN, pid))
                assert (r["started"], r["busy"], r["eta_s"]) == (True, False, eta)
                answer[0] = 400
                r = run(api.start_refetch(ADMIN, pid))
                assert (r["started"], r["busy"], r["eta_s"]) == (False, True, eta)
                assert run(api.get_refetch(pid))["is_extracting"] is False
                flag.touch()
                r = run(api.get_refetch(pid))
                assert r["is_extracting"] is True and r["last_sync"] == NOW.isoformat(timespec="seconds")
                flag.unlink()
            assert calls == ["plant1"] * 2 + [("plant2", ADMIN, None)] * 2
            fails(400, lambda: run(api.start_refetch(ADMIN)))
            fails(400, lambda: run(api.get_refetch("nope")))
            del app.trigger_extraction
            fails(503, lambda: run(api.start_refetch(ADMIN, "plant1")))
            setup()
            assert run(api.get_refetch("plant1"))["last_sync"] is None
        finally:
            api.PLANT1_BUSY = keep
            del sys.modules["dashboard.app"], sys.modules["dashboard.plant2_routes"]

def test_alert_dates_and_order():
    snap = plant1()
    snap["historical_trail"] = [{"id": str(i), "inverter": f"I{i}", "trip_time": f"2026-01-01T00:{i % 60:02d}:00"} for i in range(150)]
    setup(snap)
    out = api._all_alerts(["plant1"])
    assert out["active"][0]["trip_time"] == f"{TODAY}T09:40:00"     # bare HH:MM gets the snapshot's date
    assert len(out["history"]) == 100 and out["history"][0]["trip_time"] == "2026-01-01T00:59:00"

def test_chart():
    setup(history=power_history({120: 100.0, 121: float("nan")}, {120: 7.0, 121: 50.0}))
    DB._load_wide_metric = lambda table, day: Frame({
        "Ora": ["10.00", "10.05"], "Timestamp Fetch": ["x", "x"], "Irraggiamento (JB0_POA-0) [W/m²]": [None, "x"],
        "Irraggiamento (JB1_POA-1) [W/m²]": [0.0, float("nan")]})
    c = api._chart("plant1", "2026-01-02")
    assert c["power_kw"][120:123] == [100.0, 50.0, None] and c["source"][119:123] == "-vl-"
    assert c["poa_wm2"][120:122] == [0.0, None] and c["energy_kwh"] == 12.5 and c["state"] == "ok"
    assert {len(c[k]) for k in ("time", "power_kw", "poa_wm2", "source")} == {288}
    s = api._sensors("plant1", "2026-01-02")["series"]
    assert [(x["name"], x["unit"], len(x["values"])) for x in s] == [
        ("JB0_POA-0", "W/m²", 288), ("JB1_POA-1", "W/m²", 288)]
    setup()
    c = api._chart("plant1", "2099-01-01")
    assert c["power_kw"] == [None] * 288 and c["state"] == "nodata" and c["energy_kwh"] is None

def test_routes():
    setup(plant1())
    run = asyncio.run
    assert run(api.get_plants())["generated_at"] and run(api.get_alerts())["generated_at"]
    assert len(run(api.get_energy("plant1", "2026-01-01", "2026-03-03"))["days"]) == 62
    fails(400, lambda: run(api.get_energy("plant1", "2026-01-01", "2026-03-04")))
    fails(400, lambda: run(api.get_energy("plant1", "2026-01-02", "2026-01-01")))
    fails(400, lambda: run(api.get_energy("plant1")))
    fails(400, lambda: run(api.get_energy("plant1", "2026-01-01")))
    fails(400, lambda: run(api.get_chart("nope")))
    fails(400, lambda: run(api.get_chart("plant1", "2026-13-01")))
    fails(400, lambda: run(api.get_sensors(None)))
    fails(400, lambda: run(api.get_heatmap("nope")))
    fails(400, lambda: run(api.get_heatmap("plant1", "2026-13-01")))
    assert run(api.get_heatmap("plant1", "2099-01-01"))["generated_at"]

def test_latest_apk():
    import tempfile
    from pathlib import Path
    with tempfile.TemporaryDirectory() as d:
        folder = Path(d)
        assert api.latest_apk(folder) is None
        for name in ("PV-Monitor-1.0.0.apk", "PV-Monitor-1.9.0-2.apk", "PV-Monitor-1.10.0-10.apk", "notes.txt"):
            (folder / name).write_bytes(b"x")
        path, name, code = api.latest_apk(folder)                   # by version code, not by name or date
        assert (path.name, name, code) == ("PV-Monitor-1.10.0-10.apk", "1.10.0", 10)


def test_finished_refetch_clears_the_cache():
    run, stamp = asyncio.run, ["2026-12-25T10:00:00"]
    setup(plant1())
    DB.get_extraction_status = lambda d: {"PR": {"status": "success", "timestamp": stamp[0]}}
    caches = api.LIVE_CACHE, api.TODAY_CACHE, api.PAST_CACHE
    def left():
        for c in caches: c.get_or_compute("k", lambda: 1)
        run(api.get_refetch("plant1"))
        return ["k" in c._done for c in caches]
    with tempfile.TemporaryDirectory() as folder:
        keep, api.PLANT1_BUSY = api.PLANT1_BUSY, Path(folder) / "busy"
        try:
            run(api.get_refetch("plant1"))
            assert left() == [True, True, True]
            stamp[0] = "2026-12-25T10:05:00"
            assert left() == [False, False, True] and left() == [True, True, True]
        finally:
            api.PLANT1_BUSY = keep

def test_routes_are_cached():
    run, reads = asyncio.run, []
    def frame(table, day):
        reads.append((table, day))
        return Frame({"Ora": [10.0], "Potenza AC (INV TX1-01) [W]": [5000.0]})
    setup(plant1(), mam=plant2([5.0], [5.0], ["10:00"], ac=5.0))
    DB._load_wide_metric = frame
    for day in (TODAY, "2026-01-02", TODAY, "2026-01-02", None):
        run(api.get_heatmap("plant1", day))
    assert reads == [("potenza_ac", TODAY), ("potenza_ac", "2026-01-02")]
    assert [k[2] for k in api.TODAY_CACHE._done] == [TODAY] and [k[2] for k in api.PAST_CACHE._done] == ["2026-01-02"]
    assert [c.ttl_s for c in (api.LIVE_CACHE, api.TODAY_CACHE, api.ENERGY_CACHE, api.PAST_CACHE)] == [20, 60, 300, 600]

    first = run(api.get_plants()), run(api.get_alerts()), run(api.get_energy("plant1", TODAY, TODAY))
    def broken(*a): raise OSError("no db")
    DB.load_latest_valid_snapshot = DB.load_latest_snapshot = MAM.load_snapshot = broken
    assert (run(api.get_plants()), run(api.get_alerts()), run(api.get_energy("plant1", TODAY, TODAY))) == first
    assert run(api.get_plants())["plants"][0]["state"] == "ok"

def test_errors_are_not_cached():
    run = asyncio.run
    setup()
    def broken(*a): raise OSError("no db")
    good = DB._load_wide_metric = lambda *a: Frame({"Ora": [10.0], "Potenza AC (INV TX1-01) [W]": [5000.0]})
    none = lambda *a: None                                          # _load_wide_metric answers None on a DB error
    for bad, conn in ((broken, none), (none, broken), (none, lambda: probe((1,)))):
        setup()
        DB._load_wide_metric, DB.get_data_conn = bad, conn
        assert run(api.get_heatmap("plant1", "2026-01-02"))["state"] == "nodata"
        DB._load_wide_metric = good
        assert run(api.get_heatmap("plant1", "2026-01-02"))["state"] == "ok"
    setup()
    fails(503, lambda: run(api.get_alerts("plant1")))
    assert run(api.get_plants())["plants"][0]["state"] == "nodata"
    DB.load_latest_valid_snapshot = lambda d: plant1()
    assert len(run(api.get_alerts("plant1"))["active"]) == 1 and run(api.get_plants())["plants"][0]["state"] == "ok"

def test_empty_day_is_cached():
    setup()
    reads = []
    DB._load_wide_metric = lambda *a: reads.append(a)
    for day in (TODAY, "2026-01-02") * 2:
        assert asyncio.run(api.get_heatmap("plant1", day))["state"] == "nodata"
    assert len(reads) == 2

def test_no_duplicate_alerts():
    snap = plant1()
    snap["active_anomalies"] *= 2
    snap["historical_trail"] = [dict(snap["active_anomalies"][0], recovery_time="10:00")]
    setup(snap)
    out = api._all_alerts(["plant1"])
    assert len(out["active"]) == 1 and out["history"] == [] and plant("plant1")["alerts"]["red"] == 1

def test_devices():
    def request(body):
        async def read():
            if body is None: raise ValueError
            return body
        return SimpleNamespace(json=read, headers={})
    seen = []
    PUSH.register_device, PUSH.unregister_device = (lambda token, user=None: seen.append(token)), seen.append
    assert asyncio.run(api.add_device(request({"token": "abc"})))["ok"] is True
    assert asyncio.run(api.remove_device(request({"token": "abc"})))["ok"] is True and seen == ["abc", "abc"]
    for bad in (None, [], {}, {"token": " "}, {"token": 5}, {"token": "x" * 4097}):
        fails(400, lambda: asyncio.run(api.add_device(request(bad))))
    del PUSH.register_device
    fails(503, lambda: asyncio.run(api.add_device(request({"token": "abc"}))))


def test_reads():
    run, sent, fault = asyncio.run, [], [None]
    fresh = NOW.isoformat(timespec="seconds")
    state = {"agent": {"status": "online", "received": fresh}, "commands": [
        {"action": "logger_read_now", "status": "running", "message": "TX2", "updated": fresh},
        {"action": "tracker_resend", "status": "done", "message": "x", "updated": fresh},
        {"action": "logger_read_now", "status": "done", "message": "old", "updated": fresh}]}
    def send(action, args, by):
        if fault[0]: raise fault[0]
        sent.append((action, args, by))
    sys.modules["db"].remote_commands = module("db.remote_commands", status=lambda limit: state, send=send)
    r = run(api.get_reads())
    assert r["agent_online"] is True and r["tracker"] is None
    assert r["logger"] == {"status": "running", "message": "TX2", "updated": fresh}      # the newest one
    state["agent"]["received"] = (NOW - timedelta(minutes=5)).isoformat(timespec="seconds")
    assert run(api.get_reads())["agent_online"] is False
    state["agent"] = {"status": "unknown"}
    assert run(api.start_read(ADMIN, "tracker"))["agent_online"] is False and sent == [("tracker_read_now", {}, "app")]
    fault[0] = ValueError("already running")
    assert run(api.start_read(ADMIN, "logger"))["logger"]["status"] == "running"
    fault[0] = FileNotFoundError("no key")
    fails(503, lambda: run(api.start_read(ADMIN, "logger")))
    for bad in (None, "vcom", "tracker_resend"):
        fails(400, lambda: run(api.start_read(ADMIN, bad)))


if __name__ == "__main__":
    for name, fn in list(globals().items()):
        if name.startswith("test_"):
            fn()
    print("OK")
