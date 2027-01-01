"""Push notifications to the phone app through Firebase Cloud Messaging.

Imports with the standard library only. firebase_admin is loaded on the first send; without it,
or without a service-account key, sending is a no-op. State is shared by three processes through
db/push_state.db.
"""
import html
import logging
import os
import re
import sqlite3
import threading
import time
from concurrent.futures import Future, ThreadPoolExecutor
from contextlib import closing
from pathlib import Path

from plants import plant_name

logger = logging.getLogger("push")

ROOT = Path(__file__).resolve().parent
STATE_DB = ROOT / "db" / "push_state.db"
KEY_FILE: Path | None = (Path(os.environ["FIREBASE_KEY"]) if os.environ.get("FIREBASE_KEY")
                         else next(iter(sorted((ROOT / "configuration" / "firebase").glob("*adminsdk*.json"))), None))

PLANTS = {"plant1": plant_name("plant1", "Plant 1"), "plant2": plant_name("plant2", "Plant 2")}
ORIGINS = {"plant1": "watchdog", "plant2": "plant2"}
TTL_S = {"critical": 6 * 3600, "recovered": 3600, "update": 3 * 86400}      # a phone switched on later does not ring for old alerts
RELAY_DELAYS = (0, 30, 120)                             # seconds before each try of a power-limit message
MAX_BODY = 1000            # FCM caps a data message at 4 KB
QUIET_S = 8 * 3600         # one "critical" and one "no longer critical" push per alert in this time: an alarm that
                           # clears and trips again is already known to whoever is working on it
FAMILY_QUIET_S = 3600      # one push an hour per kind of alarm and cabin: six inverters of TX1 going low one reading
                           # after the other are one event, not six
SETTLE_S = 600             # same rule as Telegram (processor_watchdog_final._tg_settled): these alarms must stay
SETTLING = (("SUB_OFFLINE_", "DC_", "PLANT_LINK_", "ISO_"), ("_COMMS_LOST", "_LOW_AC", "_LOW_PR"))   # active 10 minutes first
DEBOUNCED = ("ac_drop", "plant_outage", "cabin_offline")   # categories Telegram holds until crit_passes is reached

_init_lock = threading.Lock()
_sync_lock = threading.Lock()
_relay_pool = ThreadPoolExecutor(max_workers=1)    # one worker: a problem and its resolution stay in order
_warned = False


class DeliveryFailed(Exception):
    """No device got the message, for a reason worth retrying. dead: tokens FCM reported as gone."""

    def __init__(self, dead: list[str]) -> None:
        super().__init__("delivery failed")
        self.dead = dead


def _db() -> sqlite3.Connection:
    con = sqlite3.connect(STATE_DB, timeout=30)
    con.execute("CREATE TABLE IF NOT EXISTS devices(token TEXT PRIMARY KEY, added_at REAL)")
    con.execute("CREATE TABLE IF NOT EXISTS pushed(plant TEXT, alert_id TEXT, cleared_since REAL, title TEXT,"
                " PRIMARY KEY(plant, alert_id))")
    con.execute("CREATE TABLE IF NOT EXISTS announced(plant TEXT, alert_id TEXT, kind TEXT, at REAL,"
                " PRIMARY KEY(plant, alert_id, kind))")
    con.execute("CREATE TABLE IF NOT EXISTS meta(key TEXT PRIMARY KEY, value TEXT)")
    try:
        con.execute("ALTER TABLE devices ADD COLUMN user TEXT")     # whose phone: for messages meant for one person
    except sqlite3.OperationalError:
        pass                                                        # already there
    return con


def _announced(plant: str, kind: str, now: float, window: float = QUIET_S) -> set[str]:
    """Alert ids that already got a push of this kind within the window."""
    with closing(_db()) as con:
        return {row[0] for row in con.execute(
            "SELECT alert_id FROM announced WHERE plant = ? AND kind = ? AND at > ?", (plant, kind, now - window))}


def _family(label: str) -> str:
    """'INV TX1-04 · POTENZA AC CRITICA' -> 'POTENZA AC CRITICA|TX1': the kind of alarm and the cabin."""
    cabin = re.search(r"TX\d+", label)
    return f"{label.rsplit(' · ', 1)[-1]}|{cabin.group(0) if cabin else ''}"


