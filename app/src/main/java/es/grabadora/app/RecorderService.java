package es.grabadora.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.ByteArrayOutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Properties;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Graba en primer plano (sigue con la pantalla apagada) y después envía
 * el audio al Apps Script, que lo guarda en Drive y pide el resumen a Gemini.
 */
public class RecorderService extends Service {

    public static final String A_START = "start", A_STOP = "stop", A_PAUSE = "pause",
            A_RESUME = "resume", A_SEND = "send";
    static final String CHANNEL = "grabadora";
    static final int NOTIF_ID = 7;

    // Estado compartido con la interfaz
    static volatile String state = "idle";      // idle | rec | paused
    static volatile boolean sending = false;
    static volatile String sendInfo = "";
    static volatile long accMs = 0, segStart = 0;
    static final ConcurrentLinkedQueue<String> results = new ConcurrentLinkedQueue<>();

    private static MediaRecorder rec;
    private static File current;
    private static long startedAt;
    private static String title = "";

    private PowerManager.WakeLock wakeLock;
    private final ExecutorService exec = Executors.newSingleThreadExecutor();
    private Handler main;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        main = new Handler(Looper.getMainLooper());
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Grabación", NotificationManager.IMPORTANCE_LOW);
        nm.createNotificationChannel(ch);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String a = intent == null ? null : intent.getAction();
        if (A_START.equals(a)) {
            goForeground("Grabando…", true);
            begin(intent.getStringExtra("title"));
        } else if (A_PAUSE.equals(a)) {
            if (rec != null && "rec".equals(state)) {
                rec.pause();
                accMs += System.currentTimeMillis() - segStart;
                state = "paused";
                goForeground("En pausa", true);
            }
        } else if (A_RESUME.equals(a)) {
            if (rec != null && "paused".equals(state)) {
                rec.resume();
                segStart = System.currentTimeMillis();
                state = "rec";
                goForeground("Grabando…", true);
            }
        } else if (A_STOP.equals(a)) {
            finishRecording();
            sendAll();
        } else if (A_SEND.equals(a)) {
            sendAll();
        } else if ("idle".equals(state) && !sending) {
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    /* ---------------- grabación ---------------- */

    static File pendingDir(Context c) {
        File d = new File(c.getFilesDir(), "pending");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private void begin(String t) {
        if (rec != null) return;
        title = t == null ? "" : t;
        startedAt = System.currentTimeMillis();
        current = new File(pendingDir(this), "grab_" + startedAt + ".m4a");
        try {
            rec = new MediaRecorder();
            rec.setAudioSource(MediaRecorder.AudioSource.MIC);
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            rec.setAudioChannels(1);
            rec.setAudioSamplingRate(22050);
            rec.setAudioEncodingBitRate(32000);   // ~14 MB por hora
            rec.setOutputFile(current.getAbsolutePath());
            rec.prepare();
            rec.start();
            accMs = 0;
            segStart = System.currentTimeMillis();
            state = "rec";
            acquireWake();
        } catch (Exception e) {
            if (rec != null) { try { rec.release(); } catch (Exception ignored) {} }
            rec = null;
            state = "idle";
            if (current != null) current.delete();
            results.add("{\"ok\":false,\"error\":" + q("No se pudo iniciar la grabación: " + e.getMessage()) + "}");
            stopFg();
        }
    }

    private void finishRecording() {
        if (rec == null) return;
        if ("rec".equals(state)) accMs += System.currentTimeMillis() - segStart;
        boolean good = true;
        try { rec.stop(); } catch (RuntimeException e) { good = false; }  // grabación demasiado corta
        try { rec.release(); } catch (Exception ignored) {}
        rec = null;
        state = "idle";
        if (!good || current.length() < 2000) {
            current.delete();
            results.add("{\"ok\":false,\"error\":\"La grabación era demasiado corta.\"}");
            return;
        }
        Properties p = new Properties();
        p.setProperty("title", title);
        p.setProperty("startedAt", String.valueOf(startedAt));
        p.setProperty("durationSec", String.valueOf(accMs / 1000));
        p.setProperty("mime", "audio/mp4");
        writeMeta(current, p);
    }

    static int amplitude() {
        try { return (rec != null && "rec".equals(state)) ? rec.getMaxAmplitude() : 0; }
        catch (Exception e) { return 0; }
    }

    static long elapsedMs() {
        return accMs + ("rec".equals(state) ? System.currentTimeMillis() - segStart : 0);
    }

    /* ---------------- envío ---------------- */

    private void sendAll() {
        if (sending) return;
        File[] files = pendingDir(this).listFiles((d, n) -> !n.endsWith(".meta") && new File(d, n + ".meta").exists());
        if (files == null || files.length == 0) { maybeStop(); return; }
        Arrays.sort(files);
        SharedPreferences sp = getSharedPreferences("cfg", MODE_PRIVATE);
        final String url = sp.getString("url", ""), token = sp.getString("token", "");
        if (url.isEmpty() || token.isEmpty()) {
            results.add("{\"ok\":false,\"error\":\"Falta configurar la URL y el token (icono de ajustes). La grabación queda guardada en el móvil.\"}");
            maybeStop();
            return;
        }
        sending = true;
        goForeground("Enviando a Drive y Gemini…", false);
        exec.submit(() -> {
            try {
                for (int i = 0; i < files.length; i++) {
                    File f = files[i];
                    sendInfo = files.length > 1 ? ("Enviando " + (i + 1) + " de " + files.length) : "";
                    Properties meta = readMeta(f);
                    try {
                        String resp = upload(f, meta, url, token);
                        if (resp.contains("\"ok\":true")) {
                            f.delete();
                            metaFile(f).delete();
                            appendHistory(resp, meta);
                        }
                        results.add(resp);
                    } catch (Exception e) {
                        results.add("{\"ok\":false,\"error\":" + q("No se pudo enviar (" + e.getMessage() + "). La grabación queda guardada en el móvil.") + "}");
                        break;
                    }
                }
            } finally {
                sending = false;
                sendInfo = "";
                main.post(this::maybeStop);
            }
        });
    }

    private String upload(File f, Properties meta, String url, String token) throws IOException {
        String prefix = "{\"action\":\"save\",\"token\":" + q(token)
                + ",\"mimeType\":" + q(meta.getProperty("mime", "audio/mp4"))
                + ",\"title\":" + q(meta.getProperty("title", ""))
                + ",\"startedAt\":" + meta.getProperty("startedAt", "0")
                + ",\"durationSec\":" + meta.getProperty("durationSec", "0")
                + ",\"audio\":\"";
        byte[] pre = prefix.getBytes(StandardCharsets.UTF_8);
        byte[] suf = "\"}".getBytes(StandardCharsets.UTF_8);
        long n = f.length();
        long b64 = 4 * ((n + 2) / 3);

        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(false);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(30000);
        c.setReadTimeout(7 * 60 * 1000);
        c.setRequestProperty("Content-Type", "text/plain;charset=utf-8");
        c.setFixedLengthStreamingMode(pre.length + b64 + suf.length);
        OutputStream os = c.getOutputStream();
        os.write(pre);
        OutputStream keepOpen = new FilterOutputStream(os) {
            @Override public void write(byte[] b, int off, int len) throws IOException { out.write(b, off, len); }
            @Override public void close() throws IOException { out.flush(); }
        };
        OutputStream enc = Base64.getEncoder().wrap(keepOpen);
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[48 * 1024];
            int r;
            while ((r = in.read(buf)) > 0) enc.write(buf, 0, r);
        }
        enc.close();
        os.write(suf);
        os.close();

        int code = c.getResponseCode();
        int hops = 0;
        // Apps Script responde con una redirección: el resultado se recoge con GET
        while ((code == 301 || code == 302 || code == 303 || code == 307 || code == 308) && hops++ < 5) {
            String loc = c.getHeaderField("Location");
            c.disconnect();
            c = (HttpURLConnection) new URL(loc).openConnection();
            c.setReadTimeout(7 * 60 * 1000);
            code = c.getResponseCode();
        }
        String host = c.getURL().getHost();
        String body = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream());
        c.disconnect();
        if (!body.trim().startsWith("{")) throw new IOException(explain(code, host, body));
        return body;
    }

