from datetime import datetime
import os
import sys
import tempfile
import threading
import time
from pathlib import Path

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "dashboard"))

from mobile_logic import (SLOT_TIMES, LoginLimiter, TtlCache, bucket_5min, client_key, day_slots, dedupe_alerts,
                          heat_row, logger_source,
                          mask_settings, read_settings, write_settings, alert_class, alert_key, handled, tracker_stop, inverter_totals, merge_power, minute_of, newest_slot, normalize_alert, num, plant_state, power_limit_alerts,
                          sort_alerts, source_string, strip_masked, to_iso, unless_missing)


def test_inverter_totals():
    rows = [("2026-01-01T10:00:00", "A", 100.0), ("2026-01-01T10:00:00", "B", 50.0),
            ("2026-01-01T10:30:00", "A", 200.0), ("2026-01-01T10:30:00", "B", 50.0),
            ("2026-01-01T13:00:00", "A", 300.0)]                   # B silent, and 2.5 hours are not bridged
    assert inverter_totals(rows) == ("2026-01-01T10:30:00", 250.0, 100.0)     # A 75 kWh + B 25 kWh
    assert inverter_totals([]) is None


def test_alert_class_and_marks():
    now = datetime(2026, 1, 2, 12, 0)
    a = lambda kind, sev="red", trip="2026-01-02T11:30:00", origin="watchdog": {"type": kind, "severity": sev, "trip_time": trip, "origin": origin}
    assert alert_class(a("INVERTER SCATTATO"), now) == alert_class(a("DC CRITICO"), now) == "now"
    assert alert_class(a("PR CRITICO"), now) == alert_class(a("POTENZA AC BASSA", "yellow"), now) == "info"
    assert alert_class(a("PR CRITICO", trip="2026-01-01T11:00:00"), now) == "plan"          # a full day low
    assert alert_class(a("GUASTO ISOLAMENTO"), now) == alert_class(a("AVVISO DC", "yellow"), now) == "plan"
    assert alert_class(a("COMUNICAZIONE PERSA", "grey"), now) == "info"                     # 30 minutes silent
    assert alert_class(a("COMUNICAZIONE PERSA", "grey", "2026-01-02 10:59"), now) == "now"  # over an hour
    assert alert_class(a("TRACKER OFFLINE DI MASSA", trip="2026-01-02T10:30:00"), now) == "info"
    assert alert_class(a("TRACKER OFFLINE DI MASSA", trip="2026-01-02T09:59:00"), now) == "now"
    assert alert_class(a("problem", origin="power_limit"), now) == "now"
    assert alert_class(a("problem", "yellow", origin="power_limit"), now) == "plan"
    assert alert_class(a("COMUNICAZIONE PERSA", trip=None), now) == "info"                  # unknown start
    alert = {"plant": "p", "origin": "o", "id": "X", "trip_time": "2026-01-02T11:30:00"}
    mark = {"do": "later", "at": "2026-01-02T11:40:00", "trip": "2026-01-02T11:30:00", "until": "2026-01-02T13:00:00"}
    assert handled(alert, {alert_key(alert): mark}, now)["do"] == "later"
    assert handled(alert, {alert_key(alert): mark}, datetime(2026, 1, 2, 13, 0)) is None    # postponement over
    assert handled({**alert, "trip_time": "2026-01-02T11:50:00"}, {alert_key(alert): mark}, now) is None   # tripped again
    assert handled(alert, {}, now) is None


def test_tracker_stop():
    assert tracker_stop(30.0, 33.0, (10.0, 20.0), 6.0) == "none"                # within range, whatever came before
    assert tracker_stop(10.0, 30.0, None, 6.0) == "suspected"                   # first reading off target
    assert tracker_stop(10.0, 30.0, (10.0, 12.0), 6.0) == "suspected"           # was fine a reading ago
    assert tracker_stop(10.4, 30.0, (10.0, 22.0), 6.0) == "confirmed"           # off twice and did not turn
    assert tracker_stop(18.0, 30.0, (10.0, 22.0), 6.0) == "suspected"           # off twice but turning: catching up
    assert tracker_stop(None, 30.0, (10.0, 22.0), 6.0) == "none"                # no angle, nothing to judge


