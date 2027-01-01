import sys
import json
import logging
from datetime import datetime
from pathlib import Path
import paho.mqtt.client as mqtt

# Add project root to sys.path
ROOT_DIR = Path(__file__).resolve().parent.parent
if str(ROOT_DIR) not in sys.path:
    sys.path.append(str(ROOT_DIR))

# --- Configuration ---
BROKER_IP = "localhost"  # Change to the broker's IP if not running locally
TOPIC_REQUEST = "telemetry/plant/sync/request"
TOPIC_ACK = "telemetry/plant/sync/ack"
TRACKER_TOTAL = 370          # trackers in the plant
TRACKER_MIN_SHARE = 0.9      # below this share connected, the batch is incomplete
TOPIC_HEARTBEAT = "telemetry/plant/heartbeat"
TOPIC_POWER_LIMIT = "telemetry/plant/power_limit"   # Logger4000 Active Power Limit (PPC), every 5 min
TOPIC_PLANT_LIVE = "telemetry/plant/live"           # Logger4000 AC power + string currents, every 5 min while VCOM has no data
# two-way commands (db/remote_commands.py <-> plant PC 20 - Plant 1 Services/command_agent.py)
TOPIC_CMD_ACK = "telemetry/plant/cmd/ack"                     # each step of a command
TOPIC_CMD_AGENT = "telemetry/plant/cmd/agent"                 # agent online/offline (retained)
TOPIC_TRACKER_RESEND = "telemetry/plant/sync/resend"          # a saved tracker batch, sent again
TOPIC_LOGGER_HISTORY = "telemetry/plant/power_limit/history"  # saved Logger4000 readings, sent again

# Ensure log directory exists
ROOT = Path(__file__).parent
logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(message)s",
    handlers=[
        logging.FileHandler(ROOT / "receiver.log"),
        logging.StreamHandler()
    ]
)

# Corrections for known SCADA OCR misreads on specific NCU/TCU pairs.
# Key: (ncu, tcu) exactly as received. Value: correct tracker_no.
TRACKER_CORRECTIONS = {
    ("NCU_03", "TCU 04"): "Tracker 247",
    ("NCU_03", "TCU 92"): "Tracker 325",
}


def find_deviating_trackers(records: list, threshold: float) -> list:
    """Rule: a tracker only counts as faulted if BOTH actual_angle and
    target_angle are real (non-zero) readings that disagree by more than
    `threshold` degrees. A zero on either side is a legitimate resting/
    not-yet-initialized state, not a fault - don't alert on it.

    Evaluated per-record with its own try/except so one malformed OCR
    reading (non-numeric, missing) can't silently kill the deviation
    check - and therefore the Telegram alert - for the entire batch.
    """
    faulted = []
    for t in records:
        try:
            actual = float(t.get("actual_angle"))
            target = float(t.get("target_angle"))
        except (TypeError, ValueError):
            continue
        if actual == 0 or target == 0:
            continue
        deviation = abs(actual - target)
        if deviation > threshold:
            faulted.append({**t, "_deviation": deviation})
    return faulted


def on_connect(client, userdata, flags, reason_code, properties):
    if reason_code == 0:
        logging.info("Connected to MQTT Broker successfully.")
        client.subscribe(TOPIC_REQUEST, qos=1)
        client.subscribe(TOPIC_HEARTBEAT, qos=0)
        client.subscribe(TOPIC_POWER_LIMIT, qos=1)
        client.subscribe(TOPIC_PLANT_LIVE, qos=0)
        for t in (TOPIC_CMD_ACK, TOPIC_CMD_AGENT, TOPIC_TRACKER_RESEND, TOPIC_LOGGER_HISTORY):
            client.subscribe(t, qos=1)
        logging.info(f"Subscribed to: {TOPIC_REQUEST}, {TOPIC_HEARTBEAT}, {TOPIC_POWER_LIMIT} and {TOPIC_PLANT_LIVE}")
    else:
        logging.error(f"Connection failed with code {reason_code}")

