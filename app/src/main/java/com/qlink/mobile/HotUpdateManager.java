package com.qlink.mobile;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * 移动端前端热更新管理器：
 * 从 PC 端 :47996/mobile-bundle/manifest 拉取最新前端静态包 -> SHA-256 校验 -> 原子切换 web_active/。
 * 配合 5 秒启动看门狗：如果新版白屏/崩溃，自动清空 web_active 回滚到 APK 内置 assets/mobile/。
 */
public final class HotUpdateManager {
    private final File activeDir;
    private final File stagingDir;
    private final File versionFile;

    public HotUpdateManager(Context context) {
        File base = context.getFilesDir();
        this.activeDir = new File(base, "web_active");
        this.stagingDir = new File(base, "web_staging");
        this.versionFile = new File(base, "web_active_version.txt");
    }

    public boolean hasActiveBundle() {
        return new File(activeDir, "index.html").isFile();
    }

    public File getActiveDir() {
        return activeDir;
    }

    public void rollbackToBuiltin() {
        deleteRecursive(activeDir);
        if (versionFile.exists()) {
            //noinspection ResultOfMethodCallIgnored
            versionFile.delete();
        }
    }

    public JSONObject checkAndUpdate(String baseUrl, String token, String certSha256) {
        JSONObject out = new JSONObject();
        try {
            if (baseUrl == null || baseUrl.trim().isEmpty()) {
                out.put("ok", false);
                out.put("error", "未配置网关地址");
                return out;
            }
            if (token == null || token.trim().isEmpty()) {
                out.put("ok", false);
                out.put("error", "未配置安全令牌");
                return out;
            }
            String cleanBase = baseUrl.trim().replaceAll("/+$", "");
            OkHttpClient client = cleanBase.startsWith("https://")
                    ? PinnedHttpClientFactory.createPinnedClient(certSha256)
                    : PinnedHttpClientFactory.getPublicClient();

            Request manifestReq = new Request.Builder()
                    .url(cleanBase + "/mobile-bundle/manifest")
                    .header("x-qlink-mobile-token", token.trim())
                    .get()
                    .build();

            JSONObject manifest;
            try (Response resp = client.newCall(manifestReq).execute()) {
                if (!resp.isSuccessful() || resp.body() == null) {
                    out.put("ok", false);
                    out.put("error", "检查热更新失败 (HTTP " + resp.code() + ")");
                    return out;
                }
                manifest = new JSONObject(resp.body().string());
            }

            String remoteVersion = manifest.optString("version", "");
            String remoteBundleHash = manifest.optString("bundleHash", remoteVersion);
            String currentHash = readLocalVersion();
            if (!remoteBundleHash.isEmpty() && remoteBundleHash.equals(currentHash) && hasActiveBundle()) {
                out.put("ok", true);
                out.put("updated", false);
                out.put("version", remoteVersion);
                return out;
            }

            JSONArray files = manifest.optJSONArray("files");
            if (files == null || files.length() == 0) {
                out.put("ok", true);
                out.put("updated", false);
                return out;
            }

            deleteRecursive(stagingDir);
            if (!stagingDir.mkdirs()) {
                throw new IllegalStateException("无法创建暂存目录");
            }

            for (int i = 0; i < files.length(); i++) {
                JSONObject item = files.getJSONObject(i);
                // PC 端 /mobile-bundle/manifest 返回 { path, size, sha256 }，同时兼容 name 字段
                String relPath = item.optString("path", item.optString("name", "")).trim();
                String expectedSha = item.optString("sha256", "").toLowerCase(Locale.US);
                if (relPath.isEmpty() || relPath.contains("..") || relPath.startsWith("/") || relPath.startsWith("\\")) {
                    throw new SecurityException("非法更新文件路径: " + relPath);
                }

                Request fileReq = new Request.Builder()
                        .url(cleanBase + "/mobile-bundle/file/" + relPath)
                        .header("x-qlink-mobile-token", token.trim())
                        .get()
                        .build();

                byte[] bytes;
                try (Response fResp = client.newCall(fileReq).execute()) {
                    if (!fResp.isSuccessful() || fResp.body() == null) {
                        throw new IllegalStateException("下载文件失败: " + relPath);
                    }
                    bytes = fResp.body().bytes();
                }

                if (!expectedSha.isEmpty()) {
                    String actual = sha256Hex(bytes);
                    if (!expectedSha.equals(actual)) {
                        throw new SecurityException("文件校验失败: " + relPath);
                    }
                }

                File dst = new File(stagingDir, relPath);
                File parent = dst.getParentFile();
                if (parent != null && !parent.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    parent.mkdirs();
                }
                try (FileOutputStream fos = new FileOutputStream(dst)) {
                    fos.write(bytes);
                }
            }

            if (!new File(stagingDir, "index.html").isFile()) {
                throw new IllegalStateException("热更新包缺少 index.html");
            }

            deleteRecursive(activeDir);
            if (!stagingDir.renameTo(activeDir)) {
                throw new IllegalStateException("切换热更新目录失败");
            }
            writeLocalVersion(remoteBundleHash);

            out.put("ok", true);
            out.put("updated", true);
            out.put("version", remoteVersion);
        } catch (Exception e) {
            deleteRecursive(stagingDir);
            try {
                out.put("ok", false);
                out.put("error", e.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    private String readLocalVersion() {
        if (!versionFile.isFile()) return "";
        try (FileInputStream fis = new FileInputStream(versionFile);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[1024];
            int n;
            while ((n = fis.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8).trim();
        } catch (Exception e) {
            return "";
        }
    }

    private void writeLocalVersion(String v) throws Exception {
        try (FileOutputStream fos = new FileOutputStream(versionFile)) {
            fos.write((v == null ? "" : v).getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String sha256Hex(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(data);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(String.format(Locale.US, "%02x", b));
        }
        return sb.toString();
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursive(c);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
