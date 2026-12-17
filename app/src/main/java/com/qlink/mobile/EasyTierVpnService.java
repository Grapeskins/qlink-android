package com.qlink.mobile;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.VpnService;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * QLink 内置 EasyTier 跨网直连引擎（Split-Tunnel VpnService）：
 * - 仅路由 10.144.0.0/16 虚拟内网流量，不影响手机正常 5G/Wi-Fi 上网与代理
 * - 无需路由器端口映射、公网 IP 或 DDNS，手机在任何网络下均可直连家里/公司全部电脑
 */
public class EasyTierVpnService extends VpnService {
    private static final String TAG = "QLinkEasyTierVPN";
    private static final String CHANNEL_ID = "qlink_easytier_vpn";
    private static final int NOTIFICATION_ID = 47996;
    private static final String INSTANCE_NAME = "qlink-mobile";

    public static final String ACTION_START = "com.qlink.mobile.EASYTIER_START";
    public static final String ACTION_STOP = "com.qlink.mobile.EASYTIER_STOP";
    public static final String EXTRA_ROOM_NAME = "room_name";
    public static final String EXTRA_ROOM_SECRET = "room_secret";
    public static final String EXTRA_PEERS_JSON = "peers_json";
    public static final String EXTRA_HOSTNAME = "hostname";

    private static final List<String> DEFAULT_PUBLIC_PEERS = Arrays.asList(
            "tcp://public.easytier.top:11010",
            "tcp://public.easytier.cn:11010",
            "udp://public.easytier.top:11010"
    );

    private static volatile boolean sRunning = false;
    private static volatile boolean sConnecting = false;
    private static volatile String sVirtualIp = "";
    private static volatile String sRoomName = "";
    private static volatile String sLastError = "";

    private final ExecutorService vpnExecutor = Executors.newSingleThreadExecutor();
    private ParcelFileDescriptor tunPfd = null;

    public static boolean isRunning() {
        return sRunning;
    }

    public static JSONObject getStatusJson() {
        JSONObject obj = new JSONObject();
        try {
            obj.put("available", EasyTierNative.isAvailable());
            obj.put("running", sRunning);
            obj.put("connecting", sConnecting);
            obj.put("virtualIp", sVirtualIp);
            obj.put("roomName", sRoomName);
            obj.put("error", sLastError);
        } catch (Exception ignored) {}
        return obj;
    }

    @SuppressLint("HardwareIds")
    public static String computePhoneVirtualIp(Context ctx) {
        String seed = "qlink-phone";
        try {
            String aid = Settings.Secure.getString(ctx.getContentResolver(), Settings.Secure.ANDROID_ID);
            if (aid != null && !aid.trim().isEmpty()) seed = aid.trim();
        } catch (Exception ignored) {}
        int hash = seed.hashCode();
        int octet3 = 200 + (Math.abs(hash) % 50);         // 200..249 (avoids PC range)
        int octet4 = 2 + (Math.abs(hash / 53) % 248);     // 2..249
        return "10.144." + octet3 + "." + octet4;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            vpnExecutor.execute(() -> {
                teardownTunnel();
                stopForegroundCompat();
                stopSelf();
            });
            return START_NOT_STICKY;
        }

        final String roomName = safeStr(intent.getStringExtra(EXTRA_ROOM_NAME), "qlink-room");
        final String roomSecret = safeStr(intent.getStringExtra(EXTRA_ROOM_SECRET), "");
        final String peersJson = intent.getStringExtra(EXTRA_PEERS_JSON);
        final String hostName = safeStr(intent.getStringExtra(EXTRA_HOSTNAME), "QLink-Android");

        sConnecting = true;
        sLastError = "";
        sRoomName = roomName;
        startForegroundCompat("正在连接跨网直连通道...");

