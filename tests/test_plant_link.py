"""Inverter lost or link unstable: python tests/test_plant_link.py"""
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from db import plant_link as pl


def slot(hhmm, unasked=(), empty=()):
    return [(f"2026-12-28T{hhmm}:10", i, None if i in unasked or i in empty else 5.0, int(i not in unasked))
            for i in pl.INVERTERS]


ALL, FOUR = pl.INVERTERS, ["TX1-04", "TX2-04", "TX3-04"]
tx = lambda t: [i for i in ALL if i.startswith(t)]

# 28/12/2026 11:40-11:55: 33/36, nothing, 4/36, 36/36 → no inverter lost, link unstable, then not yet stable
bad = slot("11:40", FOUR) + slot("11:45", ALL) + slot("11:50", ALL[4:])
r = pl.judge(bad)
assert not r["lost"] and not r["silent"] and r["unstable"] and r["read"] == 4 and r["since"].endswith("11:40:00")
r = pl.judge(bad + slot("11:55"))
assert not r["unstable"] and not r["stable"] and not r["lost"]
assert pl.judge(bad + slot("11:55") + slot("12:00"))["stable"]
# the logger answers and one inverter has no value: lost at the 3rd reading, link fine
two = slot("10:00", empty=["TX1-04"]) + slot("10:05", empty=["TX1-04"])
assert not pl.judge(two)["lost"]
r = pl.judge(two + slot("10:10", empty=["TX1-04"]))
assert list(r["lost"]) == ["TX1-04"] and r["lost"]["TX1-04"].endswith("10:00:00") and not r["unstable"] and r["stable"]
# a slot in which it could not be asked neither confirms nor clears; a value clears
assert pl.judge(two + slot("10:10", ALL) + slot("10:15", empty=["TX1-04"]))["lost"]
assert not pl.judge(two + slot("10:10") + slot("10:15", empty=["TX1-04"]))["lost"]
# one logger silent while the others answer: that cabin, not the link
r = pl.judge([x for h in ("10:00", "10:05", "10:10") for x in slot(h, tx("TX2"))])
assert list(r["silent"]) == ["TX2"] and not r["unstable"] and not r["lost"]
# a second reading in the same slot completes the first
assert pl.judge(slot("10:00", ALL) + [(t.replace(":10", ":50"), *x) for t, *x in slot("10:00")])["read"] == 36
assert pl.judge([]) is None

pl.HISTORY_DB = Path(tempfile.mkdtemp()) / "h.db"
assert pl.status() is None                       # no table yet
from datetime import datetime
now = datetime.now().isoformat(timespec="seconds")
assert pl.record({"timestamp": now, "transformers": [
    {"tx": "TX1", "inverters": [{"num": 1, "kw": 5, "temp": 40, "iso": 900}, {"num": 2, "answered": True}]},
    {"tx": "TX2", "inverters": [], "error": "x"}]}) == 24
assert pl.record({"timestamp": now, "transformers": [{"tx": "TX3", "inverters": 0}], "inverters": [
    {"tx": "TX3", "num": 1, "active_power_kw": 7}]}) == 12
assert pl.status()["read"] == 2
print("ok")
