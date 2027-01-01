"""Tests for push.py. Run: python tests/mobile/test_push.py (never touches Firebase)."""
import sys
import tempfile
import time
from pathlib import Path
from types import ModuleType, SimpleNamespace

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

import push
from push import build_messages, decide, power_limit_message, recovery_window


def test_decide_new_once():
    new, rec, st = decide({}, {"A", "B"}, 0)
    assert new == ["A", "B"] and rec == [] and st == {"A": None, "B": None}
    assert decide(st, {"A", "B"}, 60)[0] == []                       # same fault next cycle: silent


def test_decide_recovery_needs_30_min_clear():
    st = {"A": None}
    _, rec, st = decide(st, set(), 100);  assert rec == [] and st == {"A": 100}
    _, rec, st = decide(st, set(), 1899); assert rec == []
    new, rec, st = decide(st, set(), 1900); assert rec == ["A"] and st == {} and new == []


def test_decide_flapping_is_silent():
    st = {"A": 100}                                                  # went missing at t=100
    new, rec, st = decide(st, {"A"}, 900)                            # back within the window
    assert new == [] and rec == [] and st == {"A": None}


def test_decide_night_keeps_faults():
    st = {"A": None}
    for t in (0, 7200, 40000):                                       # whole night, list empty
        _, rec, st = decide(st, set(), t, can_recover=False)
        assert rec == [] and st == {"A": None}
    assert decide(st, {"A"}, 43200)[0] == []                         # re-raised in the morning: silent


def test_build_messages():
    a = {"id": "X", "inverter": "TX1-03", "type": "INVERTER SCATTATO", "message": "m"}
    m = build_messages("plant1", [a], [])
    assert m == [{"kind": "critical", "plant": "plant1", "alert_id": "X", "origin": "watchdog",
                  "title": "Plant 1 · TX1-03 · INVERTER SCATTATO", "body": "m"}]
    many = [dict(a, id=str(i)) for i in range(6)]
    g = build_messages("plant1", many, [])
    assert len(g) == 1 and g[0]["title"] == "Plant 1 · 6 critical alerts" and g[0]["alert_id"] == ""
    assert len(build_messages("plant1", many[:5], [])) == 5
    r = build_messages("plant2", [], [a])
    assert r[0]["kind"] == "recovered" and r[0]["origin"] == "plant2" and r[0]["title"].startswith("Plant 2 · ")


def test_power_limit_message():
    crit = {"level": "critical", "type": "problem", "text": "<b>LIMITE</b>\nTX3: tutti i 12 inverter"}
    m = power_limit_message(crit)
    assert m["kind"] == "critical" and m["origin"] == "power_limit" and m["plant"] == "plant1"
    assert m["title"] == "Plant 1 · Power limit" and "<b>" not in m["body"] and "TX3" in m["body"]
    assert power_limit_message({"level": "ok", "type": "resolved", "text": "t"})["kind"] == "recovered"
    assert power_limit_message({"level": "critical", "type": "reminder", "text": "t"}) is None
    assert power_limit_message({}) is None
    a = power_limit_message({"level": "critical", "type": "problem", "text": "<b>TX3-INV02</b> sotto il limite"})
    b = power_limit_message({"level": "ok", "type": "resolved", "text": "TX3-INV02 (dalle 07:50)"})
    c = power_limit_message({"level": "critical", "type": "problem", "text": "TX1-INV05 sotto il limite"})
    assert a["alert_id"] == b["alert_id"] == "PL_TX3_limit" != c["alert_id"]   # recovery replaces only its own cabin's alert


