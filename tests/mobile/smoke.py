"""Checks the deployed /api/mobile routes against the contract.

    GET_USER=... GET_PASS=... python tests/mobile/smoke.py <base_url> [--mock] [--lan]

--mock: for tests/mobile/mock_server.py, which has no settings/login routes and no 400 for an unknown plant.
--lan: run from the server's own network, where clients need no login (skips the 401 check).
The last check locks this client's IP out of the login for 5 minutes.
"""
import base64
import json
import os
import re
import sys
import urllib.error
import urllib.request
from datetime import date, datetime, timedelta

PLANTS = ("plant1", "plant2")
SECRET = re.compile(r"^\d{6,}:[A-Za-z0-9_-]{30,}$")
ALERT_KEYS = {"id", "plant", "origin", "inverter", "type", "severity", "trip_time", "recovery_time", "message"}
RANK = {"red": 0, "yellow": 1, "grey": 2}


def call(path, method="GET", body=None, auth=True):
    """(status, parsed JSON or None)"""
    headers = {"User-Agent": "pv-monitor-smoke", "Content-Type": "application/json"}
    if auth:
        pair = f"{os.environ['GET_USER']}:{os.environ['GET_PASS']}"
        headers["Authorization"] = "Basic " + base64.b64encode(pair.encode()).decode()
    data = None if body is None else json.dumps(body).encode()
    try:
        with urllib.request.urlopen(urllib.request.Request(BASE + path, data, headers, method=method), timeout=90) as r:
            status, raw = r.status, r.read()
    except urllib.error.HTTPError as e:
        with e:
            status, raw = e.code, e.read()
    try:
        return status, json.loads(raw)
    except ValueError:
        return status, None


def get(path):
    status, body = call("/api/mobile" + path)
    assert status == 200, f"{path}: HTTP {status}"
    assert body.get("generated_at"), f"{path}: no generated_at"
    return body


def is_int(x):
    return isinstance(x, int) and not isinstance(x, bool)


def strings(node):
    if isinstance(node, str):
        yield node
    elif isinstance(node, (dict, list)):
        for child in (node.values() if isinstance(node, dict) else node):
            yield from strings(child)


def check_auth_required():
    if "--lan" in sys.argv:
        print("note: 401 check skipped, clients on the server's own LAN bypass the login")
        return
    status = call("/api/mobile/plants", auth=False)[0]
    assert status == 401, f"/plants without credentials: HTTP {status} (on the server's own LAN use --lan)"


def check_plants():
    plants = get("/plants")["plants"]
    assert [p["id"] for p in plants] == list(PLANTS)
    for p in plants:
        assert p["state"] in ("ok", "stale", "night", "nodata"), p["state"]
        assert p["source"] in ("vcom", "logger", "none"), p["source"]
        assert p["age_s"] is None or is_int(p["age_s"]), "age_s must be an integer"
        assert p["inverters_online"] is None or is_int(p["inverters_online"])
        assert is_int(p["inverters_total"])
        if p["age_s"] is None or p["age_s"] > 2700 or p["power_kw"] is None:
            assert p["state"] != "ok", f"{p['id']}: missing or old data shown as ok"
        assert (p["logger_since"] is not None) == (p["source"] == "logger")


def check_alerts():
    everything = get("/alerts")
    for a in everything["active"] + everything["history"]:
        assert set(a) == ALERT_KEYS, set(a) ^ ALERT_KEYS
        assert a["severity"] in RANK and a["plant"] in PLANTS
    ranks = [RANK[a["severity"]] for a in everything["active"]]
    assert ranks == sorted(ranks), "active alerts not ordered red, yellow, grey"
    assert len(everything["history"]) <= 100
    for plant in PLANTS:
        only = get(f"/alerts?plant={plant}")
        assert all(a["plant"] == plant for a in only["active"] + only["history"])
        ids = [a["id"] for a in everything["active"] if a["plant"] == plant and a["id"]]
        assert len(ids) == len(set(ids)), f"{plant}: an active alert is listed twice"


