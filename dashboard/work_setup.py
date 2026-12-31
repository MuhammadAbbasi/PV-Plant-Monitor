"""What an admin sets up for planned work: who signs the documents, the equipment to choose from, the emergency
numbers and the safety topics (rules and PPE), each with the kinds of work and plant parts it applies to.

Kept in db/work_setup.json once an admin saves; until then the defaults below. The defaults are a starting draft
of common practice for PV maintenance, to be checked by the company's safety officer before they are relied on.
"""
import json
from datetime import date, datetime
from pathlib import Path

FILE = Path(__file__).resolve().parent.parent / "db" / "work_setup.json"
MAX_LINES, MAX_LINE, MAX_TOPICS = 40, 300, 30

DEFAULT = {
    "author": "",                    # who the documents are "Redatto da"; set by an admin, kept out of the code
    "equipment": [
        "DJI Matrice 4T (drone termico)", "FLIR termocamera", "HT PV-ISOTEST (isolamento e continuità)",
        "HT I-V600 (curve I-V)", "HT HTA102 fonometro", "HT HTA106 termoigrometro", "Multimetro / pinza amperometrica CAT III 1000 V",
    ],
    "equipment_info": {},            # by equipment name: {"serial": ..., "cal_due": "YYYY-MM-DD" the calibration is valid until}
    "emergency": ["Numero unico di emergenza: 112"],
    "safety": [
        {"key": "general", "title": "Regole generali", "for": [],
         "rules": [
             "Accesso consentito solo a personale autorizzato, formato e informato sui rischi dell'impianto",
             "Riunione prima dell'inizio: attività, rischi, ruoli, vie di fuga e punto di raccolta",
             "Comunicare inizio e fine lavori al responsabile e alla sala controllo",
             "Mai lavorare da soli su parti elettriche o in cabina",
             "Telefono carico e numeri di emergenza a portata di mano",
             "Sospendere i lavori con temporale, vento forte o pioggia",
             "Con temperature elevate: acqua, pause all'ombra, lavori pesanti nelle ore fresche",
             "Cassetta di primo soccorso ed estintore sul mezzo",
             "Velocità ridotta all'interno dell'impianto; mezzi solo sulle strade interne",
         ],
         "dpi": ["Scarpe antinfortunistiche S3", "Elmetto", "Guanti da lavoro", "Indumenti ad alta visibilità", "Occhiali di protezione"]},
        {"key": "electrical_lv", "title": "Lavori elettrici in bassa tensione (lato DC e AC)",
         "for": ["inverters", "strings", "string_boxes", "lv_panels", "cables", "test", "efficiency check", "repair", "replacement"],
         "rules": [
             "Solo personale PES/PAV (CEI 11-27) con incarico per il lavoro",
             "Sezionare, bloccare contro la richiusura (lucchetto e cartello), verificare l'assenza di tensione",
             "Le stringhe restano in tensione con la luce: non scollegare connettori sotto carico, aprire prima il sezionatore DC",
             "Strumenti di misura idonei (CAT III 1000 V o superiore) e verificati prima dell'uso",
             "Delimitare e segnalare la zona di lavoro",
             "Nessun lavoro su parti elettriche con pioggia o forte umidità",
         ],
         "dpi": ["Guanti isolanti classe 0 (1000 V) con sovraguanti", "Visiera per arco elettrico", "Attrezzi isolati 1000 V",
                 "Tappeto isolante", "Indumenti ignifughi / arc flash"]},
        {"key": "mv", "title": "Cabine, trasformatori e media tensione", "for": ["cabins", "transformers", "mv_panels"],
         "rules": [
             "Solo personale PES abilitato alla media tensione, mai da soli",
             "Piano di lavoro e consegna dell'impianto prima di ogni intervento",
             "Manovre secondo la sequenza prevista, rispettando interblocchi e chiavi",
             "Verificare l'assenza di tensione con rivelatore MT, poi mettere a terra e in cortocircuito",
             "Rispettare le distanze di sicurezza dalle parti attive",
             "Tenere la cabina chiusa a chiave e libera da materiali",
         ],
         "dpi": ["Guanti isolanti di classe adeguata alla tensione", "Elmetto con visiera per arco elettrico", "Tuta arc flash",
                 "Pedana isolante", "Fioretto di manovra", "Rivelatore di tensione MT", "Dispositivi di messa a terra e in cortocircuito"]},
        {"key": "trackers", "title": "Tracker", "for": ["trackers"],
         "rules": [
             "Portare i tracker interessati in manuale nella posizione concordata e avvisare la sala controllo",
             "Non sostare sotto o accanto a una fila in movimento: rischio di schiacciamento",
             "Togliere alimentazione e bloccare il tracker prima di intervenire su motore o trasmissione",
             "Riportare in automatico a fine lavoro e verificare l'allineamento",
         ],
         "dpi": []},
        {"key": "mowing", "title": "Sfalcio e manutenzione del verde", "for": ["mowing", "grounds"],
         "rules": [
             "Controllare l'area prima di iniziare: pietre, cavi, pozzetti, tubazioni",
             "Mantenere almeno 15 m da altre persone durante il taglio",
             "Attenzione a cavi, strutture e moduli; tracker nella posizione concordata",
             "Rifornimento a motore spento e freddo, lontano dalla vegetazione secca; estintore a portata di mano",
             "Nella stagione secca valutare il rischio di incendio prima di iniziare",
         ],
         "dpi": ["Visiera o occhiali", "Otoprotettori", "Guanti antivibrazione", "Gambali o pantaloni antitaglio"]},
        {"key": "cleaning", "title": "Pulizia e lavaggio", "for": ["cleaning"],
         "rules": [
             "Lavare i moduli nelle ore fresche, mai a moduli caldi (shock termico)",
             "Acqua demineralizzata e pressione limitata; nessun detergente aggressivo",
             "Non camminare né appoggiarsi sui moduli",
             "Non dirigere il getto su connettori, quadri, inverter e sensori",
             "Attenzione al rischio di scivolamento su terreno bagnato",
         ],
         "dpi": ["Guanti impermeabili", "Stivali antiscivolo"]},
        {"key": "thermography", "title": "Termografia e drone", "for": ["thermography"],
         "rules": [
             "Eseguire con irraggiamento adeguato (indicativamente oltre 600 W/m²) e impianto in produzione",
             "Quadri aperti in tensione: solo personale PES, a distanza di sicurezza, senza toccare",
             "Drone: pilota abilitato, operatore registrato e assicurazione in corso di validità",
             "Controlli prima del volo: batterie, eliche, GPS, limiti di vento, area sgombra",
             "Volo a vista, senza sorvolo di persone; batterie trasportate e ricaricate in sicurezza",
         ],
         "dpi": []},
        {"key": "height", "title": "Lavori in quota", "for": ["structures", "cctv", "meteo"],
         "rules": [
             "Usare scale conformi e ben appoggiate, tre punti di contatto",
             "Oltre 2 m: imbracatura e punto di ancoraggio, oppure piattaforma di lavoro",
             "Non salire sulle strutture dei moduli",
         ],
         "dpi": ["Imbracatura anticaduta (oltre 2 m)"]},
    ],
}