def test_power_limit_one_notification_per_cabin():
    def p(n): return {"tx": "TX3", "kind": "limit", "id": f"TX3-INV{n:02d}", "detail": "100.0% invece di 87.6%"}
    with Rig() as r:
        for first, opened in ((1, 4), (5, 9), (10, 12)):          # the cabin's inverters are noticed in three groups
            push.relay_power_limit({"level": "critical", "type": "problem", "kind": "limit", "text": f"TX3-INV{first:02d} ..."},
                                   wait=True, problems=[p(n) for n in range(1, opened + 1)])
        assert r.sent == [("critical", "PL_TX3_limit")] * 3       # same id: the phone replaces the notification
        m = power_limit_message({"level": "critical", "type": "problem", "kind": "limit", "text": "TX3-INV10 ..."}, [p(n) for n in range(1, 13)])
        assert m["body"].startswith("TX3: 12 inverters") and "TX3-INV12" in m["body"]
        # one of them recovers while eleven stay open: the notification is updated, not turned into "recovered"
        push.relay_power_limit({"level": "ok", "type": "resolved", "kind": "limit", "text": "TX3-INV02 risolto"}, wait=True,
                               problems=[p(n) for n in range(1, 13) if n != 2])
        assert r.sent[-1] == ("critical", "PL_TX3_limit")
        push.relay_power_limit({"level": "ok", "type": "resolved", "kind": "limit", "text": "TX3: tutti risolti"}, wait=True, problems=[])
        assert r.sent[-1] == ("recovered", "PL_TX3_limit")


def test_sync_never_raises_without_firebase():
    push.STATE_DB = Path(tempfile.mkdtemp()) / "p.db"; push.KEY_FILE = None      # no key, no firebase
    push.sync_alerts("plant1", [{"id": "A", "severity": "red", "inverter": "i", "type": "INVERTER SCATTATO", "message": "m"}], wait=True)
    push.relay_power_limit({"level": "critical", "type": "problem", "text": "x"}, wait=True)
    push.sync_alerts("plant1", None, wait=True)                                 # bad input is swallowed too


def test_recovery_window_is_open_at_midday():
    assert recovery_window(12.30, 6.45, 17.05)                       # "now" mid-day
    assert not recovery_window(7.44, 6.45, 17.05) and recovery_window(7.45, 6.45, 17.05)   # start + 60 min
    assert recovery_window(16.35, 6.45, 17.05) and not recovery_window(16.36, 6.45, 17.05)  # sunset - 30 min
    assert not recovery_window(23.0, 6.45, 17.05)


A = {"id": "A", "severity": "red", "inverter": "TX1-03", "type": "INVERTER SCATTATO", "message": "m"}


class Rig:
    """Temp state db with stubbed _send and clock; each sync is joined before returning."""
    def __init__(self, tokens=("tok",)):
        push.STATE_DB = Path(tempfile.mkdtemp()) / "p.db"
        for t in tokens:
            push.register_device(t)
        self.sent, self.fail, self.now = [], set(), 1000.0

    def __enter__(self):
        self.real = push._send, time.time
        push._send, time.time = self.send, lambda: self.now
        return self

    def __exit__(self, *exc):
        push._send, time.time = self.real

    def send(self, tokens, data):
        if data["alert_id"] in self.fail:
            raise push.DeliveryFailed([])
        self.sent.append((data["kind"], data["alert_id"]))
        self.last = data
        return []

    def sync(self, active, later=0, **kw):
        self.now += later
        push.sync_alerts("plant1", active, wait=True, **kw)


def test_sync_once_clear_then_trip_again():
    with Rig() as r:
        alerts = [A, {"id": "Y", "severity": "yellow"}]
        r.sync(alerts); r.sync(alerts)
        assert r.sent == [("critical", "A")]                         # yellow ignored, no repeat
        r.sync([]); r.sync([], later=1800)
        assert r.sent[-1] == ("recovered", "A") and r.last["body"] == "No longer critical"
        assert r.last["title"] == "Plant 1 · TX1-03 · INVERTER SCATTATO"
        r.sync([A])                                                  # trips again the same day: already known
        r.sync([]); r.sync([], later=1800); r.sync([A])              # and clears and trips once more
        assert r.sent == [("critical", "A"), ("recovered", "A")]
        r.sync([A], later=push.QUIET_S)                              # still there: no repeat
        r.sync([]); r.sync([], later=1800)
        r.sync([A], later=push.QUIET_S)                              # a new day, a new trip
        assert r.sent == [("critical", "A"), ("recovered", "A"), ("recovered", "A"), ("critical", "A")]