def _announce(plant: str, kind: str, ids: list[str], now: float) -> None:
    with closing(_db()) as con, con:
        con.executemany("INSERT OR REPLACE INTO announced VALUES (?, ?, ?, ?)", [(plant, i, kind, now) for i in ids if i])
        con.execute("DELETE FROM announced WHERE at < ?", (now - 7 * 86400,))


def register_device(token: str, user: str | None = None) -> None:
    with closing(_db()) as con, con:
        con.execute("INSERT OR REPLACE INTO devices(token, added_at, user) VALUES (?, ?, ?)", (token, time.time(), user))


def notify_user(user: str, plant: str, alert_id: str, title: str, body: str) -> None:
    """One message to that person's phones (a task assigned, a comment on it). Never raises; not retried."""
    try:
        with closing(_db()) as con:
            tokens = [row[0] for row in con.execute("SELECT token FROM devices WHERE user = ? ORDER BY token", (user,))]
        if tokens:
            for token in _send(tokens, _message("task", plant, "planned", alert_id, title, body)):
                unregister_device(token)
    except DeliveryFailed as e:
        for token in e.dead:
            unregister_device(token)
    except Exception as e:      # type only: an exception text could quote the key file
        logger.warning("[PUSH] task message failed: %s", type(e).__name__)


def unregister_device(token: str) -> None:
    with closing(_db()) as con, con:
        con.execute("DELETE FROM devices WHERE token = ?", (token,))


def devices() -> list[str]:
    with closing(_db()) as con:
        return [row[0] for row in con.execute("SELECT token FROM devices ORDER BY token")]


def decide(state: dict[str, float | None], red_ids: set[str], now: float,
           can_recover: bool = True, clear_s: int = 1800) -> tuple[list[str], list[str], dict[str, float | None]]:
    """state maps alert id -> None (active) or the time it was first seen missing.
    Returns (new_ids, recovered_ids, next_state)."""
    next_state: dict[str, float | None] = {aid: None for aid in sorted(red_ids)}
    recovered = []
    for aid in sorted(state.keys() - red_ids):
        since = state[aid]
        if not can_recover:                      # night: the clear window only runs while judgeable
            next_state[aid] = None
        elif since is None:
            next_state[aid] = now
        elif now - since >= clear_s:
            recovered.append(aid)
        else:
            next_state[aid] = since
    return sorted(red_ids - state.keys()), recovered, next_state


def recovery_window(ora_now: float, start: float, sunset: float) -> bool:
    """True from 60 min after production start to 30 min before sunset; all three are H.MM floats."""
    def minutes(hmm: float) -> int:
        return int(hmm) * 60 + round((hmm % 1) * 100)
    return bool(minutes(start) + 60 <= minutes(ora_now) <= minutes(sunset) - 30)


def _message(kind: str, plant: str, origin: str, alert_id: str, title: str, body: str) -> dict:
    return {"kind": kind, "plant": plant, "alert_id": alert_id, "origin": origin,
            "title": title, "body": body[:MAX_BODY]}       # FCM data values must all be strings


def _label(alert: dict) -> str:
    return " · ".join(str(alert[k]) for k in ("inverter", "type") if alert.get(k))


def build_messages(plant: str, new: list[dict], recovered: list[dict], group_over: int = 5) -> list[dict]:
    """FCM data dicts, one per alert, or one summary when more than group_over."""
    name, origin = PLANTS.get(plant, plant), ORIGINS.get(plant, plant)
    out = []
    for kind, alerts, plural in (("critical", new, "critical alerts"), ("recovered", recovered, "alerts no longer critical")):
        if len(alerts) > group_over:
            out.append(_message(kind, plant, origin, "", f"{name} · {len(alerts)} {plural}",
                                "\n".join(map(_label, alerts))))
            continue
        for a in alerts:
            body = str(a.get("message") or "") if kind == "critical" else "No longer critical"
            out.append(_message(kind, plant, origin, str(a.get("id") or ""),
                                " · ".join(filter(None, (name, _label(a)))), body))
    return out