        vpnExecutor.execute(() -> startTunnel(roomName, roomSecret, peersJson, hostName));
        return START_STICKY;
    }

    private void startTunnel(String roomName, String roomSecret, String peersJson, String hostName) {
        try {
            if (!EasyTierNative.isAvailable()) {
                throw new IllegalStateException("当前安装包未包含 EasyTier 原生内核: " + EasyTierNative.getLastError());
            }

            // Tear down any previous instance cleanly first
            teardownTunnel();

            String virtualIp = computePhoneVirtualIp(this);
            List<String> peers = parsePeers(peersJson);

            // 仅分流 10.144.0.0/16 虚拟内网，完全不影响手机正常上网，且本 App 流量可直达 10.144.x.x
            Builder cleanBuilder = new Builder()
                    .setSession("QLink 跨网直连")
                    .setMtu(1380)
                    .addAddress(virtualIp, 16)
                    .addRoute("10.144.0.0", 16);

            ParcelFileDescriptor pfd = cleanBuilder.establish();
            if (pfd == null) {
                throw new IOException("系统未授予 VPN 通道权限，请点击允许");
            }
            tunPfd = pfd;

            String toml = buildTomlConfig(INSTANCE_NAME, roomName, roomSecret, virtualIp, hostName, peers);
            int runRes = EasyTierNative.runNetworkInstance(toml);
            if (runRes != 0) {
                String err = EasyTierNative.getLastError();
                throw new IOException("EasyTier 启动失败 (" + runRes + "): " + err);
            }

            // Duplicate and detach a dedicated TUN fd for Rust so Rust owns its fd and Java owns tunPfd (no double-close)
            ParcelFileDescriptor dupPfd = pfd.dup();
            int rustFd = dupPfd.detachFd();
            int fdRes = -1;
            for (int attempt = 0; attempt < 8; attempt++) {
                fdRes = EasyTierNative.setTunFd(INSTANCE_NAME, rustFd);
                if (fdRes == 0) break;
                try { Thread.sleep(150); } catch (InterruptedException ignored) { break; }
            }
            if (fdRes != 0) {
                try { ParcelFileDescriptor.adoptFd(rustFd).close(); } catch (Throwable ignored) {}
                String err = EasyTierNative.getLastError();
                throw new IOException("EasyTier 绑定 TUN 网卡失败 (" + fdRes + "): " + err);
            }

            sVirtualIp = virtualIp;
            sRoomName = roomName;
            sRunning = true;
            sConnecting = false;
            sLastError = "";
            startForegroundCompat("跨网直连已就绪 · " + virtualIp);
            Log.i(TAG, "EasyTier VPN started: ip=" + virtualIp + " room=" + roomName + " rustFd=" + rustFd);
        } catch (Exception e) {
            Log.e(TAG, "Failed to start EasyTier VPN", e);
            sLastError = e.getMessage() != null ? e.getMessage() : "跨网直连启动失败";
            teardownTunnel();
            sRunning = false;
            sConnecting = false;
            stopForegroundCompat();
            stopSelf();
        }
    }

    private void teardownTunnel() {
        try {
            if (EasyTierNative.isAvailable()) {
                EasyTierNative.stopAllInstances();
            }
        } catch (Throwable ignored) {}
        if (tunPfd != null) {
            try {
                tunPfd.close();
            } catch (IOException ignored) {}
            tunPfd = null;
        }
        sRunning = false;
        sConnecting = false;
    }

    private List<String> parsePeers(String peersJson) {
        List<String> out = new ArrayList<>();
        if (peersJson != null && !peersJson.trim().isEmpty()) {
            try {
                JSONArray arr = new JSONArray(peersJson);
                for (int i = 0; i < arr.length(); i++) {
                    String p = arr.optString(i, "").trim();
                    if (!p.isEmpty() && !out.contains(p)) {
                        out.add(p);
                    }
                }
            } catch (Exception ignored) {}
        }
        for (String def : DEFAULT_PUBLIC_PEERS) {
            if (!out.contains(def)) out.add(def);
        }
        return out;
    }

    private static String tomlEscape(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String buildTomlConfig(
            String instanceName,
            String roomName,
            String roomSecret,
            String virtualIp,
            String hostName,
            List<String> peers
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("instance_name = \"").append(tomlEscape(instanceName)).append("\"\n");
        sb.append("hostname = \"").append(tomlEscape(hostName)).append("\"\n");
        sb.append("ipv4 = \"").append(tomlEscape(virtualIp)).append("/16\"\n");
        sb.append("dhcp = false\n");
        sb.append("listeners = []\n");
        sb.append("rpc_portal = \"0.0.0.0:0\"\n\n");

        sb.append("[network_identity]\n");
        sb.append("network_name = \"").append(tomlEscape(roomName)).append("\"\n");
        sb.append("network_secret = \"").append(tomlEscape(roomSecret)).append("\"\n\n");

        for (String p : peers) {
            sb.append("[[peer]]\n");
            sb.append("uri = \"").append(tomlEscape(p)).append("\"\n\n");
        }

        sb.append("[flags]\n");
        sb.append("default_protocol = \"udp\"\n");
        sb.append("latency_first = true\n");
        sb.append("enable_kcp_proxy = true\n");
        sb.append("multi_thread = true\n");
        sb.append("no_tun = false\n");
        return sb.toString();
    }

    private void startForegroundCompat(String text) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID,
                        "QLink 跨网直连服务",
                        NotificationManager.IMPORTANCE_LOW
                );
                ch.setDescription("保持手机与电脑的加密虚拟局域网连接");
                nm.createNotificationChannel(ch);
            }
            Intent launchIntent = new Intent(this, QLinkMainActivity.class);
            int piFlags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                    ? PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
                    : PendingIntent.FLAG_UPDATE_CURRENT;
            PendingIntent pi = PendingIntent.getActivity(this, 0, launchIntent, piFlags);

            Notification.Builder nb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(this, CHANNEL_ID)
                    : new Notification.Builder(this);
            Notification notif = nb
                    .setContentTitle("QLink 跨网直连")
                    .setContentText(text)
                    .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                    .setOngoing(true)
                    .setContentIntent(pi)
                    .build();

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIFICATION_ID, notif);
            }
        } catch (Throwable t) {
            Log.w(TAG, "startForegroundCompat warning: " + t.getMessage());
        }
    }

    private void stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Throwable ignored) {}
    }

    private static String safeStr(String s, String def) {
        return (s == null || s.trim().isEmpty()) ? def : s.trim();
    }

    @Override
    public void onRevoke() {
        vpnExecutor.execute(() -> {
            teardownTunnel();
            stopForegroundCompat();
            stopSelf();
        });
        super.onRevoke();
    }

    @Override
    public void onDestroy() {
        vpnExecutor.execute(this::teardownTunnel);
        vpnExecutor.shutdown();
        super.onDestroy();
    }
}
