"""Writes the safety sheet of every contract task of a plant as a PDF, and one PDF with all the safety topics,
so the rules can be read and corrected on paper. The rules themselves are changed in the app (Status, Work setup);
run this again afterwards for fresh PDFs.

    python scripts/safety_guide.py plant1 "<folder>"
"""
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))
from dashboard import contract, work_report, work_setup  # noqa: E402

# The contract's section number and kind of a task, as the plan form of the app reads them (logic/Alerts.kt).
PART = {1: "panels", 2: "string_boxes", 3: "inverters", 4: "lv_panels", 5: "transformers", 6: "mv_panels", 7: "cabins",
        8: "cables", 9: "grounds", 10: "cctv", 11: "meteo", 12: "aux", 13: "monitoring"}
KIND = {"ispezione/controllo": "Inspection", "verifica efficienza": "Efficiency check", "monitoraggio": "Monitoring",
        "pulizia": "Cleaning", "termografia": "Thermography", "report": "Report"}


def as_work(task: dict, plant: str) -> dict:
    """The task as a piece of planned work that covers only it."""
    section = re.match(r"\s*(\d+)", task.get("section") or "")
    part = PART.get(int(section.group(1))) if section else None
    kind = KIND.get((task.get("kind") or "").strip().lower())
    return {"title": task["text"], "plant": plant, "kinds": [kind] if kind else [], "on": {part: ""} if part else {},
            "tasks": [task["id"]], "detail": task.get("note") or ""}


def main(plant: str, folder: str) -> None:
    out = Path(folder)
    out.mkdir(parents=True, exist_ok=True)
    setup = work_setup.load()
    tasks = {t["id"]: t for t in contract.load(plant)["tasks"]}
    label = plant.title()
    everything = {"title": "Guida alla sicurezza: tutte le regole", "plant": plant, "kinds": [], "on": {}, "tasks": []}
    (out / "00 - Guida alla sicurezza - tutte le regole.pdf").write_bytes(
        work_report.build_safety(everything, tasks, label, setup, setup["safety"]))
    for task in tasks.values():
        work = as_work(task, plant)
        words = re.sub(r'[\\/:*?"<>|\s]+', " ", task["text"]).strip()[:60].strip()
        (out / f"{task['id']} - {words}.pdf").write_bytes(
            work_report.build_safety(work, tasks, label, setup, work_setup.topics_for(work, setup)))
    print(f"{len(tasks) + 1} PDF files in {out}")


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