def test_plant_state():
    assert plant_state(120, True, True) == "ok"
    assert plant_state(2701, True, True) == "stale"
    assert plant_state(None, True, True) == "stale"
    assert plant_state(99999, False, True) == "night"
    assert plant_state(120, True, False) == "nodata"
    assert plant_state(120, False, False) == "nodata"

def test_to_iso():
    assert to_iso("2026-12-25 09:40") == "2026-12-25T09:40:00"
    assert to_iso("2026-12-25T09:40:00") == "2026-12-25T09:40:00"
    assert to_iso("09:40", "2026-12-25") == "2026-12-25T09:40:00"
    assert to_iso("garbage") is None and to_iso(None) is None

def test_normalize_alert():
    a = normalize_alert({"id": "X", "inverter": "TX1-03", "type": "INVERTER SCATTATO", "severity": "red",
                         "trip_time": "2026-12-25 09:40", "message": "m", "last_tg_sent": "z"}, "plant2", "plant2")
    assert a == {"id": "X", "plant": "plant2", "origin": "plant2", "inverter": "TX1-03",
                 "type": "INVERTER SCATTATO", "severity": "red", "trip_time": "2026-12-25T09:40:00",
                 "recovery_time": None, "message": "m"}
    assert normalize_alert({"id": "Y", "severity": "purple"}, "plant1", "watchdog")["severity"] == "grey"

def test_normalize_alert_text_fields():
    a = normalize_alert({"id": 7, "inverter": 3, "type": 0, "message": 1.5}, "plant1", "watchdog")
    assert [a[k] for k in ("id", "inverter", "type", "message")] == ["7", "3", "0", "1.5"]
    state = {"latest": {"problems": [{"tx": "TX1", "inverter": "INV01", "status": 5, "detail": 9}]},
             "events": [{"time": "2026-12-24T08:05:00", "type": 4, "text": 8}]}
    (p,), (e,) = power_limit_alerts(state)
    assert (p["type"], p["message"], e["type"], e["message"]) == ("5", "9", "4", "8")

def test_normalize_alert_date_str():
    raw = {"id": "G", "severity": "red", "trip_time": "09:40", "recovery_time": "10:05"}
    a = normalize_alert(raw, "plant1", "watchdog", "2026-12-25")
    assert a["trip_time"] == "2026-12-25T09:40:00" and a["recovery_time"] == "2026-12-25T10:05:00"
    assert normalize_alert(raw, "plant1", "watchdog")["trip_time"] is None

def test_power_limit_history_ids_and_fields():
    t = "2026-12-24T08:05:00"
    state = {"latest": {"problems": [
                 {"tx": "TX3", "inverter": "INV01", "level": "critical", "since": "2026-12-25T08:10:00"},
                 {"tx": "TX3", "inverter": "INV02", "level": "warning"}]},
             "events": [{"time": t, "level": "critical", "type": "reminder", "text": "r"},
                        {"time": t, "level": "critical", "type": "alert", "text": "a"},
                        {"time": t, "level": "ok", "type": "resolved", "text": "b"}]}
    active, history = power_limit_alerts(state)
    assert [h["id"] for h in history] == [f"PL_EVT_{t}_1", f"PL_EVT_{t}_2"]
    assert [(h["severity"], h["message"]) for h in history] == [("red", "a"), ("grey", "b")]
    assert active[0]["inverter"] == "TX3-INV01" and active[0]["trip_time"] == "2026-12-25T08:10:00"
    assert active[1]["severity"] == "yellow"

def test_malformed_input():
    assert normalize_alert(None, "plant1", "watchdog") == normalize_alert({}, "plant1", "watchdog")
    active, history = power_limit_alerts({"latest": {"problems": [None, "x", {"tx": "TX1", "inverter": "INV01"}]},
                                          "events": [7, {"type": "resolved"}]})
    assert len(active) == 1 and len(history) == 1
    assert power_limit_alerts(None) == ([], []) and power_limit_alerts({"latest": "x"}) == ([], [])

def test_login_failures_expire():
    L = LoginLimiter()
    for _ in range(4): L.fail("a", 0)
    L.fail("a", 1000)
    assert L.allowed("a", 1001)

