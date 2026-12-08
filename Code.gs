/**
 * GRABADORA → DRIVE + GEMINI  (backend en Google Apps Script)
 *
 * Recibe el audio desde la app del móvil, lo guarda en la carpeta
 * "conversaciones" de tu Drive, se lo pasa a Gemini y crea un Google Doc
 * con un resumen ejecutivo al estilo de las notas de Google Meet.
 *
 * Propiedades del script (Configuración del proyecto → Propiedades del script):
 *   GEMINI_API_KEY  (obligatoria)  clave de https://aistudio.google.com/apikey
 *   GEMINI_MODEL    (opcional)     por defecto gemini-3.7-flash
 *   APP_TOKEN       (se crea solo al ejecutar configurar())
 */

const FOLDER_NAME = 'conversaciones';
const DEFAULT_MODEL = 'gemini-3.7-flash';
const FALLBACK_MODEL = 'gemini-flash-latest';
const API = 'https://generativelanguage.googleapis.com';

/** Ejecuta esta función UNA vez desde el editor para autorizar y obtener tu token. */
function configurar() {
  const props = PropertiesService.getScriptProperties();
  let token = props.getProperty('APP_TOKEN');
  if (!token) {
    token = Utilities.getUuid().replace(/-/g, '');
    props.setProperty('APP_TOKEN', token);
  }
  const folder = getFolder_();
  // Llamada mínima para que Google pida también el permiso de conexiones externas
  UrlFetchApp.fetch(API + '/v1beta/models?pageSize=1', {
    headers: { 'x-goog-api-key': props.getProperty('GEMINI_API_KEY') || 'x' },
    muteHttpExceptions: true
  });
  Logger.log('Carpeta lista: ' + folder.getUrl());
  Logger.log('GEMINI_API_KEY ' + (props.getProperty('GEMINI_API_KEY') ? 'configurada ✔' : 'FALTA ✘ (añádela en Propiedades del script)'));
  Logger.log('TU TOKEN (cópialo en la app): ' + token);
}

function doGet() {
  return json_({ ok: true, app: 'grabadora' });
}

function doPost(e) {
  try {
    const props = PropertiesService.getScriptProperties();
    const req = JSON.parse(e.postData.contents);
    const token = props.getProperty('APP_TOKEN');
    if (!token || req.token !== token) return json_({ ok: false, error: 'Token incorrecto. Revisa la configuración de la app.' });
    if (req.action === 'ping') {
      return json_({ ok: true, gemini: !!props.getProperty('GEMINI_API_KEY') });
    }

    const folder = getFolder_();
    const mime = String(req.mimeType || 'audio/webm').split(';')[0];
    const ext = ({ 'audio/webm': 'webm', 'audio/ogg': 'ogg', 'audio/mp4': 'm4a', 'audio/x-m4a': 'm4a',
      'audio/aac': 'aac', 'audio/mpeg': 'mp3', 'audio/wav': 'wav', 'audio/x-wav': 'wav', 'audio/flac': 'flac' })[mime] || 'audio';
    const when = req.startedAt ? new Date(req.startedAt) : new Date();
    const stamp = Utilities.formatDate(when, Session.getScriptTimeZone(), 'yyyy-MM-dd HH.mm');
    const title = String(req.title || '').trim().slice(0, 80);
    const base = stamp + (title ? ' - ' + title : ' - Conversación');

    // 1) Guardar el audio en Drive
    const blob = Utilities.newBlob(Utilities.base64Decode(req.audio), mime, base + '.' + ext);
    const audioFile = folder.createFile(blob);

    // 2) Resumen con Gemini + Google Doc
    let notes = null, docUrl = null, summaryError = null;
    try {
      notes = summarize_(blob, mime, title);
      docUrl = makeDoc_(folder, base, notes, audioFile.getUrl(), when, req.durationSec);
    } catch (err) {
      summaryError = String(err && err.message || err);
    }
    return json_({ ok: true, audioUrl: audioFile.getUrl(), docUrl: docUrl, notes: notes, summaryError: summaryError });
  } catch (err) {
    return json_({ ok: false, error: String(err && err.message || err) });
  }
}

/* ---------- Drive ---------- */

function getFolder_() {
  const it = DriveApp.getRootFolder().getFoldersByName(FOLDER_NAME);
  return it.hasNext() ? it.next() : DriveApp.getRootFolder().createFolder(FOLDER_NAME);
}

