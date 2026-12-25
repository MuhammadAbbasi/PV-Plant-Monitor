/* remote_commands.js — commands to the plant PC (two-way MQTT, /api/remote/*)
 * Buttons "Tracker" / "Logger" in the VCOM card, and the "Correzione dati" panel:
 * send a saved tracker slot again, send Logger4000 readings again, download a SCADA day again.
 * The plant PC agent reports every step; this page polls /api/remote/status. */
(function () {
  const PENDING = ["sent", "accepted", "running"];
  const STATUS_TXT = {
    sent: "inviato", accepted: "ricevuto", running: "in corso", done: "fatto",
    failed: "errore", rejected: "rifiutato", expired: "nessuna risposta",
  };
  const READ_LABEL = { tracker_read_now: "Tracker", logger_read_now: "Logger" };
  let last = { agent: {}, commands: [] };
  let timer = null;

  const $ = (id) => document.getElementById(id);
  const esc = (s) => String(s ?? "").replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
  const today = () => { const d = new Date(); d.setMinutes(d.getMinutes() - d.getTimezoneOffset()); return d.toISOString().slice(0, 10); };
  const hm = (iso) => (iso ? String(iso).slice(11, 16) : "");
  const dm = (iso) => (iso ? `${iso.slice(8, 10)}/${iso.slice(5, 7)}` : "");

  function agentOnline(a) {
    if (!a || a.status !== "online" || !a.received) return false;
    return Date.now() - new Date(a.received).getTime() < 3 * 60 * 1000;
  }

  async function send(action, args) {
    try {
      const r = await fetch("/api/remote/command", {
        method: "POST", headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ action, args: args || {} }),
      });
      const j = await r.json().catch(() => ({}));
      if (!r.ok || j.status !== "success") throw new Error(j.message || j.detail || `HTTP ${r.status}`);
      await poll();
      return true;
    } catch (e) {
      showMsg(`✗ ${e.message}`, "err");
      const f = $("rc-form-msg"); if (f) { f.textContent = e.message; f.className = "rc-form-msg err"; }
      return false;
    }
  }

  window.remoteCommand = function (action) {
    if (!agentOnline(last.agent) && !confirm("L'agente sul PC impianto risulta offline. Inviare comunque?")) return;
    const b = $(`rc-${action}`); if (b) b.disabled = true;
    send(action, {}).finally(render);
  };

  function showMsg(text, cls) {
    const m = $("rc-msg"); if (!m) return;
    m.textContent = text; m.className = `rc-msg ${cls || ""}`; m.title = text;
  }

  function render() {
    const a = last.agent || {}, on = agentOnline(a);
    const ag = $("rc-agent");
    if (ag) {
      ag.className = `rc-agent ${on ? "on" : "off"}`;
      ag.title = on ? `Agente comandi online · ${a.host || ""} v${a.version || ""}`
        : `Agente comandi offline${a.received ? " · ultimo contatto " + dm(a.received) + " " + hm(a.received) : ""}`;
    }
    const cmds = last.commands || [];
    for (const action of Object.keys(READ_LABEL)) {
      const b = $(`rc-${action}`); if (!b) continue;
      const c = cmds.find((x) => x.action === action);
      const busy = c && PENDING.includes(c.status);
      b.disabled = !!busy;
      b.classList.toggle("busy", !!busy);
      b.innerHTML = busy ? `<span class="spinner"></span> ${READ_LABEL[action]}` : READ_LABEL[action];
      b.title = busy ? c.message : b.getAttribute("data-title") || b.title;
    }
    // newest command in the card, for 10 minutes after it ended
    const c = cmds[0];
    if (c && (PENDING.includes(c.status) || Date.now() - new Date(c.updated).getTime() < 10 * 60 * 1000)) {
      const ok = c.status === "done", bad = ["failed", "rejected", "expired"].includes(c.status);
      showMsg(`${ok ? "✓" : bad ? "✗" : "…"} ${c.label}: ${c.message || STATUS_TXT[c.status]}`, ok ? "ok" : bad ? "err" : "run");
    } else showMsg("", "");
    renderPanel();
    clearTimeout(timer);
    timer = setTimeout(poll, cmds.some((x) => PENDING.includes(x.status)) || $("rc-modal") ? 3000 : 15000);
  }

  async function poll() {
    try {
      const r = await fetch("/api/remote/status");
      if (r.ok) last = await r.json();
    } catch (e) { /* offline: keep the last state */ }
    render();
  }

  // ── "Correzione dati" panel ──────────────────────────────────────────────
  const KINDS = {
    tracker_resend: { label: "Reinvia slot tracker", help: "Invia di nuovo un rilevamento Tracker Sync già salvato sul PC impianto (oggi o ieri) e sostituisce quello slot nello storico. Nessun avviso Telegram." },
    logger_resend: { label: "Reinvia letture Logger4000", help: "Invia di nuovo le letture Logger4000 salvate (ultimi 31 giorni) e riempie i buchi VCOM di quel giorno." },
    scada_download: { label: "Riscarica report SCADA", help: "L'Auto Downloader riscarica i report orari mancanti o non validi del giorno scelto (attende che SCADA sia libero, poi riparte da solo)." },
  };

  window.openRemotePanel = function () {
    if ($("rc-modal")) return;
    const div = document.createElement("div");
    div.id = "rc-modal";
    div.innerHTML = `
      <div class="rc-box" role="dialog" aria-label="Comandi PC impianto">
        <div class="rc-head"><h3>Comandi PC impianto</h3><span id="rc-agent-big" class="rc-agent"></span>
          <button class="rc-x" aria-label="Chiudi">&times;</button></div>
        <div class="rc-form">
          <label>Operazione<select id="rc-kind">${Object.entries(KINDS).map(([k, v]) => `<option value="${k}">${v.label}</option>`).join("")}</select></label>
          <label>Giorno<input type="date" id="rc-date" value="${today()}" max="${today()}"></label>
          <label class="rc-f rc-f-tracker_resend">Slot (ora)<input type="time" id="rc-time" step="1800" value="${String(new Date().getHours()).padStart(2, "0")}:00"></label>
          <label class="rc-f rc-f-logger_resend">Dalle<input type="time" id="rc-from" value="00:00"></label>
          <label class="rc-f rc-f-logger_resend">Alle<input type="time" id="rc-to" value="23:59"></label>
          <button id="rc-go" class="rc-go">Invia</button>
        </div>
        <p class="rc-help" id="rc-help"></p>
        <p class="rc-form-msg" id="rc-form-msg"></p>
        <div class="rc-list" id="rc-list"></div>
      </div>`;
    document.body.appendChild(div);
    const close = () => { div.remove(); render(); };
    div.addEventListener("click", (e) => { if (e.target === div) close(); });
    div.querySelector(".rc-x").onclick = close;
    document.addEventListener("keydown", function k(e) { if (e.key === "Escape") { close(); document.removeEventListener("keydown", k); } });
    const kind = $("rc-kind");
    const sync = () => {
      div.querySelectorAll(".rc-f").forEach((n) => (n.style.display = n.classList.contains(`rc-f-${kind.value}`) ? "" : "none"));
      $("rc-help").textContent = KINDS[kind.value].help;
    };
    kind.onchange = sync; sync();
    $("rc-go").onclick = async () => {
      const k = kind.value, args = { date: $("rc-date").value };
      if (k === "tracker_resend") args.time = $("rc-time").value;
      if (k === "logger_resend") { args.from = $("rc-from").value; args.to = $("rc-to").value; }
      const m = $("rc-form-msg"); m.textContent = ""; m.className = "rc-form-msg";
      $("rc-go").disabled = true;
      if (await send(k, args)) { m.textContent = "Comando inviato"; m.className = "rc-form-msg ok"; }
      $("rc-go").disabled = false;
    };
    poll();
  };

  function renderPanel() {
    const list = $("rc-list"); if (!list) return;
    const a = last.agent || {}, on = agentOnline(a);
    const big = $("rc-agent-big");
    if (big) { big.className = `rc-agent ${on ? "on" : "off"}`; big.innerHTML = `<span class="rc-dot"></span>${on ? "online" : "offline"}${a.host ? " · " + esc(a.host) : ""}`; }
    const rows = (last.commands || []).map((c) => {
      const args = c.args || {};
      const what = [args.date ? dm(args.date) : "", args.time || "", args.from ? `${args.from}–${args.to || ""}` : ""].filter(Boolean).join(" ");
      return `<div class="rc-row s-${esc(c.status)}"><span class="rc-t">${dm(c.created)} ${hm(c.created)}</span>
        <span class="rc-l">${esc(c.label)}${what ? ` <em>${esc(what)}</em>` : ""}</span>
        <span class="rc-s">${esc(STATUS_TXT[c.status] || c.status)}</span>
        <span class="rc-m">${esc(c.message)}</span></div>`;
    }).join("");
    list.innerHTML = rows || '<p class="rc-help">Nessun comando inviato finora.</p>';
  }

  document.addEventListener("DOMContentLoaded", () => {
    for (const action of Object.keys(READ_LABEL)) { const b = $(`rc-${action}`); if (b) b.setAttribute("data-title", b.title); }
    poll();
  });
})();
