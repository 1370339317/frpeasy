package com.frpeasy.agent;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.AtomicFile;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** 客户端配置：面板地址、安装令牌、本机名称、是否开机自启。 */
final class Prefs {
    static final String FILE = "frpeasy";

    final String server;
    final String token;
    final String name;
    final boolean autoStart;

    private Prefs(String server, String token, String name, boolean autoStart) {
        this.server = server;
        this.token = token;
        this.name = name;
        this.autoStart = autoStart;
    }

    static Prefs load(Context c) {
        SharedPreferences sp = c.getSharedPreferences(FILE, Context.MODE_PRIVATE);
        return new Prefs(
                sp.getString("server", ""),
                sp.getString("token", ""),
                sp.getString("name", defaultName()),
                sp.getBoolean("auto_start", true));
    }

    static void save(Context c, String server, String token, String name, boolean autoStart) {
        c.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
                .putString("server", server.trim())
                .putString("token", token.trim())
                .putString("name", name.trim())
                .putBoolean("auto_start", autoStart)
                .apply();
    }

    /** 是否启用 Root 守护（su）。 */
    static boolean rootMode(Context c) {
        return c.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean("root_mode", false);
    }

    static void setRootMode(Context c, boolean v) {
        android.content.SharedPreferences.Editor e =
                c.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit();
        e.putBoolean("root_mode", v);
        // 记住这台设备曾经启用过 Root 守护：开机清理残留时只在此时才去调 su，
        // 普通设备（从没用过 root）开机路径完全不碰 su，避免 Magisk 弹窗拖慢自启。
        if (v) e.putBoolean("root_ever", true);
        if (!e.commit()) throw new IllegalStateException("无法保存 Root 模式状态");
    }

    /** 这台设备是否曾经启用过 Root 守护（用于开机时判断要不要清理 root 残留）。 */
    static boolean rootEver(Context c) {
        return c.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean("root_ever", false);
    }

    /** App 私有的稳定随机标识；AtomicFile 保证崩溃时不留下半个 UUID。 */
    static synchronized String deviceId(Context c) throws Exception {
        AtomicFile file = new AtomicFile(new File(c.getFilesDir(), "device_id"));
        if (file.getBaseFile().exists() || new File(file.getBaseFile() + ".bak").exists()) {
            try (FileInputStream in = file.openRead()) {
                byte[] raw = new byte[128];
                int n = in.read(raw);
                String value = new String(raw, 0, Math.max(0, n), StandardCharsets.UTF_8).trim();
                return UUID.fromString(value).toString();
            }
        }
        String id = UUID.randomUUID().toString();
        FileOutputStream out = file.startWrite();
        try {
            out.write((id + "\n").getBytes(StandardCharsets.UTF_8));
            file.finishWrite(out);
        } catch (Exception e) {
            file.failWrite(out);
            throw e;
        }
        return id;
    }

    /** Root 身份已存在时恢复设备标识；有不同标识则拒绝覆盖，防止合并两台设备。 */
    static synchronized void restoreDeviceId(Context c, String recovered) throws Exception {
        String canonical = UUID.fromString(recovered).toString();
        AtomicFile file = new AtomicFile(new File(c.getFilesDir(), "device_id"));
        if (file.getBaseFile().exists() || new File(file.getBaseFile() + ".bak").exists()) {
            if (deviceId(c).equals(canonical)) return;
            // 清除 App 数据再安装时可能已经生成新 UUID，但尚无 App 身份；
            // root 身份和旧 UUID 才是权威来源。已有 App 身份时仍拒绝跨设备覆盖。
            File appState = new File(new File(c.getFilesDir(), "agent"), "agent.state");
            if (appState.isFile()) {
                throw new IllegalStateException("App/Root device_id conflict");
            }
        }
        FileOutputStream out = file.startWrite();
        try {
            out.write((canonical + "\n").getBytes(StandardCharsets.UTF_8));
            file.finishWrite(out);
        } catch (Exception e) {
            file.failWrite(out);
            throw e;
        }
    }

    static String defaultName() {
        String m = android.os.Build.MANUFACTURER == null ? "" : android.os.Build.MANUFACTURER;
        String d = android.os.Build.MODEL == null ? "android" : android.os.Build.MODEL;
        return (m + " " + d).trim();
    }

    /** 面板地址规范化：补 http:// 前缀、去尾部斜杠。 */
    static String normalizeServer(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) return "";
        if (!s.startsWith("http://") && !s.startsWith("https://")) s = "http://" + s;
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }
}
