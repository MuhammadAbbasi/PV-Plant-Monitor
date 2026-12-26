"""Logger4000 provenance: which cells logger_fill wrote. Temp SQLite files only; stdlib only."""
import shutil
import sqlite3
import sys
import tempfile
from contextlib import closing
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "db"))
import logger_fill

DAY = "2026-01-15"                       # past day: the "now" cut-off does not truncate the fill
A, B = "TX1-01", "TX1-02"
# VCOM rows (Ora, A, B): holes at 10:00 (B) and 10:02 (A), no row for the other minutes
VCOM = [(10.00, 1.0, None), (10.01, 2.0, 3.0), (10.02, None, 4.0)]
# samples at 10:00 and 10:05, the last one held 9 minutes -> 10:00..10:14
VCOM_HAD = {(A, 600), (A, 601), (B, 601), (B, 602)}
EXPECTED = {(i, m) for i in (A, B) for m in range(600, 615)} - VCOM_HAD


TEMP_DIRS = []


def _setup() -> Path:
    tmp = Path(tempfile.mkdtemp())
    TEMP_DIRS.append(tmp)
    logger_fill.DATA_DB = tmp / "data.db"
    logger_fill.HISTORY_DB = tmp / "history.db"
    with closing(sqlite3.connect(logger_fill.DATA_DB)) as con, con:
        con.execute(f'CREATE TABLE potenza_ac (_date TEXT, "Timestamp Fetch" TEXT, Ora REAL, '
                    f'"Potenza AC (INV {A}) [W]" REAL, "Potenza AC (INV {B}) [W]" REAL)')
        con.executemany("INSERT INTO potenza_ac VALUES (?, 'VCOM', ?, ?, ?)",
                        [(DAY, *r) for r in VCOM])
    with closing(sqlite3.connect(logger_fill.HISTORY_DB)) as con, con:
        con.execute("CREATE TABLE power_limit_history "
                    "(ts TEXT, inverter_id TEXT, kw REAL, temperature_c REAL, insulation_kohm REAL)")
        con.executemany("INSERT INTO power_limit_history VALUES (?, ?, 5.0, 40.0, 900.0)",
                        [(f"{DAY}T10:{m:02d}:00", i) for m in (0, 5) for i in (A, B)])
    return tmp


def _pairs(filled: dict) -> set:
    return {(i, m) for i, minutes in filled.items() for m in minutes}


def _cells() -> dict:
    """{(inverter, minute): watt} of every non-empty potenza_ac cell."""
    with closing(sqlite3.connect(logger_fill.DATA_DB)) as con:
        rows = con.execute(f'SELECT Ora, "Potenza AC (INV {A}) [W]", "Potenza AC (INV {B}) [W]" '
                           f'FROM potenza_ac WHERE _date = ?', (DAY,)).fetchall()
    return {(i, int(o) * 60 + round(o % 1 * 100)): w
            for o, a, b in rows for i, w in ((A, a), (B, b)) if w is not None}


# VCOM values untouched, every hole holds the logger's 5 kW in W
CELLS = {**{p: 5000.0 for p in EXPECTED}, (A, 600): 1.0, (A, 601): 2.0, (B, 601): 3.0, (B, 602): 4.0}


def test_provenance_failure_does_not_abort_the_fill():
    _setup()
    with closing(sqlite3.connect(logger_fill.DATA_DB)) as con, con:
        con.execute("CREATE TABLE logger_fill_cells (x)")     # incompatible: the insert fails
    assert logger_fill.fill_day(DAY)["potenza_ac"] == {"cells": len(EXPECTED), "rows_added": 12}
    assert _cells() == CELLS


def test_records_exactly_the_filled_cells():
    _setup()
    assert logger_fill.filled_minutes(DAY) == {}          # no provenance table yet
    assert logger_fill.fill_day(DAY)["potenza_ac"] == {"cells": len(EXPECTED), "rows_added": 12}
    assert _pairs(logger_fill.filled_minutes(DAY)) == EXPECTED
    assert _cells() == CELLS
    assert logger_fill.filled_minutes(DAY, "temperatura") == {}
    assert logger_fill.filled_minutes("2026-01-14") == {}


def test_second_fill_adds_nothing():
    _setup()
    logger_fill.fill_day(DAY)
    assert logger_fill.fill_day(DAY)["potenza_ac"] == {"cells": 0, "rows_added": 0}
    assert _pairs(logger_fill.filled_minutes(DAY)) == EXPECTED


def test_dry_run_writes_nothing():
    tmp = _setup()
    shutil.copy(logger_fill.DATA_DB, tmp / "before.db")
    assert logger_fill.fill_day(DAY, dry=True)["potenza_ac"]["cells"] == len(EXPECTED)
    assert logger_fill.filled_minutes(DAY) == {}
    assert logger_fill.DATA_DB.read_bytes() == (tmp / "before.db").read_bytes()


if __name__ == "__main__":
    try:
        test_provenance_failure_does_not_abort_the_fill()
        test_records_exactly_the_filled_cells()
        test_second_fill_adds_nothing()
        test_dry_run_writes_nothing()
    finally:
        for d in TEMP_DIRS:
            shutil.rmtree(d, ignore_errors=True)
    print("OK")
