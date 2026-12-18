package com.dsh.xaibridge;

import android.content.Context;
import android.content.SharedPreferences;

public final class Prefs {

    private static final String PREF_NAME = "xaibridge_prefs";
    private static final String KEY_TOKEN = "bearer_token";
    private static final String KEY_HOST = "bridge_host";
    private static final String KEY_PORT = "bridge_port";
    private static final String KEY_STANDIN_PKG = "default_standin_pkg";
    private static final String KEY_STANDIN_NAME = "default_standin_name";
    private static final String KEY_TIMEOUT_SEC = "default_timeout_sec";
    private static final String KEY_AUTO_SYNC_TRIED = "auto_sync_tried";
    private static final String KEY_PROMPT_TEMPLATE = "default_prompt_template";

    public static final String DEFAULT_HOST = "127.0.0.1";
    public static final int DEFAULT_PORT = 18321;
    public static final String DEFAULT_STANDIN_PKG = "com.Qunar";
    public static final String DEFAULT_STANDIN_NAME = "去哪儿旅行";
    public static final int DEFAULT_TIMEOUT_SEC = 90;
    public static final String DEFAULT_PROMPT_TEMPLATE = "打开{app}，{goal}";

    private Prefs() {}

    private static SharedPreferences sp(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    public static String getToken(Context ctx) {
        return sp(ctx).getString(KEY_TOKEN, "");
    }

    public static void setToken(Context ctx, String token) {
        sp(ctx).edit().putString(KEY_TOKEN, token == null ? "" : token.trim()).apply();
    }

    public static String getHost(Context ctx) {
        String h = sp(ctx).getString(KEY_HOST, DEFAULT_HOST);
        return (h == null || h.trim().isEmpty()) ? DEFAULT_HOST : h.trim();
    }

    public static void setHost(Context ctx, String host) {
        sp(ctx).edit().putString(KEY_HOST, (host == null || host.trim().isEmpty()) ? DEFAULT_HOST : host.trim()).apply();
    }

    public static int getPort(Context ctx) {
        int p = sp(ctx).getInt(KEY_PORT, DEFAULT_PORT);
        return (p > 0 && p <= 65535) ? p : DEFAULT_PORT;
    }

    public static void setPort(Context ctx, int port) {
        sp(ctx).edit().putInt(KEY_PORT, (port > 0 && port <= 65535) ? port : DEFAULT_PORT).apply();
    }

    public static String getBaseUrl(Context ctx) {
        return "http://" + getHost(ctx) + ":" + getPort(ctx);
    }

    public static String getDefaultStandInPkg(Context ctx) {
        String pkg = sp(ctx).getString(KEY_STANDIN_PKG, DEFAULT_STANDIN_PKG);
        return (pkg == null || pkg.trim().isEmpty()) ? DEFAULT_STANDIN_PKG : pkg.trim();
    }

    public static String getDefaultStandInName(Context ctx) {
        String name = sp(ctx).getString(KEY_STANDIN_NAME, DEFAULT_STANDIN_NAME);
        return (name == null || name.trim().isEmpty()) ? DEFAULT_STANDIN_NAME : name.trim();
    }

    public static void setDefaultStandIn(Context ctx, String pkg, String name) {
        sp(ctx).edit()
                .putString(KEY_STANDIN_PKG, pkg == null ? DEFAULT_STANDIN_PKG : pkg.trim())
                .putString(KEY_STANDIN_NAME, name == null ? DEFAULT_STANDIN_NAME : name.trim())
                .apply();
    }

    public static int getDefaultTimeoutSec(Context ctx) {
        int sec = sp(ctx).getInt(KEY_TIMEOUT_SEC, DEFAULT_TIMEOUT_SEC);
        return Math.max(10, Math.min(600, sec));
    }

    public static void setDefaultTimeoutSec(Context ctx, int sec) {
        sp(ctx).edit().putInt(KEY_TIMEOUT_SEC, Math.max(10, Math.min(600, sec))).apply();
    }

    public static boolean isAutoSyncTried(Context ctx) {
        return sp(ctx).getBoolean(KEY_AUTO_SYNC_TRIED, false);
    }

    public static void setAutoSyncTried(Context ctx, boolean tried) {
        sp(ctx).edit().putBoolean(KEY_AUTO_SYNC_TRIED, tried).apply();
    }

    public static String getPromptTemplate(Context ctx) {
        String tpl = sp(ctx).getString(KEY_PROMPT_TEMPLATE, DEFAULT_PROMPT_TEMPLATE);
        return (tpl == null || tpl.trim().isEmpty()) ? DEFAULT_PROMPT_TEMPLATE : tpl.trim();
    }

    public static void setPromptTemplate(Context ctx, String tpl) {
        sp(ctx).edit().putString(KEY_PROMPT_TEMPLATE, (tpl == null || tpl.trim().isEmpty()) ? DEFAULT_PROMPT_TEMPLATE : tpl.trim()).apply();
    }
}
