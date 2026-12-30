"""The Word documents of one piece of work, in the layout of the reports sent to the client: the report of finished
work, and the safety sheet with its checklists that goes to the technician before the work.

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
# The plan form's kinds of work; a kind in the person's own words is printed as written.
KINDS = {"inspection": "Ispezione", "cleaning": "Pulizia", "thermography": "Termografia", "efficiency check": "Verifica efficienza",
         "test": "Prova", "mowing": "Sfalcio", "repair": "Riparazione", "replacement": "Sostituzione", "monitoring": "Monitoraggio",
         "report": "Report"}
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
    ids = [t["id"] for t in report.get("tasks") or []] or action.get("tasks") or []
    # the equipment chosen when planning, then what the contract asks for the tasks
    tools = list(dict.fromkeys((action.get("tools") or []) + sorted({tasks[i]["tool"] for i in ids if tasks.get(i, {}).get("tool")})))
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
    lines = [("Attività", action.get("title")), ("Tipo di lavoro", ", ".join(KINDS.get(k.lower(), k) for k in action.get("kinds") or [])),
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


def _open(template: Path, title: str, when: datetime, author: str, plant_label: str):
    """The document with its cover: the template's when there is one, a plain heading otherwise."""
    import docx

    doc = docx.Document(str(template)) if template.is_file() else docx.Document()
    if not template.is_file():
        doc.add_heading(f"{plant_label} - {title}", 0)
        return doc
    for table in doc.tables:                 # ponytail: the template is a humidity report; its data table goes
        if table.rows and table.rows[0].cells[0].text.strip().upper().startswith("REPORT UMIDIT"):
            table._element.getparent().remove(table._element)
    cover = [p for p in doc.paragraphs[:30] if p.text.strip()]
    if len(cover) >= 3:
        _set(cover[1], title)
        _set(cover[2], f"{when.day} {MONTHS[when.month - 1]} {when.year}")
    for p in cover:
        if p.text.lower().startswith("redatto da"):
            _set(p, f"Redatto da: {author}")
        elif p.text.lower().startswith("data:"):
            _set(p, f"Data: {when.strftime('%d/%m/%Y')}")
    return doc


def _heading(doc, text: str) -> None:
    from docx.shared import Pt
    paragraph = doc.add_paragraph()
    paragraph.paragraph_format.keep_with_next = True
    run = paragraph.add_run(text)
    run.bold, run.font.size = True, Pt(12)


def _table(doc, header: list, lines: list, widths: list) -> None:
    from docx.shared import Cm, Pt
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


def _photos(doc, shots: list, folder: Path) -> None:
    """Two photos a row, each in a frame of the same size with its number and caption under it."""
    from docx.enum.table import WD_TABLE_ALIGNMENT
    from docx.enum.text import WD_ALIGN_PARAGRAPH
    from docx.oxml import parse_xml
    from docx.oxml.ns import nsdecls
    from docx.shared import Cm, Pt

    wide, high = Cm(7.8), Cm(5.85)           # 4:3, what a phone takes; an upright photo is fitted to the height
    grid = doc.add_table(rows=0, cols=2)
    grid.alignment = WD_TABLE_ALIGNMENT.CENTER
    for start in range(0, len(shots), 2):
        row = grid.add_row()
        row._tr.get_or_add_trPr().append(parse_xml(f"<w:cantSplit {nsdecls('w')}/>"))      # photo and caption stay on one page
        for cell, (number, c) in zip(row.cells, enumerate(shots[start:start + 2], start + 1)):
            cell.width = Cm(8.25)
            frame = cell.paragraphs[0]
            frame.alignment = WD_ALIGN_PARAGRAPH.CENTER
            picture = frame.add_run().add_picture(str(folder / c["photo"]), width=wide)
            if picture.height > high:
                picture.width, picture.height = int(picture.width * high / picture.height), high
            caption = cell.add_paragraph()
            caption.alignment = WD_ALIGN_PARAGRAPH.CENTER
            caption.paragraph_format.space_after = Pt(10)
            title = caption.add_run(f"Foto {number}")
            title.bold, title.font.size = True, Pt(8)
            words = " - ".join(v for v in (_clock(c.get("at")), c.get("name"), c.get("text")) if v)
            if words:
                rest = caption.add_run(f" - {words}")
                rest.font.size = Pt(8)
    doc.add_paragraph()


def _bytes(doc) -> bytes:
    out = io.BytesIO()
    doc.save(out)
    return out.getvalue()


