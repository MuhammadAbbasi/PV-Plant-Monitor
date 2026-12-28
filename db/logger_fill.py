"""
logger_fill.py — fill the gaps in VCOM inverter data with the Logger4000 readings.

VCOM (1-min tables) is the primary source. When VCOM has no value for an inverter at a minute
(VCOM portal without data, missing day, inverter not reported), the value read directly from the
plant's Logger4000s (db/power_limit_history.db, per inverter every 5 min, written by
tracker_testing/receiver.py) is written into the empty cell, so every dashboard view (heatmap,
Analisi, inverter health matrix, reports) shows a value:

    potenza_ac             <- Active Power [kW] x 1000          (W)
    temperatura            <- Interior Temperature              (degC)
    resistenza_isolamento  <- Parallel Ground Impedance         (kOhm)

  * only empty cells are written: a VCOM value is never overwritten;
  * a logger sample covers the following minutes up to HOLD_MIN (then the slot stays empty);
  * rows created from scratch (minute missing in VCOM) carry "Timestamp Fetch" = "Logger4000";
  * when the VCOM extractor saves the day again it replaces the whole day (DELETE + INSERT);
    the next fill (after the next Logger4000 reading) puts the logger values back only where
    VCOM is still empty.

    python db/logger_fill.py [YYYY-MM-DD ...] [--dry-run]   # fill these days (default: today)
"""
import logging
import sqlite3
import sys
import threading
from datetime import date, datetime, timedelta
from pathlib import Path

DB_DIR = Path(__file__).resolve().parent
DATA_DB = DB_DIR / "scada_data.db"
HISTORY_DB = DB_DIR / "power_limit_history.db"
# (table, column prefix "<prefix>TX1-01)...", power_limit_history column, factor)
METRICS = [
    ("potenza_ac",            "Potenza AC (INV ",               "kw",              1000.0),
    ("temperatura",           "Temperatura inverter (INV ",     "temperature_c",   1.0),
    ("resistenza_isolamento", "Resistenza di isolamento (INV ", "insulation_kohm", 1.0),
]
FILL_TAG = "Logger4000"
HOLD_MIN = 9            # a 5-min sample fills up to 9 minutes (one lost sample is bridged)

log = logging.getLogger("logger_fill")
_lock = threading.Lock()


def _inverter_columns(con, table: str, prefix: str) -> dict:
    """{"TX1-01": 'Potenza AC (INV TX1-01) [W]', ...}"""
    cols = [r[1] for r in con.execute(f'PRAGMA table_info("{table}")')]
    return {c[len(prefix):c.index(")")]: c for c in cols if c.startswith(prefix) and ")" in c}


def _logger_samples(day: str, field: str, factor: float) -> dict:
    """{minute_of_day: {inverter_id: value}} from the Logger4000 history of that day."""
    if not HISTORY_DB.exists():
        return {}
    h = sqlite3.connect(f"file:{HISTORY_DB}?mode=ro", uri=True, timeout=10)
    try:
        rows = []
        # limit readings, then the fast ones (db/plant_link.py): a table may miss, or miss this value
        for table in ("power_limit_history", "logger_values"):
            if field in {r[1] for r in h.execute(f"PRAGMA table_info({table})")}:
                rows += h.execute(f"SELECT ts, inverter_id, {field} FROM {table} "
                                  f"WHERE ts >= ? AND ts < ? AND {field} IS NOT NULL",
                                  (f"{day}T00:00:00", f"{day}T23:59:59.9")).fetchall()
    finally:
        h.close()
    out = {}
    for ts, inv, v in sorted(rows, key=lambda r: r[0]):     # the last value of a minute wins
        try:
            t = datetime.fromisoformat(ts[:19])
        except ValueError:
            continue
        out.setdefault(t.hour * 60 + t.minute, {})[inv] = float(v) * factor
    return out


def _slot_values(samples: dict, last_minute: int) -> dict:
    """{minute: {inverter: watt}} for every minute covered by a sample (held HOLD_MIN)."""
    slots, current = {}, {}
    starts = sorted(samples)
    if not starts:
        return slots
    j = 0
    for m in range(starts[0], min(last_minute, starts[-1] + HOLD_MIN) + 1):
        while j < len(starts) and starts[j] <= m:
            for inv, w in samples[starts[j]].items():
                current[inv] = (starts[j], w)
            j += 1
        vals = {inv: w for inv, (t0, w) in current.items() if m - t0 <= HOLD_MIN}
        if vals:
            slots[m] = vals
    return slots


def filled_minutes(day: str, table: str = "potenza_ac") -> dict:
    """{inverter_id: {minute_of_day, ...}} of the cells of `table` filled from the Logger4000."""
    con = sqlite3.connect(DATA_DB, timeout=10)
    try:
        rows = con.execute("SELECT inverter, minute FROM logger_fill_cells WHERE day = ? AND tbl = ?",
                           (day, table)).fetchall()
    except sqlite3.OperationalError as e:
        if "no such table" not in str(e):
            raise
        return {}                                       # nothing has been filled yet
    finally:
        con.close()
    out = {}
    for inv, m in rows:
        out.setdefault(inv, set()).add(m)
    return out


