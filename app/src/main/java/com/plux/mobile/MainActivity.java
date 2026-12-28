package com.plux.mobile;

import android.Manifest;
import android.app.Activity;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.webkit.WebViewAssetLoader;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

public class MainActivity extends Activity {
    private static final String ASSETS = "https://appassets.androidplatform.net/assets/";
    /** Откуда качаются файлы игры (см. cache/manifest.json в репозитории). */
    private static final String MANIFEST_URL =
            "https://raw.githubusercontent.com/stikovrustam-png/plux-mobile/main/cache/manifest.json";
    private static final String FOLDER = "plux_cache";

    private WebView web;
    private SharedPreferences prefs;
    private volatile boolean downloading = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("plux", MODE_PRIVATE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING);
        if (Build.VERSION.SDK_INT >= 28) {
            getWindow().getAttributes().layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }

        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        web = new WebView(this);
        web.setBackgroundColor(0xFF000000);
        web.setOnLongClickListener(v -> true);
        web.setHapticFeedbackEnabled(false);
        // экран статичный: без полос прокрутки и растягивания при свайпе
        web.setVerticalScrollBarEnabled(false);
        web.setHorizontalScrollBarEnabled(false);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);

        web.addJavascriptInterface(new Bridge(), "PluxNative");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                WebResourceResponse cached = fromCache(request.getUrl().toString());
                return cached != null ? cached : loader.shouldInterceptRequest(request.getUrl());
            }
        });

        setContentView(web);
        web.setWebChromeClient(new android.webkit.WebChromeClient() {
            @Override
            public void onPermissionRequest(final android.webkit.PermissionRequest request) {
                runOnUiThread(() -> askMic(request));
            }
        });
        web.loadUrl(ASSETS + "index.html");
    }

    /* ---------- загрузка файлов игры в личную папку приложения ---------- */

    private static final int REQ_GOOGLE = 88;

    /* системное окно выбора почты Google */
    @Override
    protected void onActivityResult(int code, int result, android.content.Intent data) {
        super.onActivityResult(code, result, data);
        if (code != REQ_GOOGLE) return;
        String mail = result == RESULT_OK && data != null
                ? data.getStringExtra(android.accounts.AccountManager.KEY_ACCOUNT_NAME) : null;
        js("window.onGoogleAccount && onGoogleAccount(" + org.json.JSONObject.quote(mail == null ? "" : mail) + ")");
    }

    private class Bridge {
        @JavascriptInterface
        public void pickGoogle() {
            MainActivity.this.runOnUiThread(() -> {
                try {
                    startActivityForResult(android.accounts.AccountManager.newChooseAccountIntent(
                            null, null, new String[]{"com.google"}, null, null, null, null), REQ_GOOGLE);
                } catch (Exception e) {
                    js("window.onGoogleAccount && onGoogleAccount('')");
                }
            });
        }

        @JavascriptInterface
        public void exitGame() {
            MainActivity.this.runOnUiThread(() -> finishAndRemoveTask());
        }

        @JavascriptInterface
        public boolean isReady() {
            boolean have = prefs.getBoolean("cache_done", false) && cacheRoot().isDirectory();
            if (!have) return false;
            try {   // на сервере новая версия файлов: надо докачать
                String v = new JSONObject(readText(MANIFEST_URL)).getString("version");
                return v.equals(prefs.getString("cache_version", ""));
            } catch (Exception e) {
                return true;   // нет связи: играем с тем, что уже скачано
            }
        }

        @JavascriptInterface
        public void startDownload() {
            MainActivity.this.runOnUiThread(() -> beginDownload());
        }
    }

    private void beginDownload() {
        if (!downloading) startThread();
    }

    private static final int REQ_MIC = 77;
    private android.webkit.PermissionRequest micRequest;

    /* микрофон даём только своим страницам и только на звук */
    private void askMic(android.webkit.PermissionRequest request) {
        if (!"appassets.androidplatform.net".equals(request.getOrigin().getHost())
                || !java.util.Arrays.asList(request.getResources()).contains(android.webkit.PermissionRequest.RESOURCE_AUDIO_CAPTURE)) {
            request.deny();
        } else if (Build.VERSION.SDK_INT < 23
                || checkSelfPermission(Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            request.grant(new String[]{android.webkit.PermissionRequest.RESOURCE_AUDIO_CAPTURE});
        } else {
            micRequest = request;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == REQ_MIC) {
            if (micRequest != null) {
                if (results.length > 0 && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) askMic(micRequest);
                else micRequest.deny();
                micRequest = null;
            }
            return;
        }
    }

    private void startThread() {
        if (downloading) return;
        downloading = true;
        new Thread(() -> {
            try {
                runDownload();
            } catch (Exception e) {
                String m = e.getMessage() == null ? "Ошибка загрузки" : e.getMessage();
                js("onError(" + JSONObject.quote(m) + ")");
            } finally {
                downloading = false;
            }
        }).start();
    }

    private void runDownload() throws Exception {
        JSONObject m = new JSONObject(readText(MANIFEST_URL));
        String base = m.getString("base");
        JSONArray files = m.getJSONArray("files");
        /* качаем только новые и изменённые файлы */
        java.util.List<JSONObject> need = new java.util.ArrayList<>();
        long total = 0;
        for (int i = 0; i < files.length(); i++) {
            JSONObject f = files.getJSONObject(i);
            File have = new File(cacheRoot(), f.getString("path"));
            if (have.isFile() && have.length() == f.getLong("size") && md5(have).equals(f.getString("md5"))) continue;
            need.add(f);
            total += f.getLong("size");
        }

        /* качаем в 8 потоков: мелких файлов много, так скорость упирается в интернет */
        final long all = total;
        final java.util.concurrent.atomic.AtomicLong done = new java.util.concurrent.atomic.AtomicLong();
        js("onProgress(0," + Math.max(total, 1) + ")");
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(8);
        try {
            java.util.List<java.util.concurrent.Future<?>> tasks = new java.util.ArrayList<>();
            for (final JSONObject f : need) {
                final String path = f.getString("path"), sum = f.getString("md5");
                tasks.add(pool.submit(() -> {
                    byte[] buf = new byte[65536];
                    HttpURLConnection c = open(base + path);
                    try (InputStream in = c.getInputStream(); OutputStream out = openOut(path)) {
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            out.write(buf, 0, n);
                            done.addAndGet(n);
                        }
                    } finally {
                        c.disconnect();
                    }
                    if (!md5(new File(cacheRoot(), path)).equals(sum))
                        throw new IOException("Файл скачался с ошибкой, повторите: " + path);
                    return null;
                }));
            }
            for (java.util.concurrent.Future<?> task : tasks) {
                while (!task.isDone()) {
                    js("onProgress(" + done.get() + "," + all + ")");
                    Thread.sleep(100);
                }
                task.get();
            }
        } finally {
            pool.shutdownNow();
        }
        total = Math.max(total, 1);
        js("onProgress(" + total + "," + total + ")");
        prefs.edit().putBoolean("cache_done", true).putString("cache_version", m.getString("version")).apply();
        js("onDone()");
    }

    private HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(20000);
        c.setRequestProperty("User-Agent", "PluxMobile");
        int code = c.getResponseCode();
        if (code != 200) throw new IOException("Сервер файлов недоступен (код " + code + ")");
        return c;
    }

    private String readText(String url) throws IOException {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            return b.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }

    /* кэш лежит во внутренней памяти приложения (/data/data/com.plux.mobile/files):
       файловые менеджеры без root туда не попадают, папка удаляется вместе с игрой */
    private File cacheRoot() {
        dropOldCache();
        return new File(getFilesDir(), FOLDER);
    }

    /* прежние версии держали кэш в Android/data, где его видно: убираем */
    private void dropOldCache() {
        File ext = getExternalFilesDir(null);
        if (ext != null) delete(new File(ext, FOLDER));
    }

    private static void delete(File f) {
        File[] inside = f.listFiles();
        if (inside != null) for (File c : inside) delete(c);
        f.delete();
    }

    private static String md5(File f) throws Exception {
        java.security.MessageDigest d = java.security.MessageDigest.getInstance("MD5");
        try (InputStream in = new java.io.FileInputStream(f)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) d.update(buf, 0, n);
        }
        return String.format("%032x", new java.math.BigInteger(1, d.digest()));
    }

    /* путь, который просит игра -> папка в кэше */
    private static final String[][] PLACES = {
            {"lytkarino/", "map/lytkarino/"}, {"ped.ifp", "anim/ped.ifp"}, {"timecyc.dat", "data/timecyc.dat"},
            {"skin", "models/skins/skin"}, {"vokzal/", "models/buildings/vokzal/"},
            {"fuel/", "models/buildings/fuel/"}, {"house/", "models/buildings/house/"},
            {"bolnica", "models/buildings/bolnica"}, {"zabor/", "models/objects/zabor/"}};

    private WebResourceResponse fromCache(String url) {
        if (!url.startsWith(ASSETS)) return null;
        String rel = url.substring(ASSETS.length()).split("[?#]")[0];
        for (String[] p : PLACES) {
            if (!rel.startsWith(p[0])) continue;
            try {
                File root = new File(getFilesDir(), FOLDER);
                File f = new File(root, p[1] + rel.substring(p[0].length()));
                if (!f.isFile() || !f.getCanonicalPath().startsWith(root.getCanonicalPath() + File.separator)) return null;
                String type = rel.endsWith(".webp") ? "image/webp" : rel.endsWith(".png") ? "image/png"
                        : rel.endsWith(".json") ? "application/json" : "application/octet-stream";
                return new WebResourceResponse(type, null, new java.io.FileInputStream(f));
            } catch (IOException e) {
                return null;
            }
        }
        return null;
    }

    private OutputStream openOut(String path) throws IOException {
        File root = cacheRoot();
        File f = new File(root, path);
        if (!f.getCanonicalPath().startsWith(root.getCanonicalPath() + File.separator))
            throw new IOException("Неверный путь файла");
        File dir = f.getParentFile();
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) throw new IOException("Не удалось создать папку кэша");
        return new FileOutputStream(f);
    }

    private void js(final String code) {
        web.post(() -> web.evaluateJavascript(code, null));
    }

    /* ---------- окно ---------- */

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
    }

    @Override
    public void onBackPressed() {
        String u = web.getUrl();
        if (u != null && u.contains("edovo.html")) {
            web.loadUrl(ASSETS + "index.html");
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onPause() { super.onPause(); web.onPause(); }

    @Override
    protected void onResume() { super.onResume(); web.onResume(); }
}