def on_message(client, userdata, msg):
    try:
        payload = json.loads(msg.payload.decode())
        
        if msg.topic == TOPIC_HEARTBEAT:
            handle_heartbeat(payload)
        elif msg.topic == TOPIC_REQUEST:
            handle_sync_request(client, payload)
        elif msg.topic == TOPIC_POWER_LIMIT:
            handle_power_limit(payload)
        elif msg.topic == TOPIC_PLANT_LIVE:
            handle_plant_live(payload)
        elif msg.topic == TOPIC_CMD_ACK:
            handle_cmd_ack(payload)
        elif msg.topic == TOPIC_CMD_AGENT:
            from db import remote_commands
            remote_commands.set_agent(payload)
        elif msg.topic == TOPIC_TRACKER_RESEND:
            handle_tracker_resend(payload)
        elif msg.topic == TOPIC_LOGGER_HISTORY:
            handle_logger_history(payload)
            
    except Exception as e:
        logging.error(f"Failed to process message on {msg.topic}: {e}")

def handle_heartbeat(payload):
    site_id = payload.get("site", "Unknown")
    status = payload.get("status", "unknown")
    logging.info(f"Heartbeat from {site_id}: {status}")
    
    # Update Link Status file for Dashboard
    status_file = ROOT_DIR / "db" / "link_status.json"
    try:
        status_data = {
            "last_heartbeat": datetime.now().isoformat(),
            "site": site_id,
            "status": status
        }
        with open(status_file, "w", encoding="utf-8") as f:
            json.dump(status_data, f)
    except Exception as e:
        logging.error(f"Failed to update link status: {e}")

