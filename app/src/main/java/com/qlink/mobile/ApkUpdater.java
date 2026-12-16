package com.qlink.mobile;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.core.content.FileProvider;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * QLink Android 应用内一键在线更新管理器：
 * - 支持国内镜像加速兜底 + GitHub Releases 直连
 * - 启动静默检查（12 小时节流）+ 设置页手动检查
 * - 实时下载进度回调
 * - 文件大小 + SHA-256 哈希 + 安装包签名证书一致性三重校验
 * - Android 8+ 未知来源安装权限自动引导与授权返回后自动继续安装
 * - 启动自动清理旧安装包缓存
 */
public final class ApkUpdater {
    private static final String PREFS_NAME = "qlink_mobile_prefs";
    private static final String KEY_LAST_CHECK_MS = "apk_last_check_ms";
    private static final long CHECK_THROTTLE_MS = 12L * 60L * 60L * 1000L; // 12 hours

    private static final String VERSION_JSON_URL =
            "https://github.com/Grapeskins/qlink-android/releases/latest/download/version.json";

    private static final String[] MIRROR_PREFIXES = new String[]{
            "https://ghfast.top/",
            "https://gh-proxy.com/",
            "" // direct GitHub fallback
    };

    public interface ProgressListener {
        void onProgress(int pct, String message);
    }

    private final Context appContext;
    private final File updateDir;
    private final OkHttpClient httpClient;
    private volatile JSONObject latestManifest = null;
    private volatile File pendingInstallFile = null;

