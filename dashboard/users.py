"""People who sign in to the app: a name, a password, a role and what a technician is allowed to do.

The shared dashboard login is not stored here: it stays a full admin.
State: db/users.db (git-ignored). Self-check: python tests/test_users.py
"""
import hashlib
import hmac
import os
import re
import sqlite3
import time
from contextlib import closing
from pathlib import Path

DB = Path(__file__).resolve().parent.parent / "db" / "users.db"
ROLES = ("admin", "technician")
# What an admin can grant a technician on top of looking at the plants and working on the tasks assigned to them:
# plan = create, assign and delete work and see everyone's; alerts = mark alerts; read = send "Read now" to the plant.
PERMS = ("plan", "alerts", "read")
USERNAME = re.compile(r"[a-z0-9._-]{2,30}")
MIN_PASSWORD = 8
ROUNDS = 200_000
CACHE_S = 600           # the app sends the password with every request: the slow hash runs once in this time

_process_key = os.urandom(32)
_checked: dict[str, tuple[bytes, float]] = {}       # username -> (digest of the accepted password, until)


def _db() -> sqlite3.Connection:
    con = sqlite3.connect(DB, timeout=10)
    con.execute("CREATE TABLE IF NOT EXISTS users(username TEXT PRIMARY KEY, name TEXT, salt BLOB, hash BLOB,"
                " role TEXT, perms TEXT, disabled INTEGER, created_at REAL)")
    return con


def _hash(password: str, salt: bytes) -> bytes:
    return hashlib.pbkdf2_hmac("sha256", password.encode("utf-8", "surrogatepass"), salt, ROUNDS)


def _public(row) -> dict:
    username, name, role, perms, disabled = row
    return {"username": username, "name": name or username, "role": role if role in ROLES else "technician",
            "perms": [p for p in (perms or "").split(",") if p in PERMS], "disabled": bool(disabled)}


def listing() -> list[dict]:
    with closing(_db()) as con:
        return [_public(r) for r in con.execute("SELECT username, name, role, perms, disabled FROM users ORDER BY name")]


def get(username: str) -> dict | None:
    with closing(_db()) as con:
        row = con.execute("SELECT username, name, role, perms, disabled FROM users WHERE username = ?", (username,)).fetchone()
    return _public(row) if row else None


def save(username: str, name: str | None = None, password: str | None = None, role: str | None = None,
         perms: list | None = None, disabled: bool | None = None) -> dict:
    """Create the account, or change the fields given. ValueError says what is wrong, in words for the screen."""
    username = (username or "").strip().lower()
    if not USERNAME.fullmatch(username):
        raise ValueError("User name: 2 to 30 of a-z, 0-9, dot, dash")
    if password is not None and len(password) < MIN_PASSWORD:
        raise ValueError(f"Password: at least {MIN_PASSWORD} characters")
    if role is not None and role not in ROLES:
        raise ValueError("Unknown role")
    with closing(_db()) as con, con:
        if not con.execute("SELECT 1 FROM users WHERE username = ?", (username,)).fetchone():
            if password is None:
                raise ValueError("A password is needed")
            con.execute("INSERT INTO users VALUES (?, ?, x'', x'', 'technician', '', 0, ?)", (username, username, time.time()))
        if password is not None:
            salt = os.urandom(16)
            con.execute("UPDATE users SET salt = ?, hash = ? WHERE username = ?", (salt, _hash(password, salt), username))
        for column, value in (("name", (name or "").strip()[:60] or None), ("role", role),
                              ("perms", None if perms is None else ",".join(p for p in PERMS if p in perms)),
                              ("disabled", None if disabled is None else int(disabled))):
            if value is not None:
                con.execute(f"UPDATE users SET {column} = ? WHERE username = ?", (value, username))
    _checked.pop(username, None)
    return get(username)


def check(username: str, password: str) -> dict | None:
    """The account when the password is right and it is not disabled."""
    username = (username or "").strip().lower()
    proof = hmac.new(_process_key, password.encode("utf-8", "surrogatepass"), hashlib.sha256).digest()
    known = _checked.get(username)
    if not (known and known[1] > time.time() and hmac.compare_digest(known[0], proof)):
        with closing(_db()) as con:
            row = con.execute("SELECT salt, hash FROM users WHERE username = ?", (username,)).fetchone()
        # an unknown name costs the same hash, so the answer time does not tell which names exist
        salt, good = row if row else (b"\0" * 16, b"")
        if not hmac.compare_digest(_hash(password, bytes(salt)), bytes(good)) or not row:
            return None
        _checked[username] = (proof, time.time() + CACHE_S)
    user = get(username)
    return user if user and not user["disabled"] else None
