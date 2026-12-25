"""
remote_commands.py  —  dashboard -> plant PC commands (two-way MQTT)
=====================================================================
The dashboard publishes a signed command on telemetry/plant/cmd; the plant PC's
command agent (09 Testing/20 - Plant 1 Services/command_agent.py) runs it and reports
each step on telemetry/plant/cmd/ack.  The receiver (tracker_testing/receiver.py)
stores those reports here; the web page reads them through /api/remote/status.

State: db/remote_commands.db (commands + agent state).  Key: db/remote_cmd.key
(hex, same bytes as %LOCALAPPDATA%\\Plant1Services\\cmd_key on the plant PC, never committed).
"""
import hashlib
import hmac
import json
import re
import sqlite3
import uuid
from datetime import date, datetime, timedelta
from pathlib import Path

ROOT = Path(__file__).resolve().parent
DB = ROOT / "remote_commands.db"
KEY_FILE = ROOT / "remote_cmd.key"
BROKER = "localhost"
TOPIC_CMD = "telemetry/plant/cmd"
PENDING = ("sent", "accepted", "running")
FINAL = ("done", "failed", "rejected", "expired")
NO_ANSWER_S = 120          # 'sent' without any answer from the plant PC
TIMEOUT_S = {"tracker_read_now": 45 * 60, "logger_read_now": 20 * 60, "tracker_resend": 10 * 60,
             "logger_resend": 15 * 60, "scada_download": 4 * 3600}
LABELS = {"tracker_read_now": "Tracker Sync · lettura ora", "logger_read_now": "Logger4000 · lettura ora",
          "tracker_resend": "Reinvio tracker", "logger_resend": "Reinvio Logger4000",
          "scada_download": "Riscarica report SCADA"}


def _conn():
    con = sqlite3.connect(DB, timeout=10)
    con.execute("""CREATE TABLE IF NOT EXISTS commands (
        id TEXT PRIMARY KEY, action TEXT NOT NULL, args TEXT, by TEXT, created TEXT NOT NULL,
        status TEXT NOT NULL, message TEXT, updated TEXT NOT NULL)""")
    con.execute("CREATE TABLE IF NOT EXISTS agent (k INTEGER PRIMARY KEY CHECK (k = 1), state TEXT, received TEXT)")
    return con


def _now() -> str:
    return datetime.now().isoformat(timespec="seconds")


def _signature(key: bytes, cmd: dict) -> str:
    body = json.dumps({k: cmd.get(k) for k in ("id", "action", "args", "ts")},
                      sort_keys=True, separators=(",", ":"))
    return hmac.new(key, body.encode(), hashlib.sha256).hexdigest()


def validate(action: str, args: dict) -> dict:
    """Clean arguments, or ValueError with a message for the user."""
    if action not in TIMEOUT_S:
        raise ValueError("Comando sconosciuto")
    args = args if isinstance(args, dict) else {}
    out = {}
    if action in ("tracker_resend", "logger_resend", "scada_download"):
        d = str(args.get("date") or "")
        if not re.fullmatch(r"\d{4}-\d{2}-\d{2}", d):
            raise ValueError("Data non valida")
        day = datetime.strptime(d, "%Y-%m-%d").date()
        oldest = date.today() - timedelta(days=1 if action == "tracker_resend" else 31)
        if not oldest <= day <= date.today() + timedelta(days=1):     # +1: the plant PC's clock is behind
            raise ValueError("Data fuori intervallo" + (" (solo oggi o ieri)" if action == "tracker_resend" else
                                                         " (ultimi 31 giorni)"))
        out["date"] = d
    for k in {"tracker_resend": ("time",), "logger_resend": ("from", "to")}.get(action, ()):
        v = str(args.get(k) or "")
        if v and not re.fullmatch(r"([01]\d|2[0-3]):[0-5]\d", v):
            raise ValueError("Ora non valida (HH:MM)")
        if v:
            out[k] = v
    if action == "tracker_resend" and "time" not in out:
        raise ValueError("Indica l'ora dello slot (es. 10:00)")
    return out


