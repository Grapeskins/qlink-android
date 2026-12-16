package com.qlink.mobile;

import android.annotation.SuppressLint;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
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

import java.util.Iterator;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * QLink Android 一体化主入口：
 * - 离线优先热更新 WebView（WebViewAssetLoader + 5 秒防白屏自动回滚）
 * - 原生 QLinkBridge（自签证书指纹校验、离线 WoL/巴法云开机、扫码配对、系统剪贴板、文件选择上传）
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
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private volatile boolean appReadySignaled = false;
    private boolean loadedFromHotUpdate = false;
    private String pendingScanCallbackId = null;
    private ValueCallback<Uri[]> pendingFileCallback = null;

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
                ValueCallback<Uri[]> cb = pendingFileCallback;
                pendingFileCallback = null;
                if (cb == null) return;
                Uri[] uris = null;
                if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                    Intent data = result.getData();
                    if (data.getClipData() != null) {
                        ClipData clip = data.getClipData();
                        uris = new Uri[clip.getItemCount()];
                        for (int i = 0; i < clip.getItemCount(); i++) {
                            uris[i] = clip.getItemAt(i).getUri();
                        }
                    } else if (data.getData() != null) {
                        uris = new Uri[]{data.getData()};
                    }
                }
                cb.onReceiveValue(uris);
            }
    );

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(Color.parseColor("#090d16"));
        getWindow().setNavigationBarColor(Color.parseColor("#090d16"));

        hotUpdateManager = new HotUpdateManager(this);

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
    }

    private void loadInitialBundle() {
        appReadySignaled = false;
        loadedFromHotUpdate = hotUpdateManager.hasActiveBundle();
        String url = loadedFromHotUpdate
                ? (ASSET_ORIGIN + "/active/index.html")
                : (ASSET_ORIGIN + "/assets/mobile/index.html");
        webView.loadUrl(url);

        if (loadedFromHotUpdate) {
            // 5 秒启动看门狗：热更新包若异常白屏则自动回滚到内置包
            mainHandler.postDelayed(() -> {
                if (!appReadySignaled && !isFinishing()) {
                    hotUpdateManager.rollbackToBuiltin();
                    Toast.makeText(this, "热更新包异常，已自动回滚到内置版本", Toast.LENGTH_SHORT).show();
                    webView.loadUrl(ASSET_ORIGIN + "/assets/mobile/index.html");
                }
            }, 5000);
        }
    }

    private void invokeJsCallback(final String cbId, final String jsonPayload) {
        mainHandler.post(() -> {
            if (webView == null) return;
            String quoted = JSONObject.quote(jsonPayload == null ? "{}" : jsonPayload);
            String js = "window.__qlinkNativeCb && window.__qlinkNativeCb(" + JSONObject.quote(cbId) + ", " + quoted + ");";
            webView.evaluateJavascript(js, null);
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
        }

        @JavascriptInterface
        public String loadConfigJson() {
            return prefs().getString(KEY_CONFIG_JSON, "{}");
        }

        @JavascriptInterface
        public void saveConfigJson(String json) {
            prefs().edit().putString(KEY_CONFIG_JSON, json == null ? "{}" : json).apply();
            try {
                JSONObject obj = new JSONObject(json);
                String fp = obj.optString("certSha256", "");
                if (!fp.isEmpty()) {
                    prefs().edit().putString(KEY_CERT_SHA256, fp).apply();
                }
            } catch (Exception ignored) {}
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
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm == null || !cm.hasPrimaryClip()) return "";
                ClipData clip = cm.getPrimaryClip();
                if (clip == null || clip.getItemCount() == 0) return "";
                CharSequence cs = clip.getItemAt(0).coerceToText(QLinkMainActivity.this);
                return cs == null ? "" : cs.toString();
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public boolean writeClipboard(String text) {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm == null) return false;
                cm.setPrimaryClip(ClipData.newPlainText("QLink", text == null ? "" : text));
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public void apiRequest(String callbackId, String method, String url, String headersJson, String body, String certSha256) {
            executor.execute(() -> {
                JSONObject out = new JSONObject();
                try {
                    String pin = (certSha256 != null && !certSha256.trim().isEmpty())
                            ? certSha256.trim()
                            : prefs().getString(KEY_CERT_SHA256, "");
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
        public void sendOfflineWake(String callbackId, String payloadJson) {
            executor.execute(() -> {
                JSONObject out = new JSONObject();
                try {
                    JSONObject p = new JSONObject(payloadJson);
                    String mode = p.optString("mode", "wol");
                    if ("bemfa".equals(mode)) {
                        JSONObject body = new JSONObject();
                        body.put("uid", p.optString("uid", ""));
                        body.put("topic", p.optString("topic", ""));
                        body.put("type", p.optInt("type", 1));
                        body.put("msg", p.optString("msg", "on"));
                        out = NativeWakeHelper.triggerWebhook("https://apis.bemfa.com/va/postJsonMsg", "POST", null, body.toString());
                    } else if ("webhook".equals(mode)) {
                        out = NativeWakeHelper.triggerWebhook(
                                p.optString("url", ""),
                                p.optString("method", "POST"),
                                p.optString("headersJson", ""),
                                p.optString("body", "")
                        );
                    } else {
                        out = NativeWakeHelper.sendWol(
                                p.optString("mac", ""),
                                p.optString("host", "255.255.255.255"),
                                p.optInt("port", 9)
                        );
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
                JSONObject res = hotUpdateManager.checkAndUpdate(baseUrl, token, certSha256);
                invokeJsCallback(callbackId, res.toString());
                if (res.optBoolean("updated", false)) {
                    mainHandler.post(() -> loadInitialBundle());
                }
            });
        }

        @JavascriptInterface
        public void openNativeStream(@NonNull String host) {
            mainHandler.post(() -> {
                // 直接唤起同进程 Artemis 原生串流大厅（内置完整 120FPS 硬件解码引擎）
                Intent intent = new Intent(QLinkMainActivity.this, PcView.class);
                intent.putExtra("qlink_target_host", host);
                startActivity(intent);
            });
        }
    }
}