def test_power_limit_alerts():
    state = {"latest": {"problems": [{"id": "TX3-INV01", "tx": "TX3", "inverter": "INV01", "status": "not_following_ppc",
                                      "level": "critical", "detail": "d", "since": "2026-12-25T08:10:00"}]},
             "events": [{"time": "2026-12-24T09:25:00", "level": "ok", "type": "resolved", "text": "t"},
                        {"time": "2026-12-24T08:05:00", "level": "critical", "type": "reminder", "text": "r"}]}
    active, history = power_limit_alerts(state)
    assert active[0]["id"] == "PL_TX3-INV01" and active[0]["origin"] == "power_limit"
    assert active[0]["severity"] == "red" and active[0]["plant"] == "plant1"
    assert active[0]["type"] == "not_following_ppc" and active[0]["message"] == "d"
    assert [h["type"] for h in history] == ["resolved"]          # reminders are dropped
    assert power_limit_alerts({}) == ([], [])

def test_sort_alerts():
    xs = [{"severity": "yellow", "trip_time": "2026-12-25T10:00:00"}, {"severity": "red", "trip_time": "2026-12-25T08:00:00"},
          {"severity": "red", "trip_time": "2026-12-25T09:00:00"}, {"severity": "grey", "trip_time": None}]
    assert [(a["severity"], a["trip_time"]) for a in sort_alerts(xs)] == [
        ("red", "2026-12-25T09:00:00"), ("red", "2026-12-25T08:00:00"), ("yellow", "2026-12-25T10:00:00"), ("grey", None)]

def al(inverter="TX1-03", type="T", trip="2026-12-25T09:00:00", origin="watchdog", severity="red", plant="plant1",
       message="m", id="", **kw):
    return {"id": id, "plant": plant, "origin": origin, "inverter": inverter, "type": type, "severity": severity,
            "trip_time": trip, "recovery_time": None, "message": message, **kw}

def test_dedupe_alerts():
    red, yellow = al(), al(severity="yellow")
    different = [al(plant="plant2"), al(inverter="TX1-04"), al(type="U"), al(trip="2026-12-25T10:00:00")]
    active, history = dedupe_alerts([yellow, red, *different], [])
    assert len(active) == 5 and [a["severity"] for a in active] == ["red"] * 5      # the red repeat is the one kept
    assert dedupe_alerts([red], [al(recovery_time="x"), al(trip="2026-12-24T09:00:00")])[1] == [
        al(trip="2026-12-24T09:00:00")]                                             # still active: not history
    first = al(recovery_time="2026-12-25T11:00:00")
    assert dedupe_alerts([], [first, al(recovery_time="2026-12-25T10:00:00")]) == ([], [first])
    events = [al("", "resolved", origin="power_limit", message=m) for m in ("TX1", "TX2", "TX1")]
    assert dedupe_alerts([], events)[1] == events[:2]                               # one time, different events
    assert dedupe_alerts([], []) == ([], [])

def test_dedupe_by_id():
    mppts = [al(id=f"DC_TX1-05_MPPT_{n}") for n in (2, 7)]                          # one inverter, type and time
    assert dedupe_alerts(mppts + mppts[:1], []) == (mppts, [])
    again = al(id="DC_TX1-05_MPPT_2", trip="2026-12-24T09:00:00")
    assert dedupe_alerts([], mppts + [again, again]) == ([], mppts + [again])       # an id recurs on other days
    assert dedupe_alerts(mppts[:1], mppts + [again]) == (mppts[:1], [mppts[1], again])

def test_dedupe_open_power_limit():
    day = "2026-12-25T"
    active = [al("TX3-INV01", "not_following_ppc", day + "08:10:00", "power_limit", id="PL_TX3-INV01")]
    def event(time, type, message, i=0):
        return al("", type, day + time, "power_limit", message=message, id=f"PL_EVT_{time}_{i}")
    own = [event("08:20:00", "problem", "TX3: tutti i 12 inverter 3 letture consecutive, dalle 08:10"),   # as recorded
           event("08:10:00", "not_following_ppc", "TX3-INV01: NON segue")]                                  # same time
    keep = [event("08:20:00", "problem", "TX1: tutti i 12 inverter, dalle 08:10"),
            event("08:20:00", "problem", "TX3-INV05, dalle 08:10"),
            event("08:10:00", "comm_error", "TX3-INV01: errore di comunicazione"),
            event("08:10:00", "comm_error", "TX3: tutti i 12 inverter"),
            event("08:10:00", "problem", "no inverter named"),
            event("08:10:00", "resolved", "TX3-INV02 (dalle 07:50)"),
            event("08:30:00", "resolved", "TX3-INV03 (dalle 08:10)")]
    assert dedupe_alerts(active, own + keep) == (active, keep)
    assert dedupe_alerts([], own + keep)[1] == own + keep
    assert dedupe_alerts([], [event("09:00:00", "problem", "x", 1), event("09:00:00", "problem", "x", 2)])[1] == [
        event("09:00:00", "problem", "x", 1)]                                       # the index is not an identity

