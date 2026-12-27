"""Stand-in for the /api/mobile/* routes, for developing the Android app.

    python mock_server.py [port]          (default 8765, binds 127.0.0.1; login demo / demo)
    MOCK_MODE=normal|stale|nodata|unknown_alerts   read at startup
    MOCK_TRACKER_AGE_MIN=59   trackers answer with one frozen payload that old (at startup)
    unknown_alerts: /alerts answers 503; Plant 2 has null alert counts, energy and inverters online, and its chart fails
    web401: only the web dashboard's own routes answer 401, as while the address is locked out
    locked: every request answers 429, as after too many wrong passwords
    MOCK_APK_DIR=<folder>   the releases for /api/mobile/app: newest <name>-<versionName>-<versionCode>.apk
    MOCK_APK_KBPS=500       send the APK this slowly, to watch or interrupt the download

Besides /api/mobile/* it serves the web dashboard routes the app reads (trackers, strings, link, VCOM, Logger4000),
in the shapes of the real ones. POST refetch "extracts" for 10 s; a second POST meanwhile answers busy.

From the Android emulator the address is http://10.0.2.2:8765 (debug builds only).
"""
import base64
import json
import math
import os
import re
import sys
import time
from datetime import date, datetime, timedelta
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

MODE = os.environ.get("MOCK_MODE", "normal")
AUTH = "Basic " + base64.b64encode(b"demo:demo").decode()
SLOTS = [f"{i // 12:02d}:{i % 12 * 5:02d}" for i in range(288)]
SUNRISE, SUNSET = "07:10", "16:50"

PLANTS = {
    "plant1": {"name": "Plant 1", "kwp": 12625.0, "pr": 0.81,
               "inverters": [f"TX{t}-{n:02d}" for t in (1, 2, 3) for n in range(1, 13)]},
    "plant2": {"name": "Plant 2", "kwp": 7295.96, "pr": None,
                "inverters": [f"INV-{n:02d}" for n in range(1, 21)]},
}
OFFLINE = {"plant1": "TX1-03"}  # one tripped inverter
DOWN_DAY = (date.today() - timedelta(days=2)).isoformat()  # a day without any data


def now():
    return datetime.now().replace(microsecond=0)


def iso(t):
    return t.isoformat() if t else None


def data_time():
    if MODE == "nodata":
        return None
    return now() - (timedelta(hours=3) if MODE == "stale" else timedelta(minutes=2))


def sun(i):
    """0..1 bell between sunrise and sunset, with a small cloud dip."""
    rise, down = SLOTS.index(SUNRISE), SLOTS.index(SUNSET)
    if not rise <= i <= down:
        return 0.0
    v = math.sin(math.pi * (i - rise) / (down - rise)) ** 1.3
    return v * (0.78 if 140 <= i <= 147 else 1.0)


def filled(day):
    """Number of slots that have data on [day]."""
    today = date.today().isoformat()
    if MODE == "nodata" or day > today or day == DOWN_DAY:
        return 0
    if day < today:
        return 288
    t = data_time()
    return (t.hour * 60 + t.minute) // 5 + 1 if t.date().isoformat() == today else 0


def data_state(day, have):
    if not have:
        return "nodata"
    return "stale" if MODE == "stale" and day == date.today().isoformat() else "ok"


