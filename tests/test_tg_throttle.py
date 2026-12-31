"""Telegram throttle of the watchdog: python tests/test_tg_throttle.py"""
import os
import sys
from datetime import datetime, timedelta

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
from processor_watchdog_final import _tg_settled, irradiance_unstable, iso_fault_active, sensor_issues

NOW = datetime(2026, 12, 26, 10, 0)


def alarm(aid, minutes_active, **more):
    return {"id": aid, "trip_time": (NOW - timedelta(minutes=minutes_active)).isoformat(), **more}


def test_settle():
    assert not _tg_settled(alarm("SUB_OFFLINE_TX3", 1), NOW, {})           # the 46-second cabin "outage"
    assert not _tg_settled(alarm("TX3-04_LOW_AC", 6), NOW, {})
    assert _tg_settled(alarm("SUB_OFFLINE_TX3", 10), NOW, {})
    assert not _tg_settled(alarm("ISO_TX3-07", 0), NOW, {})                # damp mornings: 21 inverters around 50 kOhm
    assert _tg_settled(alarm("TX1-01_HIGH_TEMP", 0), NOW, {})              # other alarms: unchanged
    assert _tg_settled({"id": "DC_TX2-12_MPPT_9", "trip_time": None}, NOW, {})


def test_iso_limit():
    assert iso_fault_active(47, False) and not iso_fault_active(53, False)
    assert not iso_fault_active(50, True) and not iso_fault_active(53, True)   # at the limit or above: cleared
    assert iso_fault_active(None, True) and not iso_fault_active(None, False)


def test_retrip():
    sent = {"SUB_OFFLINE_TX3": NOW - timedelta(minutes=30)}
    assert not _tg_settled(alarm("SUB_OFFLINE_TX3", 15), NOW, sent)        # tripped again within the hour
    assert _tg_settled(alarm("SUB_OFFLINE_TX3", 15), NOW, {"SUB_OFFLINE_TX3": NOW - timedelta(minutes=61)})
    # still the same alarm: its own 4 h / 8 h repeat decides, not this rule
    assert _tg_settled(alarm("SUB_OFFLINE_TX3", 300, last_tg_sent="x"), NOW, sent)


# POA of 26 Dec 2026 (JB1_POA-1), every 5 minutes
RAMP = [374, 387, 421, 429, 455, 474, 502, 530, 544, 535]                  # 09:00-09:45, clear
CLOUDS = [570, 495, 234, 286, 191, 106, 444, 215, 419, 471]                # 10:25-11:10, the false alarms


def test_sky():
    at = lambda vals, start=540: [(start + 5 * i, v) for i, v in enumerate(vals)]
    assert not irradiance_unstable(at(RAMP))
    assert irradiance_unstable(at(CLOUDS))
    last = 540 + 5 * (len(CLOUDS) - 1)
    assert irradiance_unstable(at(CLOUDS), now_min=last + 30)       # data still fresh
    assert not irradiance_unstable(at(CLOUDS), now_min=last + 120)  # data stopped two hours ago: no verdict
    assert not irradiance_unstable(at([5, 9, 16, 33, 48, 68, 82]))           # dawn
    assert not irradiance_unstable([]) and not irradiance_unstable([(600, 500.0)])
    assert not irradiance_unstable([(540, 300), (600, 600)])                 # an hour apart: not a jump
    assert not irradiance_unstable(at(CLOUDS) + at([450] * 10, 600 + 60))    # calm again 45 minutes later


def test_sensors():
    at = lambda vals: [(600 + 5 * i, v) for i, v in enumerate(vals)]
    col = "Irraggiamento ({}) [W/m2]".format
    ok = {col("JB1_POA-1"): at([500] * 8), col("JB3_POA-3"): at([480] * 8), col("JB1_GHI-1"): at([400] * 8)}
    assert sensor_issues(ok) == {}
    silent = sensor_issues({**ok, col("JB3_POA-3"): []})                     # 26 Dec 2026: cabin 3 sensors empty
    assert list(silent) == ["JB3_POA-3"] and "senza dati" in silent["JB3_POA-3"]
    stale = sensor_issues({**ok, col("JB3_POA-3"): [(500, 480.0)]})          # last reading 100 minutes old
    assert list(stale) == ["JB3_POA-3"]
    low = {**ok, col("JB3_POA-3"): at([400] * 8)}                            # 20 % under the other one
    assert list(sensor_issues(low)) == ["JB3_POA-3"] and "-20%" in sensor_issues(low)["JB3_POA-3"]
    assert sensor_issues(low, sky_variable=True) == {}                       # clouds: sensors may differ
    night = {col("JB1_POA-1"): at([3] * 8), col("JB3_POA-3"): []}
    assert sensor_issues(night) == {} and sensor_issues({}) == {}
    assert sensor_issues({col("JB1_POA-1"): at([150] * 8), col("JB3_POA-3"): at([100] * 8)}) == {}   # weak light


def test_one_cause_one_message():
    from tg_mute import explained_by_insulation as same
    inv = [{"id": "TX1-INV03", "insulation_kohm": 36.0}, {"id": "TX1-INV08", "insulation_kohm": 49.0},
           {"id": "TX2-INV09", "insulation_kohm": 80.0}, {"id": "TX2-INV10", "insulation_kohm": None}]
    stop = lambda *ids, type="problem", kind="stopped": {"kind": kind, "type": type, "inverters": list(ids)}
    from tg_mute import recently_low
    seen, quiet = {}, set()
    inv = recently_low(inv, seen, "2026-12-31T08:10:00")
    assert inv == {"TX1-INV03", "TX1-INV08"}
    assert same(stop("TX1-INV03", "TX1-INV08"), inv, quiet) and len(quiet) == 2                      # 31 Dec 2026
    assert same(stop("TX1-INV03", type="reminder"), inv, quiet)
    assert same(stop("TX1-INV03", "TX1-INV08", type="resolved"), inv, quiet) and quiet == set()      # its "resolved" too
    assert not same(stop("TX2-INV09"), inv, quiet)                       # stopped with good insulation: sent
    assert not same(stop("TX2-INV10"), inv, quiet)                       # no insulation value: sent
    assert not same(stop("TX1-INV03", "TX2-INV09"), inv, quiet) and quiet == set()   # mixed: sent whole
    assert not same(stop("TX2-INV09", type="resolved"), inv, quiet)      # was announced, so is its "resolved"
    assert not same(stop("TX1-INV03", kind="limit"), inv, quiet)         # the power limit is another matter
    # insulation back at 08:15: the inverter climbs, "low power" is held for half an hour, then judged
    back = [{"id": "TX1-INV03", "insulation_kohm": 70.0}]
    assert same(stop("TX1-INV03", kind="low_power"), recently_low(back, seen, "2026-12-31T08:35:00"), quiet)
    assert same(stop("TX1-INV03", kind="low_power", type="resolved"), set(), quiet) and quiet == set()
    assert not same(stop("TX1-INV03", kind="low_power"), recently_low(back, seen, "2026-12-31T08:45:00"), quiet)
    assert seen == {}


if __name__ == "__main__":
    test_one_cause_one_message()
    test_sensors()
    test_sky()
    test_settle()
    test_retrip()
    test_iso_limit()
    print("OK")
