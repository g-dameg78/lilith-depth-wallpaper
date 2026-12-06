package org.lilithos.photolab;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.WallpaperManager;
import android.content.ClipData;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Color;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.provider.OpenableColumns;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.graphics.Insets;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Native Android wrapper for Lilith 4D Photo Lab.
 * Connects to a local LAN GPU Photo Lab server, enables native Android Gallery & Share-Sheet
 * photo picking, renders the full WebGL2 3D preview, downloads 60fps MP4s directly to Gallery,
 * and saves 16-bit 4D packs directly into /sdcard/Lilith4D/ for live wallpapers.
 */
public final class PhotoLabActivity extends Activity {
    private static final String TAG = "LilithPhotoLab";
    private static final String PREFS_NAME = "lilith_photolab_prefs";
    private static final String KEY_SERVER_URL = "server_url";
    private static final int REQ_WEB_FILE_CHOOSER = 1001;
    private static final int REQ_NATIVE_GALLERY = 1002;

    private final ExecutorService ioPool = Executors.newCachedThreadPool();
    private SharedPreferences prefs;
    private WebView webView;
    private TextView statusLabel;
    private ValueCallback<Uri[]> filePathCallback;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#07080D"));
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets sb = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(sb.left, sb.top, sb.right, sb.bottom);
            return insets;
        });

        // Compact native top bar: title + Gallery button + Server config + Reload
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackgroundColor(Color.parseColor("#0D0F18"));
        topBar.setPadding(dp(12), dp(8), dp(12), dp(8));

        TextView title = new TextView(this);
        title.setText("Lilith 4D Lab");
        title.setTextColor(Color.parseColor("#C5A3FF"));
        title.setTextSize(15f);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        topBar.addView(title, titleLp);

        Button pickBtn = makeBarButton("+ Gallery", "#623FA8");
        pickBtn.setOnClickListener(v -> launchNativeGalleryPicker());
        topBar.addView(pickBtn);

        Button srvBtn = makeBarButton("Server", "#232036");
        srvBtn.setOnClickListener(v -> showServerDialog(false));
        topBar.addView(srvBtn);

        Button reloadBtn = makeBarButton("↻", "#232036");
        reloadBtn.setOnClickListener(v -> loadServerPage());
        topBar.addView(reloadBtn);

        root.addView(topBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        statusLabel = new TextView(this);
        statusLabel.setBackgroundColor(Color.parseColor("#141726"));
        statusLabel.setTextColor(Color.parseColor("#9C96B4"));
        statusLabel.setTextSize(11f);
        statusLabel.setPadding(dp(12), dp(4), dp(12), dp(4));
        statusLabel.setVisibility(View.GONE);
        root.addView(statusLabel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#07080D"));
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null);

        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setAllowContentAccess(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);

        webView.addJavascriptInterface(new AndroidBridge(), "LilithAndroid");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                statusLabel.setVisibility(View.GONE);
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest req, WebResourceError err) {
                super.onReceivedError(view, req, err);
                if (req != null && req.isForMainFrame()) {
                    String msg = "Cannot reach Photo Lab server (" + getServerBaseUrl() + "). Tap 'Server' to set your GPU PC address.";
                    statusLabel.setText(msg);
                    statusLabel.setVisibility(View.VISIBLE);
                }
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(
                    WebView view,
                    ValueCallback<Uri[]> callback,
                    FileChooserParams params) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;
                try {
                    Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("image/*");
                    i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                            "image/*", "image/jpeg", "image/png", "image/webp", "image/heic", "image/x-adobe-dng", "application/octet-stream"
                    });
                    startActivityForResult(Intent.createChooser(i, "Pick a photo to turn 3D"), REQ_WEB_FILE_CHOOSER);
                    return true;
                } catch (Throwable t) {
                    filePathCallback = null;
                    Toast.makeText(PhotoLabActivity.this, "Could not open gallery: " + t.getMessage(), Toast.LENGTH_LONG).show();
                    return false;
                }
            }
        });

        webView.setDownloadListener((url, userAgent, contentDisposition, mimetype, contentLength) -> {
            String fname = guessFilename(url, mimetype);
            downloadMediaAsync(url, fname);
        });

        root.addView(webView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);

        applyIntentExtras(getIntent());
        String srv = getServerBaseUrl();
        if (srv.isEmpty()) {
            showServerDialog(true);
        } else {
            loadServerPage();
            handleIncomingShare(getIntent());
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (applyIntentExtras(intent)) {
            loadServerPage();
        }
        handleIncomingShare(intent);
    }

    private boolean applyIntentExtras(Intent intent) {
        if (intent == null) return false;
        String extraUrl = intent.getStringExtra("server_url");
        if (extraUrl != null && !extraUrl.trim().isEmpty()) {
            String norm = normalizeServerUrl(extraUrl);
            prefs.edit().putString(KEY_SERVER_URL, norm).apply();
            Log.i(TAG, "Configured server_url via intent: " + norm);
            return true;
        }
        return false;
    }

    private void handleIncomingShare(Intent intent) {
        if (intent == null || !Intent.ACTION_SEND.equals(intent.getAction())) return;
        Uri uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
        if (uri != null) {
            uploadUriToServerAsync(uri);
        }
    }

    private void launchNativeGalleryPicker() {
        if (getServerBaseUrl().isEmpty()) {
            showServerDialog(true);
            return;
        }
        try {
            Intent i = new Intent(Intent.ACTION_GET_CONTENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("image/*");
            startActivityForResult(Intent.createChooser(i, "Pick a photo from Gallery"), REQ_NATIVE_GALLERY);
        } catch (Throwable t) {
            Toast.makeText(this, "Gallery open failed: " + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_WEB_FILE_CHOOSER) {
            Uri[] result = null;
            if (resultCode == RESULT_OK && data != null) {
                Uri u = data.getData();
                if (u != null) {
                    result = new Uri[]{u};
                } else if (data.getClipData() != null) {
                    ClipData cd = data.getClipData();
                    result = new Uri[cd.getItemCount()];
                    for (int i = 0; i < cd.getItemCount(); i++) {
                        result[i] = cd.getItemAt(i).getUri();
                    }
                }
            }
            if (filePathCallback != null) {
                filePathCallback.onReceiveValue(result);
                filePathCallback = null;
            }
        } else if (requestCode == REQ_NATIVE_GALLERY) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                uploadUriToServerAsync(data.getData());
            }
        }
    }

    private void uploadUriToServerAsync(Uri uri) {
        String base = getServerBaseUrl();
        if (base.isEmpty()) {
            Toast.makeText(this, "Set Photo Lab server URL first", Toast.LENGTH_SHORT).show();
            return;
        }
        String fname = queryDisplayName(uri);
        postWebToast("Uploading " + fname + " -> generating 16-bit 3D depth on GPU...", "");
        runOnUiThread(() -> {
            statusLabel.setText("Converting " + fname + " to 3D on GPU server...");
            statusLabel.setVisibility(View.VISIBLE);
        });

        ioPool.execute(() -> {
            HttpURLConnection conn = null;
            try {
                String qs = "filename=" + URLEncoder.encode(fname, "UTF-8") + "&scene=auto&strength=0.042&focus=0.52";
                URL url = new URL(base + "/api/convert?" + qs);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(180000);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/octet-stream");

                try (InputStream is = getContentResolver().openInputStream(uri);
                     OutputStream os = conn.getOutputStream()) {
                    if (is == null) throw new RuntimeException("Cannot read selected image");
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = is.read(buf)) > 0) {
                        os.write(buf, 0, n);
                    }
                }

                int code = conn.getResponseCode();
                InputStream respIn = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
                String body = readAllString(respIn);
                if (code < 200 || code >= 300) {
                    throw new RuntimeException("HTTP " + code + ": " + body);
                }
                JSONObject j = new JSONObject(body);
                if (!j.optBoolean("ok", false)) {
                    throw new RuntimeException(j.optString("error", "Conversion failed"));
                }
                JSONObject pack = j.getJSONObject("pack");
                String packName = pack.getString("name");
                double elapsed = pack.optDouble("elapsed_sec", 0.0);

                runOnUiThread(() -> {
                    statusLabel.setVisibility(View.GONE);
                    String safeName = packName.replace("\\", "\\\\").replace("'", "\\'");
                    webView.evaluateJavascript("if (typeof refreshLibrary === 'function') refreshLibrary('" + safeName + "');", null);
                    postWebToast("Converted " + packName + " in " + elapsed + "s!", "ok");
                    Toast.makeText(this, "3D ready: " + packName, Toast.LENGTH_SHORT).show();
                });
            } catch (Throwable t) {
                Log.e(TAG, "Gallery upload/convert failed", t);
                runOnUiThread(() -> {
                    statusLabel.setVisibility(View.GONE);
                    postWebToast("Convert failed: " + t.getMessage(), "err");
                    Toast.makeText(this, "Convert failed: " + t.getMessage(), Toast.LENGTH_LONG).show();
                });
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.trim().isEmpty()) return n;
            }
        } catch (Throwable ignored) {}
        String last = uri.getLastPathSegment();
        if (last != null && !last.trim().isEmpty()) {
            int slash = last.lastIndexOf('/');
            return (slash >= 0) ? last.substring(slash + 1) : last;
        }
        return "gallery_" + (System.currentTimeMillis() / 1000) + ".jpg";
    }

    private String getServerBaseUrl() {
        return prefs.getString(KEY_SERVER_URL, "").trim();
    }

    private static String normalizeServerUrl(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) return "";
        if (!s.startsWith("http://") && !s.startsWith("https://")) {
            s = "http://" + s;
        }
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (s.endsWith("/viewer")) s = s.substring(0, s.length() - "/viewer".length());
        return s;
    }

    private void loadServerPage() {
        String base = getServerBaseUrl();
        if (base.isEmpty()) {
            showServerDialog(true);
            return;
        }
        statusLabel.setText("Connecting to " + base + " ...");
        statusLabel.setVisibility(View.VISIBLE);
        webView.loadUrl(base + "/viewer/");
    }

    private void showServerDialog(boolean required) {
        EditText input = new EditText(this);
        input.setHint("http://your-gpu-pc-ip:18404");
        input.setText(getServerBaseUrl());
        input.setSingleLine(true);

        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("Lilith 4D GPU Server")
                .setMessage("Enter the URL of your local Lilith 4D Photo Lab server (e.g. http://192.168.1.50:18404):")
                .setView(input)
                .setPositiveButton("Connect", (d, w) -> {
                    String norm = normalizeServerUrl(input.getText().toString());
                    if (!norm.isEmpty()) {
                        prefs.edit().putString(KEY_SERVER_URL, norm).apply();
                        loadServerPage();
                    }
                });
        if (!required) {
            b.setNegativeButton("Cancel", null);
        }
        b.show();
    }

    private void downloadToFile(String urlStr, File dst) throws Exception {
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(120000);
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) throw new RuntimeException("HTTP " + code + " downloading " + dst.getName());
            try (InputStream is = new BufferedInputStream(conn.getInputStream());
                 FileOutputStream fos = new FileOutputStream(dst)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = is.read(buf)) > 0) {
                    fos.write(buf, 0, n);
                }
            }
        } finally {
            conn.disconnect();
        }
    }

    private void downloadMediaAsync(String urlStr, String filename) {
        ioPool.execute(() -> {
            try {
                boolean isVideo = filename.toLowerCase().endsWith(".mp4");
                File baseDir = isVideo
                        ? new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "Lilith4D")
                        : new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Lilith4D");
                File dst = new File(baseDir, filename);
                downloadToFile(urlStr, dst);
                MediaScannerConnection.scanFile(this, new String[]{dst.getAbsolutePath()}, null, null);
                String msg = "Saved to " + (isVideo ? "Movies/Lilith4D/" : "Download/Lilith4D/") + filename;
                postWebToast(msg, "ok");
                runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show());
            } catch (Throwable t) {
                Log.e(TAG, "Download failed", t);
                postWebToast("Save failed: " + t.getMessage(), "err");
                runOnUiThread(() -> Toast.makeText(this, "Save failed: " + t.getMessage(), Toast.LENGTH_LONG).show());
            }
        });
    }

    private void savePackAsync(String stem, String colorUrl, String depthUrl, String metaUrl) {
        ioPool.execute(() -> {
            try {
                File dir = new File(Environment.getExternalStorageDirectory(), "Lilith4D");
                if (!dir.exists()) dir.mkdirs();
                // Flat sibling layout works cleanly across Android 16 & Android 17 scoped storage
                File cFile = new File(dir, stem + ".png");
                File dFile = new File(dir, stem + ".depth_rg8.png");
                File mFile = new File(dir, stem + ".parallax.json");
                downloadToFile(colorUrl, cFile);
                downloadToFile(depthUrl, dFile);
                try { downloadToFile(metaUrl, mFile); } catch (Throwable ignored) {}
                String msg = "Saved 4D pack '" + stem + "' to /sdcard/Lilith4D/";
                postWebToast(msg, "ok");
                runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show());
            } catch (Throwable t) {
                Log.e(TAG, "Save pack failed", t);
                postWebToast("Save pack failed: " + t.getMessage(), "err");
                runOnUiThread(() -> Toast.makeText(this, "Save failed: " + t.getMessage(), Toast.LENGTH_LONG).show());
            }
        });
    }

    private void postWebToast(String msg, String cls) {
        runOnUiThread(() -> {
            if (webView == null) return;
            String safeMsg = msg.replace("\\", "\\\\").replace("'", "\\'");
            String safeCls = (cls == null ? "" : cls).replace("'", "");
            webView.evaluateJavascript("if (window.__lilithAndroidToast) window.__lilithAndroidToast('" + safeMsg + "','" + safeCls + "');", null);
        });
    }

    private static String guessFilename(String url, String mime) {
        try {
            String path = new URL(url).getPath();
            int slash = path.lastIndexOf('/');
            if (slash >= 0 && slash + 1 < path.length()) return path.substring(slash + 1);
        } catch (Throwable ignored) {}
        return (mime != null && mime.contains("mp4")) ? "lilith4d.mp4" : "lilith4d.zip";
    }

    private static String readAllString(InputStream is) throws Exception {
        if (is == null) return "";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) out.write(buf, 0, n);
        return out.toString(StandardCharsets.UTF_8.name());
    }

    private Button makeBarButton(String text, String bgHex) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(12f);
        b.setBackgroundColor(Color.parseColor(bgHex));
        b.setPadding(dp(10), dp(4), dp(10), dp(4));
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(6);
        b.setLayoutParams(lp);
        return b;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        ioPool.shutdownNow();
    }

    private final class AndroidBridge {
        @JavascriptInterface
        public void downloadMedia(String url, String filename) {
            downloadMediaAsync(url, (filename == null || filename.isEmpty()) ? guessFilename(url, "") : filename);
        }

        @JavascriptInterface
        public void savePackToDevice(String stem, String colorUrl, String depthUrl, String metaUrl) {
            savePackAsync(stem, colorUrl, depthUrl, metaUrl);
        }

        @JavascriptInterface
        public void openWallpaperApp() {
            runOnUiThread(() -> {
                String[] pkgs = new String[]{
                        "org.lilithos.depthwallpaper.stationary",
                        "org.lilithos.depthwallpaper"
                };
                for (String pkg : pkgs) {
                    Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
                    if (launch != null) {
                        startActivity(launch);
                        return;
                    }
                }
                startActivity(new Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER));
            });
        }
    }
}
