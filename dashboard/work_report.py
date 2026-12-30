"""The Word report of one finished piece of work, in the layout of the reports sent to the client.

It starts from db/report_template_<plant>.docx when that exists (a copy of an official report: cover, plant overview and
specifications are kept, its own data table is dropped) and from an empty document otherwise. Needs python-docx.
"""
import io
import sys
from datetime import datetime
from pathlib import Path

# python-docx and lxml sit in pylibs/ for a machine whose Python does not have them (site-packages wins when it does)
sys.path.append(str(Path(__file__).resolve().parent.parent / "pylibs"))

MONTHS = ("gennaio", "febbraio", "marzo", "aprile", "maggio", "giugno", "luglio", "agosto", "settembre", "ottobre",
          "novembre", "dicembre")
TYPES = {"ordinary": "Ordinaria", "extraordinary": "Straordinaria"}
ORIGINS = {"preventive": "Preventiva", "predictive": "Predittiva", "fault": "Correttiva (guasto)"}
PRIORITIES = {"critical": "Critica", "high": "Alta", "medium": "Media", "low": "Bassa"}
# The plant parts work can be on, after the sections of the contract's task table.
PARTS = {"panels": "Moduli", "strings": "Stringhe", "structures": "Strutture", "string_boxes": "Scatole di giunzione",
         "inverters": "Inverter", "lv_panels": "Quadri BT", "transformers": "Trasformatori BT/MT", "mv_panels": "Quadri MT",
         "cabins": "Cabine", "cables": "Cavi", "grounds": "Strade, recinzione, verde", "cctv": "TVCC e sicurezza",
         "meteo": "Stazione meteo", "meters": "Contatori", "aux": "Ausiliari e IT", "monitoring": "Sistema di monitoraggio"}


def _clock(iso) -> str:
    return datetime.fromisoformat(iso).strftime("%d/%m/%Y %H:%M") if iso else ""