def test_young_device_alarm_waits():
    from datetime import datetime
    with Rig() as r:
        r.now = 1.8e9                                                # a real date: Windows has no 1970 local time
        cabin = dict(A, id="SUB_OFFLINE_TX3", trip_time=datetime.fromtimestamp(r.now - 46).isoformat())
        r.sync([cabin]); r.sync([])                                  # the 46-second cabin "outage"
        assert r.sent == []
        r.sync([cabin], later=600)
        assert r.sent == [("critical", "SUB_OFFLINE_TX3")]


def test_power_limit_same_problem_once():
    with Rig() as r:
        problem = {"level": "critical", "type": "problem", "text": "TX3: tutti i 12 inverter"}
        push.relay_power_limit(problem, wait=True); push.relay_power_limit(problem, wait=True)
        assert len(r.sent) == 1
        r.now += push.QUIET_S + 1
        push.relay_power_limit(problem, wait=True)
        assert len(r.sent) == 2


def test_failed_send_is_retried_and_others_are_not_repeated():
    with Rig() as r:
        r.fail = {"B"}
        r.sync([A, dict(A, id="B", type="DC CRITICO")])
        r.fail = set()
        r.sync([A, dict(A, id="B", type="DC CRITICO")])
        assert r.sent == [("critical", "A"), ("critical", "B")]
        r.sync([])
        r.fail = {"A"}; r.sync([], later=1800)                       # cleared message fails too
        r.fail = set(); r.sync([])
        assert r.sent[2:] == [("recovered", "B"), ("recovered", "A")]


def test_no_devices_counts_as_handled():
    with Rig(tokens=()) as r:
        r.sync([A])
        push.register_device("late")
        r.sync([A])
        assert r.sent == []


def test_more_than_five_new_is_one_grouped_message():
    with Rig() as r:
        many = [dict(A, id=str(i)) for i in range(6)]
        r.fail = {""}; r.sync(many)                                  # group fails: all six retried
        r.fail = set(); r.sync(many); r.sync(many)
        assert r.sent == [("critical", "")] and r.last["title"] == "Plant 1 · 6 critical alerts"


def test_one_cabin_one_kind_rings_once_an_hour():
    low = lambda n: dict(A, id=f"TX1-{n:02d}_LOW_AC", inverter=f"INV TX1-{n:02d}", type="POTENZA AC CRITICA")
    with Rig() as r:                                                 # 31 Dec 2026, 08:43-08:52: six pushes
        r.sync([low(12)])
        r.sync([low(12), low(4), low(7), low(10), low(11)], later=300)
        r.sync([low(12), low(4), low(7), low(10), low(11), low(9)], later=300)
        assert r.sent == [("critical", "TX1-12_LOW_AC")]
        six = [low(n) for n in (12, 4, 7, 10, 11, 9)]
        tx2 = dict(low(3), inverter="INV TX2-03", id="TX2-03_LOW_AC")
        r.sync(six + [tx2])                                                            # another cabin rings
        assert r.sent[-1] == ("critical", "TX2-03_LOW_AC") and len(r.sent) == 2
        r.sync(six + [tx2, low(1), low(2)], later=push.FAMILY_QUIET_S)                 # an hour on: one message for two
        assert r.sent[-1] == ("critical", "") and r.last["title"] == "Plant 1 \u00b7 2 critical alerts" and len(r.sent) == 3
        r.sync([]); r.sync([], later=1800)                                             # all clear: one message per cabin
        assert [k for k, _ in r.sent[3:]] == ["recovered", "recovered"]
    with Rig() as r:                                                 # restarting after an insulation fault: held
        r.sync([dict(A, starting_after_iso=True)])
        assert r.sent == []
        r.sync([A])
        assert r.sent == [("critical", "A")]