    public ApkUpdater(Context context) {
        this.appContext = context.getApplicationContext();
        this.updateDir = new File(appContext.getCacheDir(), "apk_updates");
        this.httpClient = new OkHttpClient.Builder()
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(45, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build();
    }

    public void cleanupOldApks() {
        try {
            if (!updateDir.exists()) return;
            File[] files = updateDir.listFiles();
            if (files == null) return;
            for (File f : files) {
                if (f.isFile() && f.getName().endsWith(".apk")) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        } catch (Exception ignored) {}
    }

    @SuppressWarnings("deprecation")
    public long getCurrentVersionCode() {
        try {
            PackageInfo pi = appContext.getPackageManager().getPackageInfo(appContext.getPackageName(), 0);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                return pi.getLongVersionCode();
            }
            return pi.versionCode;
        } catch (Exception e) {
            return 0L;
        }
    }

    public String getCurrentVersionName() {
        try {
            PackageInfo pi = appContext.getPackageManager().getPackageInfo(appContext.getPackageName(), 0);
            return pi.versionName != null ? pi.versionName : "4.0.0";
        } catch (Exception e) {
            return "4.0.0";
        }
    }

    public JSONObject getVersionInfoJson() {
        JSONObject out = new JSONObject();
        try {
            out.put("versionName", getCurrentVersionName());
            out.put("versionCode", getCurrentVersionCode());
        } catch (Exception ignored) {}
        return out;
    }

    public JSONObject checkForUpdate(boolean manual) {
        JSONObject out = new JSONObject();
        try {
            SharedPreferences sp = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            long now = System.currentTimeMillis();
            if (!manual) {
                long last = sp.getLong(KEY_LAST_CHECK_MS, 0L);
                if (now - last < CHECK_THROTTLE_MS) {
                    out.put("ok", true);
                    out.put("throttled", true);
                    out.put("hasUpdate", false);
                    out.put("currentVersion", getCurrentVersionName());
                    return out;
                }
            }

            JSONObject manifest = fetchVersionManifestWithFallback();
            if (manifest == null) {
                out.put("ok", false);
                out.put("hasUpdate", false);
                out.put("error", "暂时无法连接更新服务器，请检查网络后重试");
                return out;
            }

            sp.edit().putLong(KEY_LAST_CHECK_MS, now).apply();
            latestManifest = manifest;

            long remoteCode = manifest.optLong("versionCode", 0L);
            String remoteName = manifest.optString("versionName", "");
            long localCode = getCurrentVersionCode();
            boolean hasUpdate = remoteCode > localCode && !manifest.optString("downloadUrl", "").isEmpty();

            out.put("ok", true);
            out.put("hasUpdate", hasUpdate);
            out.put("currentVersion", getCurrentVersionName());
            out.put("currentVersionCode", localCode);
            out.put("versionName", remoteName);
            out.put("versionCode", remoteCode);
            out.put("size", manifest.optLong("size", 0L));
            out.put("sha256", manifest.optString("sha256", ""));
            out.put("downloadUrl", manifest.optString("downloadUrl", ""));
            out.put("releaseNotes", manifest.optString("releaseNotes", ""));
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("hasUpdate", false);
                out.put("error", e.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    public JSONObject downloadAndPrepareInstall(Activity activity, @Nullable ProgressListener listener) {
        JSONObject out = new JSONObject();
        try {
            JSONObject manifest = latestManifest;
            if (manifest == null) {
                JSONObject checked = checkForUpdate(true);
                if (!checked.optBoolean("hasUpdate", false)) {
                    out.put("ok", false);
                    out.put("error", checked.optString("error", "当前已是最新版本"));
                    return out;
                }
                manifest = latestManifest;
            }

            String downloadUrl = manifest.optString("downloadUrl", "").trim();
            long expectedSize = manifest.optLong("size", 0L);
            String expectedSha256 = manifest.optString("sha256", "").trim().toLowerCase(Locale.US);
            String versionName = manifest.optString("versionName", "latest");

            if (downloadUrl.isEmpty()) {
                out.put("ok", false);
                out.put("error", "更新清单缺少安装包下载地址");
                return out;
            }

            if (!updateDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                updateDir.mkdirs();
            }
            File targetApk = new File(updateDir, "QLink-v" + versionName.replaceAll("[^0-9A-Za-z._-]", "_") + ".apk");
            File tmpApk = new File(updateDir, targetApk.getName() + ".part");
            if (tmpApk.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmpApk.delete();
            }

            boolean downloaded = downloadFileWithMirrors(downloadUrl, tmpApk, expectedSize, listener);
            if (!downloaded) {
                if (tmpApk.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    tmpApk.delete();
                }
                out.put("ok", false);
                out.put("error", "下载安装包失败（所有镜像源均不可达），请稍后重试");
                return out;
            }

            if (listener != null) listener.onProgress(100, "正在校验安装包完整性与签名...");

            if (expectedSize > 0 && tmpApk.length() != expectedSize) {
                //noinspection ResultOfMethodCallIgnored
                tmpApk.delete();
                out.put("ok", false);
                out.put("error", "安装包大小校验不一致，已取消安装");
                return out;
            }

            if (!expectedSha256.isEmpty()) {
                String actualSha = sha256File(tmpApk);
                if (!expectedSha256.equalsIgnoreCase(actualSha)) {
                    //noinspection ResultOfMethodCallIgnored
                    tmpApk.delete();
                    out.put("ok", false);
                    out.put("error", "安装包 SHA-256 校验失败，文件可能已损坏");
                    return out;
                }
            }

            if (!verifySigningCertMatch(tmpApk)) {
                //noinspection ResultOfMethodCallIgnored
                tmpApk.delete();
                out.put("ok", false);
                out.put("error", "安装包签名与当前应用不一致，无法覆盖安装（已拦截）");
                return out;
            }

            if (targetApk.exists()) {
                //noinspection ResultOfMethodCallIgnored
                targetApk.delete();
            }
            if (!tmpApk.renameTo(targetApk)) {
                out.put("ok", false);
                out.put("error", "准备安装包文件失败");
                return out;
            }

            pendingInstallFile = targetApk;
            boolean launched = triggerInstallOrRequestPermission(activity, targetApk);
            out.put("ok", true);
            out.put("needPermission", !launched);
            out.put("message", launched
                    ? "校验通过，正在拉起系统安装界面..."
                    : "请在系统设置中允许 QLink 安装应用，返回后将自动继续安装");
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", e.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    public void resumePendingInstallIfPermitted(Activity activity) {
        File apk = pendingInstallFile;
        if (apk == null || !apk.isFile()) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (!appContext.getPackageManager().canRequestPackageInstalls()) {
                return;
            }
        }
        pendingInstallFile = null;
        launchSystemInstaller(activity, apk);
    }

    private boolean triggerInstallOrRequestPermission(Activity activity, File apkFile) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (!appContext.getPackageManager().canRequestPackageInstalls()) {
                Intent permIntent = new Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + appContext.getPackageName())
                );
                permIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                activity.runOnUiThread(() -> {
                    try {
                        activity.startActivity(permIntent);
                    } catch (Exception ignored) {}
                });
                return false;
            }
        }
        pendingInstallFile = null;
        launchSystemInstaller(activity, apkFile);
        return true;
    }

    private void launchSystemInstaller(Activity activity, File apkFile) {
        activity.runOnUiThread(() -> {
            try {
                Uri contentUri = FileProvider.getUriForFile(
                        appContext,
                        appContext.getPackageName() + ".fileprovider",
                        apkFile
                );
                Intent intent = new Intent(Intent.ACTION_VIEW);
                intent.setDataAndType(contentUri, "application/vnd.android.package-archive");
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                activity.startActivity(intent);
            } catch (Exception e) {
                try {
                    Toast.makeText(activity, "无法拉起系统安装界面：" + e.getMessage(), Toast.LENGTH_LONG).show();
                } catch (Exception ignored) {}
            }
        });
    }