    /** Explica en claro qué devolvió Google cuando la respuesta no es JSON. */
    static String explain(int code, String host, String body) {
        String b = body == null ? "" : body;
        String low = b.toLowerCase();
        if (host.contains("accounts.google") || low.contains("servicelogin") || low.contains("signin"))
            return "Google pide iniciar sesión: en Implementar › Gestionar implementaciones pon 'Quién tiene acceso: Cualquier usuario' y crea una versión nueva.";
        if (low.contains("dopost"))
            return "La implementación no tiene el código del script (falta doPost). Pega Code.gs, guarda y en Gestionar implementaciones › editar elige 'Nueva versión'.";
        if (code == 404 || low.contains("no se ha encontrado") || low.contains("not found"))
            return "No existe esa URL (" + code + "). Copia de nuevo la URL de la aplicación web, la que termina en /exec.";
        if (low.contains("unable to open") || low.contains("no se puede abrir") || low.contains("permission") || low.contains("permiso"))
            return "Google no deja abrir el script (" + code + "). Revisa que el acceso sea 'Cualquier usuario' y que hayas ejecutado configurar() aceptando los permisos.";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("<title>(.*?)</title>", java.util.regex.Pattern.DOTALL | java.util.regex.Pattern.CASE_INSENSITIVE).matcher(b);
        String t = m.find() ? m.group(1).trim() : b.replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim();
        if (t.length() > 160) t = t.substring(0, 160) + "…";
        return "Respuesta inesperada de Google (código " + code + ", " + host + "): " + t;
    }

