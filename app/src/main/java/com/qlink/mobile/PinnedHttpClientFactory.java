package com.qlink.mobile;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import okhttp3.OkHttpClient;

/**
 * 专为 QLink 自签证书网关 (:47996) 构建的 OkHttpClient：
 * 使用自定义 X509TrustManager 强校验服务端叶子证书 DER SHA-256 指纹，
 * 既 100% 防中间人攻击，又彻底解决自签证书在 Android 上的 SSLHandshakeException。
 */
public final class PinnedHttpClientFactory {
    private static volatile OkHttpClient publicClient;
    private static volatile String cachedPin;
    private static volatile OkHttpClient cachedPinnedClient;

    private PinnedHttpClientFactory() {}

    public static OkHttpClient getPublicClient() {
        if (publicClient == null) {
            synchronized (PinnedHttpClientFactory.class) {
                if (publicClient == null) {
                    publicClient = new OkHttpClient.Builder()
                            .connectTimeout(10, TimeUnit.SECONDS)
                            .readTimeout(20, TimeUnit.SECONDS)
                            .writeTimeout(30, TimeUnit.SECONDS)
                            .retryOnConnectionFailure(false)
                            .build();
                }
            }
        }
        return publicClient;
    }

    public static OkHttpClient createPinnedClient(final String expectedSha256Hex) {
        final String cleanPin = normalizeHex(expectedSha256Hex);
        if (!cleanPin.isEmpty() && cleanPin.equals(cachedPin) && cachedPinnedClient != null) {
            return cachedPinnedClient;
        }
        synchronized (PinnedHttpClientFactory.class) {
            if (!cleanPin.isEmpty() && cleanPin.equals(cachedPin) && cachedPinnedClient != null) {
                return cachedPinnedClient;
            }
            try {
                X509TrustManager trustManager = new X509TrustManager() {
                    @Override
                    public void checkClientTrusted(X509Certificate[] chain, String authType) {}

                    @Override
                    public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                        if (chain == null || chain.length == 0) {
                            throw new CertificateException("服务端未提供证书");
                        }
                        if (cleanPin.isEmpty()) {
                            // 尚未扫码绑定指纹前拒绝不可信连接
                            throw new CertificateException("尚未绑定电脑证书指纹，请先扫码配对");
                        }
                        try {
                            MessageDigest md = MessageDigest.getInstance("SHA-256");
                            byte[] digest = md.digest(chain[0].getEncoded());
                            String actual = bytesToHex(digest);
                            if (!cleanPin.equals(actual)) {
                                throw new CertificateException("证书指纹不匹配，已拒绝连接");
                            }
                        } catch (CertificateException ce) {
                            throw ce;
                        } catch (Exception e) {
                            throw new CertificateException("证书校验失败: " + e.getMessage(), e);
                        }
                    }

                    @Override
                    public X509Certificate[] getAcceptedIssuers() {
                        return new X509Certificate[0];
                    }
                };

                SSLContext sslContext = SSLContext.getInstance("TLS");
                sslContext.init(null, new TrustManager[]{trustManager}, new SecureRandom());

                OkHttpClient client = new OkHttpClient.Builder()
                        .sslSocketFactory(sslContext.getSocketFactory(), trustManager)
                        .hostnameVerifier((hostname, session) -> true)
                        .connectTimeout(10, TimeUnit.SECONDS)
                        .readTimeout(30, TimeUnit.SECONDS)
                        .writeTimeout(60, TimeUnit.SECONDS)
                        .retryOnConnectionFailure(false)
                        .build();
                if (!cleanPin.isEmpty()) {
                    cachedPin = cleanPin;
                    cachedPinnedClient = client;
                }
                return client;
            } catch (Exception e) {
                throw new RuntimeException("初始化加密客户端失败: " + e.getMessage(), e);
            }
        }
    }

    private static String normalizeHex(String raw) {
        if (raw == null) return "";
        return raw.replaceAll("[^0-9a-fA-F]", "").toLowerCase(Locale.US);
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b));
        }
        return sb.toString();
    }
}
