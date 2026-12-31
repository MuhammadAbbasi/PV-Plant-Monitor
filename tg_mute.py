"""Telegram "hide for today".

Every Telegram message about an issue is counted per day. From the ASK_AFTER-th one the message carries a
button; pressing it silences that issue until midnight (a new day has no rows, so nothing to reset).
Shared by the watchdog, the receiver and telegram_bot through db/tg_mute.db. Standard library only.
A database error never blocks an alert: nothing is muted and no button is offered.
"""
import hashlib
import logging
import sqlite3
from contextlib import closing
from datetime import date
from pathlib import Path

logger = logging.getLogger("tg_mute")

DB = Path(__file__).resolve().parent / "db" / "tg_mute.db"
ASK_AFTER = 3
PREFIX = "mute:"
MAX_BUTTONS = 8          # one row each; more would bury the chat
ISO_TRIP_KOHM = 50.0     # same limit as the watchdog: below it the inverter does not start
ISO_RAMP_SEC = 1800      # after the insulation is back, the inverter restarts and climbs: not judged this long


def recently_low(inverters: list, seen: dict, ts: str) -> set:
    """Inverters whose insulation is below the limit now or was within ISO_RAMP_SEC.
    `seen` (id -> time of the last low reading) is updated in place and kept between readings."""
    from datetime import datetime
    for i in inverters:
        if i.get("insulation_kohm") is not None and i["insulation_kohm"] < ISO_TRIP_KOHM:
            seen[i.get("id")] = ts
    now = datetime.fromisoformat(ts)
    for k in [k for k, t in seen.items() if (now - datetime.fromisoformat(t)).total_seconds() > ISO_RAMP_SEC]:
        del seen[k]
    return set(seen)


def explained_by_insulation(alert: dict, low: set, quiet: set) -> bool:
    """True when a Logger4000 "stopped" or "low power" message says nothing new: every inverter it names
    is in `low` (insulation below the limit now or a short time ago, see recently_low), which the
    watchdog already reports as GUASTO ISOLAMENTO; an inverter that has just restarted is still climbing.
    `quiet` holds "kind:inverter" of the messages held back, so their "resolved" is held back too."""
    ids = set(alert.get("inverters") or [])
    kind = alert.get("kind")
    if kind not in ("stopped", "low_power") or not ids:
        return False
    keys = {f"{kind}:{i}" for i in ids}
    held = keys <= quiet if alert.get("type") == "resolved" else ids <= low
    quiet -= keys
    if held and alert.get("type") != "resolved":
        quiet |= keys
    return held


def _db() -> sqlite3.Connection:
    con = sqlite3.connect(DB, timeout=10)
    con.execute("CREATE TABLE IF NOT EXISTS sent(day TEXT, key TEXT, label TEXT, count INTEGER, muted INTEGER,"
                " PRIMARY KEY(day, key))")
    return con


def _today() -> str:
    return date.today().isoformat()


def short_key(prefix: str, text: str) -> str:
    """A key that always fits Telegram's 64-byte callback data, for issues without a short id."""
    return f"{prefix}_{hashlib.md5(text.encode()).hexdigest()[:12]}"


def note_sent(key: str, label: str, day: str | None = None) -> bool:
    """Count one message about `key`. True when it is time to offer the button."""
    if not key:
        return False
    day = day or _today()
    try:
        with closing(_db()) as con, con:
            con.execute("DELETE FROM sent WHERE day < ?", (day,))
            con.execute("INSERT INTO sent VALUES (?, ?, ?, 1, 0) ON CONFLICT(day, key)"
                        " DO UPDATE SET count = count + 1, label = excluded.label", (day, key, label))
            return con.execute("SELECT count FROM sent WHERE day = ? AND key = ?", (day, key)).fetchone()[0] >= ASK_AFTER
    except Exception as e:
        logger.warning("[TG MUTE] count failed: %s", type(e).__name__)
        return False


def muted_keys(day: str | None = None) -> set[str]:
    try:
        with closing(_db()) as con:
            return {r[0] for r in con.execute("SELECT key FROM sent WHERE day = ? AND muted = 1", (day or _today(),))}
    except Exception as e:
        logger.warning("[TG MUTE] read failed: %s", type(e).__name__)
        return set()


def mute(key: str, day: str | None = None) -> str | None:
    """Silence `key` until midnight. Returns its label, or None for a button of another day."""
    with closing(_db()) as con, con:
        row = con.execute("SELECT label FROM sent WHERE day = ? AND key = ?", (day or _today(), key)).fetchone()
        if not row:
            return None
        con.execute("UPDATE sent SET muted = 1 WHERE day = ? AND key = ?", (day or _today(), key))
        return row[0]


def markup(issues: dict[str, str]) -> dict:
    """Telegram reply_markup: one button per issue {key: label}."""
    rows = [[{"text": f"🔕 {label}"[:60], "callback_data": PREFIX + key}]
            for key, label in list(issues.items())[:MAX_BUTTONS] if len((PREFIX + key).encode()) <= 64]
    return {"inline_keyboard": rows}


def demo() -> None:
    global DB
    import tempfile
    with tempfile.TemporaryDirectory() as tmp:
        DB = Path(tmp) / "t.db"
        d1, d2 = "2026-12-27", "2026-12-28"
        assert [note_sent("A", "TX3 limit", d1) for _ in range(4)] == [False, False, True, True]
        assert muted_keys(d1) == set()
        assert mute("A", d1) == "TX3 limit" and muted_keys(d1) == {"A"}
        assert mute("nope", d1) is None
        assert muted_keys(d2) == set()                      # midnight: nothing is hidden any more
        assert note_sent("A", "TX3 limit", d2) is False     # and the count starts again
        assert mute("A", d1) is None                        # yesterday's button is dead
        assert not note_sent("", "x", d1)
        k = short_key("PL", "limit:" + ",".join(f"TX3-INV{i:02d}" for i in range(12)))
        m = markup({k: "TX3: tutti i 12 inverter", "x" * 70: "too long"})
        assert len(m["inline_keyboard"]) == 1 and m["inline_keyboard"][0][0]["callback_data"] == PREFIX + k
    print("OK")


if __name__ == "__main__":
    demo()
