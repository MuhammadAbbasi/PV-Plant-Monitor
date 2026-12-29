"""Tracker numbers come from the NCU/TCU survey, never from the TCU number: python tests/test_tracker_numbers.py"""
import sqlite3
import sys
import tempfile
from datetime import datetime
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from db import db_manager as db

# as SCADA shows them (NCU 1)
for tcu, tracker in ((70, 21), (74, 29), (78, 37), (3, 74)):
    assert db.resolve_tracker_id("NCU_01", f"TCU {tcu:02d}") == tracker
units = [(n, t) for n, last in ((1, 121), (2, 122), (3, 127)) for t in range(1, last + 1)]
numbers = {(n, t): db.resolve_tracker_id(f"NCU_0{n}", f"TCU {t:02d}") for n, t in units}
assert sorted(numbers.values()) == list(range(1, 371))              # every tracker once
for n, lo, hi in ((1, 1, 121), (2, 122, 243), (3, 244, 370)):
    assert all(lo <= v <= hi for (ncu, _), v in numbers.items() if ncu == n)

assert db.tracker_number("NCU_03", "TCU 04", "Tracker 274") == 247   # misread on screen: the survey wins
assert db.tracker_number(None, None, "Tracker 029") == 29
real, db._NCU_TCU_TO_TRACKER = db._NCU_TCU_TO_TRACKER, {}            # survey file unreadable
assert db.tracker_number("NCU_01", "TCU 74", "Tracker 029") == 29
assert db.tracker_number("NCU_01", "TCU 74", None) == 0              # unknown, not 74
db._NCU_TCU_TO_TRACKER = real

# stored and given back under tracker 29
conn = sqlite3.connect(Path(tempfile.mkdtemp()) / "t.db")
cols = "ncu_id TEXT, tcu_id TEXT, tracker_no TEXT, target_angle REAL, actual_angle REAL, alarm TEXT, mode TEXT"
conn.execute(f"CREATE TABLE tracker_status ({cols}, last_update TEXT, PRIMARY KEY (ncu_id, tcu_id))")
conn.execute(f"CREATE TABLE tracker_history (id INTEGER PRIMARY KEY, timestamp TEXT, {cols})")
db.get_data_conn = lambda: conn
row = {"ncu": "NCU_01", "tcu": "TCU 74", "tracker_no": "Tracker 74", "target_angle": 87.2, "actual_angle": 31.8,
       "alarm": "green", "mode": "AM"}
db.save_tracker_data([row])
assert db.get_all_tracker_status()[0]["tracker_no"] == "029"
assert list(db.get_tracker_history_compact()["trackers"]) == ["29"]
db.save_tracker_slot([row], datetime.now().isoformat())
assert db.get_all_tracker_status()[0]["tracker_no"] == "029"
print("ok")
