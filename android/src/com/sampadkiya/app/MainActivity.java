package com.sampadkiya.app;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Iterator;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;

// Sampadkiya as an Android app: the web app is bundled in assets/www and served
// from https://appassets.androidplatform.net/ so storage, fetch and modules work as on the web.
public class MainActivity extends Activity {
    static final String HOST = "appassets.androidplatform.net";
    static final String BASE = "https://" + HOST + "/";
    static final int PICK = 7;

    // Runs before the app's own scripts: no service worker inside the APK, and a
    // wake-lock that keeps the screen on through Android while pages are transcribed.
    static final String SHIM = "<script>(function(){"
        + "try{if(navigator.serviceWorker){navigator.serviceWorker.register=function(){return Promise.reject(new Error('off'))};}}catch(e){}"
        + "var n=0;try{Object.defineProperty(navigator,'wakeLock',{configurable:true,value:{request:function(){n++;SampAndroid.keepOn(true);"
        + "var l=[],s={released:false,type:'screen',onrelease:null,addEventListener:function(t,f){if(t==='release')l.push(f)},removeEventListener:function(){},"
        + "release:function(){if(s.released)return Promise.resolve();s.released=true;if(--n<=0){n=0;SampAndroid.keepOn(false);}"
        + "l.forEach(function(f){try{f()}catch(e){}});return Promise.resolve();}};return Promise.resolve(s);}}});}catch(e){}"
        + "})();</script>";