def handle_sync_request(client, payload):
    site_id = payload.get("site", "Unknown")
    data = payload.get("data", [])
    
    logging.info(f"--- Incoming Sync Request ---")
    logging.info(f"Site ID: {site_id}")
    logging.info(f"Records: {len(data)}")

    # 2. DATA PROCESSING
    seen = set()
    unique_data = []
    duplicates = []
    
    for record in data:
        key = (record.get("ncu"), record.get("tcu"))
        if key in seen:
            duplicates.append(f"{key[0]} - {key[1]}")
        else:
            seen.add(key)
            unique_data.append(record)

    if duplicates:
        logging.warning(f"Detected {len(duplicates)} duplicates in batch.")

    # Apply tracker number corrections for known SCADA OCR misreads
    for record in unique_data:
        key = (record.get("ncu"), record.get("tcu"))
        if key in TRACKER_CORRECTIONS:
            original = record.get("tracker_no")
            record["tracker_no"] = TRACKER_CORRECTIONS[key]
            logging.info(f"Corrected {key}: {original} -> {record['tracker_no']}")

    # Send Telegram Summary
    try:
        import requests
        settings_path = ROOT_DIR / "user_settings.json"
        config = {}
        if settings_path.exists():
            with open(settings_path, "r", encoding="utf-8") as f:
                config = json.load(f)
        
        if config and config.get("telegram", {}).get("enabled"):
            token = config["telegram"]["bot_token"]
            # Use personal_id ONLY for tracker updates as requested
            chat_id = config["telegram"].get("personal_id")
            
            # compute some stats from unique_data
            total_trackers = len(unique_data)
            
            # Use dynamic deviation threshold from config (default to 5.0)
            dev_threshold = config.get("thresholds", {}).get("tracker_deviation", 5.0)
            deviating = find_deviating_trackers(unique_data, dev_threshold)
            critical_dev = len(deviating)

            # Check Telegram preference for tracker deviation (default to True)
            alert_pref_tg = config.get("alert_preferences", {}).get("tracker_deviation", {}).get("telegram", True)

            ncu_counts = {}
            for t in unique_data:
                ncu = t.get("ncu", "Unknown")
                ncu_counts[ncu] = ncu_counts.get(ncu, 0) + 1

            ncu_str = ", ".join([f"{str(k).replace('&', '&amp;').replace('<', '&lt;')}: {v}" for k, v in ncu_counts.items()])

            if critical_dev > 0 and alert_pref_tg:
                msg = f"🚨 <b>Tracker Deviation Alert</b>\n\n" \
                      f"• <b>Total Units:</b> {total_trackers}\n" \
                      f"• <b>NCUs:</b> {ncu_str}\n" \
                      f"• <b>Deviating (&gt;{dev_threshold}°):</b> {critical_dev}\n"

                for t in deviating[:10]:
                    ncu = str(t.get("ncu", "?")).replace("&", "&amp;").replace("<", "&lt;")
                    tcu = str(t.get("tcu", "?")).replace("&", "&amp;").replace("<", "&lt;")
                    tno = t.get("tracker_no")
                    label = f"{ncu}-{tcu}" + (f" ({tno})" if tno else "")
                    msg += f"  ⚠️ <code>{label}</code>: actual {t['actual_angle']}° vs target {t['target_angle']}° (Δ{t['_deviation']:.1f}°)\n"
                if critical_dev > 10:
                    msg += f"  … and {critical_dev - 10} more\n"

                if duplicates:
                    msg += f"\n⚠️ <b>Duplicates filtered:</b> {len(duplicates)}"

                resp = requests.post(f"https://api.telegram.org/bot{token}/sendMessage",
                             json={"chat_id": chat_id, "text": msg, "parse_mode": "HTML"}, timeout=15)
                resp.raise_for_status()
                logging.info(f"Telegram deviation alert sent: {[t.get('tracker_no') or t.get('tcu') for t in deviating]}")
            else:
                logging.info(f"No critical deviations ({critical_dev}) or Telegram alert disabled ({alert_pref_tg}). Skipping Telegram alert.")
    except Exception as te:
        logging.error(f"Failed to send Telegram summary: {te}")
        if hasattr(te, 'response') and te.response is not None:
            logging.error(f"Telegram response: {te.response.text}")

    # Save to database
    try:
        from db.db_manager import save_tracker_data
        save_tracker_data(unique_data)
        logging.info(f"Successfully saved {len(unique_data)} records to database.")
    except Exception as e:
        logging.error(f"Failed to save to database: {e}")

    # Save records for inspection as fallback
    filename = ROOT / f"sync_{site_id}_{datetime.now().strftime('%Y%m%d_%H%M%S')}.json"
    with open(filename, "w") as f:
         json.dump(data, f, indent=4)
    logging.info(f"Raw data saved to {filename.name}")

    # 3. Completeness: a tracker counts as connected when SCADA gave it a real state.
    #    Under 90 % of the plant, the ACK asks the publisher to verify the full data at its next run.
    connected = sum(1 for r in unique_data if r.get("mode") and r.get("mode") != "No State")
    complete = connected >= TRACKER_TOTAL * TRACKER_MIN_SHARE
    if not complete:
        logging.warning(f"Incomplete tracker data: {connected}/{TRACKER_TOTAL} connected "
                        f"(< {TRACKER_MIN_SHARE:.0%}) — publisher asked to verify at its next run")

    # 4. Send Handshake Acknowledgment (ACK)
    ack_payload = json.dumps({
        "status": "received",
        "site": site_id,
        "server_timestamp": datetime.now().isoformat(),
        "duplicates_ignored": len(duplicates),
        "connected": connected,
        "expected": TRACKER_TOTAL,
        "complete": complete,
        "verify_next_run": not complete,
    })
    client.publish(TOPIC_ACK, ack_payload, qos=1)
    logging.info(f"ACK sent to {site_id}")
    logging.info("-" * 30)


# --- Two-way commands: reports from the plant PC, data sent again on request ---
def handle_cmd_ack(payload):
    from db import remote_commands
    if remote_commands.update(str(payload.get("id", "")), payload.get("status", ""), payload.get("message", "")):
        logging.info(f"[CMD] {payload.get('id')} {payload.get('status')}: {payload.get('message')}")


