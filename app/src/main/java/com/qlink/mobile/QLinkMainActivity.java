package com.qlink.mobile;

import android.annotation.SuppressLint;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.webkit.WebViewAssetLoader;

import com.journeyapps.barcodescanner.ScanContract;
import com.journeyapps.barcodescanner.ScanOptions;
import com.limelight.PcView;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.BufferedSink;

/**
 * QLink Android 一体化主入口：
 * - 离线优先热更新 WebView（WebViewAssetLoader + 5 秒防白屏自动回滚）
 * - 原生 QLinkBridge（自签证书 SHA-256 指纹校验、离线 WoL/巴法云开机、扫码配对、系统剪贴板、流式文件上传/下载）
 * - 同进程直连 Artemis 120FPS 硬件解码串流引擎
 */
public class QLinkMainActivity extends AppCompatActivity {
    private static final String PREFS_NAME = "qlink_mobile_prefs";
    private static final String KEY_CONFIG_JSON = "config_json";
    private static final String KEY_CERT_SHA256 = "cert_sha256";
    private static final String ASSET_ORIGIN = "https://appassets.androidplatform.net";

    private WebView webView;
    private WebViewAssetLoader assetLoader;
    private HotUpdateManager hotUpdateManager;
    private ApkUpdater apkUpdater;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Runnable hotUpdateWatchdogRunnable = null;

    private volatile boolean appReadySignaled = false;
    private boolean loadedFromHotUpdate = false;
    private String pendingScanCallbackId = null;
    private ValueCallback<Uri[]> pendingFileCallback = null;
    private PendingNativeUpload pendingNativeUpload = null;
    private String pendingVpnCallbackId = null;
    private String pendingVpnConfigJson = null;
    private volatile long ignoreClipUntil = 0L;
    private volatile String lastEmittedClipText = "";
    private volatile boolean clipBaselineCaptured = false;
    private ClipboardManager clipboardManager = null;
    private final ClipboardManager.OnPrimaryClipChangedListener clipChangedListener = () -> {
        mainHandler.post(() -> checkAndEmitPhoneClipboard(false));
    };

    private static final class PendingNativeUpload {
        final String callbackId;
        final String baseUrl;
        final String token;
        final String certSha256;
        final String deviceId;

        PendingNativeUpload(String callbackId, String baseUrl, String token, String certSha256, String deviceId) {
            this.callbackId = callbackId;
            this.baseUrl = baseUrl;
            this.token = token;
            this.certSha256 = certSha256;
            this.deviceId = deviceId;
        }
    }