    static String ping(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences("cfg", MODE_PRIVATE);
        String url = sp.getString("url", "").trim(), token = sp.getString("token", "");
        if (!url.startsWith("https://script.google.com/") ) return "{\"ok\":false,\"error\":\"La URL debe empezar por https://script.google.com/macros/s/ y terminar en /exec.\"}";
        if (url.endsWith("/dev")) return "{\"ok\":false,\"error\":\"Esa es la URL de prueba (/dev). Usa la de la implementación, que termina en /exec.\"}";
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(20000);
            c.setReadTimeout(60000);
            c.setRequestProperty("Content-Type", "text/plain;charset=utf-8");
            try (OutputStream os = c.getOutputStream()) {
                os.write(("{\"action\":\"ping\",\"token\":" + q(token) + "}").getBytes(StandardCharsets.UTF_8));
            }
            int code = c.getResponseCode();
            int hops = 0;
            while ((code >= 301 && code <= 308) && hops++ < 5) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                c = (HttpURLConnection) new URL(loc).openConnection();
                code = c.getResponseCode();
            }
            String host = c.getURL().getHost();
            String body = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream());
            if (!body.trim().startsWith("{")) return "{\"ok\":false,\"error\":" + q(explain(code, host, body)) + "}";
            return body;
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":" + q("Sin conexión con el servidor: " + e.getMessage()) + "}";
        }
    }

    /* ---------------- historial y metadatos ---------------- */

    private void appendHistory(String resp, Properties meta) {
        String line = "{\"t\":" + meta.getProperty("startedAt", "0")
                + ",\"dur\":" + meta.getProperty("durationSec", "0")
                + ",\"title\":" + q(meta.getProperty("title", ""))
                + ",\"r\":" + resp.replace("\n", " ") + "}\n";
        try (FileOutputStream fo = new FileOutputStream(new File(getFilesDir(), "historial.jsonl"), true)) {
            fo.write(line.getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {}
    }

    static String history(Context c) {
        File f = new File(c.getFilesDir(), "historial.jsonl");
        if (!f.exists()) return "[]";
        try (InputStream in = new FileInputStream(f)) {
            String[] lines = readAll(in).split("\n");
            StringBuilder sb = new StringBuilder("[");
            int from = Math.max(0, lines.length - 50);
            boolean first = true;
            for (int i = lines.length - 1; i >= from; i--) {
                if (lines[i].trim().isEmpty()) continue;
                if (!first) sb.append(',');
                sb.append(lines[i]);
                first = false;
            }
            return sb.append(']').toString();
        } catch (IOException e) { return "[]"; }
    }

    static File metaFile(File audio) { return new File(audio.getAbsolutePath() + ".meta"); }

    static void writeMeta(File audio, Properties p) {
        try (FileOutputStream fo = new FileOutputStream(metaFile(audio))) { p.store(fo, null); }
        catch (IOException ignored) {}
    }

    static Properties readMeta(File audio) {
        Properties p = new Properties();
        try (InputStream in = new FileInputStream(metaFile(audio))) { p.load(in); }
        catch (IOException ignored) {}
        return p;
    }

    static int pendingCount(Context c) {
        // solo cuentan las terminadas (la que se está grabando aún no tiene .meta)
        File[] fs = pendingDir(c).listFiles((d, n) -> !n.endsWith(".meta") && new File(d, n + ".meta").exists());
        return fs == null ? 0 : fs.length;
    }

    static String readAll(InputStream in) throws IOException {
        if (in == null) return "";
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] b = new byte[8192];
        int r;
        while ((r = in.read(b)) > 0) bo.write(b, 0, r);
        in.close();
        return new String(bo.toByteArray(), StandardCharsets.UTF_8);
    }

    static String q(String s) {
        if (s == null) s = "";
        StringBuilder sb = new StringBuilder("\"");
        for (char ch : s.toCharArray()) {
            switch (ch) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (ch < 0x20 || ch == 0x2028 || ch == 0x2029) sb.append(String.format("\\u%04x", (int) ch));
                    else sb.append(ch);
            }
        }
        return sb.append('"').toString();
    }

    /* ---------------- primer plano, notificación, wakelock ---------------- */

    private void goForeground(String text, boolean mic) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle("Grabadora")
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(pi);
        if (mic) {
            Intent stop = new Intent(this, RecorderService.class).setAction(A_STOP);
            PendingIntent ps = PendingIntent.getService(this, 1, stop, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            b.addAction(new Notification.Action.Builder((android.graphics.drawable.Icon) null,"Detener y enviar", ps).build());
            b.setUsesChronometer(true).setWhen(System.currentTimeMillis() - elapsedMs());
        }
        Notification n = b.build();
        if (Build.VERSION.SDK_INT >= 29) {
            int type = mic ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE : ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
            startForeground(NOTIF_ID, n, type);
        } else {
            startForeground(NOTIF_ID, n);
        }
        acquireWake();
    }

    private void acquireWake() {
        if (wakeLock == null) {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "grabadora:rec");
            wakeLock.setReferenceCounted(false);
        }
        if (!wakeLock.isHeld()) wakeLock.acquire(4 * 60 * 60 * 1000L);
    }

    private void maybeStop() {
        if ("idle".equals(state) && !sending) stopFg();
    }

    private void stopFg() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override public void onDestroy() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        exec.shutdown();
        super.onDestroy();
    }
}