/* ---------- Gemini ---------- */

const PROMPT = [
  'Eres el asistente que toma notas en las reuniones, igual que la función "Tomar notas por mí" de Google Meet.',
  'Escucha con atención la grabación adjunta y devuelve SOLO un JSON válido con esta forma exacta:',
  '{',
  '  "titulo": "título breve y descriptivo de la conversación",',
  '  "resumen": "resumen ejecutivo de 3 a 6 frases: de qué se habló, conclusiones y lo que importa",',
  '  "participantes": ["nombres si se mencionan; si no, Hablante 1, Hablante 2…"],',
  '  "temas": [ { "titulo": "tema", "puntos": ["punto concreto, indicando quién lo dijo cuando sea relevante"] } ],',
  '  "decisiones": ["decisión tomada"],',
  '  "proximos_pasos": [ { "tarea": "acción concreta", "responsable": "persona o cadena vacía", "fecha": "plazo o cadena vacía" } ],',
  '  "transcripcion": [ { "minuto": "mm:ss", "hablante": "nombre o Hablante N", "texto": "lo que dijo" } ]',
  '}',
  'Reglas: escribe en español. No inventes nada que no se diga en el audio.',
  'Agrupa los temas como lo haría Meet (2 a 6 temas, con detalles útiles: cifras, fechas, nombres).',
  'Si algún apartado no aplica, deja la lista vacía. La transcripción debe ser completa y fiel.'
].join('\n');

function summarize_(blob, mime, title) {
  const props = PropertiesService.getScriptProperties();
  const key = props.getProperty('GEMINI_API_KEY');
  if (!key) throw new Error('Falta GEMINI_API_KEY en las propiedades del script.');

  // Los .m4a del móvil Android son AAC en contenedor MP4: si Gemini no acepta un tipo, se prueba el siguiente
  const mimes = /mp4|m4a/.test(mime) ? ['audio/mp4', 'video/mp4', 'audio/aac'] : [mime];
  const models = [props.getProperty('GEMINI_MODEL') || DEFAULT_MODEL, FALLBACK_MODEL];
  let lastErr = '';
  for (const m of mimes) {
    let fileUri;
    try { fileUri = uploadToGemini_(blob, m, key); } catch (e) { lastErr = String(e.message || e); continue; }
    const body = {
      contents: [{
        role: 'user',
        parts: [
          { file_data: { mime_type: m, file_uri: fileUri } },
          { text: PROMPT + (title ? '\nContexto que dio el usuario: "' + title + '".' : '') }
        ]
      }],
      generationConfig: { responseMimeType: 'application/json', temperature: 0.2 }
    };
    for (const model of models) {
      const res = UrlFetchApp.fetch(API + '/v1beta/models/' + model + ':generateContent', {
        method: 'post', contentType: 'application/json', headers: { 'x-goog-api-key': key },
        payload: JSON.stringify(body), muteHttpExceptions: true
      });
      const code = res.getResponseCode();
      if (code === 404) { lastErr = 'Modelo no encontrado: ' + model; continue; }
      if (code === 400) { lastErr = 'Gemini 400: ' + res.getContentText().slice(0, 300); break; } // probar otro tipo de audio
      if (code !== 200) throw new Error('Gemini ' + code + ': ' + res.getContentText().slice(0, 400));
      const data = JSON.parse(res.getContentText());
      const parts = (((data.candidates || [])[0] || {}).content || {}).parts || [];
      const text = parts.map(function (p) { return p.text || ''; }).join('').trim()
        .replace(/^```(?:json)?\s*/i, '').replace(/```$/, '');
      const notes = JSON.parse(text);
      notes.modelo = model;
      return notes;
    }
  }
  throw new Error(lastErr);
}