    private final ActivityResultLauncher<Intent> vpnPermissionLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                String cbId = pendingVpnCallbackId;
                String cfgJson = pendingVpnConfigJson;
                pendingVpnCallbackId = null;
                pendingVpnConfigJson = null;
                if (result.getResultCode() == RESULT_OK) {
                    actuallyStartEasyTierVpn(cbId, cfgJson);
                } else if (cbId != null) {
                    JSONObject res = new JSONObject();
                    try {
                        res.put("ok", false);
                        res.put("canceled", true);
                        res.put("error", "需要授予一次性 VPN 通道权限才能跨网直连所有电脑");
                    } catch (Exception ignored) {}
                    invokeJsCallback(cbId, res.toString());
                }
            }
    );

    private final ActivityResultLauncher<ScanOptions> qrLauncher = registerForActivityResult(
            new ScanContract(),
            result -> {
                String cbId = pendingScanCallbackId;
                pendingScanCallbackId = null;
                if (cbId == null) return;
                JSONObject res = new JSONObject();
                try {
                    if (result.getContents() != null) {
                        res.put("ok", true);
                        res.put("text", result.getContents());
                    } else {
                        res.put("ok", false);
                        res.put("canceled", true);
                    }
                } catch (Exception ignored) {}
                invokeJsCallback(cbId, res.toString());
            }
    );

    private final ActivityResultLauncher<Intent> filePickerLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                List<Uri> picked = extractPickedUris(result.getResultCode(), result.getData());

                // 优先处理原生流式上传任务（绕过 WebView 自签证书与 CORS 限制）
                PendingNativeUpload nativeTask = pendingNativeUpload;
                if (nativeTask != null) {
                    pendingNativeUpload = null;
                    if (picked.isEmpty()) {
                        JSONObject res = new JSONObject();
                        try {
                            res.put("ok", false);
                            res.put("canceled", true);
                            res.put("okCount", 0);
                            res.put("total", 0);
                        } catch (Exception ignored) {}
                        invokeJsCallback(nativeTask.callbackId, res.toString());
                        return;
                    }
                    startNativeUploadBatch(nativeTask, picked);
                    return;
                }

                // 兜底：WebView 原生 <input type="file"> 回调
                ValueCallback<Uri[]> cb = pendingFileCallback;
                pendingFileCallback = null;
                if (cb == null) return;
                Uri[] uris = picked.isEmpty() ? null : picked.toArray(new Uri[0]);
                cb.onReceiveValue(uris);
            }
    );

    private List<Uri> extractPickedUris(int resultCode, @Nullable Intent data) {
        List<Uri> out = new ArrayList<>();
        if (resultCode != RESULT_OK || data == null) return out;
        if (data.getClipData() != null) {
            ClipData clip = data.getClipData();
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri u = clip.getItemAt(i).getUri();
                if (u != null) out.add(u);
            }
        } else if (data.getData() != null) {
            out.add(data.getData());
        }
        return out;
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(Color.parseColor("#090d16"));
        getWindow().setNavigationBarColor(Color.parseColor("#090d16"));

        hotUpdateManager = new HotUpdateManager(this);
        apkUpdater = new ApkUpdater(this);
        executor.execute(() -> apkUpdater.cleanupOldApks());

        // 同时挂载热更新目录 (/active/) 与 APK 内置兜底目录 (/assets/)
        WebViewAssetLoader.Builder loaderBuilder = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this));
        if (hotUpdateManager.getActiveDir().exists() || hotUpdateManager.getActiveDir().mkdirs()) {
            loaderBuilder.addPathHandler("/active/",
                    new WebViewAssetLoader.InternalStoragePathHandler(this, hotUpdateManager.getActiveDir()));
        }
        assetLoader = loaderBuilder.build();

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#090d16"));
        setContentView(webView);

        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(true);
        ws.setMediaPlaybackRequiresUserGesture(false);

        webView.addJavascriptInterface(new QLinkJsBridge(), "QLinkBridge");

        webView.setWebViewClient(new WebViewClient() {
            @Nullable
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return assetLoader.shouldInterceptRequest(request.getUrl());
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> filePathCallback, FileChooserParams fileChooserParams) {
                if (pendingFileCallback != null) {
                    pendingFileCallback.onReceiveValue(null);
                }
                pendingFileCallback = filePathCallback;
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try {
                    filePickerLauncher.launch(intent);
                    return true;
                } catch (Exception e) {
                    pendingFileCallback = null;
                    return false;
                }
            }
        });

        loadInitialBundle();

        // 注册系统剪贴板监听：手机端复制文字后自动同步给电脑（无需手动粘贴发送）
        try {
            clipboardManager = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboardManager != null) {
                clipboardManager.addPrimaryClipChangedListener(clipChangedListener);
            }
        } catch (Exception ignored) {}
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (apkUpdater != null) {
            apkUpdater.resumePendingInstallIfPermitted(this);
        }
        mainHandler.postDelayed(() -> checkAndEmitPhoneClipboard(true), 350);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            mainHandler.postDelayed(() -> checkAndEmitPhoneClipboard(true), 200);
        }
    }

    private void checkAndEmitPhoneClipboard(boolean allowBaselineCapture) {
        if (webView == null || !appReadySignaled) return;
        if (System.currentTimeMillis() < ignoreClipUntil) return;
        try {
            ClipboardManager cm = clipboardManager != null
                    ? clipboardManager
                    : (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) {
                if (allowBaselineCapture) clipBaselineCaptured = true;
                return;
            }
            ClipData clip = cm.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) {
                if (allowBaselineCapture) clipBaselineCaptured = true;
                return;
            }
            CharSequence cs = clip.getItemAt(0).coerceToText(this);
            if (cs == null) {
                if (allowBaselineCapture) clipBaselineCaptured = true;
                return;
            }
            String text = cs.toString();
            if (text.isEmpty() || text.length() > 512 * 1024) {
                if (allowBaselineCapture) clipBaselineCaptured = true;
                return;
            }
            if (!clipBaselineCaptured && allowBaselineCapture) {
                // 冷启动首次读取仅记录当前基线，避免把打开 App 前手机里的旧剪贴板误推覆盖电脑剪贴板
                lastEmittedClipText = text;
                clipBaselineCaptured = true;
                return;
            }
            clipBaselineCaptured = true;
            if (text.equals(lastEmittedClipText)) return;
            lastEmittedClipText = text;
            String js = "window.__qlinkPhoneClipboardChanged && window.__qlinkPhoneClipboardChanged(" + JSONObject.quote(text) + ");";
            webView.evaluateJavascript(js, null);
        } catch (Exception ignored) {}
    }

    private void cancelHotUpdateWatchdog() {
        if (hotUpdateWatchdogRunnable != null) {
            mainHandler.removeCallbacks(hotUpdateWatchdogRunnable);
            hotUpdateWatchdogRunnable = null;
        }
    }

    private void loadInitialBundle() {
        cancelHotUpdateWatchdog();
        appReadySignaled = false;
        loadedFromHotUpdate = hotUpdateManager.hasActiveBundle();
        String url = loadedFromHotUpdate
                ? (ASSET_ORIGIN + "/active/index.html")
                : (ASSET_ORIGIN + "/assets/mobile/index.html");
        webView.loadUrl(url);

        if (loadedFromHotUpdate) {
            // 5 秒启动看门狗：热更新包若异常白屏则自动回滚到内置包（可取消，防止重复触发泄漏）
            hotUpdateWatchdogRunnable = () -> {
                hotUpdateWatchdogRunnable = null;
                if (!appReadySignaled && !isFinishing() && !isDestroyed()) {
                    hotUpdateManager.rollbackToBuiltin();
                    Toast.makeText(this, "热更新包异常，已自动回滚到内置版本", Toast.LENGTH_SHORT).show();
                    if (webView != null) {
                        webView.loadUrl(ASSET_ORIGIN + "/assets/mobile/index.html");
                    }
                }
            };
            mainHandler.postDelayed(hotUpdateWatchdogRunnable, 5000);
        }
    }

    private void emitApkProgress(int pct, String message) {
        mainHandler.post(() -> {
            if (webView == null) return;
            try {
                JSONObject ev = new JSONObject();
                ev.put("pct", pct);
                ev.put("message", message == null ? "" : message);
                String js = "window.__qlinkApkProgress && window.__qlinkApkProgress(" + JSONObject.quote(ev.toString()) + ");";
                webView.evaluateJavascript(js, null);
            } catch (Exception ignored) {}
        });
    }

    private void invokeJsCallback(final String cbId, final String jsonPayload) {
        if (cbId == null || cbId.isEmpty()) return;
        mainHandler.post(() -> {
            if (webView == null) return;
            String quoted = JSONObject.quote(jsonPayload == null ? "{}" : jsonPayload);
            String js = "window.__qlinkNativeCb && window.__qlinkNativeCb(" + JSONObject.quote(cbId) + ", " + quoted + ");";
            webView.evaluateJavascript(js, null);
        });
    }

    private void emitUploadProgress(int index, int total, String fileName, int pct) {
        mainHandler.post(() -> {
            if (webView == null) return;
            try {
                JSONObject ev = new JSONObject();
                ev.put("index", index);
                ev.put("total", total);
                ev.put("fileName", fileName);
                ev.put("pct", pct);
                String js = "window.__qlinkUploadProgress && window.__qlinkUploadProgress(" + JSONObject.quote(ev.toString()) + ");";
                webView.evaluateJavascript(js, null);
            } catch (Exception ignored) {}
        });
    }

    private void startNativeUploadBatch(PendingNativeUpload task, List<Uri> uris) {
        executor.execute(() -> {
            JSONObject out = new JSONObject();
            int okCount = 0;
            String lastError = "";
            try {
                String cleanBase = task.baseUrl.trim().replaceAll("/+$", "");
                String pin = resolvePin(task.certSha256);
                OkHttpClient client = cleanBase.startsWith("https://") && !pin.isEmpty()
                        ? PinnedHttpClientFactory.createPinnedClient(pin)
                        : PinnedHttpClientFactory.getPublicClient();

                String devId = (task.deviceId == null || task.deviceId.trim().isEmpty()) ? "local" : task.deviceId.trim();
                ContentResolver resolver = getContentResolver();

                for (int i = 0; i < uris.size(); i++) {
                    Uri uri = uris.get(i);
                    String fileName = queryDisplayName(resolver, uri);
                    long totalBytes = queryFileSize(resolver, uri);
                    final int fileIdx = i;
                    final int totalFiles = uris.size();
                    emitUploadProgress(fileIdx, totalFiles, fileName, 0);

                    String encodedName = URLEncoder.encode(fileName, "UTF-8").replace("+", "%20");
                    String encodedDev = URLEncoder.encode(devId, "UTF-8").replace("+", "%20");
                    String encodedSender = URLEncoder.encode("QLink 手机端", "UTF-8").replace("+", "%20");
                    String uploadUrl = cleanBase + "/api/upload?deviceId=" + encodedDev + "&name=" + encodedName;

                    RequestBody streamBody = new RequestBody() {
                        @Nullable
                        @Override
                        public MediaType contentType() {
                            return MediaType.parse("application/octet-stream");
                        }

                        @Override
                        public long contentLength() {
                            return totalBytes >= 0 ? totalBytes : -1L;
                        }

                        @Override
                        public void writeTo(@NonNull BufferedSink sink) throws IOException {
                            try (InputStream is = resolver.openInputStream(uri)) {
                                if (is == null) throw new IOException("无法读取所选文件");
                                byte[] buf = new byte[65536];
                                long sent = 0;
                                int lastPct = -1;
                                int read;
                                while ((read = is.read(buf)) != -1) {
                                    sink.write(buf, 0, read);
                                    sent += read;
                                    if (totalBytes > 0) {
                                        int pct = (int) Math.min(100, (sent * 100L) / totalBytes);
                                        if (pct != lastPct) {
                                            lastPct = pct;
                                            emitUploadProgress(fileIdx, totalFiles, fileName, pct);
                                        }
                                    }
                                }
                                emitUploadProgress(fileIdx, totalFiles, fileName, 100);
                            }
                        }
                    };

                    Request req = new Request.Builder()
                            .url(uploadUrl)
                            .header("x-qlink-mobile-token", task.token == null ? "" : task.token.trim())
                            .header("x-file-name", encodedName)
                            .header("x-sender", encodedSender)
                            .post(streamBody)
                            .build();

                    try (Response resp = client.newCall(req).execute()) {
                        if (resp.isSuccessful()) {
                            okCount++;
                        } else {
                            lastError = "上传 " + fileName + " 失败 (HTTP " + resp.code() + ")";
                        }
                    } catch (Exception e) {
                        lastError = "上传 " + fileName + " 失败: " + e.getMessage();
                    }
                }
                out.put("ok", okCount > 0);
                out.put("okCount", okCount);
                out.put("total", uris.size());
                if (!lastError.isEmpty()) out.put("error", lastError);
            } catch (Exception e) {
                try {
                    out.put("ok", false);
                    out.put("okCount", okCount);
                    out.put("total", uris.size());
                    out.put("error", e.getMessage());
                } catch (Exception ignored) {}
            }
            invokeJsCallback(task.callbackId, out.toString());
        });
    }

    private String queryDisplayName(ContentResolver resolver, Uri uri) {
        String name = "mobile-file.bin";
        try (Cursor c = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String val = c.getString(idx);
                    if (val != null && !val.trim().isEmpty()) name = val.trim();
                }
            }
        } catch (Exception ignored) {}
        return name;
    }

    private long queryFileSize(ContentResolver resolver, Uri uri) {
        try (Cursor c = resolver.query(uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.SIZE);
                if (idx >= 0 && !c.isNull(idx)) return c.getLong(idx);
            }
        } catch (Exception ignored) {}
        return -1L;
    }

    private String resolvePin(@Nullable String certSha256) {
        if (certSha256 != null && !certSha256.trim().isEmpty()) {
            return certSha256.trim();
        }
        return prefs().getString(KEY_CERT_SHA256, "");
    }

    private void launchArtemisStream(@Nullable String hostOrPayload) {
        mainHandler.post(() -> {
            String host = "";
            String devName = "";
            if (hostOrPayload != null && !hostOrPayload.trim().isEmpty()) {
                String trimmed = hostOrPayload.trim();
                if (trimmed.startsWith("{")) {
                    try {
                        JSONObject obj = new JSONObject(trimmed);
                        host = obj.optString("host", "");
                        if (host.isEmpty()) host = obj.optString("publicHost", "");
                        if (host.isEmpty()) host = obj.optString("virtualIp", "");
                        devName = obj.optString("name", "");
                    } catch (Exception ignored) {
                        host = trimmed;
                    }
                } else {
                    host = trimmed;
                }
            }
            Intent intent = new Intent(QLinkMainActivity.this, PcView.class);
            if (!host.isEmpty()) {
                intent.putExtra("qlink_target_host", host);
                intent.putExtra("qlink_auto_launch_desktop", true);
            }
            startActivity(intent);
            if (!host.isEmpty()) {
                String label = devName.isEmpty() ? host : (devName + " (" + host + ")");
                Toast.makeText(QLinkMainActivity.this, "正在直连远程桌面：" + label, Toast.LENGTH_SHORT).show();
            }
        });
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
        cancelHotUpdateWatchdog();
        mainHandler.removeCallbacksAndMessages(null);
        try {
            if (clipboardManager != null) {
                clipboardManager.removePrimaryClipChangedListener(clipChangedListener);
            }
        } catch (Exception ignored) {}
        executor.shutdownNow();
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    private SharedPreferences prefs() {
        return getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    private final class QLinkJsBridge {
        @JavascriptInterface
        public boolean isNativeApp() {
            return true;
        }

        @JavascriptInterface
        public void notifyAppReady() {
            appReadySignaled = true;
            mainHandler.post(QLinkMainActivity.this::cancelHotUpdateWatchdog);
        }

        @JavascriptInterface
        public void notifyReady() {
            appReadySignaled = true;
            mainHandler.post(QLinkMainActivity.this::cancelHotUpdateWatchdog);
        }

        @JavascriptInterface
        public String getOverlaySettings() {
            JSONObject obj = new JSONObject();
            try {
                boolean enabled = prefs().getBoolean("qlink_hud_enabled", false);
                boolean topRight = prefs().getBoolean("qlink_hud_top_right", true);
                obj.put("enabled", enabled);
                obj.put("corner", topRight ? "top-right" : "top-left");
            } catch (Exception ignored) {}
            return obj.toString();
        }

        @JavascriptInterface
        public void setOverlaySettings(boolean enabled, String corner) {
            boolean topRight = !"top-left".equals(corner);
            prefs().edit()
                    .putBoolean("qlink_hud_enabled", enabled)
                    .putBoolean("qlink_hud_top_right", topRight)
                    .apply();
        }

        @JavascriptInterface
        public String getAppVersionInfo() {
            return apkUpdater != null ? apkUpdater.getVersionInfoJson().toString() : "{}";
        }

        @JavascriptInterface
        public void checkApkUpdate(String callbackId, boolean manual) {
            executor.execute(() -> {
                JSONObject res = apkUpdater != null
                        ? apkUpdater.checkForUpdate(manual)
                        : new JSONObject();
                invokeJsCallback(callbackId, res.toString());
            });
        }

        @JavascriptInterface
        public void downloadAndInstallApk(String callbackId) {
            executor.execute(() -> {
                JSONObject res = apkUpdater != null
                        ? apkUpdater.downloadAndPrepareInstall(QLinkMainActivity.this, QLinkMainActivity.this::emitApkProgress)
                        : new JSONObject();
                invokeJsCallback(callbackId, res.toString());
            });
        }

        @JavascriptInterface
        public String loadConfigJson() {
            return prefs().getString(KEY_CONFIG_JSON, "{}");
        }

        @JavascriptInterface
        public void saveConfigJson(String json) {
            String safe = (json == null || json.trim().isEmpty()) ? "{}" : json;
            prefs().edit().putString(KEY_CONFIG_JSON, safe).apply();
            try {
                JSONObject obj = new JSONObject(safe);
                String fp = obj.optString("certSha256", "");
                if (!fp.isEmpty()) {
                    prefs().edit().putString(KEY_CERT_SHA256, fp).apply();
                }
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public String getGatewayBase() {
            try {
                JSONObject obj = new JSONObject(prefs().getString(KEY_CONFIG_JSON, "{}"));
                return obj.optString("baseUrl", "");
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public String getToken() {
            try {
                JSONObject obj = new JSONObject(prefs().getString(KEY_CONFIG_JSON, "{}"));
                return obj.optString("token", "");
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public void scanQrCode(String callbackId) {
            mainHandler.post(() -> {
                pendingScanCallbackId = callbackId;
                ScanOptions opts = new ScanOptions();
                opts.setPrompt("扫描电脑端 QLink 设置页的绑定二维码");
                opts.setBeepEnabled(false);
                opts.setOrientationLocked(true);
                qrLauncher.launch(opts);
            });
        }

        @JavascriptInterface
        public String readClipboard() {
            final AtomicReference<String> ref = new AtomicReference<>("");
            final CountDownLatch latch = new CountDownLatch(1);
            mainHandler.post(() -> {
                try {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null && cm.hasPrimaryClip()) {
                        ClipData clip = cm.getPrimaryClip();
                        if (clip != null && clip.getItemCount() > 0) {
                            CharSequence cs = clip.getItemAt(0).coerceToText(QLinkMainActivity.this);
                            if (cs != null) ref.set(cs.toString());
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    latch.countDown();
                }
            });
            try {
                latch.await(1500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {}
            return ref.get();
        }

        @JavascriptInterface
        public boolean writeClipboard(String text) {
            final AtomicBoolean ok = new AtomicBoolean(false);
            final CountDownLatch latch = new CountDownLatch(1);
            final String safeText = text == null ? "" : text;
            ignoreClipUntil = System.currentTimeMillis() + 2500L;
            lastEmittedClipText = safeText;
            clipBaselineCaptured = true;
            mainHandler.post(() -> {
                try {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("QLink", safeText));
                        ok.set(true);
                    }
                } catch (Exception ignored) {
                } finally {
                    latch.countDown();
                }
            });
            try {
                latch.await(1500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {}
            return ok.get();
        }

        @JavascriptInterface
        public void apiRequest(String callbackId, String method, String url, String headersJson, String body, String certSha256) {
            executor.execute(() -> {
                JSONObject out = new JSONObject();
                try {
                    String pin = resolvePin(certSha256);
                    OkHttpClient client = url.startsWith("https://") && !pin.isEmpty()
                            ? PinnedHttpClientFactory.createPinnedClient(pin)
                            : PinnedHttpClientFactory.getPublicClient();

                    String m = (method == null || method.trim().isEmpty()) ? "GET" : method.trim().toUpperCase(Locale.US);
                    Request.Builder rb = new Request.Builder().url(url);
                    if (headersJson != null && !headersJson.trim().isEmpty()) {
                        JSONObject hObj = new JSONObject(headersJson);
                        Iterator<String> keys = hObj.keys();
                        while (keys.hasNext()) {
                            String k = keys.next();
                            rb.header(k, hObj.optString(k, ""));
                        }
                    }
                    if ("GET".equals(m) || "HEAD".equals(m)) {
                        rb.method(m, null);
                    } else {
                        MediaType mt = MediaType.get("application/json; charset=utf-8");
                        rb.method(m, RequestBody.create(body == null ? "" : body, mt));
                    }
                    try (Response resp = client.newCall(rb.build()).execute()) {
                        String respBody = resp.body() != null ? resp.body().string() : "";
                        out.put("ok", resp.isSuccessful());
                        out.put("status", resp.code());
                        out.put("body", respBody);
                    }
                } catch (Exception e) {
                    try {
                        out.put("ok", false);
                        out.put("status", 0);
                        out.put("error", e.getMessage());
                    } catch (Exception ignored) {}
                }
                invokeJsCallback(callbackId, out.toString());
            });
        }

        @JavascriptInterface
        public void pickAndUploadFiles(String callbackId, String baseUrl, String token, String certSha256, String deviceId) {
            mainHandler.post(() -> {
                if (baseUrl == null || baseUrl.trim().isEmpty()) {
                    JSONObject err = new JSONObject();
                    try {
                        err.put("ok", false);
                        err.put("error", "未配置网关地址，请先扫码绑定电脑");
                    } catch (Exception ignored) {}
                    invokeJsCallback(callbackId, err.toString());
                    return;
                }
                pendingNativeUpload = new PendingNativeUpload(callbackId, baseUrl, token, certSha256, deviceId);
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try {
                    filePickerLauncher.launch(intent);
                } catch (Exception e) {
                    pendingNativeUpload = null;
                    JSONObject err = new JSONObject();
                    try {
                        err.put("ok", false);
                        err.put("error", "无法打开文件选择器: " + e.getMessage());
                    } catch (Exception ignored) {}
                    invokeJsCallback(callbackId, err.toString());
                }
            });
        }

        @JavascriptInterface
        public void downloadFile(String callbackId, String url, String fileName, String token, String certSha256) {
            executor.execute(() -> {
                JSONObject out = new JSONObject();
                try {
                    if (url == null || url.trim().isEmpty()) {
                        throw new IllegalArgumentException("下载地址为空");
                    }
                    String safeName = (fileName == null || fileName.trim().isEmpty())
                            ? "qlink-download.bin"
                            : fileName.trim().replaceAll("[\\\\/:*?\"<>|]", "_");

                    String pin = resolvePin(certSha256);
                    OkHttpClient client = url.startsWith("https://") && !pin.isEmpty()
                            ? PinnedHttpClientFactory.createPinnedClient(pin)
                            : PinnedHttpClientFactory.getPublicClient();

                    Request req = new Request.Builder()
                            .url(url.trim())
                            .header("x-qlink-mobile-token", token == null ? "" : token.trim())
                            .get()
                            .build();

                    long totalWritten = 0;
                    String savedDesc;
                    try (Response resp = client.newCall(req).execute()) {
                        if (!resp.isSuccessful() || resp.body() == null) {
                            throw new IOException("下载失败 (HTTP " + resp.code() + ")");
                        }
                        try (InputStream is = resp.body().byteStream()) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                ContentValues cv = new ContentValues();
                                cv.put(MediaStore.Downloads.DISPLAY_NAME, safeName);
                                cv.put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream");
                                cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/QLink");
                                ContentResolver resolver = getContentResolver();
                                Uri itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                                if (itemUri == null) throw new IOException("无法创建下载文件");
                                try (OutputStream os = resolver.openOutputStream(itemUri)) {
                                    if (os == null) throw new IOException("无法写入下载目录");
                                    totalWritten = copyStream(is, os);
                                }
                                savedDesc = "Downloads/QLink/" + safeName;
                            } else {
                                File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                                if (dir == null) dir = getFilesDir();
                                File qlinkDir = new File(dir, "QLink");
                                if (!qlinkDir.exists()) {
                                    //noinspection ResultOfMethodCallIgnored
                                    qlinkDir.mkdirs();
                                }
                                File dst = new File(qlinkDir, safeName);
                                try (OutputStream os = new FileOutputStream(dst)) {
                                    totalWritten = copyStream(is, os);
                                }
                                savedDesc = dst.getAbsolutePath();
                            }
                        }
                    }

                    out.put("ok", true);
                    out.put("fileName", safeName);
                    out.put("bytes", totalWritten);
                    out.put("savedPath", savedDesc);
                } catch (Exception e) {
                    try {
                        out.put("ok", false);
                        out.put("error", e.getMessage());
                    } catch (Exception ignored) {}
                }
                invokeJsCallback(callbackId, out.toString());
            });
        }

        @JavascriptInterface
        public void sendOfflineWake(String callbackId, String payloadJson) {
            executor.execute(() -> {
                JSONObject out = new JSONObject();
                try {
                    JSONObject p = new JSONObject(payloadJson);
                    if (p.has("mode")) {
                        out = executeWakeMode(p);
                    } else if (p.has("powerControl")) {
                        out = executeDeviceOfflineWake(p.optJSONObject("powerControl"));
                    } else {
                        out.put("ok", false);
                        out.put("error", "未提供有效的离线唤醒配置");
                    }
                } catch (Exception e) {
                    try {
                        out.put("ok", false);
                        out.put("error", e.getMessage());
                    } catch (Exception ignored) {}
                }
                invokeJsCallback(callbackId, out.toString());
            });
        }

        @JavascriptInterface
        public void checkHotUpdate(String callbackId, String baseUrl, String token, String certSha256) {
            executor.execute(() -> {
                String pin = resolvePin(certSha256);
                JSONObject res = hotUpdateManager.checkAndUpdate(baseUrl, token, pin);
                invokeJsCallback(callbackId, res.toString());
                if (res.optBoolean("updated", false)) {
                    mainHandler.postDelayed(() -> loadInitialBundle(), 600);
                }
            });
        }

        @JavascriptInterface
        public void openNativeStream(@NonNull String host) {
            launchArtemisStream(host);
        }

        @JavascriptInterface
        public void launchStream(@NonNull String payloadJson) {
            launchArtemisStream(payloadJson);
        }

        @JavascriptInterface
        public String getMeshStatus() {
            return EasyTierVpnService.getStatusJson().toString();
        }

        @JavascriptInterface
        public void startMeshVpn(String callbackId, String configJson) {
            mainHandler.post(() -> {
                if (!EasyTierNative.isAvailable()) {
                    JSONObject err = EasyTierVpnService.getStatusJson();
                    try {
                        err.put("ok", false);
                        err.put("error", "内置跨网直连内核暂不可用: " + EasyTierNative.getLastError());
                    } catch (Exception ignored) {}
                    invokeJsCallback(callbackId, err.toString());
                    return;
                }
                Intent prep = VpnService.prepare(QLinkMainActivity.this);
                if (prep != null) {
                    pendingVpnCallbackId = callbackId;
                    pendingVpnConfigJson = configJson;
                    try {
                        vpnPermissionLauncher.launch(prep);
                    } catch (Exception e) {
                        pendingVpnCallbackId = null;
                        pendingVpnConfigJson = null;
                        JSONObject err = new JSONObject();
                        try {
                            err.put("ok", false);
                            err.put("error", "无法弹出 VPN 授权框: " + e.getMessage());
                        } catch (Exception ignored) {}
                        invokeJsCallback(callbackId, err.toString());
                    }
                } else {
                    actuallyStartEasyTierVpn(callbackId, configJson);
                }
            });
        }

        @JavascriptInterface
        public void stopMeshVpn(String callbackId) {
            mainHandler.post(() -> {
                try {
                    Intent intent = new Intent(QLinkMainActivity.this, EasyTierVpnService.class);
                    intent.setAction(EasyTierVpnService.ACTION_STOP);
                    startService(intent);
                } catch (Exception ignored) {}
                executor.execute(() -> {
                    try { Thread.sleep(300); } catch (InterruptedException ignored) {}
                    JSONObject st = EasyTierVpnService.getStatusJson();
                    try { st.put("ok", true); } catch (Exception ignored) {}
                    invokeJsCallback(callbackId, st.toString());
                });
            });
        }
    }

    private void actuallyStartEasyTierVpn(@Nullable String callbackId, @Nullable String configJson) {
        try {
            JSONObject cfg = (configJson != null && !configJson.trim().isEmpty())
                    ? new JSONObject(configJson)
                    : new JSONObject();
            String roomName = cfg.optString("roomName", "qlink-room");
            String roomSecret = cfg.optString("roomSecret", "");
            org.json.JSONArray peersArr = cfg.optJSONArray("publicPeers");
            String peersJson = peersArr != null ? peersArr.toString() : "[]";
            String hostname = "QLink-" + Build.MODEL.replaceAll("[^A-Za-z0-9_-]", "");

            Intent intent = new Intent(this, EasyTierVpnService.class);
            intent.setAction(EasyTierVpnService.ACTION_START);
            intent.putExtra(EasyTierVpnService.EXTRA_ROOM_NAME, roomName);
            intent.putExtra(EasyTierVpnService.EXTRA_ROOM_SECRET, roomSecret);
            intent.putExtra(EasyTierVpnService.EXTRA_PEERS_JSON, peersJson);
            intent.putExtra(EasyTierVpnService.EXTRA_HOSTNAME, hostname);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent);
            } else {
                startService(intent);
            }

            if (callbackId != null) {
                executor.execute(() -> {
                    for (int i = 0; i < 30; i++) {
                        JSONObject st = EasyTierVpnService.getStatusJson();
                        if (st.optBoolean("running", false)) {
                            try { st.put("ok", true); } catch (Exception ignored) {}
                            invokeJsCallback(callbackId, st.toString());
                            return;
                        }
                        if (!st.optBoolean("connecting", false) && !st.optString("error", "").isEmpty()) {
                            try { st.put("ok", false); } catch (Exception ignored) {}
                            invokeJsCallback(callbackId, st.toString());
                            return;
                        }
                        try { Thread.sleep(150); } catch (InterruptedException ignored) { break; }
                    }
                    JSONObject st = EasyTierVpnService.getStatusJson();
                    try { st.put("ok", st.optBoolean("running", false)); } catch (Exception ignored) {}
                    invokeJsCallback(callbackId, st.toString());
                });
            }
        } catch (Exception e) {
            if (callbackId != null) {
                JSONObject err = new JSONObject();
                try {
                    err.put("ok", false);
                    err.put("error", e.getMessage());
                } catch (Exception ignored) {}
                invokeJsCallback(callbackId, err.toString());
            }
        }
    }

    private JSONObject executeWakeMode(JSONObject p) throws Exception {
        String mode = p.optString("mode", "wol");
        if ("bemfa".equals(mode)) {
            JSONObject body = new JSONObject();
            body.put("uid", p.optString("uid", ""));
            body.put("topic", p.optString("topic", ""));
            body.put("type", p.optInt("type", p.optInt("protocolType", 1)));
            body.put("msg", p.optString("msg", "on"));
            return NativeWakeHelper.triggerWebhook("https://apis.bemfa.com/va/postJsonMsg", "POST", null, body.toString());
        } else if ("webhook".equals(mode)) {
            return NativeWakeHelper.triggerWebhook(
                    p.optString("url", ""),
                    p.optString("method", "POST"),
                    p.optString("headersJson", ""),
                    p.optString("body", "")
            );
        } else {
            return NativeWakeHelper.sendWol(
                    p.optString("mac", ""),
                    p.optString("host", "255.255.255.255"),
                    p.optInt("port", 9)
            );
        }
    }

    private JSONObject executeDeviceOfflineWake(@Nullable JSONObject pc) throws Exception {
        JSONObject fail = new JSONObject();
        if (pc == null) {
            fail.put("ok", false);
            fail.put("error", "该设备未配置离线唤醒通道");
            return fail;
        }
        String primary = pc.optString("primary", "bemfa");
        String[] order = "wol".equals(primary)
                ? new String[]{"wol", "bemfa", "webhook"}
                : ("webhook".equals(primary)
                ? new String[]{"webhook", "bemfa", "wol"}
                : new String[]{"bemfa", "wol", "webhook"});

        String lastErr = "该设备未配置可用的离线唤醒通道";
        for (String channel : order) {
            if ("bemfa".equals(channel)) {
                JSONObject b = pc.optJSONObject("bemfa");
                if (b != null && b.optBoolean("enabled", false)
                        && !b.optString("uid", "").isEmpty()
                        && !b.optString("topic", "").isEmpty()) {
                    JSONObject body = new JSONObject();
                    body.put("uid", b.optString("uid", ""));
                    body.put("topic", b.optString("topic", ""));
                    body.put("type", b.optInt("protocolType", 1));
                    body.put("msg", b.optString("bootCmd", "on"));
                    JSONObject r = NativeWakeHelper.triggerWebhook("https://apis.bemfa.com/va/postJsonMsg", "POST", null, body.toString());
                    if (r.optBoolean("ok", false)) {
                        r.put("message", "已通过手机直连巴法云发送开机指令");
                        return r;
                    }
                    lastErr = r.optString("error", "巴法云唤醒失败");
                }
            } else if ("wol".equals(channel)) {
                JSONObject w = pc.optJSONObject("wol");
                if (w != null && w.optBoolean("enabled", false) && !w.optString("mac", "").isEmpty()) {
                    String mac = w.optString("mac", "");
                    String broadcast = w.optString("broadcast", "").trim();
                    if (broadcast.isEmpty()) broadcast = w.optString("host", "").trim();
                    if (broadcast.isEmpty()) broadcast = "255.255.255.255";
                    int lanPort = w.optInt("lanPort", w.optInt("port", 9));
                    String wanHost = w.optString("wanHost", "").trim();
                    int wanPort = w.optInt("wanPort", 9009);

                    JSONObject lanRes = NativeWakeHelper.sendWol(mac, broadcast, lanPort);
                    boolean anyOk = lanRes.optBoolean("ok", false);
                    StringBuilder msg = new StringBuilder();
                    if (anyOk) msg.append(broadcast).append(":").append(lanPort);

                    if (!wanHost.isEmpty()) {
                        JSONObject wanRes = NativeWakeHelper.sendWol(mac, wanHost, wanPort);
                        if (wanRes.optBoolean("ok", false)) {
                            if (msg.length() > 0) msg.append(" & ");
                            msg.append(wanHost).append(":").append(wanPort);
                            anyOk = true;
                        } else if (!anyOk) {
                            lastErr = wanRes.optString("error", "WoL 公网唤醒失败");
                        }
                    }

                    if (anyOk) {
                        JSONObject okOut = new JSONObject();
                        okOut.put("ok", true);
                        okOut.put("message", "已发送网络唤醒包至 " + msg);
                        return okOut;
                    }
                    lastErr = lanRes.optString("error", "WoL 唤醒失败");
                }
            } else if ("webhook".equals(channel)) {
                JSONObject wh = pc.optJSONObject("webhook");
                if (wh != null && wh.optBoolean("enabled", false) && !wh.optString("bootUrl", "").isEmpty()) {
                    Object hdrs = wh.opt("headers");
                    String headersJson = hdrs instanceof JSONObject ? hdrs.toString() : wh.optString("headers", "");
                    JSONObject r = NativeWakeHelper.triggerWebhook(
                            wh.optString("bootUrl", ""),
                            wh.optString("method", "POST"),
                            headersJson,
                            wh.optString("body", "")
                    );
                    if (r.optBoolean("ok", false)) {
                        r.put("message", "已通过手机直连 Webhook 发送开机指令");
                        return r;
                    }
                    lastErr = r.optString("error", "Webhook 唤醒失败");
                }
            }
        }
        fail.put("ok", false);
        fail.put("error", lastErr);
        return fail;
    }

    private static long copyStream(InputStream is, OutputStream os) throws IOException {
        byte[] buf = new byte[65536];
        long total = 0;
        int n;
        while ((n = is.read(buf)) != -1) {
            os.write(buf, 0, n);
            total += n;
        }
        os.flush();
        return total;
    }
}