def handle_tracker_resend(payload):
    """A Tracker Sync batch sent again for its original slot: replaces that slot in the
    history (no Telegram, no ACK to Tracker Sync). Only for a command the dashboard sent."""
    from db import remote_commands
    cmd_id = str(payload.get("cmd_id", ""))
    if not remote_commands.is_pending(cmd_id, "tracker_resend"):
        logging.warning(f"[CMD] tracker batch for unknown/finished command {cmd_id!r} ignored")
        return
    seen, records = set(), []
    for r in payload.get("data") or []:
        key = (r.get("ncu"), r.get("tcu"))
        if key in seen:
            continue
        seen.add(key)
        if key in TRACKER_CORRECTIONS:
            r["tracker_no"] = TRACKER_CORRECTIONS[key]
        records.append(r)
    try:
        from db.db_manager import save_tracker_slot
        n, replaced, current = save_tracker_slot(records, payload["timestamp"])
    except Exception as e:
        logging.error(f"[CMD] tracker batch {cmd_id} not saved: {e}")
        remote_commands.update(cmd_id, "failed", f"Dashboard: salvataggio non riuscito ({e})")
        return
    hhmm = str(payload.get("timestamp", ""))[11:16]
    msg = (f"{n} tracker salvati per lo slot delle {hhmm} ({replaced} righe sostituite)"
           + (" · stato attuale aggiornato" if current else ""))
    logging.info(f"[CMD] {cmd_id} {msg} from {payload.get('source')}")
    remote_commands.update(cmd_id, "done", msg)


_logger_history_parts: dict = {}     # cmd_id -> {"parts": n, "got": set(), "rows": n}


def handle_logger_history(payload):
    """Saved Logger4000 readings sent again: into power_limit_history, then the VCOM gaps
    of that day are filled again (logger_fill) when the last part has arrived."""
    from db import remote_commands
    cmd_id = str(payload.get("cmd_id", ""))
    if not remote_commands.is_pending(cmd_id, "logger_resend"):
        logging.warning(f"[CMD] logger history for unknown/finished command {cmd_id!r} ignored")
        return
    st = _logger_history_parts.setdefault(cmd_id, {"parts": int(payload.get("parts") or 1), "got": set(), "rows": 0})
    try:
        for rnd in payload.get("rounds") or []:
            _record_power_limit_history({"timestamp": rnd.get("timestamp"), "inverters": rnd.get("inverters")})
            st["rows"] += 1
    except Exception as e:
        _logger_history_parts.pop(cmd_id, None)
        logging.error(f"[CMD] logger history {cmd_id} not saved: {e}")
        remote_commands.update(cmd_id, "failed", f"Dashboard: salvataggio non riuscito ({e})")
        return
    st["got"].add(payload.get("part"))
    if len(st["got"]) < st["parts"]:
        remote_commands.update(cmd_id, "running", f"Parte {len(st['got'])}/{st['parts']} salvata")
        return
    _logger_history_parts.pop(cmd_id, None)
    day = str(payload.get("day", ""))[:10]

    def fill():
        try:
            from db import logger_fill
            res = logger_fill.fill_day(day)
            cells = sum(v.get("cells", 0) for v in res.values())
            msg = f"{st['rows']} letture salvate · VCOM {day[8:10]}/{day[5:7]}: {cells} celle vuote riempite"
            remote_commands.update(cmd_id, "done", msg)
            logging.info(f"[CMD] {cmd_id} {msg}")
        except Exception as e:
            logging.error(f"[CMD] logger fill {day} failed: {e}")
            remote_commands.update(cmd_id, "done", f"{st['rows']} letture salvate · riempimento VCOM non riuscito ({e})")
    import threading
    threading.Thread(target=fill, daemon=True, name="cmd-logger-fill").start()


# --- Live plant data (Logger4000 TX1-TX3, every minute) ---
PLANT_LIVE_FILE = ROOT_DIR / "db" / "plant_live.json"     # latest reading only, read by /api/plant/live


