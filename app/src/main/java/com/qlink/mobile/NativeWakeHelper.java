package com.qlink.mobile;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.Iterator;
import java.util.Locale;

import org.json.JSONObject;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * 原生离线唤醒引擎：三台电脑全关机时，手机依然能直接发送 UDP 魔术包或直连巴法云开机卡。
 */
public final class NativeWakeHelper {
    private static final MediaType JSON_TYPE = MediaType.get("application/json; charset=utf-8");

    private NativeWakeHelper() {}

    public static JSONObject sendWol(String macRaw, String host, int port) {
        JSONObject out = new JSONObject();
        try {
            byte[] macBytes = parseMac(macRaw);
            byte[] packet = new byte[6 + 16 * 6];
            for (int i = 0; i < 6; i++) packet[i] = (byte) 0xFF;
            for (int i = 6; i < packet.length; i += 6) {
                System.arraycopy(macBytes, 0, packet, i, 6);
            }
            String targetHost = (host == null || host.trim().isEmpty()) ? "255.255.255.255" : host.trim();
            int targetPort = (port > 0 && port <= 65535) ? port : 9;
            InetAddress address = InetAddress.getByName(targetHost);

            try (DatagramSocket socket = new DatagramSocket()) {
                socket.setBroadcast(true);
                DatagramPacket dp = new DatagramPacket(packet, packet.length, address, targetPort);
                for (int i = 0; i < 3; i++) {
                    socket.send(dp);
                    if (i < 2) Thread.sleep(80);
                }
            }
            out.put("ok", true);
            out.put("message", "已发送网络唤醒包至 " + targetHost + ":" + targetPort);
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", e.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    public static JSONObject triggerWebhook(String url, String method, String headersJson, String bodyStr) {
        JSONObject out = new JSONObject();
        try {
            if (url == null || (!url.startsWith("https://") && !url.startsWith("http://"))) {
                out.put("ok", false);
                out.put("error", "无效的触发地址");
                return out;
            }
            String httpMethod = (method == null || method.trim().isEmpty()) ? "POST" : method.trim().toUpperCase(Locale.US);
            Request.Builder rb = new Request.Builder().url(url.trim());
            if (headersJson != null && !headersJson.trim().isEmpty()) {
                JSONObject hObj = new JSONObject(headersJson);
                Iterator<String> keys = hObj.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    rb.header(k, hObj.optString(k, ""));
                }
            }
            if ("GET".equals(httpMethod)) {
                rb.get();
            } else {
                RequestBody body = RequestBody.create(bodyStr == null ? "" : bodyStr, JSON_TYPE);
                rb.method(httpMethod, body);
            }
            OkHttpClient client = PinnedHttpClientFactory.getPublicClient();
            try (Response resp = client.newCall(rb.build()).execute()) {
                String respText = resp.body() != null ? resp.body().string() : "";
                out.put("ok", resp.isSuccessful());
                out.put("status", resp.code());
                out.put("body", respText);
                if (!resp.isSuccessful()) {
                    out.put("error", "云端返回 HTTP " + resp.code());
                }
            }
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", e.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    private static byte[] parseMac(String raw) {
        if (raw == null) throw new IllegalArgumentException("MAC 地址为空");
        String hex = raw.replaceAll("[^0-9a-fA-F]", "");
        if (hex.length() != 12) throw new IllegalArgumentException("MAC 地址格式无效");
        byte[] bytes = new byte[6];
        for (int i = 0; i < 6; i++) {
            bytes[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return bytes;
    }
}