def load() -> dict:
    try:
        return {**DEFAULT, **json.loads(FILE.read_text(encoding="utf-8"))}
    except (OSError, ValueError):
        return DEFAULT


def _lines(value) -> list:
    if not isinstance(value, list):
        raise ValueError("a list is needed")
    return [str(v).strip()[:MAX_LINE] for v in value if str(v).strip()][:MAX_LINES]


def clean(raw) -> dict:
    """What an admin sent, cut to size; ValueError when it is not a setup."""
    if not isinstance(raw, dict) or not isinstance(raw.get("safety"), list):
        raise ValueError("not a setup")
    topics = []
    for t in raw["safety"][:MAX_TOPICS]:
        if not isinstance(t, dict) or not str(t.get("title") or "").strip():
            raise ValueError("a topic needs a title")
        topics.append({"key": str(t.get("key") or t["title"]).strip()[:40], "title": str(t["title"]).strip()[:120],
                       "for": [v.lower() for v in _lines(t.get("for") or [])], "rules": _lines(t.get("rules") or []),
                       "dpi": _lines(t.get("dpi") or [])})
    equipment = _lines(raw.get("equipment") or [])
    # An app from before serial numbers sends none: what is known about the equipment it kept stays.
    given = raw["equipment_info"] if isinstance(raw.get("equipment_info"), dict) else load()["equipment_info"]
    info = {}
    for name in equipment:
        one = given.get(name) if isinstance(given.get(name), dict) else {}
        due = str(one.get("cal_due") or "").strip()
        if due:
            date.fromisoformat(due)             # ValueError when it is not a date
        if due or str(one.get("serial") or "").strip():
            info[name] = {"serial": str(one.get("serial") or "").strip()[:60], "cal_due": due}
    return {"author": str(raw.get("author") or "").strip()[:80], "equipment": equipment, "equipment_info": info,
            "emergency": _lines(raw.get("emergency") or []), "safety": topics}


def save(raw) -> dict:
    setup = clean(raw)
    FILE.write_text(json.dumps(setup, ensure_ascii=False, indent=1), encoding="utf-8")
    return setup


def topics_for(action: dict, setup: dict) -> list:
    """The safety topics that apply to this work: those for every work, and those naming one of its kinds or parts."""
    marks = {k.lower() for k in action.get("kinds") or []} | set(action.get("on") or {})
    if action.get("trackers"):
        marks.add("trackers")
    return [t for t in setup["safety"] if not t["for"] or marks & set(t["for"])]


def window(action: dict):
    """(start, end) of the time planned work holds its equipment: to its end, or to the end of the day it starts.
    None for work without a time, and for finished work."""
    start = action.get("start")
    if not start or action.get("done_at"):
        return None
    return start, action.get("end") or start[:10] + "T23:59"


def bookings(actions: list) -> dict:
    """By equipment name, the planned work that holds it, soonest first."""
    held: dict = {}
    for a in sorted((a for a in actions if window(a)), key=lambda a: a["start"]):
        start, end = window(a)
        for tool in a.get("tools") or []:
            held.setdefault(tool, []).append({"id": a.get("id"), "title": a.get("title"), "start": start, "end": end,
                                              "who": a.get("assignee_name")})
    return held


def clash(tools: list, start, end, actions: list):
    """Why this equipment cannot be taken for start..end: the first booking that overlaps, in words. None when free."""
    mine = window({"start": start, "end": end})
    if not mine:
        return None
    held = bookings(actions)
    for tool in tools:
        for b in held.get(tool, []):
            if mine[0] < b["end"] and b["start"] < mine[1]:
                span = " to ".join(datetime.fromisoformat(v).strftime("%d/%m %H:%M") for v in (b["start"], b["end"]))
                return f"{tool} is booked {span} for \"{b['title']}\""
    return None