    WebView web;
    ValueCallback<Uri[]> fileCb;
    volatile byte[] shared;
    volatile String sharedName = "editorials.pdf";
    volatile boolean delivering;
    boolean pageReady;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(Color.parseColor("#f6f3ec"));
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        web = new WebView(this);
        setContentView(web);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);
        s.setTextZoom(100);
        s.setMediaPlaybackRequiresUserGesture(false);
        web.addJavascriptInterface(new Bridge(), "SampAndroid");
        web.setWebViewClient(new Client());
        web.setWebChromeClient(new Chrome());
        takeIntent(getIntent());
        web.loadUrl(BASE);
    }

    class Bridge {
        @JavascriptInterface
        public void keepOn(final boolean on) {
            runOnUiThread(() -> {
                if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }

        // POST from Java for AI APIs that don't allow browser (CORS) requests, e.g. Z.ai GLM.
        @JavascriptInterface
        public void http(final String id, final String url, final String headersJson, final String body) {
            new Thread(() -> {
                int status = 0;
                String text;
                HttpURLConnection c = null;
                try {
                    if (!url.startsWith("https://api.z.ai/") && !url.startsWith("https://open.bigmodel.cn/")) throw new IOException("host not allowed");
                    c = (HttpURLConnection) new URL(url).openConnection();
                    c.setRequestMethod("POST");
                    c.setConnectTimeout(30000);
                    c.setReadTimeout(300000);
                    c.setDoOutput(true);
                    JSONObject h = new JSONObject(headersJson);
                    Iterator<String> it = h.keys();
                    while (it.hasNext()) { String k = it.next(); c.setRequestProperty(k, h.getString(k)); }
                    try (OutputStream o = c.getOutputStream()) { o.write(body.getBytes(StandardCharsets.UTF_8)); }
                    status = c.getResponseCode();
                    InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
                    text = in == null ? "" : new String(readAll(in), StandardCharsets.UTF_8);
                } catch (Exception e) {
                    status = 0;
                    text = String.valueOf(e.getMessage());
                } finally {
                    if (c != null) c.disconnect();
                }
                final String js = "window.__httpDone&&window.__httpDone(" + JSONObject.quote(id) + "," + status + "," + JSONObject.quote(text) + ")";
                runOnUiThread(() -> web.evaluateJavascript(js, null));
            }).start();
        }
    }

    // ---- PDFs shared to the app or opened with it ----
    @SuppressWarnings("deprecation")
    void takeIntent(Intent i) {
        if (i == null) return;
        Uri u = null;
        if (Intent.ACTION_SEND.equals(i.getAction())) u = i.getParcelableExtra(Intent.EXTRA_STREAM);
        else if (Intent.ACTION_VIEW.equals(i.getAction())) u = i.getData();
        if (u == null) return;
        final Uri uri = u;
        new Thread(() -> {
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                if (in == null) return;
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[65536];
                int r;
                while ((r = in.read(buf)) > 0) bo.write(buf, 0, r);
                final byte[] bytes = bo.toByteArray();
                final String name = nameOf(uri);
                runOnUiThread(() -> {
                    shared = bytes;
                    sharedName = name;
                    delivering = false;
                    if (pageReady) deliver();
                });
            } catch (Exception e) { /* unreadable file: ignore */ }
        }).start();
    }

    String nameOf(Uri u) {
        try (Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.isEmpty()) return n;
            }
        } catch (Exception e) { /* fall through */ }
        String p = u.getLastPathSegment();
        return p != null && p.toLowerCase().endsWith(".pdf") ? p : "editorials.pdf";
    }

    // Hands the PDF to the web app the same way its share-target does: via the 'samp-share' cache.
    void deliver() {
        if (shared == null || delivering) return;
        delivering = true;
        String js = "(async()=>{try{const r=await fetch('/__shared.pdf');if(!r.ok)return;const b=await r.blob();"
            + "const c=await caches.open('samp-share');await c.put('shared.pdf',new Response(b,{headers:{'content-type':'application/pdf','x-name':encodeURIComponent("
            + JSONObject.quote(sharedName) + ")}}));location.replace('/?share=1');}catch(e){}})()";
        web.evaluateJavascript(js, null);
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        takeIntent(i);
    }

    // ---- serving the bundled app ----
    WebResourceResponse serve(Uri u) {
        if (!HOST.equals(u.getHost())) return null;
        String p = u.getPath();
        if (p == null || p.isEmpty() || p.equals("/")) p = "/index.html";
        if (p.equals("/__shared.pdf")) {
            byte[] b = shared;
            shared = null;
            delivering = false;
            if (b == null) return notFound();
            return new WebResourceResponse("application/pdf", null, new ByteArrayInputStream(b));
        }
        try {
            InputStream in = getAssets().open("www" + p);
            String mime = mime(p);
            if (p.endsWith(".html")) in = inject(in);
            boolean text = mime.startsWith("text/") || mime.contains("javascript") || mime.contains("json") || mime.contains("svg");
            WebResourceResponse res = new WebResourceResponse(mime, text ? "utf-8" : null, in);
            HashMap<String, String> h = new HashMap<>();
            h.put("Cache-Control", "no-cache");
            res.setResponseHeaders(h);
            return res;
        } catch (IOException e) {
            return notFound();
        }
    }

    WebResourceResponse notFound() {
        return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", new HashMap<>(), new ByteArrayInputStream(new byte[0]));
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int r;
        while ((r = in.read(buf)) > 0) bo.write(buf, 0, r);
        in.close();
        return bo.toByteArray();
    }

    InputStream inject(InputStream in) throws IOException {
        String html = new String(readAll(in), StandardCharsets.UTF_8);
        int at = html.indexOf("<head>");
        html = at >= 0 ? html.substring(0, at + 6) + SHIM + html.substring(at + 6) : SHIM + html;
        return new ByteArrayInputStream(html.getBytes(StandardCharsets.UTF_8));
    }

    static String mime(String p) {
        String l = p.toLowerCase();
        if (l.endsWith(".html")) return "text/html";
        if (l.endsWith(".js") || l.endsWith(".mjs")) return "text/javascript";
        if (l.endsWith(".css")) return "text/css";
        if (l.endsWith(".json")) return "application/json";
        if (l.endsWith(".webmanifest")) return "application/manifest+json";
        if (l.endsWith(".svg")) return "image/svg+xml";
        if (l.endsWith(".png")) return "image/png";
        if (l.endsWith(".jpg") || l.endsWith(".jpeg")) return "image/jpeg";
        if (l.endsWith(".webp")) return "image/webp";
        if (l.endsWith(".woff2")) return "font/woff2";
        return "application/octet-stream";
    }

    class Client extends WebViewClient {
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
            return serve(r.getUrl());
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
            Uri u = r.getUrl();
            if (HOST.equals(u.getHost())) return false;
            try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception e) { /* no app for link */ }
            return true;
        }

        @Override
        public void onPageStarted(WebView v, String url, android.graphics.Bitmap icon) {
            pageReady = false;
        }

        @Override
        public void onPageFinished(WebView v, String url) {
            pageReady = true;
            if (shared != null) deliver();
        }
    }

    class Chrome extends WebChromeClient {
        @Override
        public boolean onShowFileChooser(WebView w, ValueCallback<Uri[]> cb, FileChooserParams params) {
            if (fileCb != null) fileCb.onReceiveValue(null);
            fileCb = cb;
            try {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("application/pdf");
                startActivityForResult(i, PICK);
                return true;
            } catch (Exception e) {
                fileCb = null;
                return false;
            }
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != PICK || fileCb == null) return;
        Uri[] out = (res == RESULT_OK && data != null && data.getData() != null) ? new Uri[]{data.getData()} : null;
        fileCb.onReceiveValue(out);
        fileCb = null;
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }
}
