package th.drone.spraycalc;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import android.window.OnBackInvokedDispatcher;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends Activity {

    private static final String APP_HOST = "appassets.local";
    private static final String APP_URL = "https://" + APP_HOST + "/index.html";
    private static final int COLOR_GREEN = Color.parseColor("#166534");
    private static final int COLOR_CREAM = Color.parseColor("#F3F0E3");

    // OTA configuration (GitHub raw public repo)
    private static final String OTA_MANIFEST_URL =
            "https://raw.githubusercontent.com/peerapoltakawee-dev/drone-spray-calc/main/ota/version.json";
    private static final String OTA_INDEX_FALLBACK_URL =
            "https://raw.githubusercontent.com/peerapoltakawee-dev/drone-spray-calc/main/ota/index.html";
    private static final int BUNDLED_WEB_VERSION = 1;
    private static final String PREFS_NAME = "ota_prefs";
    private static final String KEY_STORED_WEB_VERSION = "stored_web_version";
    private static final String KEY_STORED_WEB_LABEL = "stored_web_label";
    private static final String KEY_LAST_CHECK_MS = "last_check_ms";
    private static final long AUTO_CHECK_INTERVAL_MS = 15L * 60L * 1000L; // 15 min
    private static final long READY_WATCHDOG_MS = 12_000L;

    private static final String OVERRIDE_DIR = "web_override";
    private static final String OVERRIDE_FILE = "index.html";

    private WebView webView;
    private View statusBarScrim;
    private View navBarScrim;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean isCheckingUpdate = new AtomicBoolean(false);
    private volatile boolean currentLoadIsOverride = false;
    private volatile boolean appReadyReceived = false;
    private Runnable watchdogRunnable;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        cleanupStaleOverrideIfApkNewer();

        Window window = getWindow();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            window.setStatusBarColor(COLOR_GREEN);
            window.setNavigationBarColor(COLOR_CREAM);
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false);
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(COLOR_CREAM);

        statusBarScrim = new View(this);
        statusBarScrim.setBackgroundColor(COLOR_GREEN);
        root.addView(statusBarScrim, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0));

        webView = new WebView(this);
        webView.setBackgroundColor(COLOR_CREAM);
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        root.addView(webView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        navBarScrim = new View(this);
        navBarScrim.setBackgroundColor(COLOR_CREAM);
        root.addView(navBarScrim, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0));

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                android.graphics.Insets sys = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                android.graphics.Insets ime = insets.getInsets(WindowInsets.Type.ime());

                ViewGroup.LayoutParams topLp = statusBarScrim.getLayoutParams();
                if (topLp.height != sys.top) {
                    topLp.height = sys.top;
                    statusBarScrim.setLayoutParams(topLp);
                }

                int bottomHeight = Math.max(sys.bottom, ime.bottom);
                ViewGroup.LayoutParams botLp = navBarScrim.getLayoutParams();
                if (botLp.height != bottomHeight) {
                    botLp.height = bottomHeight;
                    navBarScrim.setLayoutParams(botLp);
                }

                root.setPadding(sys.left, 0, sys.right, 0);
                return WindowInsets.CONSUMED;
            });
        }

        setContentView(root);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            root.post(() -> {
                WindowInsetsController controller = window.getInsetsController();
                if (controller != null) {
                    controller.setSystemBarsAppearance(
                            WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS |
                                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                    );
                }
            });
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            window.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        settings.setTextZoom(100);
        settings.setMediaPlaybackRequiresUserGesture(true);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setSupportZoom(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            settings.setForceDark(WebSettings.FORCE_DARK_OFF);
        }

        webView.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");
        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (uri != null && APP_HOST.equalsIgnoreCase(uri.getHost())) {
                    String path = uri.getPath();
                    if (path == null || path.isEmpty() || "/".equals(path)) {
                        path = "/index.html";
                    }
                    String assetPath = path.startsWith("/") ? path.substring(1) : path;
                    if (!assetPath.contains("..")) {
                        if ("index.html".equals(assetPath)) {
                            return serveIndexHtml();
                        }
                        try {
                            InputStream is = getAssets().open(assetPath);
                            String mime = getMimeType(assetPath);
                            Map<String, String> headers = new HashMap<>();
                            headers.put("Cache-Control", "no-cache");
                            return new WebResourceResponse(mime, "UTF-8", 200, "OK", headers, is);
                        } catch (IOException ignored) {
                            return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", null, null);
                        }
                    }
                }
                return super.shouldInterceptRequest(view, request);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (uri == null) return false;
                if (APP_HOST.equalsIgnoreCase(uri.getHost())) {
                    return false;
                }
                openExternalUrl(uri.toString());
                return true;
            }
        });

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    this::handleBackAction
            );
        }

        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState);
        } else {
            loadAppWithWatchdog();
        }

        // Silent OTA check on startup
        mainHandler.postDelayed(() -> triggerUpdateCheck(false), 1500L);
    }

    @Override
    protected void onResume() {
        super.onResume();
        long lastCheck = getOtaPrefs().getLong(KEY_LAST_CHECK_MS, 0L);
        if (System.currentTimeMillis() - lastCheck > AUTO_CHECK_INTERVAL_MS) {
            triggerUpdateCheck(false);
        }
    }

    private void loadAppWithWatchdog() {
        appReadyReceived = false;
        if (watchdogRunnable != null) {
            mainHandler.removeCallbacks(watchdogRunnable);
        }
        watchdogRunnable = () -> {
            if (!appReadyReceived && currentLoadIsOverride) {
                // Roll back broken override cleanly to bundled safe version
                deleteOverride();
                currentLoadIsOverride = false;
                if (webView != null) {
                    webView.loadUrl(APP_URL);
                }
            }
        };
        mainHandler.postDelayed(watchdogRunnable, READY_WATCHDOG_MS);
        webView.loadUrl(APP_URL);
    }

    private WebResourceResponse serveIndexHtml() {
        Map<String, String> headers = new HashMap<>();
        headers.put("Cache-Control", "no-store");
        File override = getOverrideFile();
        int storedVer = getOtaPrefs().getInt(KEY_STORED_WEB_VERSION, BUNDLED_WEB_VERSION);
        if (override.exists() && override.length() > 1000 && storedVer > BUNDLED_WEB_VERSION) {
            try {
                InputStream is = new FileInputStream(override);
                currentLoadIsOverride = true;
                return new WebResourceResponse("text/html", "UTF-8", 200, "OK", headers, is);
            } catch (IOException ignored) {
                currentLoadIsOverride = false;
            }
        }
        currentLoadIsOverride = false;
        try {
            InputStream is = getAssets().open("index.html");
            return new WebResourceResponse("text/html", "UTF-8", 200, "OK", headers, is);
        } catch (IOException e) {
            return new WebResourceResponse("text/plain", "UTF-8", 500, "Error", null, null);
        }
    }

    private SharedPreferences getOtaPrefs() {
        return getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
    }

    private File getOverrideFile() {
        File dir = new File(getFilesDir(), OVERRIDE_DIR);
        return new File(dir, OVERRIDE_FILE);
    }

    private void deleteOverride() {
        File override = getOverrideFile();
        if (override.exists()) {
            //noinspection ResultOfMethodCallIgnored
            override.delete();
        }
        getOtaPrefs().edit()
                .remove(KEY_STORED_WEB_VERSION)
                .remove(KEY_STORED_WEB_LABEL)
                .apply();
    }

    private void cleanupStaleOverrideIfApkNewer() {
        int storedVer = getOtaPrefs().getInt(KEY_STORED_WEB_VERSION, BUNDLED_WEB_VERSION);
        if (BUNDLED_WEB_VERSION >= storedVer && getOverrideFile().exists()) {
            deleteOverride();
        }
    }

    private int getCurrentWebVersion() {
        int stored = getOtaPrefs().getInt(KEY_STORED_WEB_VERSION, BUNDLED_WEB_VERSION);
        if (stored > BUNDLED_WEB_VERSION && getOverrideFile().exists()) {
            return stored;
        }
        return BUNDLED_WEB_VERSION;
    }

    private String getCurrentVersionLabel() {
        int stored = getOtaPrefs().getInt(KEY_STORED_WEB_VERSION, BUNDLED_WEB_VERSION);
        if (stored > BUNDLED_WEB_VERSION && getOverrideFile().exists()) {
            String label = getOtaPrefs().getString(KEY_STORED_WEB_LABEL, null);
            if (label != null && !label.isEmpty()) return label;
        }
        return getApkVersionName();
    }

    private String getApkVersionName() {
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            return info.versionName != null ? info.versionName : "1.0.0";
        } catch (Exception e) {
            return "1.0.0";
        }
    }

    private int getApkVersionCode() {
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                return (int) info.getLongVersionCode();
            }
            //noinspection deprecation
            return info.versionCode;
        } catch (Exception e) {
            return 1;
        }
    }

    private void triggerUpdateCheck(boolean manual) {
        if (!isCheckingUpdate.compareAndSet(false, true)) {
            if (manual) {
                sendOtaEvent("checking", getCurrentVersionLabel(), "กำลังเช็กอัปเดต...", "");
            }
            return;
        }
        if (manual) {
            sendOtaEvent("checking", getCurrentVersionLabel(), "กำลังเช็กอัปเดต...", "");
        }
        executor.execute(() -> {
            try {
                getOtaPrefs().edit().putLong(KEY_LAST_CHECK_MS, System.currentTimeMillis()).apply();
                String manifestUrl = OTA_MANIFEST_URL + "?t=" + System.currentTimeMillis();
                byte[] rawManifest = httpGetBytes(manifestUrl, 6000, 10000);
                JSONObject manifest = new JSONObject(new String(rawManifest, StandardCharsets.UTF_8));

                int remoteApkCode = manifest.optInt("apkVersionCode", getApkVersionCode());
                String remoteApkLabel = manifest.optString("apkVersionName", getApkVersionName());
                String remoteApkUrl = manifest.optString("apkUrl", "");

                if (remoteApkCode > getApkVersionCode() && !remoteApkUrl.isEmpty()) {
                    sendOtaEvent("apk_available", remoteApkLabel,
                            manifest.optString("notes", "มีเวอร์ชันแอป (APK) ใหม่"),
                            remoteApkUrl);
                    return;
                }

                int remoteWebVer = manifest.optInt("webVersion", 1);
                String remoteLabel = manifest.optString("versionLabel", "1.0." + remoteWebVer);
                String remoteSha256 = manifest.optString("sha256", "").trim().toLowerCase();
                String remoteIndexUrl = manifest.optString("indexUrl", OTA_INDEX_FALLBACK_URL);
                String notes = manifest.optString("notes", "");

                int currentWebVer = getCurrentWebVersion();
                if (remoteWebVer > currentWebVer) {
                    if (manual) {
                        sendOtaEvent("downloading", remoteLabel, "กำลังดาวน์โหลดเวอร์ชัน " + remoteLabel + "...", "");
                    }
                    String dlUrl = remoteIndexUrl + (remoteIndexUrl.contains("?") ? "&" : "?")
                            + "v=" + remoteWebVer + "&t=" + System.currentTimeMillis();
                    byte[] newHtml = httpGetBytes(dlUrl, 8000, 20000);

                    if (newHtml.length < 10000) {
                        throw new IOException("ไฟล์อัปเดตไม่สมบูรณ์");
                    }
                    String actualSha = sha256Hex(newHtml);
                    if (!remoteSha256.isEmpty() && !remoteSha256.equals(actualSha)) {
                        throw new IOException("ตรวจสอบความถูกต้องไฟล์ไม่ผ่าน");
                    }

                    File overrideDir = new File(getFilesDir(), OVERRIDE_DIR);
                    if (!overrideDir.exists() && !overrideDir.mkdirs()) {
                        throw new IOException("สร้างโฟลเดอร์อัปเดตไม่สำเร็จ");
                    }
                    File tmp = new File(overrideDir, OVERRIDE_FILE + ".tmp");
                    try (FileOutputStream fos = new FileOutputStream(tmp)) {
                        fos.write(newHtml);
                        fos.getFD().sync();
                    }
                    File target = getOverrideFile();
                    if (target.exists() && !target.delete()) {
                        // Continue and attempt rename
                    }
                    if (!tmp.renameTo(target)) {
                        throw new IOException("บันทึกไฟล์อัปเดตไม่สำเร็จ");
                    }

                    getOtaPrefs().edit()
                            .putInt(KEY_STORED_WEB_VERSION, remoteWebVer)
                            .putString(KEY_STORED_WEB_LABEL, remoteLabel)
                            .apply();

                    sendOtaEvent("ready", remoteLabel,
                            notes.isEmpty() ? "อัปเดตพร้อมใช้งาน กดเพื่อรีโหลดได้เลย" : notes,
                            "");
                } else if (manual) {
                    sendOtaEvent("up_to_date", getCurrentVersionLabel(), "เป็นเวอร์ชันล่าสุดแล้ว", "");
                }
            } catch (Exception e) {
                if (manual) {
                    sendOtaEvent("error", getCurrentVersionLabel(), "เช็กอัปเดตไม่ได้ ลองใหม่เมื่อมีเน็ต", "");
                }
            } finally {
                isCheckingUpdate.set(false);
            }
        });
    }

    private void sendOtaEvent(String status, String version, String message, String url) {
        mainHandler.post(() -> {
            if (webView == null) return;
            try {
                JSONObject obj = new JSONObject();
                obj.put("status", status);
                obj.put("version", version);
                obj.put("message", message);
                obj.put("url", url);
                obj.put("currentVersion", getCurrentVersionLabel());
                String js = "if(window.__onOtaEvent){window.__onOtaEvent(" + obj.toString() + ");}";
                webView.evaluateJavascript(js, null);
            } catch (Exception ignored) {
            }
        });
    }

    private byte[] httpGetBytes(String urlStr, int connectTimeout, int readTimeout) throws IOException {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(connectTimeout);
            conn.setReadTimeout(readTimeout);
            conn.setUseCaches(false);
            conn.setRequestProperty("Cache-Control", "no-cache");
            conn.setInstanceFollowRedirects(true);
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code);
            }
            try (InputStream is = conn.getInputStream();
                 ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) != -1) {
                    bos.write(buf, 0, n);
                }
                return bos.toByteArray();
            }
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(data);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private void openExternalUrl(String urlStr) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(urlStr));
            startActivity(intent);
        } catch (Exception ignored) {
        }
    }

    private void handleBackAction() {
        if (webView == null) {
            finish();
            return;
        }
        webView.evaluateJavascript(
                "(function(){ return window.__handleAndroidBack ? Boolean(window.__handleAndroidBack()) : false; })()",
                value -> {
                    if (!"true".equals(value)) {
                        finish();
                    }
                }
        );
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        handleBackAction();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (webView != null) {
            webView.saveState(outState);
        }
    }

    @Override
    protected void onDestroy() {
        if (watchdogRunnable != null) {
            mainHandler.removeCallbacks(watchdogRunnable);
        }
        executor.shutdownNow();
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    private static String getMimeType(String path) {
        String lower = path.toLowerCase();
        if (lower.endsWith(".html") || lower.endsWith(".htm")) return "text/html";
        if (lower.endsWith(".js") || lower.endsWith(".mjs")) return "application/javascript";
        if (lower.endsWith(".css")) return "text/css";
        if (lower.endsWith(".woff2")) return "font/woff2";
        if (lower.endsWith(".woff")) return "font/woff";
        if (lower.endsWith(".ttf")) return "font/ttf";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".json")) return "application/json";
        return "application/octet-stream";
    }

    private File collectionFile(String name) {
        String safe = name == null ? "default" : name.replaceAll("[^a-zA-Z0-9_-]", "_");
        return new File(getFilesDir(), "db_" + safe + ".json");
    }

    public class AndroidBridge {

        @JavascriptInterface
        public synchronized String loadCollection(String collection) {
            File file = collectionFile(collection);
            if (!file.exists()) {
                return "";
            }
            try (FileInputStream fis = new FileInputStream(file);
                 ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                byte[] buf = new byte[4096];
                int read;
                while ((read = fis.read(buf)) != -1) {
                    bos.write(buf, 0, read);
                }
                return new String(bos.toByteArray(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                return "";
            }
        }

        @JavascriptInterface
        public synchronized boolean saveCollection(String collection, String json) {
            File target = collectionFile(collection);
            File tmp = new File(getFilesDir(), target.getName() + ".tmp");
            byte[] data = (json == null ? "" : json).getBytes(StandardCharsets.UTF_8);
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(data);
                fos.getFD().sync();
            } catch (IOException e) {
                return false;
            }
            if (target.exists() && !target.delete()) {
                // Attempt rename anyway
            }
            return tmp.renameTo(target);
        }

        @JavascriptInterface
        public boolean shareText(String title, String text) {
            try {
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType("text/plain");
                send.putExtra(Intent.EXTRA_SUBJECT, title != null ? title : "บิลฉีดยาโดรน");
                send.putExtra(Intent.EXTRA_TEXT, text != null ? text : "");
                Intent chooser = Intent.createChooser(send, title != null ? title : "แชร์บิลให้ลูกค้า");
                chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                runOnUiThread(() -> startActivity(chooser));
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public String getAppInfo() {
            try {
                JSONObject info = new JSONObject();
                info.put("apkVersionName", getApkVersionName());
                info.put("apkVersionCode", getApkVersionCode());
                info.put("webVersion", getCurrentWebVersion());
                info.put("versionLabel", getCurrentVersionLabel());
                info.put("isOverride", currentLoadIsOverride);
                return info.toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        @JavascriptInterface
        public void markAppReady() {
            appReadyReceived = true;
            mainHandler.post(() -> {
                if (watchdogRunnable != null) {
                    mainHandler.removeCallbacks(watchdogRunnable);
                }
            });
        }

        @JavascriptInterface
        public void checkForUpdate(boolean manual) {
            triggerUpdateCheck(manual);
        }

        @JavascriptInterface
        public void applyPendingUpdate() {
            mainHandler.post(() -> {
                if (webView != null) {
                    loadAppWithWatchdog();
                }
            });
        }

        @JavascriptInterface
        public void openUrl(String url) {
            if (url != null && (url.startsWith("https://") || url.startsWith("http://"))) {
                runOnUiThread(() -> openExternalUrl(url));
            }
        }
    }
}
