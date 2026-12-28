"""
plant_link.py — was an inverter lost, or could we not read it?

Every Logger4000 reading (receiver.py, several per 5 minutes when VCOM has no data) is stored per
inverter in db/power_limit_history.db, table logger_values. `answered` = the logger replied about
that inverter (a value, or "offline"); 0 = the link to the plant broke before we could ask.

status() looks at the newest 5-minute slots:
  lost      inverters whose logger replied without a value in LOST_SLOTS slots in a row
  silent    transformers never reached in the last LOST_SLOTS slots while the others were read
  unstable  readings incomplete in the last LOST_SLOTS slots (the link, not the inverters)
Slots in which an inverter could not be asked say nothing about it.
"""
import logging
import sqlite3
from contextlib import closing
from datetime import datetime, timedelta
from pathlib import Path

HISTORY_DB = Path(__file__).resolve().parent / "power_limit_history.db"
TXS = ("TX1", "TX2", "TX3")
INVERTERS = [f"{tx}-{n:02d}" for tx in TXS for n in range(1, 13)]
LOST_SLOTS = 3          # readings in a row before an inverter counts as lost
STABLE_SLOTS = 2        # complete readings in a row before the link counts as stable again
WINDOW_MIN = 40         # readings looked at
KEEP_DAYS = 7

log = logging.getLogger("plant_link")


def record(payload: dict) -> int:
    """Store one reading: telemetry/plant/live (values under transformers) or .../power_limit."""
    ts = str(payload.get("timestamp") or datetime.now().isoformat(timespec="seconds"))[:19]
    rows = {}
    for t in payload.get("transformers") or []:
        if t.get("tx") in TXS:
            rows.update({f"{t['tx']}-{n:02d}": (None, None, None, 0) for n in range(1, 13)})
        for i in (t["inverters"] if isinstance(t.get("inverters"), list) else []):     # live
            kw = i.get("kw")
            rows[f"{t['tx']}-{int(i['num']):02d}"] = (kw, i.get("temp"), i.get("iso"),
                                                      int(kw is not None or bool(i.get("answered"))))
    for i in payload.get("inverters") or []:                                            # power_limit
        if i.get("tx") and i.get("num"):
            kw = i.get("active_power_kw")
            rows[f"{i['tx']}-{int(i['num']):02d}"] = (kw, i.get("temperature_c"), i.get("insulation_kohm"),
                                                      int(kw is not None or bool(i.get("answered"))))
    if not rows:
        return 0
    with closing(sqlite3.connect(HISTORY_DB, timeout=10)) as con, con:
        con.execute("CREATE TABLE IF NOT EXISTS logger_values (ts TEXT NOT NULL, inverter_id TEXT NOT NULL, kw REAL, "
                    "temperature_c REAL, insulation_kohm REAL, answered INTEGER, PRIMARY KEY (ts, inverter_id))")
        con.executemany("INSERT OR REPLACE INTO logger_values VALUES (?,?,?,?,?,?)",
                        [(ts, inv, *v) for inv, v in rows.items()])
        con.execute("DELETE FROM logger_values WHERE ts < ?",
                    ((datetime.now() - timedelta(days=KEEP_DAYS)).isoformat(timespec="seconds"),))
    return len(rows)


def judge(rows: list) -> dict | None:
    """rows: (ts, inverter_id, kw, answered). None without readings."""
    slots = {}                                   # slot start -> {inverter: "read" | "empty" | "unasked"}
    rank = {"unasked": 0, "empty": 1, "read": 2}
    for ts, inv, kw, answered in rows:
        t = datetime.fromisoformat(ts[:19])
        slot = slots.setdefault(t.replace(minute=t.minute // 5 * 5, second=0), {})
        state = "read" if kw is not None else "empty" if answered else "unasked"
        if rank[state] >= rank.get(slot.get(inv), -1):
            slot[inv] = state
    if not slots:
        return None
    order = sorted(slots, reverse=True)
    state = lambda s, inv: slots[s].get(inv, "unasked")
    iso = lambda s: s.isoformat(timespec="seconds")

    lost = {}
    for inv in INVERTERS:
        asked = [s for s in order if state(s, inv) != "unasked"][:LOST_SLOTS]
        if len(asked) == LOST_SLOTS and all(state(s, inv) == "empty" for s in asked):
            lost[inv] = iso(asked[-1])

    recent = order[:LOST_SLOTS]
    silent = {}
    for tx in TXS:
        mine = [i for i in INVERTERS if i.startswith(tx)]
        others = [i for i in INVERTERS if not i.startswith(tx)]
        if len(recent) == LOST_SLOTS and all(
                all(state(s, i) == "unasked" for i in mine)
                and sum(state(s, i) == "read" for i in others) >= len(others) * 0.8 for s in recent):
            silent[tx] = iso(recent[-1])

    unasked = {s: sum(state(s, i) == "unasked" for i in INVERTERS if i[:3] not in silent) for s in order}
    return {
        "lost": lost, "silent": silent,
        "unstable": len(recent) == LOST_SLOTS and all(unasked[s] for s in recent),
        "stable": len(order) >= STABLE_SLOTS and not any(unasked[s] for s in order[:STABLE_SLOTS]),
        "since": iso(recent[-1]),
        "read": sum(state(order[0], i) == "read" for i in INVERTERS),
    }


def status() -> dict | None:
    """judge() on the last WINDOW_MIN minutes. None when there are no recent readings."""
    since = (datetime.now() - timedelta(minutes=WINDOW_MIN)).isoformat(timespec="seconds")
    try:
        with closing(sqlite3.connect(f"file:{HISTORY_DB}?mode=ro", uri=True, timeout=10)) as con:
            return judge(con.execute("SELECT ts, inverter_id, kw, answered FROM logger_values WHERE ts >= ?",
                                     (since,)).fetchall())
    except sqlite3.OperationalError as e:
        log.debug(f"logger_values: {e}")
        return None
