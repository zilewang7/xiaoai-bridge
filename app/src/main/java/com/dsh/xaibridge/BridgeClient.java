package com.dsh.xaibridge;

import android.content.Context;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

public final class BridgeClient {

    private BridgeClient() {}

    public static final class ApiResult {
        public final boolean ok;
        public final int httpCode;
        public final JSONObject json;
        public final String rawBody;
        public final String error;
        public final long elapsedMs;

        public ApiResult(boolean ok, int httpCode, JSONObject json, String rawBody, String error, long elapsedMs) {
            this.ok = ok;
            this.httpCode = httpCode;
            this.json = json;
            this.rawBody = rawBody;
            this.error = error;
            this.elapsedMs = elapsedMs;
        }
    }

    public static final class BytesResult {
        public final boolean ok;
        public final int httpCode;
        public final byte[] data;
        public final String error;
        public final long elapsedMs;

        public BytesResult(boolean ok, int httpCode, byte[] data, String error, long elapsedMs) {
            this.ok = ok;
            this.httpCode = httpCode;
            this.data = data;
            this.error = error;
            this.elapsedMs = elapsedMs;
        }
    }

    public static ApiResult getHealth(Context ctx) {
        return requestJson(ctx, "GET", "/health", null, 5000);
    }

    public static ApiResult getForeground(Context ctx) {
        return requestJson(ctx, "GET", "/device/foreground", null, 6000);
    }

    public static ApiResult getDualApps(Context ctx) {
        return requestJson(ctx, "GET", "/device/dual_apps", null, 6000);
    }

    public static BytesResult getScreenshot(Context ctx, String format, int quality, float scale) {
        String path = String.format(Locale.US, "/device/screenshot?format=%s&quality=%d&scale=%.2f",
                format, quality, scale);
        return requestBytes(ctx, path, 15000);
    }

    public static ApiResult tap(Context ctx, JSONObject body) {
        return requestJson(ctx, "POST", "/device/tap", body, 8000);
    }

    public static ApiResult swipe(Context ctx, JSONObject body) {
        return requestJson(ctx, "POST", "/device/swipe", body, 10000);
    }

    public static ApiResult key(Context ctx, int keycode) {
        try {
            JSONObject body = new JSONObject();
            body.put("keycode", keycode);
            return requestJson(ctx, "POST", "/device/key", body, 8000);
        } catch (Exception e) {
            return new ApiResult(false, -1, null, "", e.getMessage(), 0);
        }
    }

    public static ApiResult typeText(Context ctx, String text, boolean enter) {
        try {
            JSONObject body = new JSONObject();
            body.put("text", text == null ? "" : text);
            body.put("enter", enter);
            return requestJson(ctx, "POST", "/device/type", body, 10000);
        } catch (Exception e) {
            return new ApiResult(false, -1, null, "", e.getMessage(), 0);
        }
    }

    public static ApiResult launch(Context ctx, JSONObject body) {
        return requestJson(ctx, "POST", "/device/launch", body, 10000);
    }

    public static ApiResult getXiaoAiStatus(Context ctx) {
        return requestJson(ctx, "GET", "/xiaoai/status", null, 6000);
    }

    public static ApiResult stopXiaoAi(Context ctx) {
        return requestJson(ctx, "POST", "/xiaoai/stop", new JSONObject(), 8000);
    }

    public static ApiResult runXiaoAi(Context ctx, JSONObject body, int timeoutMs) {
        int readTimeout = Math.max(20000, timeoutMs + 15000);
        return requestJson(ctx, "POST", "/xiaoai/run", body, readTimeout);
    }

    public static ApiResult requestJson(Context ctx, String method, String path, JSONObject body, int readTimeoutMs) {
        long t0 = System.currentTimeMillis();
        HttpURLConnection conn = null;
        try {
            URL url = new URL(Prefs.getBaseUrl(ctx) + path);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestProperty("Accept", "application/json");
            String token = Prefs.getToken(ctx);
            if (!token.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + token);
            }
            if (body != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bytes);
                }
            }
            int code = conn.getResponseCode();
            InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
            String raw = readAllText(is);
            long elapsed = System.currentTimeMillis() - t0;
            JSONObject json = null;
            if (raw != null && !raw.trim().isEmpty()) {
                try {
                    json = new JSONObject(raw);
                } catch (Exception ignored) {
                }
            }
            boolean ok = code >= 200 && code < 300 && (json == null || json.optBoolean("ok", true));
            String err = ok ? "" : extractError(code, json, raw);
            return new ApiResult(ok, code, json, raw, err, elapsed);
        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - t0;
            return new ApiResult(false, -1, null, "", e.getClass().getSimpleName() + ": " + e.getMessage(), elapsed);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static BytesResult requestBytes(Context ctx, String path, int readTimeoutMs) {
        long t0 = System.currentTimeMillis();
        HttpURLConnection conn = null;
        try {
            URL url = new URL(Prefs.getBaseUrl(ctx) + path);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(readTimeoutMs);
            String token = Prefs.getToken(ctx);
            if (!token.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + token);
            }
            int code = conn.getResponseCode();
            if (code >= 200 && code < 300) {
                byte[] bytes = readAllBytes(conn.getInputStream());
                return new BytesResult(true, code, bytes, "", System.currentTimeMillis() - t0);
            } else {
                String err = readAllText(conn.getErrorStream());
                return new BytesResult(false, code, null, "HTTP " + code + (err.isEmpty() ? "" : ": " + err), System.currentTimeMillis() - t0);
            }
        } catch (Exception e) {
            return new BytesResult(false, -1, null, e.getClass().getSimpleName() + ": " + e.getMessage(), System.currentTimeMillis() - t0);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String extractError(int code, JSONObject json, String raw) {
        if (json != null) {
            String e = json.optString("error", "");
            if (!e.isEmpty()) return "HTTP " + code + " · " + e;
            String msg = json.optString("message", "");
            if (!msg.isEmpty()) return "HTTP " + code + " · " + msg;
        }
        if (raw != null && !raw.trim().isEmpty()) {
            return "HTTP " + code + " · " + (raw.length() > 200 ? raw.substring(0, 200) : raw);
        }
        return "HTTP " + code;
    }

    private static byte[] readAllBytes(InputStream is) throws Exception {
        if (is == null) return new byte[0];
        try (InputStream in = is; ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        }
    }

    private static String readAllText(InputStream is) {
        if (is == null) return "";
        try {
            return new String(readAllBytes(is), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }
}