def power_limit_message(alert: dict, problems: list | None = None) -> dict | None:
    """Message for one power-limit alert from the logger PC; None for reminders and unknown shapes.
    [problems]: what is open right now. Alerts of one cabin and kind share an id, so the phone keeps ONE
    notification for them, replaced by each new message with every inverter that is open."""
    kind = alert.get("type")
    if kind == "reminder":
        return None
    if kind == "resolved":
        kind = "recovered"
    elif alert.get("level") == "critical":
        kind = "critical"
    else:
        return None
    body = html.unescape(re.sub(r"<[^>]+>", "", str(alert.get("text") or "")))
    # ponytail: id parsed from the text (the logger PC sends no id); no match -> "" and the app keys on title+body
    m = re.search(r"TX\d+(?:-INV\d+)?", body)
    if not m:
        return _message(kind, "plant1", "power_limit", "", f"{PLANTS['plant1']} · Power limit", body)
    what, tx = alert.get("kind") or "limit", m.group(0).split("-")[0]
    once = f"PL_{m.group(0)}_{what}"                 # this very message: not sent twice
    same = [p for p in problems or [] if isinstance(p, dict) and p.get("tx") == tx and p.get("kind") == what]
    if len(same) > 1 or (same and kind == "recovered"):     # one recovered, others still open: the notification stays
        once += f":{len(same)}"
        kind = "critical"
        body = f"{tx}: {len(same)} inverters · {same[0].get('detail') or ''}\n" + ", ".join(sorted(str(p.get("id")) for p in same))
    message = _message(kind, "plant1", "power_limit", f"PL_{tx}_{what}", f"{PLANTS['plant1']} · Power limit", body)
    return {**message, "_once": once}


def _warn_once(reason: str) -> None:
    global _warned
    if not _warned:
        _warned = True
        logger.warning("[PUSH] not sending: %s", reason)


def _send(tokens: list[str], data: dict) -> list[str]:
    """The only function that touches firebase_admin. Returns the tokens FCM reports as dead,
    raises DeliveryFailed when no token got the message because of a transient error."""
    if not KEY_FILE or not KEY_FILE.is_file():
        _warn_once("no Firebase key file")
        return []
    try:
        import firebase_admin
        from firebase_admin import credentials, exceptions, messaging
    except ImportError:
        _warn_once("firebase-admin is not installed")
        return []
    with _init_lock:
        try:
            app = firebase_admin.get_app()
        except ValueError:
            app = firebase_admin.initialize_app(credentials.Certificate(str(KEY_FILE)), {"httpTimeout": 10})
    dead, delivered, error = [], False, None
    # One send() per token, not send_each_for_multicast: that one uses a thread pool, which refuses
    # work once the main thread has finished (extractor.py --once).
    for token in tokens:
        try:
            messaging.send(messaging.Message(
                token=token, data=data, android=messaging.AndroidConfig(
                    priority="high", ttl=TTL_S.get(data.get("kind"), 3600))), app=app)
            delivered = True
        except (messaging.UnregisteredError, messaging.SenderIdMismatchError):
            dead.append(token)
        except exceptions.InvalidArgumentError:            # retrying cannot help
            logger.warning("[PUSH] FCM rejected a message or token")
        except Exception as e:
            error = type(e).__name__
    if error:
        logger.warning("[PUSH] FCM send failed: %s", error)
        if not delivered:
            raise DeliveryFailed(dead)
    return dead


def _deliver(data: dict) -> bool:
    """Send one message to every device and forget dead tokens. False means: try again later."""
    try:
        tokens = devices()      # inside the try: a locked state db means "try again", not "drop"
        if not tokens:
            return True
        dead, done = _send(tokens, data), True
    except DeliveryFailed as e:
        dead, done = e.dead, False
    except Exception as e:      # type only: an exception text could quote the key file
        logger.warning("[PUSH] send failed: %s", type(e).__name__)
        return False
    for token in dead:
        unregister_device(token)
    return done


def _relay(data: dict) -> None:
    """Nothing re-sends a power-limit alert later, so retry here. Later messages wait: order is kept.
    ponytail: in memory only, a restart of the receiver while waiting loses the message."""
    data = dict(data)
    plant, kind = data["plant"], data["kind"]
    alert_id = data.pop("_once", data["alert_id"])      # the phone's id is the cabin's; this one tells messages apart
    if alert_id and alert_id in _announced(plant, kind, time.time()):
        return                                  # the same problem again within QUIET_S: already known
    for delay in RELAY_DELAYS:
        time.sleep(delay)
        if _deliver(data):
            _announce(plant, kind, [alert_id], time.time())
            return
    logger.warning("[PUSH] power limit message given up after %d tries", len(RELAY_DELAYS))