def test_two_problems_on_one_inverter():
    base = {"tx": "TX3", "inverter": "INV01", "level": "critical", "since": "2026-12-25T08:10:00"}
    active, _ = power_limit_alerts({"latest": {"problems": [
        {**base, "kind": "limit", "status": "not_following_ppc"}, {**base, "kind": "iso_mismatch", "status": "iso_mismatch"}]}})
    assert [a["id"] for a in active] == ["PL_TX3-INV01", "PL_TX3-INV01_iso_mismatch"]
    assert len(dedupe_alerts(active + active, [])[0]) == 2

def test_dedupe_power_limit():
    watchdog = al("INV TX3-01", "Not_following_ppc", severity="yellow")
    same, other, unnamed = (al(i, "not_following_ppc", "2026-12-25T08:00:00", "power_limit")
                            for i in ("TX3-INV01", "TX3-INV02", ""))
    past = al("TX3-INV01", "not_following_ppc", "2026-12-24T08:00:00", "power_limit")
    active, history = dedupe_alerts([same, other, unnamed, watchdog], [past])
    assert active == [other, unnamed, watchdog] and history == [past]
    assert dedupe_alerts([same], []) == ([same], [])

def test_ttl_cache():
    calls, cache = [], TtlCache(20, max_entries=2)
    def fn():
        calls.append(1)
        return len(calls)
    assert [cache.get_or_compute("a", fn, now=t) for t in (0, 19.9, 20, 39)] == [1, 1, 2, 2]
    def broken():
        calls.append(1)
        raise OSError
    for _ in range(2):
        try:
            cache.get_or_compute("bad", broken, now=0)
        except OSError:
            continue
        raise AssertionError("error swallowed")
    assert len(calls) == 4 and cache.get_or_compute("bad", fn, now=0) == 5          # ran each time, then recovers
    cache.get_or_compute("c", fn, now=0)
    assert set(cache._done) == {"bad", "c"} and not cache._running                  # bounded, oldest out

def test_ttl_cache_clear_while_computing():
    cache = TtlCache(20)
    def stale():
        cache.clear()
        return "read before the clear"
    assert cache.get_or_compute("k", stale) == "read before the clear"
    assert cache.get_or_compute("k", lambda: "fresh") == "fresh"

def test_ttl_cache_concurrent():
    for error in (None, OSError("x")):
        cache, calls, out, release = TtlCache(20), [], [], threading.Event()
        def fn():
            calls.append(1)
            release.wait(5)
            if error: raise error
            return "v"
        def call():
            try: out.append(cache.get_or_compute("k", fn))
            except OSError as e: out.append(e)
        threads = [threading.Thread(target=call) for _ in range(8)]
        for t in threads: t.start()
        time.sleep(0.2)                                                            # all eight are waiting
        assert cache.get_or_compute("other", lambda: 1) == 1                       # another key is not blocked
        release.set()
        for t in threads: t.join(5)
        assert len(calls) == 1 and out == [error or "v"] * 8

def test_bucket_5min():
    out = bucket_5min({600: 10.0, 601: 20.0, 602: None, 610: 0.0})
    assert len(out) == 288 and out[120] == 15.0 and out[122] == 0.0 and out[121] is None

def test_merge_power():
    p, s = merge_power([1.0, None, None, 4.0], [9.0, 2.0, None, 9.0])
    assert p == [1.0, 2.0, None, 4.0] and s == "vl-v"

def test_source_string():
    # slot 0 = minutes 0-4, slot 1 = 5-9, slot 2 = 10-14
    assert source_string({0, 1, 2, 5}, {3, 6, 7, 8}, [0, 1, 2]) == "vl-"   # majority wins; tie -> v

def test_heat_row():
    values = {600: 10.0, 601: 20.0, 605: 0.0, 606: 3.0, 607: 3.0, 610: None, 1000: 9.0}
    assert heat_row(values, {606, 607, 611}, [119, 120, 121, 122]) == ([None, 15.0, 2.0, None], "-vl-")
    assert heat_row({}, {600}, [120]) == ([None], "-")          # provenance without a value is no data
    assert heat_row(values, set(), []) == ([], "")