    @Nullable
    private JSONObject fetchVersionManifestWithFallback() {
        for (String prefix : MIRROR_PREFIXES) {
            String url = prefix.isEmpty() ? VERSION_JSON_URL : (prefix + VERSION_JSON_URL);
            Request req = new Request.Builder()
                    .url(url)
                    .header("User-Agent", "QLink-Android/" + getCurrentVersionName())
                    .get()
                    .build();
            try (Response resp = httpClient.newCall(req).execute()) {
                if (resp.isSuccessful() && resp.body() != null) {
                    String body = resp.body().string();
                    JSONObject obj = new JSONObject(body);
                    if (obj.has("versionCode") && obj.has("downloadUrl")) {
                        return obj;
                    }
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    private boolean downloadFileWithMirrors(String rawUrl, File dst, long expectedSize, @Nullable ProgressListener listener) {
        List<String> urls = new ArrayList<>();
        if (rawUrl.startsWith("https://github.com/")) {
            for (String prefix : MIRROR_PREFIXES) {
                urls.add(prefix.isEmpty() ? rawUrl : (prefix + rawUrl));
            }
        } else {
            urls.add(rawUrl);
        }

        for (int i = 0; i < urls.size(); i++) {
            String url = urls.get(i);
            String sourceLabel = i < urls.size() - 1 ? "加速镜像" : "官方源";
            if (listener != null) listener.onProgress(0, "正在通过" + sourceLabel + "连接下载...");
            Request req = new Request.Builder()
                    .url(url)
                    .header("User-Agent", "QLink-Android/" + getCurrentVersionName())
                    .get()
                    .build();
            try (Response resp = httpClient.newCall(req).execute()) {
                if (!resp.isSuccessful() || resp.body() == null) continue;
                long contentLen = resp.body().contentLength();
                long total = contentLen > 0 ? contentLen : expectedSize;
                try (InputStream is = resp.body().byteStream();
                     FileOutputStream fos = new FileOutputStream(dst)) {
                    byte[] buf = new byte[65536];
                    long downloaded = 0;
                    int lastPct = -1;
                    int read;
                    while ((read = is.read(buf)) != -1) {
                        fos.write(buf, 0, read);
                        downloaded += read;
                        if (total > 0 && listener != null) {
                            int pct = (int) Math.min(99, (downloaded * 100L) / total);
                            if (pct != lastPct) {
                                lastPct = pct;
                                listener.onProgress(pct, "正在下载 (" + sourceLabel + ") " + pct + "%");
                            }
                        }
                    }
                    fos.flush();
                }
                if (dst.length() > 0 && isValidDownloadedApk(dst, expectedSize)) {
                    return true;
                }
                // Mirror returned HTML error page or truncated payload — delete and try next mirror
                //noinspection ResultOfMethodCallIgnored
                dst.delete();
            } catch (Exception ignored) {
                if (dst.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    dst.delete();
                }
            }
        }
        return false;
    }

    private static boolean isValidDownloadedApk(File file, long expectedSize) {
        if (file == null || !file.isFile()) return false;
        long len = file.length();
        if (len < 1024L) return false;
        if (expectedSize > 0L && len != expectedSize) return false;
        // APK files are ZIP archives starting with PK\x03\x04 (reject HTML/JSON mirror error pages)
        try (FileInputStream fis = new FileInputStream(file)) {
            byte[] header = new byte[4];
            if (fis.read(header) != 4) return false;
            return header[0] == 0x50 && header[1] == 0x4B && header[2] == 0x03 && header[3] == 0x04;
        } catch (Exception e) {
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    private boolean verifySigningCertMatch(File apkFile) {
        try {
            PackageManager pm = appContext.getPackageManager();
            Set<String> installedDigests = getCertDigests(
                    pm.getPackageInfo(
                            appContext.getPackageName(),
                            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                                    ? PackageManager.GET_SIGNING_CERTIFICATES
                                    : PackageManager.GET_SIGNATURES
                    )
            );
            PackageInfo archiveInfo = pm.getPackageArchiveInfo(
                    apkFile.getAbsolutePath(),
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                            ? PackageManager.GET_SIGNING_CERTIFICATES
                            : PackageManager.GET_SIGNATURES
            );
            if (archiveInfo == null) return false;
            Set<String> archiveDigests = getCertDigests(archiveInfo);
            if (installedDigests.isEmpty() || archiveDigests.isEmpty()) return false;
            return installedDigests.equals(archiveDigests);
        } catch (Exception e) {
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    private static Set<String> getCertDigests(@Nullable PackageInfo pi) throws Exception {
        Set<String> out = new HashSet<>();
        if (pi == null) return out;
        Signature[] sigs = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && pi.signingInfo != null) {
            SigningInfo si = pi.signingInfo;
            sigs = si.hasMultipleSigners() ? si.getApkContentsSigners() : si.getSigningCertificateHistory();
        } else if (pi.signatures != null) {
            sigs = pi.signatures;
        }
        if (sigs == null) return out;
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        for (Signature s : sigs) {
            byte[] d = md.digest(s.toByteArray());
            out.add(toHex(d));
        }
        return out;
    }

    private static String sha256File(File f) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (FileInputStream fis = new FileInputStream(f)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = fis.read(buf)) != -1) {
                    md.update(buf, 0, n);
                }
            }
            return toHex(md.digest());
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b));
        }
        return sb.toString();
    }
}
