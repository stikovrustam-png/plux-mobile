package com.plux.mobile;

import android.Manifest;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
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
    private static final String FOLDER = "Plux_Cache";
    private static final int REQ_STORAGE = 7;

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
                return loader.shouldInterceptRequest(request.getUrl());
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

    /* ---------- загрузка файлов игры в Download/Plux_Cache ---------- */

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
            return prefs.getBoolean("cache_done", false);
        }

        @JavascriptInterface
        public void startDownload() {
            MainActivity.this.runOnUiThread(() -> beginDownload());
        }
    }

    private void beginDownload() {
        if (downloading) return;
        if (Build.VERSION.SDK_INT < 29
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_STORAGE);
            return;
        }
        startThread();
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
        if (code == REQ_STORAGE) {
            if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) startThread();
            else js("onError(" + JSONObject.quote("Нужно разрешение на доступ к памяти") + ")");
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
        long total = 0;
        for (int i = 0; i < files.length(); i++) total += files.getJSONObject(i).getLong("size");

        long done = 0, last = 0;
        byte[] buf = new byte[65536];
        js("onProgress(0," + total + ")");
        for (int i = 0; i < files.length(); i++) {
            String path = files.getJSONObject(i).getString("path");
            HttpURLConnection c = open(base + path);
            try (InputStream in = c.getInputStream(); OutputStream out = openOut(path)) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    done += n;
                    long now = System.currentTimeMillis();
                    if (now - last > 100) {
                        last = now;
                        js("onProgress(" + done + "," + total + ")");
                    }
                }
            } finally {
                c.disconnect();
            }
        }
        js("onProgress(" + total + "," + total + ")");
        prefs.edit().putBoolean("cache_done", true).apply();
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

    private OutputStream openOut(String path) throws IOException {
        String dir = FOLDER;
        String name = path;
        int s = path.lastIndexOf('/');
        if (s >= 0) {
            dir = FOLDER + "/" + path.substring(0, s);
            name = path.substring(s + 1);
        }
        if (Build.VERSION.SDK_INT >= 29) {
            String rel = Environment.DIRECTORY_DOWNLOADS + "/" + dir + "/";
            ContentResolver r = getContentResolver();
            Uri coll = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
            Cursor cur = r.query(coll, new String[]{MediaStore.MediaColumns._ID},
                    MediaStore.MediaColumns.RELATIVE_PATH + "=? AND " + MediaStore.MediaColumns.DISPLAY_NAME + "=?",
                    new String[]{rel, name}, null);
            if (cur != null) {
                while (cur.moveToNext()) r.delete(ContentUris.withAppendedId(coll, cur.getLong(0)), null, null);
                cur.close();
            }
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, rel);
            Uri u = r.insert(coll, v);
            if (u == null) throw new IOException("Не удалось создать файл " + name);
            OutputStream o = r.openOutputStream(u);
            if (o == null) throw new IOException("Не удалось записать файл " + name);
            return o;
        } else {
            File d = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), dir);
            d.mkdirs();
            return new FileOutputStream(new File(d, name));
        }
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