def test_mask_settings():
    s = {"telegram": {"bot_token": "123:abc", "chat_id": "5"}, "thresholds": {"x": 1}}
    m = mask_settings(s)
    assert m["telegram"]["bot_token"] == "***" and m["telegram"]["chat_id"] == "5" and s["telegram"]["bot_token"] == "123:abc"
    assert strip_masked({"telegram": {"bot_token": "***", "chat_id": "6"}}) == {"telegram": {"chat_id": "6"}}

def test_login_limiter():
    L = LoginLimiter()
    for _ in range(5): assert L.allowed("a", 0); L.fail("a", 0)
    assert not L.allowed("a", 299) and L.allowed("a", 301) and L.allowed("b", 0)
    L.fail("c", 0); L.ok("c"); assert L._fails.get("c") is None

def test_login_limiter_prunes_old_clients():
    L = LoginLimiter()
    for i in range(L.MAX_CLIENTS): L.fail(f"c{i}", 0)
    L.fail("recent", 299)
    assert len(L._fails) == L.MAX_CLIENTS + 1               # none is old enough yet
    L.fail("new", 301)
    assert set(L._fails) == {"recent", "new"}

def test_settings_file():
    with tempfile.TemporaryDirectory() as folder:
        path = Path(folder) / "s.json"
        write_settings(path, {"telegram": {"bot_token": "t"}})
        assert read_settings(path) == {"telegram": {"bot_token": "t"}}
        for bad in ("", '{"telegram": {', "[1]"):           # the POST route answers 500 and does not write
            path.write_text(bad, encoding="utf-8")
            try:
                read_settings(path)
            except ValueError:
                continue
            raise AssertionError(bad)
        try:
            write_settings(path, {"x": object()})           # a failed save leaves the old file, and no copy
        except TypeError:
            pass
        assert path.read_text(encoding="utf-8") == "[1]" and os.listdir(folder) == ["s.json"]

def test_client_key():
    assert client_key("203.0.113.7") == "203.0.113.7"
    assert client_key("2001:db8:1:2::1") == client_key("2001:db8:1:2:ffff:ffff:ffff:ffff") == "2001:db8:1:2::/64"
    assert client_key("2001:db8:1:3::1") != client_key("2001:db8:1:2::1")
    assert client_key("::ffff:203.0.113.7") == "203.0.113.7"    # mapped IPv4 must not share one /64
    assert client_key("garbage") == "garbage" and client_key("") == ""

def test_strip_masked_blank_secrets():
    patch = {"telegram": {"bot_token": "", "chat_id": ""}, "odoo": {"password": "  ", "url": ""},
             "x": [{"api_key": None, "name": ""}]}
    assert strip_masked(patch) == {"telegram": {"chat_id": ""}, "odoo": {"url": ""}, "x": [{"name": ""}]}
    assert strip_masked({"telegram": {"bot_token": "new"}}) == {"telegram": {"bot_token": "new"}}

def test_num_and_missing():
    assert num("87,6") == 87.6 and num(3) == 3.0 and num(0) == 0.0
    assert [num(x) for x in (None, "x", "", float("nan"), float("inf"), True)] == [None] * 6
    assert unless_missing(0.0, False) is None and unless_missing(0.0, True) == 0.0
    assert unless_missing(5.0, False) == 5.0 and unless_missing(None, True) is None

def test_minute_of():
    assert [minute_of(x) for x in (12.05, "12.05", "8.5", 8.5, "09:40", "09:40:59", 0.0, "23.59")] == [
        725, 725, 530, 530, 580, 580, 0, 1439]
    assert [minute_of(x) for x in ("24:00", 24.0, "x", None, float("nan"), "a:b", float("inf"))] == [None] * 7

def test_day_slots():
    out = day_slots(["10.00", "10.01", "10.05", "24.00", "x"], [10, "20,0", float("nan"), 5, 5])
    assert len(out) == len(SLOT_TIMES) == 288 and out[120] == 15.0 and out[121] is None
    assert sum(v is not None for v in out) == 1 and SLOT_TIMES[120] == "10:00" and SLOT_TIMES[287] == "23:55"
    assert newest_slot(out) == 120 and newest_slot([None] * 288) is None and newest_slot([0.0, None]) == 0

