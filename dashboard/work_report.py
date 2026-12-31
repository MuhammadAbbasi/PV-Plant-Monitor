"""The documents of one piece of work: the Word report of finished work, in the layout of the reports sent to the
client, and the PDF safety sheet with its checklists that goes to the technician before the work.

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


def rows(action: dict, tasks: dict, info: dict | None = None) -> list:
    """The label and value lines of the summary table; lines without a value are left out.
    [info]: by equipment name, its serial number, printed after the name."""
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
             ("Pianificato da", action.get("by_name")), ("Componenti", "; ".join(parts)), ("Strumenti", ", ".join(t + (f" (S/N {(info or {})[t]['serial']})" if (info or {}).get(t, {}).get("serial") else "") for t in tools)),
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


def build(action: dict, tasks: dict, plant_label: str, template: Path, photos: Path, author: str = "", info: dict | None = None) -> bytes:
    """The report of finished work."""
    report = action.get("report") or {}
    done = datetime.fromisoformat(action.get("done_at") or datetime.now().isoformat())
    doc = _open(template, "Report di intervento", done, author, plant_label)
    _heading(doc, "REPORT DI INTERVENTO")
    _table(doc, [], rows(action, tasks, info), [5, 11.5])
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


NAVY = "#1F3864"          # the blue of the reports' covers


def build_safety(action: dict, tasks: dict, plant_label: str, setup: dict, topics: list) -> bytes:
    """The PDF sheet the technician gets with the work: what and where, the safety rules and PPE of [topics], the
    equipment, the contract tasks as a checklist and the signatures. [setup] is dashboard/work_setup's. Needs reportlab."""
    from xml.sax.saxutils import escape
    from reportlab.lib import colors
    from reportlab.lib.pagesizes import A4
    from reportlab.lib.styles import ParagraphStyle
    from reportlab.lib.units import cm
    from reportlab.platypus import KeepTogether, Paragraph, SimpleDocTemplate, Spacer, Table, TableStyle

    navy, line = colors.HexColor(NAVY), colors.HexColor("#B4B4B4")
    body = ParagraphStyle("body", fontName="Helvetica", fontSize=9, leading=11.5)
    bold = ParagraphStyle("bold", parent=body, fontName="Helvetica-Bold")
    head = ParagraphStyle("head", parent=bold, fontSize=11, leading=14, textColor=navy, spaceBefore=10, spaceAfter=4, keepWithNext=1)
    when = datetime.fromisoformat(action.get("start") or action.get("created_at") or datetime.now().isoformat())
    title = "Scheda di sicurezza e check-list di intervento"
    width = A4[0] - 4 * cm
    grid = [("GRID", (0, 0), (-1, -1), 0.5, line), ("VALIGN", (0, 0), (-1, -1), "MIDDLE"),
            ("TOPPADDING", (0, 0), (-1, -1), 3), ("BOTTOMPADDING", (0, 0), (-1, -1), 3)]

    def text(value, style=body):
        return Paragraph(escape(str(value or "")), style)

    def box():      # an empty square to tick by hand; drawn, since the standard fonts have no such sign
        return Table([[""]], colWidths=[0.32 * cm], rowHeights=[0.32 * cm], style=[("BOX", (0, 0), (-1, -1), 0.8, colors.black)])

    def table(lines: list, widths: list, header: list | None = None, tall: float | None = None):
        data = ([[text(h, bold) for h in header]] if header else []) + lines
        style = grid + ([("BACKGROUND", (0, 0), (-1, 0), colors.HexColor("#E8ECF3"))] if header else [])
        return Table(data, colWidths=[w * cm for w in widths], rowHeights=tall, repeatRows=1 if header else 0, style=TableStyle(style))

    def ticks(items: list):
        return table([[box(), text(i)] for i in items], [0.9, width / cm - 0.9])

    def section(name: str, *parts):
        return KeepTogether([Paragraph(escape(name), head), *parts])

    story = [
        Paragraph(escape(plant_label), ParagraphStyle("plant", fontName="Helvetica", fontSize=22, leading=26, textColor=navy)),
        Paragraph(escape(title), ParagraphStyle("title", parent=bold, fontSize=13, leading=17, textColor=navy, spaceBefore=4)),
        Paragraph(escape(f"{when.day} {MONTHS[when.month - 1]} {when.year}  -  Redatto da: {setup.get('author') or ''}"),
                  ParagraphStyle("by", parent=body, spaceBefore=3, spaceAfter=10)),
        table([[text(k, bold), text(v)] for k, v in rows(action, tasks)], [4.5, width / cm - 4.5]),
    ]
    if action.get("detail"):
        story.append(section("Descrizione", text(action["detail"])))
    story.append(section("Prima di iniziare", ticks([
        "Ho letto questa scheda e conosco i rischi dell'attività", "I DPI richiesti sono disponibili e in buono stato",
        "L'attrezzatura è controllata e idonea", "La zona di lavoro è delimitata e segnalata",
        "Il responsabile e la sala controllo sono avvisati dell'inizio dei lavori"])))
    story += [section(t["title"], ticks(t["rules"])) for t in topics if t["rules"]]
    dpi = list(dict.fromkeys(d for t in topics for d in t["dpi"]))
    if dpi:
        story.append(section("Dispositivi di protezione individuale", ticks(dpi)))
    ids = action.get("tasks") or []
    tools = list(dict.fromkeys((action.get("tools") or []) + sorted({tasks[i]["tool"] for i in ids if tasks.get(i, {}).get("tool")})))
    if tools:
        def known(tool: str) -> str:           # serial number and until when the calibration holds; said when it is over
            one = (setup.get("equipment_info") or {}).get(tool, {})
            due = one.get("cal_due")
            late = " - SCADUTA" if due and due < when.strftime("%Y-%m-%d") else ""
            return " - ".join(v for v in (f"S/N {one['serial']}" if one.get("serial") else "",
                                          f"taratura valida fino al {datetime.fromisoformat(due).strftime('%d/%m/%Y')}{late}" if due else "") if v)
        story.append(section("Attrezzatura e strumenti", table([[box(), text(t), text(known(t))] for t in tools], [0.9, 7.5, width / cm - 8.4],
                                                               ["", "Strumento", "Matricola e taratura"])))
    if ids:
        story += [Paragraph("Check-list delle attività contrattuali (Allegato 2.1.33)", head),
                  table([[box(), text(i), text(tasks.get(i, {}).get("text")), ""] for i in ids], [0.9, 1.7, 10, width / cm - 12.6],
                        ["", "Task", "Attività", "Note"])]
    if setup.get("emergency"):
        story.append(section("Emergenza", *[text(e) for e in setup["emergency"]]))
    story.append(section("Firme", table(
        [[text("Responsabile dei lavori", bold), text(action.get("by_name")), "", ""],
         [text("Tecnico incaricato", bold), text(action.get("assignee_name")), "", ""], [text("Fine lavori", bold), "", "", ""]],
        [4.3, 4.3, 3.4, width / cm - 12], ["", "Nome", "Data e ora", "Firma"], tall=[None, 1.1 * cm, 1.1 * cm, 1.1 * cm])))

    def page(canvas, doc):
        canvas.setFont("Helvetica", 8)
        canvas.setFillColor(colors.grey)
        canvas.drawString(2 * cm, 1.2 * cm, f"{plant_label} - {title}")
        canvas.drawRightString(A4[0] - 2 * cm, 1.2 * cm, f"Pagina {doc.page}")

    out = io.BytesIO()
    SimpleDocTemplate(out, pagesize=A4, leftMargin=2 * cm, rightMargin=2 * cm, topMargin=1.8 * cm, bottomMargin=2 * cm,
                      title=f"{plant_label} - {title}", author=setup.get("author") or "").build(story, onFirstPage=page, onLaterPages=page)
    return out.getvalue()