def check_plant(plant):
    today = date.today()
    c = get(f"/chart?plant={plant}&date={today}")
    assert len(c["time"]) == len(c["power_kw"]) == len(c["poa_wm2"]) == len(c["source"]) == 288
    assert set(c["source"]) <= set("vl-"), set(c["source"])
    assert all(kw is None for kw, s in zip(c["power_kw"], c["source"]) if s == "-")

    c = get(f"/chart?plant={plant}&date=2099-01-01")
    assert c["power_kw"] == [None] * 288 and c["state"] == "nodata"

    first = today - timedelta(days=6)
    e = get(f"/energy?plant={plant}&start={first}&end={today}")
    assert [d["date"] for d in e["days"]] == [str(first + timedelta(days=i)) for i in range(7)]

    s = get(f"/sensors?plant={plant}&date={today}")
    assert len(s["time"]) == 288
    for series in s["series"]:
        assert len(series["values"]) == 288 and series["unit"] in ("W/m²", "°C"), series["name"]


def minutes(hhmm):
    return int(hhmm[:2]) * 60 + int(hhmm[3:])


def check_heatmap(plant):
    for day in (date.today() - timedelta(days=1), date.today()):
        h, c = get(f"/heatmap?plant={plant}&date={day}"), get(f"/chart?plant={plant}&date={day}")
        ids = [i["id"] for i in h["inverters"]]
        assert ids and set(ids) == set(h["kw"]) == set(h["source"])
        assert all(i["kwp"] > 0 for i in h["inverters"])
        for i in ids:
            assert len(h["kw"][i]) == len(h["source"][i]) == len(h["time"]), i
            assert set(h["source"][i]) <= set("vl-"), i
            if "--mock" not in sys.argv:        # the mock has 13:00-13:30 as "-" but with a value
                assert all((kw is None) == (s == "-") for kw, s in zip(h["kw"][i], h["source"][i])), i
        if day != date.today() and any(c["power_kw"]):
            assert h["time"], f"{plant} {day}: the chart has power but the heatmap is empty"
        assert (h["state"] == "nodata") == (not h["time"])
        producing = any(kw for i in ids for kw in h["kw"][i])       # else a full outage: whole daylight window
        for edge in (0, -1) if producing else ():
            assert any(h["kw"][i][edge] is not None for i in ids), "empty slot at the edge of the grid"
        if h["time"]:
            assert minutes(h["time"][0]) >= minutes(c["sunrise"]) - 95, h["time"][0]
            assert minutes(h["time"][-1]) <= minutes(c["sunset"]) + 95, h["time"][-1]
    h = get(f"/heatmap?plant={plant}&date=2099-01-01")
    assert h["time"] == [] and h["state"] == "nodata"


def check_refetch(plant):
    """Status only: POST /refetch would start a real extraction."""
    r = get(f"/refetch?plant={plant}")
    assert isinstance(r["is_extracting"], bool)
    assert r["last_sync"] is None or datetime.fromisoformat(r["last_sync"])


def check_bad_input():
    for path in ("/chart?plant=nope", "/energy?plant=plant1", "/alerts?plant=nope", "/chart?plant=plant1&date=2026-13-45",
                 "/energy?plant=plant1&start=2026-01-01&end=2026-12-31", "/heatmap?plant=nope",
                 "/heatmap?plant=plant1&date=2026-13-45", "/refetch?plant=nope"):
        assert call("/api/mobile" + path)[0] == 400, path
    assert call("/api/mobile/devices", "POST", {"token": ""})[0] == 400


def check_settings_masked():
    status, settings = call("/api/settings")
    assert status == 200, f"/api/settings: HTTP {status}"
    assert not any(SECRET.match(s) for s in strings(settings)), "/api/settings exposes a bot token"


def check_lockout():
    wrong = {"username": "smoke-test", "password": "deliberately-wrong"}
    codes = [call("/api/auth/login", "POST", wrong, auth=False)[0] for _ in range(6)]
    print("note: this client's IP is now locked out of the login for 5 minutes")
    assert codes[-1] == 429, codes


if __name__ == "__main__":
    BASE = sys.argv[1].rstrip("/")
    check_auth_required()
    check_plants()
    check_alerts()
    for plant_id in PLANTS:
        check_plant(plant_id)
        check_heatmap(plant_id)
        check_refetch(plant_id)
    if "--mock" in sys.argv:
        print("mock server: input, settings and lockout checks skipped")
    else:
        check_bad_input()
        check_settings_masked()
        check_lockout()             # must stay last
    print("OK")