def test_logger_source():
    filled = {"A": {598, 599, 600, 601}, "B": {599, 600, 601}, "C": {601}}
    assert logger_source(filled, 601, 3) == ("logger", "09:59")      # 598: only 1 of 3
    assert logger_source(filled, 602, 3) == ("vcom", None)
    assert logger_source({"A": {600}, "B": {600}}, 600, 4) == ("vcom", None)    # half is not most
    assert logger_source({"A": {0, 1}}, 1, 1) == ("logger", "00:00")
    assert logger_source({}, 600, 36) == ("vcom", None)
    assert logger_source(filled, None, 3) == logger_source(filled, 601, 0) == ("none", None)


def test_planned_trackers_and_reminders():
    from mobile_logic import planned_due, planned_trackers
    at = datetime.fromisoformat
    mow = {"id": "a", "title": "Sfalcio", "start": "2026-12-30T05:30", "end": "2026-12-30T12:00", "trackers": [32, 69], "done_at": None}
    day = {"id": "b", "title": "Wash", "start": "2026-12-30T08:00", "end": None, "trackers": [69, 70], "done_at": None}
    loose = {"id": "c", "title": "No time", "start": None, "end": None, "trackers": [1, 2], "done_at": None}
    during = planned_trackers([mow, day, loose], at("2026-12-30T09:00"))
    assert sorted(during) == list(range(32, 71)) and during[69] == "Sfalcio" and during[70] == "Wash"
    assert planned_trackers([mow, loose], at("2026-12-30T05:29")) == {} == planned_trackers([mow], at("2026-12-30T12:01"))
    assert list(planned_trackers([day], at("2026-12-30T23:30"))) == [69, 70]         # no end: to the end of its day
    assert planned_trackers([{**mow, "done_at": "x"}, {**mow, "trackers": ["x", 2]}], at("2026-12-30T09:00")) == {}
    due = lambda now, told=(): [a["id"] for a in planned_due([mow, day, loose], set(told), at(now))]
    assert due("2026-12-30T04:59") == [] and due("2026-12-30T05:00") == ["a"] and due("2026-12-30T07:31") == ["b"]
    assert due("2026-12-30T07:30") == ["a", "b"] and due("2026-12-30T07:30", ["a"]) == ["b"]


def test_string_history():
    from mobile_logic import string_history, string_slot_rows
    payload = {"timestamp": "2026-12-30T10:07:31", "transformers": [
        {"tx": "TX1", "inverters": [{"num": 1, "online": True, "a": [8.0, 0.0, 7.5]}, {"num": 2, "online": False, "a": [1.0]}]},
        {"tx": "TX2", "error": "timeout", "inverters": [{"num": 1, "online": True, "a": [5.0]}]}]}
    assert string_slot_rows(payload) == [("2026-12-30T10:05", "TX1-01", [8.0, 0.0, 7.5])] and string_slot_rows({}) == []
    logged = [("09:55", [0.0, 0.0, 0.0]), ("10:00", [8.0, 0.0, 7.5]), ("10:10", [8.2, None, 7.0]), ("10:15", [0.0, 0.0, 0.0])]
    h = string_history([("10:00", 1, "A", 0, None)], logged, {(1, "B")})          # VCOM measured nothing: the logger
    assert h["source"] == "logger" and h["time"] == ["10:00", "10:05", "10:10"]     # only the hours with current
    assert [(r["label"], r["reserve"], r["a"]) for r in h["rows"]] == [
        ("1A", False, [8.0, None, 8.2]), ("1B", True, [0.0, None, None]), ("2A", False, [7.5, None, 7.0])]
    v = string_history([("10:00", 2, "A", 0, 6.0), ("10:00", 1, "B", 1, 0.0), ("10:05", 2, "A", 0, 6.5)], logged)
    assert v["source"] == "vcom" and [(r["label"], r["reserve"], r["a"]) for r in v["rows"]] == [("1B", True, [0.0, None]), ("2A", False, [6.0, 6.5])]
    assert string_history([], [("02:00", [0.0, 0.0])]) == {"source": "none", "time": [], "rows": []}     # a night has no picture


if __name__ == "__main__":
    for name, fn in list(globals().items()):
        if name.startswith("test_"):
            fn()
    print("OK")