def build(action: dict, tasks: dict, plant_label: str, template: Path, photos: Path, author: str = "") -> bytes:
    """The report of finished work."""
    report = action.get("report") or {}
    done = datetime.fromisoformat(action.get("done_at") or datetime.now().isoformat())
    doc = _open(template, "Report di intervento", done, author, plant_label)
    _heading(doc, "REPORT DI INTERVENTO")
    _table(doc, [], rows(action, tasks), [5, 11.5])
    for title, words in (("Descrizione", action.get("detail")), ("Rilievi e azioni eseguite", report.get("found")),
                         ("Analisi delle cause e azioni preventive", report.get("cause"))):
        if words:
            _heading(doc, title)
            doc.add_paragraph(words)
    if report.get("tasks"):
        _heading(doc, "Attività contrattuali (Allegato 2.1.33)")
        _table(doc, ["Task", "Attività", "Freq.", "Stato", "Note"],
               [[t["id"], tasks.get(t["id"], {}).get("text", ""), tasks.get(t["id"], {}).get("freq", ""), t["status"], t.get("note", "")]
                for t in report["tasks"]], [1.6, 7.4, 1.2, 2.6, 3.7])
    shots = [c for c in action.get("comments") or [] if c.get("photo") and (photos / c["photo"]).is_file()]
    if shots:
        _heading(doc, "Documentazione fotografica")
        _photos(doc, shots, photos)
    notes = [c for c in action.get("comments") or [] if not c.get("photo") and c.get("text")]
    if notes:
        _heading(doc, "Note")
        for c in notes:
            doc.add_paragraph(f"{_clock(c.get('at'))} - {c.get('name')}: {c['text']}")
    return _bytes(doc)


BOX = "\u2610"      # an empty box to tick by hand


def build_safety(action: dict, tasks: dict, plant_label: str, template: Path, setup: dict, topics: list) -> bytes:
    """The sheet the technician gets with the work: what and where, the safety rules and PPE of [topics], the equipment,
    the contract tasks as a checklist and the signatures. [setup] is dashboard/work_setup's."""
    when = datetime.fromisoformat(action.get("start") or action.get("created_at") or datetime.now().isoformat())
    doc = _open(template, "Scheda di sicurezza e check-list di intervento", when, setup.get("author") or "", plant_label)
    _heading(doc, "SCHEDA DI SICUREZZA E CHECK-LIST DI INTERVENTO")
    _table(doc, [], rows(action, tasks), [5, 11.5])
    if action.get("detail"):
        _heading(doc, "Descrizione")
        doc.add_paragraph(action["detail"])
    _heading(doc, "Prima di iniziare")
    _table(doc, ["", "Controllo"], [[BOX, line] for line in (
        "Ho letto questa scheda e conosco i rischi dell'attività", "I DPI richiesti sono disponibili e in buono stato",
        "L'attrezzatura è controllata e idonea", "La zona di lavoro è delimitata e segnalata",
        "Il responsabile e la sala controllo sono avvisati dell'inizio dei lavori")], [1, 15.5])
    for topic in topics:
        if topic["rules"]:
            _heading(doc, topic["title"])
            _table(doc, [], [[BOX, rule] for rule in topic["rules"]], [1, 15.5])
    dpi = list(dict.fromkeys(d for topic in topics for d in topic["dpi"]))
    if dpi:
        _heading(doc, "Dispositivi di protezione individuale")
        _table(doc, [], [[BOX, d] for d in dpi], [1, 15.5])
    ids = action.get("tasks") or []
    tools = list(dict.fromkeys((action.get("tools") or []) + sorted({tasks[i]["tool"] for i in ids if tasks.get(i, {}).get("tool")})))
    if tools:
        _heading(doc, "Attrezzatura e strumenti")
        _table(doc, ["", "Strumento", "Matricola / note"], [[BOX, t, ""] for t in tools], [1, 9, 6.5])
    if ids:
        _heading(doc, "Check-list delle attività contrattuali (Allegato 2.1.33)")
        _table(doc, ["", "Task", "Attività", "Note"], [[BOX, i, tasks.get(i, {}).get("text", ""), ""] for i in ids], [1, 1.6, 9.4, 4.5])
    if setup.get("emergency"):
        _heading(doc, "Emergenza")
        for line in setup["emergency"]:
            doc.add_paragraph(line)
    _heading(doc, "Firme")
    _table(doc, ["", "Nome", "Data e ora", "Firma"],
           [["Responsabile dei lavori", action.get("by_name") or "", "", ""], ["Tecnico incaricato", action.get("assignee_name") or "", "", ""],
            ["Fine lavori", "", "", ""]], [4.5, 4.5, 3.5, 4])
    return _bytes(doc)