def _sync(plant: str, red: dict[str, dict], unconfirmed: set[str], now: float, can_recover: bool) -> None:
    with closing(_db()) as con:
        rows = con.execute("SELECT alert_id, cleared_since, title FROM pushed WHERE plant = ?", (plant,)).fetchall()
    old = {aid: since for aid, since, _ in rows}
    titles = {aid: title for aid, _, title in rows}
    # the filter only holds back new ids: an already pushed one must not look cleared after a restart
    red = {aid: a for aid, a in red.items() if aid in old or aid not in unconfirmed}
    new, recovered, state = decide(old, set(red), now, can_recover)
    titles.update({aid: _label(a) for aid, a in red.items()})
    # tripped again, or cleared again, within QUIET_S: the state is kept, nothing is sent
    new = [i for i in new if i not in _announced(plant, "critical", now)]
    known_clear = [i for i in recovered if i in _announced(plant, "recovered", now)]
    recovered = [i for i in recovered if i not in known_clear]
    with closing(_db()) as con, con:
        con.executemany("DELETE FROM pushed WHERE plant = ? AND alert_id = ?", [(plant, i) for i in known_clear])

    def record(ids: list[str], since_by_id: dict) -> None:
        with closing(_db()) as con, con:
            con.executemany("INSERT OR REPLACE INTO pushed VALUES (?, ?, ?, ?)",
                            [(plant, i, since_by_id[i], titles[i]) for i in ids])

    # Before sending, save the timers only. A new alert is recorded, and a cleared one forgotten,
    # after its own message went out, so a failure is retried next cycle and nothing else repeats.
    record([i for i in state if i not in new], state)
    for kind, ids in (("critical", new), ("recovered", recovered)):
        rung = _announced(plant, "family:" + kind, now, FAMILY_QUIET_S)
        families: dict[str, list[str]] = {}
        for i in ids:
            families.setdefault(_family(titles[i]), []).append(i)
        for family, group in families.items():
            if family not in rung:           # else: this kind of alarm in this cabin rang within the hour; shown, not rung
                if kind == "critical":
                    data = build_messages(plant, [red[i] for i in group], [], group_over=1)[0]
                else:
                    data = build_messages(plant, [], [{"id": i, "type": titles[i]} for i in group], group_over=1)[0]
                if not _deliver(data):
                    continue
                _announce(plant, "family:" + kind, [family], now)
            _announce(plant, kind, group, now)
            if kind == "critical":
                record(group, state)
            else:
                with closing(_db()) as con, con:
                    con.executemany("DELETE FROM pushed WHERE plant = ? AND alert_id = ?", [(plant, i) for i in group])


def sync_alerts(plant: str, active: list[dict], can_recover: bool = True, req_passes: float | None = None,
                wait: bool = False) -> threading.Thread | None:
    """Notify new red alerts and 30-minute-old clearances of one plant, in the background. Never raises.

    req_passes is the plant's ac_crit_passes; new alarms of a debounced category below it are held back.
    The thread is not a daemon, so a one-shot process finishes its sends before exiting."""
    def run(*args) -> None:
        try:
            _sync(*args)
        except Exception as e:
            logger.warning("[PUSH] %s sync failed: %s", plant, type(e).__name__)
        finally:
            _sync_lock.release()

    try:
        # copied here: the caller goes on to sort and reuse its list
        # Only what needs someone at once rings a phone; "red" keeps its name from when severity decided this.
        from dashboard.mobile_logic import alert_class
        red = {a["id"]: dict(a) for a in active if a.get("id") and alert_class(a) == "now"}
        unconfirmed = set()
        if req_passes is not None:
            try:
                required = max(1, int(round(float(req_passes))))
            except (TypeError, ValueError):
                required = 2
            if plant == "plant1":
                required = min(10, required)             # same clamp as the watchdog
            unconfirmed = {aid for aid, a in red.items()
                           if a.get("pref_category") in DEBOUNCED and int(a.get("crit_passes", 0)) < required}
        unconfirmed |= {aid for aid, a in red.items() if a.get("starting_after_iso")}   # restarting: Telegram waits too
        for aid, a in red.items():                   # too young: wait, like Telegram does
            if aid.startswith(SETTLING[0]) or aid.endswith(SETTLING[1]):
                try:
                    from datetime import datetime
                    if time.time() - datetime.fromisoformat(str(a.get("trip_time"))).timestamp() < SETTLE_S:
                        unconfirmed.add(aid)
                except (ValueError, OSError):
                    pass
        if not _sync_lock.acquire(blocking=False):
            logger.warning("[PUSH] %s: previous cycle still sending, skipped", plant)
            return None
        try:
            thread = threading.Thread(target=run, args=(plant, red, unconfirmed, time.time(), can_recover))
            thread.start()
        except Exception:
            _sync_lock.release()
            raise
        if wait:
            thread.join()
        return thread
    except Exception as e:
        logger.warning("[PUSH] %s sync failed: %s", plant, type(e).__name__)
        return None