def send(action: str, args: dict, by: str = "dashboard") -> dict:
    """Validate, store and publish one command. ValueError for the user, RuntimeError if it cannot be sent."""
    args = validate(action, args)
    key = bytes.fromhex(KEY_FILE.read_text(encoding="ascii").strip())
    con = _conn()
    try:
        _expire(con)
        busy = con.execute(f"SELECT id FROM commands WHERE action = ? AND status IN {PENDING}",
                           (action,)).fetchone()
        if busy:
            raise ValueError("Lo stesso comando è già in corso")
        cmd = {"id": uuid.uuid4().hex[:12], "action": action, "args": args, "ts": _now(), "by": by}
        cmd["sig"] = _signature(key, cmd)
        import paho.mqtt.publish as publish
        try:
            publish.single(TOPIC_CMD, json.dumps(cmd), qos=1, hostname=BROKER, port=1883,
                           client_id=f"DASH_CMD_{cmd['id']}")
        except Exception as e:
            raise RuntimeError(f"Broker MQTT non raggiungibile: {e}")
        with con:
            con.execute("INSERT INTO commands VALUES (?,?,?,?,?,?,?,?)",
                        (cmd["id"], action, json.dumps(args), by, cmd["ts"], "sent",
                         "Inviato al PC impianto", cmd["ts"]))
        return {"id": cmd["id"], "action": action, "status": "sent"}
    finally:
        con.close()


def update(cmd_id: str, status: str, message: str = "") -> bool:
    """A report from the plant PC (or from the receiver itself). Never moves a final state back."""
    if status not in PENDING + FINAL:
        return False
    con = _conn()
    try:
        with con:
            cur = con.execute(f"UPDATE commands SET status = ?, message = ?, updated = ? "
                              f"WHERE id = ? AND status NOT IN {FINAL}",
                              (status, (message or "")[:300], _now(), cmd_id))
        return cur.rowcount > 0
    finally:
        con.close()


def is_pending(cmd_id: str, action: str) -> bool:
    con = _conn()
    try:
        return con.execute(f"SELECT 1 FROM commands WHERE id = ? AND action = ? AND status IN {PENDING}",
                           (cmd_id, action)).fetchone() is not None
    finally:
        con.close()


def set_agent(state: dict):
    con = _conn()
    try:
        with con:
            con.execute("INSERT OR REPLACE INTO agent VALUES (1, ?, ?)", (json.dumps(state), _now()))
    finally:
        con.close()


def _expire(con):
    now = datetime.now()
    rows = con.execute(f"SELECT id, action, status, updated FROM commands WHERE status IN {PENDING}").fetchall()
    with con:
        for cid, action, st, upd in rows:
            age = (now - datetime.fromisoformat(upd)).total_seconds()
            if st == "sent" and age > NO_ANSWER_S:
                con.execute("UPDATE commands SET status='expired', message=?, updated=? WHERE id=?",
                            ("Nessuna risposta dal PC impianto (agente offline?)", _now(), cid))
            elif age > TIMEOUT_S.get(action, 3600):
                con.execute("UPDATE commands SET status='expired', message=?, updated=? WHERE id=?",
                            ("Nessun esito entro il tempo massimo", _now(), cid))


def status(limit: int = 15) -> dict:
    con = _conn()
    try:
        _expire(con)
        rows = con.execute("SELECT id, action, args, by, created, status, message, updated FROM commands "
                           "ORDER BY created DESC LIMIT ?", (limit,)).fetchall()
        ag = con.execute("SELECT state, received FROM agent WHERE k = 1").fetchone()
    finally:
        con.close()
    agent = json.loads(ag[0]) if ag else {"status": "unknown"}
    if ag:
        agent["received"] = ag[1]
    return {"agent": agent,
            "commands": [{"id": r[0], "action": r[1], "label": LABELS.get(r[1], r[1]), "args": json.loads(r[2] or "{}"),
                          "by": r[3], "created": r[4], "status": r[5], "message": r[6], "updated": r[7]}
                         for r in rows]}
