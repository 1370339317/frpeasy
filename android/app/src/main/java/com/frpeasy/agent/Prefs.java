package com.frpeasy.agent;

import android.content.Context;
import android.content.SharedPreferences;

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
        c.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean("root_mode", v).apply();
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
