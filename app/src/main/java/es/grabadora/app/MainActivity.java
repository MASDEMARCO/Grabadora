package es.grabadora.app;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

public class MainActivity extends Activity {

    private static final int REQ_PERMS = 1, REQ_FILE = 2;
    private WebView web;
    private String pendingStartTitle = null;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(Color.parseColor("#151413"));
        getWindow().setNavigationBarColor(Color.parseColor("#151413"));

        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#151413"));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if ("https".equals(u.getScheme())) {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) {}
                    return true;
                }
                return false;
            }
        });
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
        askPermissions();
    }

    private void askPermissions() {
        List<String> need = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.POST_NOTIFICATIONS);
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), REQ_PERMS);
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        boolean mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        if (pendingStartTitle != null && mic) startRec(pendingStartTitle);
        pendingStartTitle = null;
        js("window.onPermission && window.onPermission(" + mic + ")");
    }

    private void startRec(String title) {
        Intent i = new Intent(this, RecorderService.class).setAction(RecorderService.A_START).putExtra("title", title);
        startForegroundService(i);
    }

    private void service(String action) {
        Intent i = new Intent(this, RecorderService.class).setAction(action);
        if (RecorderService.A_SEND.equals(action)) startForegroundService(i);
        else startService(i);
    }

    private void js(String code) {
        web.post(() -> web.evaluateJavascript(code, null));
    }

    @Override protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req, result, data);
        if (req != REQ_FILE || result != RESULT_OK || data == null || data.getData() == null) return;
        final Uri u = data.getData();
        new Thread(() -> {
            try {
                String mime = getContentResolver().getType(u);
                if (mime == null) mime = "audio/mpeg";
                long ts = System.currentTimeMillis();
                File out = new File(RecorderService.pendingDir(this), "imp_" + ts + ".audio");
                try (InputStream in = getContentResolver().openInputStream(u); OutputStream os = new FileOutputStream(out)) {
                    byte[] buf = new byte[64 * 1024];
                    int r;
                    while ((r = in.read(buf)) > 0) os.write(buf, 0, r);
                }
                Properties p = new Properties();
                p.setProperty("title", importTitle);
                p.setProperty("startedAt", String.valueOf(ts));
                p.setProperty("durationSec", "0");
                p.setProperty("mime", mime);
                RecorderService.writeMeta(out, p);
                runOnUiThread(() -> service(RecorderService.A_SEND));
            } catch (Exception e) {
                js("window.onNativeError && window.onNativeError(" + RecorderService.q("No se pudo leer el audio: " + e.getMessage()) + ")");
            }
        }).start();
    }

    private String importTitle = "";

    /** Puente que usa la interfaz (assets/index.html). */
    class Bridge {
        @JavascriptInterface public String status() {
            StringBuilder r = new StringBuilder("[");
            String x;
            boolean first = true;
            while ((x = RecorderService.results.poll()) != null) {
                if (!first) r.append(',');
                r.append(x);
                first = false;
            }
            r.append(']');
            return "{\"state\":\"" + RecorderService.state + "\""
                    + ",\"ms\":" + RecorderService.elapsedMs()
                    + ",\"amp\":" + RecorderService.amplitude()
                    + ",\"sending\":" + RecorderService.sending
                    + ",\"info\":" + RecorderService.q(RecorderService.sendInfo)
                    + ",\"pending\":" + RecorderService.pendingCount(MainActivity.this)
                    + ",\"results\":" + r + "}";
        }

        @JavascriptInterface public void start(String title) {
            runOnUiThread(() -> {
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    pendingStartTitle = title == null ? "" : title;
                    askPermissions();
                } else startRec(title);
            });
        }
        @JavascriptInterface public void stop() { runOnUiThread(() -> service(RecorderService.A_STOP)); }
        @JavascriptInterface public void pause() { runOnUiThread(() -> service(RecorderService.A_PAUSE)); }
        @JavascriptInterface public void resume() { runOnUiThread(() -> service(RecorderService.A_RESUME)); }
        @JavascriptInterface public void send() { runOnUiThread(() -> service(RecorderService.A_SEND)); }

        @JavascriptInterface public void pickFile(String title) {
            importTitle = title == null ? "" : title;
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("audio/*");
                startActivityForResult(i, REQ_FILE);
            });
        }

        @JavascriptInterface public void setConfig(String url, String token) {
            getSharedPreferences("cfg", MODE_PRIVATE).edit()
                    .putString("url", url == null ? "" : url.trim())
                    .putString("token", token == null ? "" : token.trim())
                    .apply();
        }

        @JavascriptInterface public String getConfig() {
            SharedPreferences sp = getSharedPreferences("cfg", MODE_PRIVATE);
            return "{\"url\":" + RecorderService.q(sp.getString("url", "")) + ",\"token\":" + RecorderService.q(sp.getString("token", "")) + "}";
        }

        @JavascriptInterface public void ping() {
            new Thread(() -> {
                String r = RecorderService.ping(MainActivity.this);
                js("window.onPing && window.onPing(" + RecorderService.q(r) + ")");
            }).start();
        }

        @JavascriptInterface public String history() { return RecorderService.history(MainActivity.this); }
    }
}