def _hours(start, end) -> str:
    minutes = int((datetime.fromisoformat(end) - datetime.fromisoformat(start)).total_seconds() // 60)
    return f"{minutes // 60} h {minutes % 60:02d} min"


def rows(action: dict, tasks: dict) -> list:
    """The label and value lines of the summary table; lines without a value are left out."""
    report = action.get("report") or {}
    on = action.get("on") or {}
    parts = [f"Tracker {action['trackers'][0]}-{action['trackers'][1]}"] if action.get("trackers") else []
    parts += [PARTS.get(key, key) + (f": {which}" if which else "") for key, which in on.items()]
    tools = sorted({tasks[t["id"]]["tool"] for t in report.get("tasks") or [] if tasks.get(t["id"], {}).get("tool")})
    down = ""
    if report.get("down_from") and report.get("down_to"):
        down = f"dal {_clock(report['down_from'])} al {_clock(report['down_to'])} ({_hours(report['down_from'], report['down_to'])})"
        down += f" - {report['down_what']}" if report.get("down_what") else ""
    cost = ""
    if report.get("cost") is not None:
        cost = f"{report['cost']:.2f} EUR - " + ("extra contratto" if report.get("cost_extra") else "incluse nel contratto")
    sla = ""
    if action.get("priority"):
        sla = f"{PRIORITIES.get(action['priority'], action['priority'])} - in sito entro {_clock(action.get('site_by'))}"
    planned = " - ".join(_clock(v) for v in (action.get("start"), action.get("end")) if v)
    lines = [("Attività", action.get("title")), ("Tipo di lavoro", ", ".join(action.get("kinds") or [])),
             ("Programmato", planned), ("Concluso", _clock(action.get("done_at"))),
             ("Tipo di manutenzione", TYPES.get(report.get("type"))), ("Origine", ORIGINS.get(report.get("origin"))),
             ("Priorità contrattuale", sla), ("Eseguito da", report.get("who")), ("Assegnato a", action.get("assignee_name")),
             ("Pianificato da", action.get("by_name")), ("Componenti", "; ".join(parts)), ("Strumenti", ", ".join(tools)),
             ("Fuori servizio", down), ("Spese", cost)]
    return [(k, str(v)) for k, v in lines if v]


def _borders(table) -> None:
    from docx.oxml import parse_xml
    from docx.oxml.ns import nsdecls
    edges = "".join(f'<w:{e} w:val="single" w:sz="4" w:space="0" w:color="BFBFBF"/>' for e in ("top", "left", "bottom", "right", "insideH", "insideV"))
    table._tbl.tblPr.append(parse_xml(f"<w:tblBorders {nsdecls('w')}>{edges}</w:tblBorders>"))


def _set(paragraph, text: str) -> None:
    """New words, the look of the first run kept."""
    if not paragraph.runs:
        paragraph.add_run(text)
        return
    paragraph.runs[0].text = text
    for run in paragraph.runs[1:]:
        run.text = ""


def build(action: dict, tasks: dict, plant_label: str, template: Path, photos: Path) -> bytes:
    import docx
    from docx.shared import Cm, Pt

    report = action.get("report") or {}
    done = datetime.fromisoformat(action.get("done_at") or datetime.now().isoformat())
    doc = docx.Document(str(template)) if template.is_file() else docx.Document()
    if template.is_file():
        for table in doc.tables:                 # ponytail: the template is a humidity report; its data table goes
            if table.rows and table.rows[0].cells[0].text.strip().upper().startswith("REPORT UMIDIT"):
                table._element.getparent().remove(table._element)
        cover = [p for p in doc.paragraphs[:30] if p.text.strip()]
        if len(cover) >= 3:
            _set(cover[1], "Report di intervento")
            _set(cover[2], f"{done.day} {MONTHS[done.month - 1]} {done.year}")
        for p in cover:
            if p.text.lower().startswith("redatto da"):
                _set(p, f"Redatto da: {(report.get('by') or '').upper()}")
            elif p.text.lower().startswith("data:"):
                _set(p, f"Data: {done.strftime('%d/%m/%Y')}")
    else:
        doc.add_heading(f"{plant_label} - Report di intervento", 0)

    def heading(text: str) -> None:
        run = doc.add_paragraph().add_run(text)
        run.bold, run.font.size = True, Pt(12)

    def table(header: list, lines: list, widths: list) -> None:
        t = doc.add_table(rows=0, cols=len(widths))
        _borders(t)
        for i, values in enumerate(([header] if header else []) + lines):
            cells = t.add_row().cells
            for cell, value, width in zip(cells, values, widths):
                cell.width = Cm(width)
                cell.text = str(value)
                for run in cell.paragraphs[0].runs:
                    run.font.size = Pt(9)
                    run.bold = (bool(header) and i == 0) or (not header and cell is cells[0])
        doc.add_paragraph()

    heading("REPORT DI INTERVENTO")
    table([], rows(action, tasks), [5, 11.5])
    for title, words in (("Descrizione", action.get("detail")), ("Rilievi e azioni eseguite", report.get("found")),
                         ("Analisi delle cause e azioni preventive", report.get("cause"))):
        if words:
            heading(title)
            doc.add_paragraph(words)
    if report.get("tasks"):
        heading("Attività contrattuali (Allegato 2.1.33)")
        table(["Task", "Attività", "Freq.", "Stato", "Note"],
              [[t["id"], tasks.get(t["id"], {}).get("text", ""), tasks.get(t["id"], {}).get("freq", ""), t["status"], t.get("note", "")]
               for t in report["tasks"]], [1.6, 7.4, 1.2, 2.6, 3.7])
    shots = [c for c in action.get("comments") or [] if c.get("photo") and (photos / c["photo"]).is_file()]
    if shots:
        heading("Documentazione fotografica")
        for c in shots:
            doc.add_picture(str(photos / c["photo"]), width=Cm(12))
            doc.add_paragraph(" - ".join(v for v in (_clock(c.get("at")), c.get("name"), c.get("text")) if v))
    notes = [c for c in action.get("comments") or [] if not c.get("photo") and c.get("text")]
    if notes:
        heading("Note")
        for c in notes:
            doc.add_paragraph(f"{_clock(c.get('at'))} - {c.get('name')}: {c['text']}")
    out = io.BytesIO()
    doc.save(out)
    return out.getvalue()