def handle_plant_live(payload):
    """AC power, status and 24 string currents per inverter → db/plant_live.json (v2 map)."""
    payload["received_at"] = datetime.now().isoformat(timespec="seconds")
    tmp = PLANT_LIVE_FILE.with_suffix(".tmp")
    tmp.write_text(json.dumps(payload, separators=(",", ":")), encoding="utf-8")
    tmp.replace(PLANT_LIVE_FILE)
    _keep_strings(payload)
    _store_strings(payload)
    _store_logger_values(payload)
    try:
        _record_plant_power(payload)
    except Exception as e:
        logging.warning(f"[PLANT LIVE] power history not recorded: {e}")


PLANT_LIVE_LAST_FILE = ROOT_DIR / "db" / "plant_live_last.json"   # each inverter's newest reading that answered


def _keep_strings(payload):
    """The phone's strings page reads this: a logger that cannot connect for a few minutes must not blank it."""
    try:
        from dashboard.mobile_logic import keep_strings
        try:
            last = json.loads(PLANT_LIVE_LAST_FILE.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            last = {}
        tmp = PLANT_LIVE_LAST_FILE.with_suffix(".tmp")
        tmp.write_text(json.dumps(keep_strings(last, payload), separators=(",", ":")), encoding="utf-8")
        tmp.replace(PLANT_LIVE_LAST_FILE)
    except Exception as e:
        logging.warning(f"[PLANT LIVE] last string readings not kept: {e}")


STRING_HISTORY_DB = ROOT_DIR / "db" / "string_history.db"
STRING_KEEP_DAYS = 60


def _store_strings(payload):
    """String currents per inverter and 5 minutes -> db/string_history.db: the phone's string history on the days
    VCOM has none. The newest reading of a slot replaces the earlier ones."""
    try:
        import sqlite3
        from datetime import timedelta
        from dashboard.mobile_logic import string_slot_rows
        rows = [(slot, inv, json.dumps(amps, separators=(",", ":"))) for slot, inv, amps in string_slot_rows(payload)]
        if not rows:
            return
        con = sqlite3.connect(STRING_HISTORY_DB, timeout=10)
        try:
            con.execute("CREATE TABLE IF NOT EXISTS logger_strings (ts TEXT NOT NULL, inverter_id TEXT NOT NULL, amps TEXT, "
                        "PRIMARY KEY (ts, inverter_id))")
            con.executemany("INSERT OR REPLACE INTO logger_strings VALUES (?,?,?)", rows)
            con.execute("DELETE FROM logger_strings WHERE ts < ?",
                        ((datetime.now() - timedelta(days=STRING_KEEP_DAYS)).isoformat(timespec="minutes"),))
            con.commit()
        finally:
            con.close()
    except Exception as e:
        logging.warning(f"[PLANT LIVE] string history not stored: {e}")


def _store_logger_values(payload):
    """Values per inverter of any Logger4000 reading (db/plant_link.py), then the VCOM gaps are filled."""
    try:
        from db import plant_link
        plant_link.record(payload)
    except Exception as e:
        logging.warning(f"[LOGGER VALUES] not recorded: {e}")
    try:
        from db import logger_fill            # VCOM gaps <- Logger4000 inverter AC power
        logger_fill.fill_recent_async()
    except Exception as e:
        logging.warning(f"[LOGGER FILL] not started: {e}")


def _record_plant_power(payload):
    """Logger4000 plant/TX active power every minute -> power_limit_history.db (Analisi overlay)."""
    import sqlite3
    ts = (payload.get("timestamp") or datetime.now().isoformat(timespec="seconds"))[:19]
    txs = {t.get("tx"): t for t in payload.get("transformers") or []}
    kw = lambda n: (txs.get(n) or {}).get("kw")
    # a transformer counts only with all its inverters: a partial sum is not its power
    ok = sum(1 for t in txs.values() if not t.get("error")
             and sum(i.get("kw") is not None for i in t.get("inverters") or []) >= 12)
    con = sqlite3.connect(ROOT_DIR / "db" / "power_limit_history.db", timeout=10)
    try:
        con.execute("""CREATE TABLE IF NOT EXISTS plant_power (
            ts TEXT PRIMARY KEY, total_kw REAL, tx1_kw REAL, tx2_kw REAL, tx3_kw REAL, tx_ok INTEGER)""")
        con.execute("INSERT OR REPLACE INTO plant_power VALUES (?,?,?,?,?,?)",
                    (ts, payload.get("total_kw"), kw("TX1"), kw("TX2"), kw("TX3"), ok))
        con.commit()
    finally:
        con.close()


# --- Active Power Limit (Logger4000 TX1-TX3) ---
POWER_LIMIT_FILE = ROOT_DIR / "db" / "power_limit.json"   # single file: latest reading + recent events
POWER_LIMIT_MAX_EVENTS = 200

PL_STATUS_IT = {
    "not_following_ppc": "NON segue il limite PPC",
    "comm_error": "errore di comunicazione",
    "logger_unreachable": "Logger4000 non raggiungibile",
    "stopped": "inverter fermo",
    "low_power": "produzione bassa",
}


def _html(s):
    return str(s).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")


def _send_group_telegram(msg: str, markup: dict | None = None):
    """Power-limit alerts go to the main group chat (telegram.chat_id)."""
    import requests
    settings_path = ROOT_DIR / "user_settings.json"
    config = json.loads(settings_path.read_text(encoding="utf-8")) if settings_path.exists() else {}
    tg = config.get("telegram", {})
    if not tg.get("enabled") or not tg.get("bot_token") or not tg.get("chat_id"):
        logging.info("[POWER LIMIT] Telegram disabled / not configured — alert not sent")
        return False
    resp = requests.post(f"https://api.telegram.org/bot{tg['bot_token']}/sendMessage",
                         json={"chat_id": tg["chat_id"], "text": msg, "parse_mode": "HTML",
                               **({"reply_markup": markup} if markup else {})}, timeout=15)
    resp.raise_for_status()
    return True


POWER_LIMIT_HISTORY_DB = ROOT_DIR / "db" / "power_limit_history.db"   # per-inverter ratio every 15 min (Analisi)


def _record_power_limit_history(payload):
    """Append each inverter's Active Power Limit Ratio to db/power_limit_history.db."""
    import sqlite3
    ts = (payload.get("timestamp") or datetime.now().isoformat(timespec="seconds"))[:19]
    rows = []
    for i in payload.get("inverters") or []:
        if i.get("tx") and i.get("num"):
            rows.append((ts, f"{i['tx']}-{int(i['num']):02d}", i.get("limit_ratio_pct"),
                         None if i.get("limit_enabled") is None else int(bool(i.get("limit_enabled"))),
                         i.get("active_power_kw"),
                         None if i.get("running") is None else int(bool(i.get("running"))),
                         i.get("device_status"), i.get("insulation_kohm"), i.get("temperature_c")))
    if not rows:
        return
    con = sqlite3.connect(POWER_LIMIT_HISTORY_DB, timeout=10)
    try:
        con.execute("""CREATE TABLE IF NOT EXISTS power_limit_history (
            ts TEXT NOT NULL, inverter_id TEXT NOT NULL, ratio_pct REAL, enabled INTEGER, kw REAL,
            PRIMARY KEY (ts, inverter_id))""")
        have = {r[1] for r in con.execute("PRAGMA table_info(power_limit_history)")}
        for col, typ in (("running", "INTEGER"), ("device_status", "TEXT"),    # Standby ratio is not applied
                         ("insulation_kohm", "REAL"), ("temperature_c", "REAL")):  # VCOM gap fill (logger_fill)
            if col not in have:
                con.execute(f"ALTER TABLE power_limit_history ADD COLUMN {col} {typ}")
        con.executemany("INSERT OR REPLACE INTO power_limit_history "
                        "(ts, inverter_id, ratio_pct, enabled, kw, running, device_status, insulation_kohm, temperature_c) "
                        "VALUES (?,?,?,?,?,?,?,?,?)", rows)
        con.commit()
    finally:
        con.close()


def _send_group_photo(caption: str, b64: str, filename: str | None, markup: dict | None = None):
    """Screenshot + caption to the main group. Telegram captions stop at 1024 characters."""
    import base64
    import requests
    settings_path = ROOT_DIR / "user_settings.json"
    config = json.loads(settings_path.read_text(encoding="utf-8")) if settings_path.exists() else {}
    tg = config.get("telegram", {})
    if not tg.get("enabled") or not tg.get("bot_token") or not tg.get("chat_id"):
        logging.info("[POWER LIMIT] Telegram disabled / not configured — alert not sent")
        return False
    long_text = len(caption) > 1000
    resp = requests.post(f"https://api.telegram.org/bot{tg['bot_token']}/sendPhoto",
                         data={"chat_id": tg["chat_id"], "parse_mode": "HTML",
                               "caption": (filename or "") if long_text else caption,
                               **({"reply_markup": json.dumps(markup)} if markup and not long_text else {})},
                         files={"photo": (filename or "screenshot.jpg", base64.b64decode(b64), "image/jpeg")},
                         timeout=60)
    resp.raise_for_status()
    if long_text:
        _send_group_telegram(caption, markup)
    return True


def _plain(html: str) -> str:
    return html.replace("<b>", "").replace("</b>", "").replace("\n", " ").strip()


def is_night(ts: str) -> bool:
    """True between sunset and sunrise at the plant, for a reading time like '2026-12-26T02:25:00'.
    Cannot be worked out -> False, so the message is sent."""
    try:
        from processor_watchdog_final import calculate_sunrise      # (sunrise, sunset) as hh.mm
        t = datetime.fromisoformat(str(ts)[:19])
        sunrise, sunset = calculate_sunrise(t.strftime("%Y-%m-%d"))
        return not sunrise <= t.hour + t.minute / 100 <= sunset
    except Exception as e:
        logging.warning(f"[POWER LIMIT] night check failed: {type(e).__name__}: {e}")
        return False


def handle_power_limit(payload):
    """Store the reading in db/power_limit.json and send the Telegram alerts it carries.
    The logger PC (power_limit_sync.py + alerts.py) decides every alert: states per inverter,
    3 wrong readings in a row to alert, 2 right ones to resolve, grouped texts (TX3-INV01 /
    "TX3: tutti i 12 inverter"), reminders, curtailment. Each alert may carry one screenshot."""
    now = datetime.now()
    try:
        _record_power_limit_history(payload)
    except Exception as e:
        logging.warning(f"[POWER LIMIT] history not recorded: {e}")
    _store_logger_values(payload)
    try:
        state = json.loads(POWER_LIMIT_FILE.read_text(encoding="utf-8")) if POWER_LIMIT_FILE.exists() else {}
    except Exception:
        state = {}
    alerts = payload.pop("alerts", None) or []
    shots = [a.pop("shot", None) for a in alerts]            # never stored in the json file
    ts = payload.get("timestamp") or now.isoformat(timespec="seconds")
    events = state.get("events", [])
    for a in alerts:
        events.insert(0, {"time": ts, "level": a.get("level"), "type": a.get("type"),
                          "text": _plain(a.get("text", ""))})
    payload["last_alerts"] = alerts
    import tg_mute
    quiet = set(state.get("iso_quiet") or [])
    try:
        seen = dict(state.get("iso_low_at") or {})
        low = tg_mute.recently_low(payload.get("inverters") or [], seen, str(ts)[:19])
        held = [tg_mute.explained_by_insulation(a, low, quiet) for a in alerts]
        state.update(iso_quiet=sorted(quiet), iso_low_at=seen)
    except Exception as e:                           # never lose an alert over this
        logging.warning(f"[POWER LIMIT] insulation check skipped: {e}")
        held = [False] * len(alerts)
    state.update(latest=payload, received_at=now.isoformat(timespec="seconds"),
                 events=events[:POWER_LIMIT_MAX_EVENTS])
    try:
        tmp = POWER_LIMIT_FILE.with_suffix(".tmp")
        tmp.write_text(json.dumps(state, indent=1), encoding="utf-8")
        tmp.replace(POWER_LIMIT_FILE)
    except Exception as e:
        logging.error(f"[POWER LIMIT] Failed to save {POWER_LIMIT_FILE.name}: {e}")

    ref = payload.get("ppc_limit_pct")
    ref_txt = f"{ref:.1f}%" if ref is not None else "n/d"
    logging.info(f"[POWER LIMIT] ref {ref_txt} · {payload.get('total_active_power_kw')} kW · "
                 f"state {payload.get('state')} · open {len(payload.get('problems') or [])} · alerts {len(alerts)}")
    for a, shot, same_cause in zip(alerts, shots, held):
        if same_cause:      # stopped for low insulation: the watchdog's GUASTO ISOLAMENTO already says so
            logging.info(f"[POWER LIMIT] {a.get('type')} not sent: insulation fault ({', '.join(a.get('inverters') or [])})")
            continue
        # a reminder at night says nothing new: kept in the events above, not sent. By day it is
        # sent even at 0 kW (limitation, maintenance, rain). The first alert and "resolved" always go.
        if a.get("type") == "reminder" and is_night(ts):
            logging.info("[POWER LIMIT] reminder not sent: night")
            continue
        try:
            import push                              # repo root is already on sys.path (top of file)
            push.relay_power_limit(a, problems=payload.get("problems"))
        except Exception as e:
            logging.warning(f"[PUSH] skipped: {e}")
        markup = None
        if a.get("type") != "resolved":              # "hide for today" (tg_mute): Telegram only, not the push
            label = ", ".join(a.get("inverters") or []) or str(a.get("kind") or "limite")
            key = tg_mute.short_key("PL", f"{a.get('kind')}:{label}")
            if key in tg_mute.muted_keys():
                logging.info(f"[POWER LIMIT] {a.get('type')} not sent: hidden for today ({label})")
                continue
            if tg_mute.note_sent(key, label):
                markup = tg_mute.markup({key: "Nascondi per oggi"})
        if a.get("kind") == "iso_mismatch":          # insulation check: the limit line does not apply
            footer = f"\n\nLogger4000 · {_html(ts.replace('T', ' ')[:16])}"
        else:
            footer = (f"\n\nLimite di riferimento <b>{ref_txt}</b> · Potenza impianto "
                      f"{payload.get('total_active_power_kw', 0):.0f} kW · {_html(ts.replace('T', ' ')[:16])}")
        if shot:
            footer += f"\n📷 {_html(a.get('shot_id'))}"
        msg = a.get("text", "") + footer
        try:
            sent = (_send_group_photo(msg, shot, a.get("shot_name"), markup) if shot
                    else _send_group_telegram(msg, markup))
            if sent:
                logging.info(f"[POWER LIMIT] Telegram {a.get('type')} sent ({', '.join(a.get('inverters') or []) or a.get('kind')})"
                             + (" with screenshot" if shot else ""))
        except Exception as e:
            logging.error(f"[POWER LIMIT] Telegram {a.get('type')} failed: {e}")


# --- Main Initialization ---
if __name__ == "__main__":
    client = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id="DASHBOARD_HOST_RECEIVER")
    client.on_connect = on_connect
    client.on_message = on_message

    logging.info("Starting Dashboard Receiver Service...")
    try:
        client.connect(BROKER_IP, 1883, 60)
        client.loop_forever()
    except KeyboardInterrupt:
        logging.info("Receiver stopped by user.")
    except Exception as e:
        logging.error(f"Critical error: {e}")
