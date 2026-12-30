"""The maintenance contract of a plant: its tasks, how often each is due, and the log of when each was done.

db/contract_<plant>.json is written by scripts/import_contract.py (from the maintenance workbook) and by the closing
reports of the app. A task is due `days` after it was last logged as done.
"""
import json
import threading
from datetime import date, timedelta
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SOON_DAYS = 14
DONE = "Completato"
STATUSES = (DONE, "Parziale / Richiede follow-up", "In attesa", "In corso")
# Allegato 2.1.33, Tabella 2: hours to the first answer from remote, and to being on site.
SLA = {"critical": (1, 2), "high": (2, 4), "medium": (4, 8), "low": (12, 24)}
_lock = threading.Lock()


def path(plant: str) -> Path:
    return ROOT / "db" / f"contract_{plant}.json"


def load(plant: str) -> dict:
    try:
        data = json.loads(path(plant).read_text(encoding="utf-8"))
    except (OSError, ValueError):
        data = {}
    return {"tasks": data.get("tasks") or [], "every_visit": data.get("every_visit") or [], "log": data.get("log") or []}


def state(days, last, today: date) -> tuple:
    """(due date, days left, state). none: not scheduled; daily: checked from remote each day; never: not done yet."""
    if not days:
        return None, None, "none"
    if days <= 1:
        return None, None, "daily"
    if not last:
        return None, None, "never"
    due = date.fromisoformat(last) + timedelta(days=days)
    left = (due - today).days
    return due.isoformat(), left, "late" if left < 0 else "soon" if left <= SOON_DAYS else "ok"


def schedule(plant: str, today: date) -> dict:
    data = load(plant)
    last: dict = {}
    for entry in data["log"]:
        if entry.get("status") == DONE and entry.get("date", "") > last.get(entry.get("task"), ""):
            last[entry["task"]] = entry["date"]
    tasks = []
    for t in data["tasks"]:
        due, left, st = state(t.get("days"), last.get(t["id"]), today)
        tasks.append({**t, "last": last.get(t["id"]), "due": due, "left": left, "state": st})
    return {"plant": plant, "tasks": tasks, "every_visit": data["every_visit"]}


def add_log(plant: str, entries: list) -> None:
    if not entries:
        return
    with _lock:
        data = load(plant)
        data["log"].extend(entries)
        tmp = path(plant).with_suffix(".tmp")
        tmp.write_text(json.dumps(data, ensure_ascii=False, separators=(",", ":")), encoding="utf-8")
        tmp.replace(path(plant))


def drop_log(plant: str, action_id: str) -> None:
    """Takes back what the closing report of that work logged (the work was reopened)."""
    with _lock:
        data = load(plant)
        kept = [e for e in data["log"] if e.get("action") != action_id]
        if len(kept) != len(data["log"]):
            data["log"] = kept
            path(plant).write_text(json.dumps(data, ensure_ascii=False, separators=(",", ":")), encoding="utf-8")
