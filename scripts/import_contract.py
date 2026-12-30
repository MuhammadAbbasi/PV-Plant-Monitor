"""Reads the maintenance workbook into db/contract_<plant>.json, which the app shows as the contract schedule.
Usage: python scripts/import_contract.py <PV_Plant_Maintenance.xlsx> <plant>

Sheets read: Task_Master (the tasks), Maintenance_Log (when each was done), Lists (the tasks of every site visit).
Entries the app logged itself are kept when the workbook is read again. The last line printed says whether the
dates worked out from the log agree with the workbook's own "Last Done Date" column.
"""
import json
import sys
import warnings
from datetime import date, datetime
from pathlib import Path

import openpyxl

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
from dashboard import contract  # noqa: E402


def text(value) -> str:
    return str(value).strip() if value is not None else ""


def day(value) -> str:
    return value.date().isoformat() if isinstance(value, datetime) else value.isoformat() if isinstance(value, date) else ""


def read(book) -> tuple:
    tasks, sheet_last, section = [], {}, ""
    for row in book["Task_Master"].iter_rows(min_row=5, values_only=True):
        task_id = text(row[0])
        if not task_id.startswith("TSK-"):
            continue
        section = text(row[1]) or section
        tasks.append({"id": task_id, "section": section, "text": text(row[2]), "note": text(row[3]), "level": text(row[4]),
                      "kind": text(row[5]), "tool": text(row[6]), "freq": text(row[7]),
                      "days": int(row[8]) if isinstance(row[8], (int, float)) else None, "company": text(row[9]),
                      "ref": text(row[15])})
        if day(row[11]):
            sheet_last[task_id] = day(row[11])
    known = {t["id"] for t in tasks}
    log = [{"date": day(r[1]), "task": text(r[2]), "company": text(r[5]), "who": text(r[6]), "status": text(r[7]),
            "found": text(r[8]), "part": text(r[9]), "ref": text(r[10])}
           for r in book["Maintenance_Log"].iter_rows(min_row=4, values_only=True) if day(r[1]) and text(r[2]) in known]
    column = [text(c.value) for c in book["Lists"]["A"]]
    start = next((i for i, v in enumerate(column) if v.lower().startswith("task ogni volta")), None)
    every = []
    for v in column[start + 1:] if start is not None else []:
        if not v.startswith("TSK-"):
            break
        every.append(v)
    return tasks, log, every, sheet_last


if __name__ == "__main__":
    workbook, plant = sys.argv[1], sys.argv[2]
    warnings.simplefilter("ignore")
    tasks, log, every, sheet_last = read(openpyxl.load_workbook(workbook, data_only=True))
    own = [e for e in contract.load(plant)["log"] if e.get("action")]
    contract.path(plant).write_text(
        json.dumps({"tasks": tasks, "every_visit": every, "log": log + own}, ensure_ascii=False, separators=(",", ":")), encoding="utf-8")
    got = {t["id"]: t["last"] for t in contract.schedule(plant, date.today())["tasks"] if t["last"]}
    wrong = {k: (sheet_last.get(k), got.get(k)) for k in set(sheet_last) | set(got) if sheet_last.get(k) != got.get(k)}
    print(f"{len(tasks)} tasks, {len(log)} log entries, {len(every)} every-visit tasks, {len(own)} from the app kept")
    print("last-done dates agree with the workbook" if not wrong else f"DIFFERENT from the workbook (sheet, log): {wrong}")
