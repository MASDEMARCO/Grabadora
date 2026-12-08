{
const A = window.Android;
const $ = id => document.getElementById(id);
const esc = s => String(s ?? '').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const safeUrl = u => /^https:\/\//.test(u || '') ? esc(u) : '#';
const parse = (t, d) => { try { return JSON.parse(t) } catch { return d } };

/* ---- configuración (guardada en el lado nativo) ---- */
let cfg = parse(A.getConfig(), {url:'', token:''});
const refreshSetup = () => $('setupNote').classList.toggle('hide', !!(cfg.url && cfg.token));
refreshSetup();
const openCfg = () => { $('cfgUrl').value = cfg.url; $('cfgTok').value = cfg.token; $('cfgMsg').textContent = ''; $('dlg').showModal(); };
$('btnCfg').onclick = openCfg; $('btnOpenCfg').onclick = openCfg;
$('cfgClose').onclick = () => $('dlg').close();
$('cfgForm').addEventListener('submit', e => {
  e.preventDefault();
  cfg = {url: $('cfgUrl').value.trim(), token: $('cfgTok').value.trim()};
  A.setConfig(cfg.url, cfg.token); refreshSetup();
  $('cfgMsg').style.color = 'var(--mute)'; $('cfgMsg').textContent = 'Probando conexión…';
  A.ping();
});
window.onPing = txt => {
  const r = parse(txt, {ok:false, error:'Respuesta no válida'});
  if (r.ok) { $('cfgMsg').style.color = 'var(--ok)'; $('cfgMsg').textContent = r.gemini ? '✔ Conectado con Drive y Gemini.' : '✔ Conectado con Drive. ⚠ Falta la clave de Gemini en Apps Script.'; }
  else { $('cfgMsg').style.color = '#ffb0a8'; $('cfgMsg').textContent = '✘ ' + r.error; }
};
window.onPermission = ok => { if (!ok) showError('Sin permiso de micrófono. Actívalo en Ajustes › Apps › Grabadora › Permisos.'); };
window.onNativeError = msg => showError(msg);

/* ---- controles ---- */
const face = $('face');
let st = {state:'idle', sending:false}, levels = [], sendT0 = 0, lastState = 'idle';
const fmt = ms => { const s = Math.floor(ms / 1000), h = Math.floor(s / 3600), m = Math.floor(s / 60) % 60, ss = s % 60; return (h ? h + ':' : '') + String(m).padStart(2, '0') + ':' + String(ss).padStart(2, '0'); };
$('btnRec').onclick = () => {
  if (st.state === 'idle') { $('work').classList.add('hide'); A.start($('title').value.trim()); }
  else A.stop();
};
$('btnPause').onclick = () => st.state === 'rec' ? A.pause() : st.state === 'paused' && A.resume();
$('btnFile').onclick = () => A.pickFile($('title').value.trim());
$('btnRetry').onclick = () => A.send();

const PAUSE = '<rect x="6" y="5" width="4" height="14" rx="1"/><rect x="14" y="5" width="4" height="14" rx="1"/>', PLAY = '<path d="M7 5v14l12-7z"/>';

function poll() {
  st = parse(A.status(), st);
  face.classList.toggle('rec', st.state === 'rec');
  face.classList.toggle('paused', st.state === 'paused');
  $('stateTxt').textContent = st.state === 'rec' ? 'Grabando' : st.state === 'paused' ? 'En pausa' : st.sending ? 'Enviando…' : 'Lista para grabar';
  $('time').textContent = fmt(st.state === 'idle' && !st.sending ? 0 : st.ms);
  $('btnPause').disabled = st.state === 'idle';
  $('btnPause').setAttribute('aria-label', st.state === 'paused' ? 'Reanudar' : 'Pausar');
  $('icoPause').innerHTML = st.state === 'paused' ? PLAY : PAUSE;
  $('btnRec').setAttribute('aria-label', st.state === 'idle' ? 'Grabar' : 'Detener');
  levels.push(st.state === 'rec' ? Math.min(1, Math.log10(1 + st.amp) / 4.3) : 0);
  if (levels.length > 400) levels.shift();
  drawBars();

  if (st.sending && !sendT0) startSending();
  if (sendT0) tickSending();
  for (const r of st.results || []) onResult(r);
  $('pendingNote').classList.toggle('hide', !(st.pending > 0 && !st.sending && st.state === 'idle'));
  if (lastState !== 'idle' && st.state === 'idle') $('title').value = '';
  lastState = st.state;
}

/* ---- medidor ---- */
const cv = $('cv'), cx = cv.getContext('2d');
function sizeCv() { const r = cv.getBoundingClientRect(), d = devicePixelRatio || 1; cv.width = r.width * d; cv.height = r.height * d; drawBars(); }
const cvObs = new ResizeObserver(sizeCv); cvObs.observe(cv);
function drawBars() {
  const W = cv.width, H = cv.height, d = devicePixelRatio || 1, bw = 4 * d, gap = 3 * d, n = Math.floor(W / (bw + gap));
  cx.clearRect(0, 0, W, H);
  const recording = st.state === 'rec';
  for (let i = 0; i < n; i++) {
    const v = levels[levels.length - n + i] ?? 0, h = Math.max(3 * d, v * H * .9);
    cx.fillStyle = recording ? (i > n - 4 ? '#ff3b2f' : '#f1eee8') : '#4a4640';
    cx.fillRect(i * (bw + gap), (H - h) / 2, bw, h);
  }
}

/* ---- envío y resultados ---- */
const step = (id, s) => { $(id).className = s; };
function startSending() {
  sendT0 = Date.now();
  $('work').classList.remove('hide'); $('steps').classList.remove('hide');
  $('err').classList.add('hide'); $('sum').innerHTML = '';
  step('s1', 'on'); step('s2', ''); step('s3', '');
  $('work').scrollIntoView({behavior: 'smooth', block: 'start'});
}
function tickSending() {
  const s = Math.round((Date.now() - sendT0) / 1000);
  if (st.sending) {
    $('elapsed').textContent = (st.info ? st.info + ' · ' : '') + 'Procesando… ' + s + ' s (1 hora de reunión ≈ 2–3 min). Puedes salir de la app.';
    if (s > 8) { step('s1', 'done'); step('s2', 'on'); }
  }
}
function showError(msg) {
  $('work').classList.remove('hide'); $('err').textContent = msg; $('err').classList.remove('hide');
}
function onResult(r) {
  const took = sendT0 ? Math.round((Date.now() - sendT0) / 1000) : 0;
  sendT0 = 0;
  $('work').classList.remove('hide');
  if (!r.ok) {
    if ($('steps').classList.contains('hide') || !took) $('steps').classList.add('hide');
    else { step('s1', 'err'); step('s2', ''); step('s3', ''); }
    $('elapsed').textContent = '';
    showError(r.error || 'Error desconocido');
    return;
  }
  $('steps').classList.remove('hide');
  step('s1', 'done');
  if (r.summaryError) { step('s2', 'err'); step('s3', 'err'); showError('El audio se guardó en Drive, pero Gemini falló: ' + r.summaryError); }
  else { step('s2', 'done'); step('s3', 'done'); $('err').classList.add('hide'); }
  $('elapsed').textContent = took ? 'Listo en ' + took + ' s' : 'Listo';
  renderSummary(r);
  renderHist();
}

function renderSummary(r) {
  const n = r.notes || {};
  const list = a => (a || []).map(x => '<li>' + esc(x) + '</li>').join('');
  const pasos = (n.proximos_pasos || []).map(p => '<li>' + esc(p.tarea) + (p.responsable ? ' — <b>' + esc(p.responsable) + '</b>' : '') + (p.fecha ? ' (' + esc(p.fecha) + ')' : '') + '</li>').join('');
  $('sum').innerHTML =
    (n.titulo ? '<h2>' + esc(n.titulo) + '</h2>' : '') +
    (n.resumen ? '<h3>Resumen</h3><p>' + esc(n.resumen) + '</p>' : '') +
    (n.decisiones?.length ? '<h3>Decisiones</h3><ul>' + list(n.decisiones) + '</ul>' : '') +
    (pasos ? '<h3>Próximos pasos</h3><ul>' + pasos + '</ul>' : '') +
    '<div class="links">' + (r.docUrl ? '<a class="pri" href="' + safeUrl(r.docUrl) + '">Abrir notas completas</a>' : '') +
    (r.audioUrl ? '<a href="' + safeUrl(r.audioUrl) + '">Audio en Drive</a>' : '') + '</div>';
}

function renderHist() {
  const h = parse(A.history(), []);
  $('hist').innerHTML = h.length ? h.map(x => {
    const r = x.r || {}, d = new Date(x.t);
    const title = r.notes?.titulo || x.title || 'Conversación';
    const when = d.toLocaleDateString('es-ES', {day:'numeric', month:'short'}) + ' · ' + d.toLocaleTimeString('es-ES', {hour:'2-digit', minute:'2-digit'}) + (x.dur ? ' · ' + Math.max(1, Math.round(x.dur / 60)) + ' min' : '');
    return '<div class="row"><div><b>' + esc(title) + '</b><small>' + esc(when) + '</small></div><nav>' +
      (r.docUrl ? '<a href="' + safeUrl(r.docUrl) + '">Notas</a>' : '') +
      (r.audioUrl ? '<a href="' + safeUrl(r.audioUrl) + '">Audio</a>' : '') + '</nav></div>';
  }).join('') : '<p class="empty">Aún no hay grabaciones. Pulsa el botón rojo para empezar.</p>';
}

renderHist();
poll();
setInterval(poll, 200);
}