def test_unconfirmed_alarms_wait():
    low = dict(A, type="POTENZA AC CRITICA", pref_category="ac_drop", crit_passes=1)
    trip = dict(A, id="S", pref_category="inverter_trip", crit_passes=1)
    with Rig() as r:
        r.sync([low, trip], req_passes=2)
        assert r.sent == [("critical", "S")]                         # tripped is exempt
        r.sync([dict(low, crit_passes=2), trip], req_passes=2)
        assert r.sent[-1] == ("critical", "A")
        r.sync([low, trip], later=3600, req_passes=2)                # already pushed: a restart is not a recovery
        r.sync([low, trip], later=3600, req_passes=2)
        assert len(r.sent) == 2


def test_overlapping_cycle_is_skipped():
    with Rig() as r:
        with push._sync_lock:
            r.sync([A])
        assert r.sent == []
        r.sync([A])
        assert r.sent == [("critical", "A")]


def test_power_limit_keeps_order():
    with Rig() as r:
        slow = r.send
        push._send = lambda t, d: (time.sleep(0.05) if d["kind"] == "critical" else None) or slow(t, d)
        push.relay_power_limit({"level": "critical", "type": "problem", "text": "x"})
        push.relay_power_limit({"level": "ok", "type": "resolved", "text": "x"}, wait=True)
        assert [kind for kind, _ in r.sent] == ["critical", "recovered"]


def test_power_limit_is_retried():
    problem = {"level": "critical", "type": "problem", "text": "x"}
    real, warnings = (push.RELAY_DELAYS, push.logger.warning), []
    assert push.RELAY_DELAYS == (0, 30, 120)
    push.RELAY_DELAYS, push.logger.warning = (0, 0, 0), lambda *a: warnings.append(a)
    try:
        for failures, sent in ((2, 1), (3, 0)):
            with Rig() as r:
                tries = []
                def send(tokens, data):
                    tries.append(1)
                    if len(tries) <= failures:
                        raise push.DeliveryFailed([])
                    return r.send(tokens, data)
                push._send = send
                assert push.relay_power_limit(problem, wait=True).exception() is None
                assert len(tries) == 3 and len(r.sent) == sent and len(warnings) == 1 - sent
    finally:
        push.RELAY_DELAYS, push.logger.warning = real


def test_ttl():
    sent = []
    err = lambda name: type(name, (Exception,), {})
    messaging = SimpleNamespace(
        Message=lambda **kw: kw, AndroidConfig=lambda **kw: kw, send=lambda m, app: sent.append(m["android"]),
        UnregisteredError=err("U"), SenderIdMismatchError=err("S"))
    fake = ModuleType("firebase_admin")
    fake.credentials, fake.messaging = None, messaging
    fake.exceptions, fake.get_app = SimpleNamespace(InvalidArgumentError=err("I")), lambda: None
    keep, push.KEY_FILE = push.KEY_FILE, Path(__file__)              # any existing file: never opened
    sys.modules["firebase_admin"] = fake
    try:
        for kind in ("critical", "recovered"):
            push._send(["tok"], {"kind": kind})
    finally:
        push.KEY_FILE = keep
        del sys.modules["firebase_admin"]
    assert sent == [{"priority": "high", "ttl": 21600}, {"priority": "high", "ttl": 3600}]


def test_dead_token_is_removed():
    push.STATE_DB = Path(tempfile.mkdtemp()) / "p.db"
    push.register_device("tok1"); push.register_device("tok2")
    push._send = lambda tokens, data: ["tok1"]          # stub: returns the tokens FCM reported as unregistered
    push._deliver({"kind": "critical", "title": "t", "body": "b"})
    assert push.devices() == ["tok2"]


if __name__ == "__main__":
    for name, fn in list(globals().items()):
        if name.startswith("test_"):
            fn()
    print("OK")