def source_char(plant, i, day):
    # Plant 1 only. Today and yesterday: Logger4000 filled a morning hole and nobody has 13:00-13:30.
    # 3 days ago: a pre-dawn logger run (03:20-06:45). 4 days ago: the source flapped all day. Else all VCOM.
    ago = (date.today() - date.fromisoformat(day)).days
    if plant != "plant1":
        return "v"
    if ago in (0, 1):
        if SLOTS.index("13:00") <= i < SLOTS.index("13:30"):
            return "-"
        return "l" if SLOTS.index("07:30") <= i < SLOTS.index("09:00") else "v"
    if ago == 3:
        return "l" if SLOTS.index("03:20") <= i < SLOTS.index("06:45") else "v"
    if ago == 4 and SLOTS.index("08:00") <= i < SLOTS.index("16:00"):
        return "l" if i % 6 < 1 + (i // 6) % 2 else "v"  # runs of one and two slots, twice an hour
    return "v"


def chart(plant, day):
    p, n = PLANTS[plant], filled(day)
    source = "".join(source_char(plant, i, day) if i < n else "-" for i in range(288))
    power = [round(p["kwp"] * 0.82 * sun(i), 1) if source[i] != "-" else None for i in range(288)]
    poa = [round(930 * sun(i), 1) if source[i] != "-" else None for i in range(288)]
    return {
        "plant": plant, "date": day, "capacity_kwp": p["kwp"], "time": SLOTS,
        "power_kw": power, "poa_wm2": poa,
        "source": source,
        "energy_kwh": round(sum(x or 0 for x in power) / 12, 1) if n else None,
        "sunrise": SUNRISE, "sunset": SUNSET, "state": data_state(day, n),
    }


def alert(id_, plant, origin, inverter, type_, severity, minutes_ago, message, recovered_ago=None):
    return {
        "id": id_, "plant": plant, "origin": origin, "inverter": inverter, "type": type_, "severity": severity,
        "trip_time": iso(now() - timedelta(minutes=minutes_ago)),
        "recovery_time": None if recovered_ago is None else iso(now() - timedelta(minutes=recovered_ago)),
        "message": message,
    }


def alerts(plant=None):
    limit = alert("", "plant1", "power_limit", "", "not_following_ppc", "red", 21,
                  "Active Power Limit Ratio 100.0% invece di 87.6%")
    active = [
        alert("TX1-03_TRIPPED", "plant1", "watchdog", "TX1-03", "INVERTER SCATTATO", "red", 54,
              "Inverter TX1-03 fermo: potenza 0 kW con irraggiamento 610 W/m². "
              "Verificare interruttore AC e allarmi sul display, poi controllare la stringa DC."),
        # as the live server sends them: one per inverter, the same text and time
        *({**limit, "id": f"PL_TX3-INV{n:02d}", "inverter": f"TX3-INV{n:02d}"} for n in range(1, 13)),
        alert("TX2-07_LOWPROD", "plant1", "watchdog", "TX2-07", "BASSA PRODUZIONE", "yellow", 180,
              "Produzione inferiore del 18% rispetto alla mediana dell'impianto."),
        alert("INV-11_STRING", "plant2", "plant2", "INV-11", "STRINGA ANOMALA", "yellow", 95,
              "Stringa 4 a 0.2 A, mediana inverter 8.9 A."),
        alert("LOGGER_LINK", "plant1", "power_limit", None, "logger_unreachable", "yellow", 40,
              "Logger dell'impianto non raggiungibile."),
        alert("TX3-02_COMM", "plant1", "watchdog", "TX3-02", "PERDITA COMUNICAZIONE", "grey", 1500,
              "Nessun dato dall'inverter da ieri."),
    ]
    history = [
        alert("INV-05_TRIPPED", "plant2", "plant2", "INV-05", "INVERTER SCATTATO", "red", 1620,
              "Inverter fermo.", recovered_ago=1560),
        alert("PL_TX1", "plant1", "power_limit", "TX1", "resolved", "grey", 240,
              "TX1: limite di potenza di nuovo rispettato.", recovered_ago=230),
        alert("TX2-01_LOWPROD", "plant1", "watchdog", "TX2-01", "BASSA PRODUZIONE", "yellow", 3000,
              "Produzione bassa.", recovered_ago=2880),
    ]
    keep = lambda xs: [a for a in xs if plant in (None, a["plant"])]
    return {"active": keep(active), "history": keep(history)}


def plants():
    out = []
    t = data_time()
    for pid, p in PLANTS.items():
        day = date.today().isoformat()
        c = chart(pid, day)
        n = filled(day)
        total = len(p["inverters"])
        mine = alerts(pid)["active"]
        hour = now().hour
        state = "nodata" if MODE == "nodata" else "stale" if MODE == "stale" \
            else "night" if not 7 <= hour < 17 else "ok"
        # "logger" only while the newest slot is Logger4000; since = start of that trailing run.
        source = {"l": "logger", "v": "vcom"}.get(c["source"][n - 1], "none") if n else "none"
        since = len(c["source"][:n].rstrip("l"))
        out.append({
            "id": pid, "name": p["name"], "capacity_kwp": p["kwp"],
            "power_kw": c["power_kw"][n - 1] if n else None,
            "energy_today_kwh": c["energy_kwh"],
            "poa_wm2": c["poa_wm2"][n - 1] if n else None,
            "sky_variable": pid == "plant1",
            "pr": p["pr"] if n else None,
            "inverters_online": total - (1 if pid in OFFLINE else 0) if n else None,
            "inverters_total": total,
            "alerts": None if MODE == "unknown_alerts" and pid == "plant2"
            else {s: sum(a["severity"] == s for a in mine) for s in ("red", "yellow", "grey")},
            "data_time": iso(t),
            "age_s": int((now() - t).total_seconds()) if t else None,
            "state": state, "source": source,
            "logger_since": SLOTS[since] if source == "logger" else None,
        })
    if MODE == "unknown_alerts":  # partial portfolio: totals must name who is missing
        out[1].update(energy_today_kwh=None, inverters_online=None)
    return {"plants": out}


def energy(plant, start, end):
    d, last, days = date.fromisoformat(start), date.fromisoformat(end), []
    while d <= min(last, d + timedelta(days=61)):
        k = PLANTS[plant]["kwp"]
        value = None if d > date.today() or MODE == "nodata" or d.isoformat() == DOWN_DAY else round(k * (2.6 + d.toordinal() % 5 * 0.3), 1)
        days.append({"date": d.isoformat(), "energy_kwh": value})
        d += timedelta(days=1)
    return {"plant": plant, "days": days}


def heatmap(plant, day):
    p, n = PLANTS[plant], filled(day)
    idx = [i for i in range(SLOTS.index(SUNRISE), SLOTS.index(SUNSET) + 1) if i < n]
    kwp = p["kwp"] / len(p["inverters"])
    # Besides the OFFLINE one (0 kW): an inverter whose data stops at 10:00 and a weak one at 60 %.
    lost, weak = {"plant1": ("TX2-05", "TX3-07"), "plant2": ("INV-07", "INV-14")}[plant]
    src = {x: "".join("-" if x == lost and i >= SLOTS.index("10:00") else source_char(plant, i, day) for i in idx)
           for x in p["inverters"]}
    if plant == "plant1":  # one inverter filled by the logger while the rest came from VCOM: a mixed slot
        src["TX1-01"] = "".join("l" if "09:30" <= SLOTS[i] < "10:00" else c for i, c in zip(idx, src["TX1-01"]))
    return {
        "plant": plant, "date": day, "time": [SLOTS[i] for i in idx],
        "inverters": [{"id": x, "kwp": round(kwp, 2)} for x in p["inverters"]],
        "kw": {x: [None if src[x][j] == "-" else 0.0 if x == OFFLINE.get(plant)
                   else round(kwp * 0.82 * sun(i) * (1 - k % 7 * 0.01) * (0.6 if x == weak else 1), 1)
                   for j, i in enumerate(idx)] for k, x in enumerate(p["inverters"])},
        "source": src,
        "state": data_state(day, idx),
    }


def strings(plant, day):
    """36 inverters x 24 inputs: a few low, one open, one inverter silent, the last MPPT's inputs in reserve."""
    def one(i, n):
        mppt, letter = n // 2 + 1, "AB"[n % 2]
        status, current = "normal", round(9 + ((i * 7 + n * 3) % 10) / 10, 2)
        if n >= 22: status, current = "reserve", 0.0
        elif i == 20: status, current = "offline", None
        elif (i, n) == (4, 7): status, current = "disconnected", 0.0
        elif (i * 5 + n) % 97 == 0: status, current = "under_observation", 5.2
        return {"mppt": mppt, "input_letter": letter, "current": current, "status": status,
                "is_reserve": status == "reserve", "ratio": None if current is None else round(current / 9.5, 3), "inverter_avg": 9.5}
    ids = [f"TX{t}-{n:02d}" for t in (1, 2, 3) for n in range(1, 13)]
    return {"plant": plant, "date": day, "time": "11:40",
            "inverters": {inv: [one(i, n) for n in range(24)] for i, inv in enumerate(ids)} if plant == "plant1" else {}}


def sensors(plant, day):
    c = chart(plant, day)
    series = [{"name": "POA", "unit": "W/m²", "values": c["poa_wm2"]}]
    if plant == "plant1":
        series.append({"name": "JB2_POA-2", "unit": "W/m²",
                       "values": [None if v is None or 150 <= i < 170 else round(v * 0.97, 1)
                                  for i, v in enumerate(c["poa_wm2"])]})
        series.append({"name": "Ambient temperature", "unit": "°C",
                       "values": [None if v is None else round(9 + v / 100, 1) for v in c["poa_wm2"]]})
    return {"plant": plant, "date": day, "time": SLOTS, "series": series}


# ---- the web dashboard's own routes ----

# tracker number -> (alarm, mode, minutes since its last update)
ODD_TRACKERS = {
    12: ("red", "AM", 2), 87: ("red", "AM", 2), 140: ("white", "AM", 2), 141: ("green", "MM", 2),
    150: ("green", "AM", 2),  # off target, see OFF_TARGET
    142: ("blue_ok", "AM", 2), 200: ("green", "WM", 2), 255: ("white", "No State", 2), 256: ("green", "AM", 190), 370: ("green", "AM", 600),
}
OFF_TARGET = (12, 87, 150)
# inverters with a special string answer
NIGHT_INVERTER, SILENT_INVERTER = "TX1-04", "TX1-05"
EXTRACT_S = 10
EXTRACTIONS = {}  # plant -> when POST refetch started it


def angle(t):
    """A day's tracking sweep, 40..140 degrees."""
    hour = t.hour + t.minute / 60
    return round(min(140.0, max(40.0, 90 + (hour - 12) * 11)), 1)


def tracker_unit(n):
    ncu, first = (1, 1) if n <= 121 else (2, 122) if n <= 243 else (3, 244)
    return f"NCU_0{ncu}", f"TCU {n - first + 1:02d}"


FROZEN_AGE_MIN, FROZEN, STARTED = os.environ.get("MOCK_TRACKER_AGE_MIN"), [], datetime.now()


def tracker_rows(at):
    return [{"ncu_id": tracker_unit(n)[0], "tcu_id": tracker_unit(n)[1], "tracker_no": f"{n:03d}",
             "target_angle": 90.0, "actual_angle": 90.0, "alarm": "green", "mode": "AM", "last_update": iso(at.replace(microsecond=0))}
            for n in range(1, 371)]


def trackers():
    if MODE == "nodata":
        return []
    out = []
    if FROZEN_AGE_MIN:  # the same answer every time, as when the site stops sending
        return FROZEN or FROZEN.extend(tracker_rows(STARTED - timedelta(minutes=int(FROZEN_AGE_MIN)))) or FROZEN
    for n in range(1, 371):
        alarm_, mode, ago = ODD_TRACKERS.get(n, ("green", "AM", 2))
        if MODE == "stale":
            ago += 180
        at = now() - timedelta(minutes=ago)
        ncu, tcu = tracker_unit(n)
        stuck = n in OFF_TARGET
        out.append({"ncu_id": ncu, "tcu_id": tcu, "tracker_no": f"{n:03d}", "target_angle": angle(at),
                    "actual_angle": 90.0 if stuck else round(angle(at) + n % 5 * 0.1, 1),
                    "alarm": alarm_, "mode": mode, "last_update": iso(at)})
    return out


def tracker_history():
    end = now() - timedelta(minutes=180 if MODE == "stale" else 2)
    times = [end - timedelta(minutes=15 * i) for i in range(144, -1, -1)]
    rows = {}
    for t in [] if MODE == "nodata" else trackers():
        n = int(t["tracker_no"])
        target = [angle(x) if 6 <= x.hour < 19 else 90.0 for x in times]
        actual = [90.0 if n in (12, 87) and i > 100 else round(v + 0.4, 1) for i, v in enumerate(target)]
        actual[60:66] = [None] * 6  # a transmission hole
        rows[str(n)] = {"actual": actual, "target": target, "mode": [t["mode"]] * len(times), "ncu": t["ncu_id"]}
    return {"timestamps": [iso(x) for x in times] if rows else [], "trackers": rows}


def inverter_detail(inverter, day):
    if inverter not in PLANTS["plant1"]["inverters"]:
        return {"error": f"unknown inverter {inverter}"}
    night, lost = inverter == NIGHT_INVERTER, inverter == SILENT_INVERTER
    strings = []
    for m in range(1, 13):
        for n, letter in ((1, "A"), (2, "B")):
            reserve = m == 12 and letter == "B"
            value, status = round(8.6 + (m * n) % 4 * 0.15, 2), "normal"
            if m == 3 and letter == "B":
                value, status = 5.9, "under_observation"
            if m == 5 and letter == "A":
                value = 7.5  # under the median, but above the server's 75 %: no warning
            if m == 7 and letter == "A":
                value, status = 0.0, "disconnected"
            if reserve:
                value, status = 0.0, "reserve"
            elif inverter == OFFLINE["plant1"]:
                value, status = None, "offline"
            elif night:
                value, status = 0.0, "normal"
            avg = 0.0 if night or inverter == OFFLINE["plant1"] else 8.8
            strings.append({"inverter_id": inverter, "position": (m - 1) * 2 + n, "mppt": m, "input_letter": letter,
                            "input_number": n, "string_code": f"STR{(m - 1) * 2 + n:02d}", "is_reserve": reserve,
                            "current": value, "inverter_avg": avg,
                            "ratio": None if value is None else round(value / avg, 3) if avg else 1.0,
                            "status": status, "diagnosis": ""})
    if not filled(day):
        strings = []
    return {"inverter": inverter, "date": day, "status": "grey" if lost else "green",
            "production": {"comms_lost": lost}, "string_currents": strings, "mppt_channels": []}


def link_status():
    if MODE == "nodata":
        return {"status": "offline", "message": "No heartbeat received yet."}
    ago = timedelta(hours=3) if MODE == "stale" else timedelta(minutes=3)
    return {"last_heartbeat": (datetime.now() - ago).isoformat(),
            "site": "PLANT1", "status": "online"}


def vcom_status():
    down = MODE == "stale"
    return {"status": "down" if down else "online", "http_code": 503 if down else 200, "error_message": "",
            "last_checked": datetime.now().isoformat(),
            "down_since": (datetime.now() - timedelta(hours=3)).isoformat() if down else None}


def power_limit():
    if MODE == "nodata":
        return {"latest": None, "events": [], "received_at": None, "stale": True}
    age = 3 * 3600 if MODE == "stale" else 240
    return {"latest": {}, "events": [], "received_at": iso(now() - timedelta(seconds=age)),
            "stale": age > 2400, "age_s": age}


def refetch_status(plant):
    started = EXTRACTIONS.get(plant)
    if started:
        done = started + timedelta(seconds=EXTRACT_S)
        if datetime.now() < done:
            return {"is_extracting": True, "last_sync": iso(data_time())}
        return {"is_extracting": False, "last_sync": iso(done.replace(microsecond=0))}
    return {"is_extracting": False, "last_sync": iso(data_time())}


def refetch_start(plant):
    busy = plant in EXTRACTIONS and refetch_status(plant)["is_extracting"]
    if not busy:
        EXTRACTIONS[plant] = datetime.now()
    return {"started": not busy, "busy": busy, "eta_s": 120 if plant == "plant1" else 30}


READS = {}  # source -> when POST read asked for it


def reads():
    """A read is sent for 3 s, runs to 10 s, then is done."""
    def one(source):
        if source not in READS:
            return None
        age = (datetime.now() - READS[source]).total_seconds()
        status = "sent" if age < 3 else "running" if age < 10 else "done"
        message = {"sent": "Inviato al PC impianto", "running": f"Reading {source}", "done": "370/370 in 21 s"}[status]
        return {"status": status, "message": message, "updated": iso(datetime.now() if status != "done"
                                                                      else READS[source] + timedelta(seconds=10))}
    return {"agent_online": MODE != "stale", "tracker": one("tracker"), "logger": one("logger")}


def latest_apk():
    """(file, version name, version code), by the real server's file-name rule."""
    folder = os.environ.get("MOCK_APK_DIR")
    found = []
    for path in Path(folder).glob("*.apk") if folder else []:
        m = re.fullmatch(r".+-(\d+(?:\.\d+)*)-(\d+)\.apk", path.name)
        if m:
            found.append((int(m.group(2)), m.group(1), path))
    if not found:
        return None
    code, name, path = max(found)
    return path, name, code


DASHBOARD = {
    "/api/trackers": lambda q: trackers(),
    "/api/trackers/history": lambda q: tracker_history(),
    "/api/plant/surveyed/inverter": lambda q: inverter_detail(q["id"], q.get("date", date.today().isoformat())),
    "/api/link_status": lambda q: link_status(),
    "/api/vcom/status": lambda q: vcom_status(),
    "/api/power_limit": lambda q: power_limit(),
}


class Handler(BaseHTTPRequestHandler):
    def reply(self, code, body):
        if code == 200 and self.path.startswith("/api/mobile/"):
            body = {**body, "generated_at": iso(now())}
        data = json.dumps(body).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def send_apk(self, path):
        data = path.read_bytes()
        self.send_response(200)
        self.send_header("Content-Type", "application/vnd.android.package-archive")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        kbps = int(os.environ.get("MOCK_APK_KBPS") or 0)
        step = kbps * 100 or len(data)  # a tenth of a second's worth
        for i in range(0, len(data), step):
            try:
                self.wfile.write(data[i:i + step])
            except ConnectionError:  # the app cancelled
                return
            if kbps:
                time.sleep(0.1)

    def handle_any(self):
        url = urlparse(self.path)
        q = {k: v[0] for k, v in parse_qs(url.query).items()}
        length = int(self.headers.get("Content-Length") or 0)
        self.rfile.read(length)
        if MODE == "locked":
            return self.reply(429, {"status": "error", "message": "Too many attempts. Try again in 5 minutes."})
        if self.headers.get("Authorization") != AUTH or MODE == "web401" and url.path in DASHBOARD:
            return self.reply(401, {"detail": "Unauthorized"})
        route = (self.command, url.path.removeprefix("/api/mobile/"))
        plant, day = q.get("plant"), q.get("date", date.today().isoformat())
        if plant not in (None, *PLANTS):
            return self.reply(404, {"detail": "unknown plant"})
        try:
            if self.command == "GET" and url.path in DASHBOARD:
                return self.reply(200, DASHBOARD[url.path](q))
            elif route == ("GET", "app"):
                apk = latest_apk()
                body = {"version_code": apk and apk[2], "version_name": apk and apk[1],
                        "size": apk and apk[0].stat().st_size}
            elif route == ("GET", "app/apk"):
                apk = latest_apk()
                return self.send_apk(apk[0]) if apk else self.reply(404, {"detail": "No release on the server"})
            elif route == ("GET", "plants"):
                body = plants()
            elif route == ("GET", "alerts") and MODE == "unknown_alerts":
                return self.reply(503, {"detail": "alerts unavailable"})
            elif route == ("GET", "alerts"):
                body = alerts(plant)
            elif route == ("GET", "chart") and MODE == "unknown_alerts" and plant == "plant2":
                return self.reply(503, {"detail": "chart unavailable"})
            elif route == ("GET", "chart"):
                body = chart(plant, day)
            elif route == ("GET", "energy"):
                body = energy(plant, q["start"], q["end"])
            elif route == ("GET", "heatmap"):
                body = heatmap(plant, day)
            elif route == ("GET", "sensors"):
                body = sensors(plant, day)
            elif route == ("GET", "strings"):
                body = strings(plant, day)
            elif route == ("GET", "refetch"):
                body = refetch_status(plant)
            elif route == ("POST", "refetch"):
                body = refetch_start(plant)
            elif route == ("GET", "read"):
                body = reads()
            elif route == ("POST", "read"):
                READS[q["source"]] = datetime.now()
                body = reads()
            elif route in (("POST", "devices"), ("DELETE", "devices")):
                body = {"ok": True}
            else:
                return self.reply(404, {"detail": "Not found"})
        except (KeyError, ValueError):
            return self.reply(400, {"detail": "bad request"})
        self.reply(200, body)

    do_GET = do_POST = do_DELETE = handle_any


if __name__ == "__main__":
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 8765
    print(f"mock server on http://127.0.0.1:{port}  mode={MODE}  login demo/demo", flush=True)
    ThreadingHTTPServer(("127.0.0.1", port), Handler).serve_forever()