def latest_release(folder: Path | None = None) -> tuple[int, str] | None:
    """(version code, version name) of the newest APK that release.ps1 published, e.g. PV-Monitor-1.1.0-2.apk."""
    found = [(int(m.group(2)), m.group(1)) for p in (folder or ROOT / "android-app" / "release").glob("*.apk")
             if (m := re.fullmatch(r".+-(\d+(?:\.\d+)*)-(\d+)\.apk", p.name))]
    return max(found, default=None)


def announce_release() -> None:
    """One push per new app release, sent when its APK appears in the release folder. Never raises.
    A failed send is not recorded, so the next call tries again."""
    try:
        latest = latest_release()
        if not latest:
            return
        with closing(_db()) as con:
            row = con.execute("SELECT value FROM meta WHERE key = 'release'").fetchone()
        if row and int(row[0]) >= latest[0]:
            return
        data = _message("update", "", "app", "", "PV Monitor · Update available",
                        f"Version {latest[1]} is ready. Open the app to install it.")
        if _deliver(data):
            with closing(_db()) as con, con:
                con.execute("INSERT OR REPLACE INTO meta VALUES ('release', ?)", (str(latest[0]),))
            logger.info("[PUSH] release %s announced", latest[1])
    except Exception as e:
        logger.warning("[PUSH] release announce failed: %s", type(e).__name__)


def announce_planned() -> None:
    """One push per planned work, from half an hour before it starts. Never raises; a failed send is tried again."""
    try:
        import json
        from datetime import datetime
        from dashboard.mobile_logic import planned_due
        try:
            actions = json.loads((ROOT / "db" / "planned_actions.json").read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return
        with closing(_db()) as con:
            told = {row[0] for row in con.execute("SELECT alert_id FROM announced WHERE kind = 'planned'")}
        for a in planned_due([a for a in actions if isinstance(a, dict)], told):
            plant = str(a.get("plant") or "")
            numbers = a.get("trackers")
            body = ". ".join(filter(None, [str(a.get("title") or ""), f"Trackers {numbers[0]}–{numbers[1]}" if numbers else "",
                                           str(a.get("detail") or "")]))
            starts = datetime.fromisoformat(a["start"]).strftime("%H:%M")
            data = _message("planned", plant, "planned", "planned-" + a["id"], f"{PLANTS.get(plant, plant)} · Planned work at {starts}", body)
            if _deliver(data):
                _announce(plant, "planned", [a["id"]], time.time())
                logger.info("[PUSH] planned work %s announced", a["id"])
    except Exception as e:
        logger.warning("[PUSH] planned work announce failed: %s", type(e).__name__)


def relay_power_limit(alert: dict, wait: bool = False, problems: list | None = None) -> Future | None:
    """Queue one power-limit alert. Never raises; sends in the background so Telegram is not delayed."""
    try:
        message = power_limit_message(alert, problems)
        if not message:
            return None
        future = _relay_pool.submit(_relay, message)
        future.add_done_callback(lambda f: f.exception() and logger.warning(
            "[PUSH] power limit relay failed: %s", type(f.exception()).__name__))
        if wait:
            future.exception()
        return future
    except Exception as e:
        logger.warning("[PUSH] power limit relay failed: %s", type(e).__name__)
        return None