def fill_day(day: str, dry: bool = False) -> dict:
    """Fill the empty cells of `day` in every METRICS table.
    Returns {table: {"cells": n, "rows_added": n}}. dry=True: count only, write nothing."""
    with _lock:
        return {table: _fill_table(day, table, prefix, field, factor, dry)
                for table, prefix, field, factor in METRICS}


def _fill_table(day: str, TABLE: str, prefix: str, field: str, factor: float, dry: bool) -> dict:
        samples = _logger_samples(day, field, factor)
        if not samples:
            return {"cells": 0, "rows_added": 0}
        now = datetime.now()
        last = 24 * 60 - 1 if day < now.strftime("%Y-%m-%d") else now.hour * 60 + now.minute
        slots = _slot_values(samples, last)

        con = sqlite3.connect(DATA_DB, timeout=60)
        try:
            con.execute("PRAGMA busy_timeout = 60000")
            invcol = _inverter_columns(con, TABLE, prefix)
            if not invcol:
                return {"cells": 0, "rows_added": 0}
            inv_ids = list(invcol)
            sel = ", ".join(f'"{invcol[i]}"' for i in inv_ids)
            existing = {}
            for row in con.execute(f'SELECT rowid, Ora, {sel} FROM "{TABLE}" WHERE _date = ?', (day,)):
                try:
                    o = float(row[1])
                except (TypeError, ValueError):
                    continue
                m = int(o) * 60 + int(round((o % 1) * 100))
                existing[m] = (row[0], dict(zip(inv_ids, row[2:])))   # last row of a minute wins

            cells, added, updates, inserts = 0, 0, [], []
            filled = []                                 # provenance: (day, table, minute, inverter)
            for m, vals in slots.items():
                if m in existing:
                    rowid, cur = existing[m]
                    put = {i: w for i, w in vals.items() if i in invcol and cur.get(i) is None}
                    if put:
                        cells += len(put)
                        updates.append((put, rowid))
                else:
                    put = {i: w for i, w in vals.items() if i in invcol}
                    if put:
                        cells += len(put)
                        added += 1
                        inserts.append((round(m // 60 + (m % 60) / 100, 2), put))
                filled += [(day, TABLE, m, i) for i in put]

            if (updates or inserts) and not dry:
                # ponytail: provenance rows are never pruned (≤ ~52k rows on a full VCOM-down day); add a 90-day prune if the table grows.
                try:                                    # provenance must never stop the fill itself
                    con.execute("CREATE TABLE IF NOT EXISTS logger_fill_cells("
                                "day TEXT NOT NULL, tbl TEXT NOT NULL, minute INTEGER NOT NULL, inverter TEXT NOT NULL, "
                                "PRIMARY KEY(day, tbl, minute, inverter)) WITHOUT ROWID")
                except sqlite3.Error as e:
                    log.warning(f"[LOGGER FILL] cannot create logger_fill_cells: {e}")
                with con:
                    for put, rowid in updates:
                        sets = ", ".join(f'"{invcol[i]}" = ?' for i in put)
                        con.execute(f'UPDATE "{TABLE}" SET {sets} WHERE rowid = ?', [*put.values(), rowid])
                    for ora, put in inserts:
                        names = ", ".join(f'"{invcol[i]}"' for i in put)
                        con.execute(f'INSERT INTO "{TABLE}" (_date, "Timestamp Fetch", Ora, {names}) '
                                    f'VALUES (?, ?, ?, {", ".join("?" * len(put))})',
                                    [day, FILL_TAG, ora, *put.values()])
                    try:
                        con.executemany("INSERT OR IGNORE INTO logger_fill_cells VALUES (?, ?, ?, ?)", filled)
                    except sqlite3.Error as e:
                        log.warning(f"[LOGGER FILL] {day} {TABLE}: provenance not recorded: {e}")
                        if not con.in_transaction:      # SQLite rolled the cell writes back too: not filled
                            raise
            return {"cells": cells, "rows_added": added}
        finally:
            con.close()


def fill_recent():
    """Today, plus yesterday during the first hour (its last samples arrive after midnight)."""
    days = [date.today()]
    if datetime.now().hour == 0:
        days.insert(0, date.today() - timedelta(days=1))
    for d in days:
        for table, r in fill_day(d.isoformat()).items():
            if r["cells"]:
                log.info(f"[LOGGER FILL] {d} {table}: {r['cells']} empty VCOM cells filled from Logger4000 "
                         f"({r['rows_added']} minutes missing in VCOM)")


def fill_recent_async():
    """Run fill_recent in the background (called after every Logger4000 reading)."""
    def run():
        try:
            fill_recent()
        except Exception as e:
            log.warning(f"[LOGGER FILL] failed: {e}")
    threading.Thread(target=run, name="logger_fill", daemon=True).start()


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(message)s")
    args = [a for a in sys.argv[1:] if a != "--dry-run"]
    for d in args or [date.today().isoformat()]:
        print(d, fill_day(d, dry="--dry-run" in sys.argv))