/** Sube el audio a la Files API de Gemini (admite grabaciones largas). */
function uploadToGemini_(blob, mime, key) {
  const bytes = blob.getBytes();
  const start = UrlFetchApp.fetch(API + '/upload/v1beta/files', {
    method: 'post', contentType: 'application/json',
    headers: {
      'x-goog-api-key': key,
      'X-Goog-Upload-Protocol': 'resumable',
      'X-Goog-Upload-Command': 'start',
      'X-Goog-Upload-Header-Content-Length': String(bytes.length),
      'X-Goog-Upload-Header-Content-Type': mime
    },
    payload: JSON.stringify({ file: { display_name: blob.getName() } }),
    muteHttpExceptions: true
  });
  if (start.getResponseCode() !== 200) throw new Error('Subida a Gemini: ' + start.getContentText().slice(0, 300));
  const headers = start.getAllHeaders();
  let uploadUrl = null;
  Object.keys(headers).forEach(function (k) { if (k.toLowerCase() === 'x-goog-upload-url') uploadUrl = headers[k]; });
  if (!uploadUrl) throw new Error('Gemini no devolvió URL de subida.');

  const up = UrlFetchApp.fetch(uploadUrl, {
    method: 'post', contentType: mime, payload: bytes, muteHttpExceptions: true,
    headers: { 'X-Goog-Upload-Offset': '0', 'X-Goog-Upload-Command': 'upload, finalize' }
  });
  if (up.getResponseCode() !== 200) throw new Error('Subida a Gemini: ' + up.getContentText().slice(0, 300));
  let file = JSON.parse(up.getContentText()).file;

  for (let i = 0; i < 60 && file.state === 'PROCESSING'; i++) {
    Utilities.sleep(3000);
    file = JSON.parse(UrlFetchApp.fetch(API + '/v1beta/' + file.name, { headers: { 'x-goog-api-key': key } }).getContentText());
  }
  if (file.state && file.state !== 'ACTIVE') throw new Error('Gemini no pudo procesar el audio (' + file.state + ').');
  return file.uri;
}

/* ---------- Google Doc con las notas ---------- */

function makeDoc_(folder, base, n, audioUrl, when, durationSec) {
  const doc = DocumentApp.create(base + ' - Notas');
  const b = doc.getBody();
  b.clear();
  const H = DocumentApp.ParagraphHeading;

  b.appendParagraph(n.titulo || base).setHeading(H.TITLE);
  const fecha = Utilities.formatDate(when, Session.getScriptTimeZone(), "d MMM yyyy, HH:mm");
  const dur = durationSec ? ' · ' + Math.round(durationSec / 60) + ' min' : '';
  b.appendParagraph(fecha + dur + ' · Notas generadas por Gemini').setItalic(true);
  const link = b.appendParagraph('Escuchar la grabación');
  link.setLinkUrl(audioUrl);

  if (n.participantes && n.participantes.length) {
    b.appendParagraph('Participantes').setHeading(H.HEADING2);
    b.appendParagraph(n.participantes.join(', '));
  }

  b.appendParagraph('Resumen').setHeading(H.HEADING1);
  b.appendParagraph(n.resumen || '—');

  if (n.decisiones && n.decisiones.length) {
    b.appendParagraph('Decisiones').setHeading(H.HEADING2);
    n.decisiones.forEach(function (d) { b.appendListItem(d).setGlyphType(DocumentApp.GlyphType.BULLET); });
  }

  if (n.proximos_pasos && n.proximos_pasos.length) {
    b.appendParagraph('Próximos pasos').setHeading(H.HEADING1);
    n.proximos_pasos.forEach(function (p) {
      let t = '☐ ' + (p.tarea || '');
      if (p.responsable) t += ' — ' + p.responsable;
      if (p.fecha) t += ' (' + p.fecha + ')';
      b.appendParagraph(t);
    });
  }

  if (n.temas && n.temas.length) {
    b.appendParagraph('Detalles').setHeading(H.HEADING1);
    n.temas.forEach(function (tema) {
      b.appendParagraph(tema.titulo || '').setHeading(H.HEADING3);
      (tema.puntos || []).forEach(function (p) { b.appendListItem(p).setGlyphType(DocumentApp.GlyphType.BULLET); });
    });
  }

  if (n.transcripcion && n.transcripcion.length) {
    b.appendPageBreak();
    b.appendParagraph('Transcripción').setHeading(H.HEADING1);
    n.transcripcion.forEach(function (l) {
      const p = b.appendParagraph('');
      const head = (l.minuto ? '[' + l.minuto + '] ' : '') + (l.hablante || '') + ': ';
      p.appendText(head).setBold(true);
      p.appendText(l.texto || '').setBold(false);
    });
  }

  doc.saveAndClose();
  const file = DriveApp.getFileById(doc.getId());
  file.moveTo(folder);
  return file.getUrl();
}

function json_(obj) {
  return ContentService.createTextOutput(JSON.stringify(obj)).setMimeType(ContentService.MimeType.JSON);
}
