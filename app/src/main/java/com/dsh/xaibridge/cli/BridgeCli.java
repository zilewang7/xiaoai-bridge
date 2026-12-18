package com.dsh.xaibridge.cli;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Xml;

import org.json.JSONArray;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 内置于 APK 的零 Python 手机端 CLI。
 * 通过 Android 原生 app_process 直接运行，无需 PC / WSL / Python / Termux。
 */
public final class BridgeCli {

    private static final String CLI_VERSION = "2.4.0";
    private static final String DEFAULT_TOKEN_FILE = "/data/user/0/com.miui.voiceassist/files/xaibridge_token.txt";
    private static final String TASKS_FILE = "/data/user/0/com.dsh.xaibridge/files/xaibridge_tasks.json";
    private static final int MAX_WAIT_MS = 15_000;
    private static final int MAX_UI_NODES = 60;
    private static final int MAX_TEXT_LEN = 80;
    private static final Pattern BOUNDS_PATTERN = Pattern.compile("\\[(-?\\d+),(-?\\d+)\\]\\[(-?\\d+),(-?\\d+)\\]");

    private String host = "127.0.0.1";
    private int port = 18321;
    private String token = null;
    private int timeoutSec = 120;
    private boolean compact = false;

    public static void main(String[] args) {
        int code = 1;
        try {
            code = new BridgeCli().run(args);
        } catch (Throwable t) {
            try {
                JSONObject err = new JSONObject()
                        .put("ok", false)
                        .put("error", t.getMessage() != null ? t.getMessage() : t.toString());
                System.err.println(err.toString(2));
            } catch (Throwable ignore) {
                System.err.println("ERROR: " + t);
            }
        }
        System.exit(code);
    }

    private int run(String[] rawArgs) throws Exception {
        List<String> pos = new ArrayList<>();
        Map<String, String> opts = new HashMap<>();

        for (int i = 0; i < rawArgs.length; i++) {
            String a = rawArgs[i];
            if ("--host".equals(a) && i + 1 < rawArgs.length) { host = rawArgs[++i]; }
            else if ("--port".equals(a) && i + 1 < rawArgs.length) { port = Integer.parseInt(rawArgs[++i]); }
            else if ("--token".equals(a) && i + 1 < rawArgs.length) { token = rawArgs[++i]; }
            else if ("--timeout".equals(a) && i + 1 < rawArgs.length) { timeoutSec = Integer.parseInt(rawArgs[++i]); }
            else if ("--compact".equals(a)) { compact = true; }
            else if (a.startsWith("--")) {
                int eq = a.indexOf('=');
                if (eq > 2) {
                    String k = a.substring(2, eq);
                    String v = a.substring(eq + 1);
                    if ("host".equals(k)) host = v;
                    else if ("port".equals(k)) port = Integer.parseInt(v);
                    else if ("token".equals(k)) token = v;
                    else if ("timeout".equals(k)) timeoutSec = Integer.parseInt(v);
                    else opts.put(k, v);
                } else {
                    String k = a.substring(2);
                    if (isFlagOnly(k)) {
                        opts.put(k, "true");
                    } else if (i + 1 < rawArgs.length && !rawArgs[i + 1].startsWith("--")) {
                        opts.put(k, rawArgs[++i]);
                    } else {
                        opts.put(k, "true");
                    }
                }
            } else {
                pos.add(a);
            }
        }

        if (pos.isEmpty() || "help".equals(pos.get(0)) || opts.containsKey("help")) {
            printUsage();
            return 0;
        }

        String cmd = pos.get(0);
        if ("task-list".equals(cmd)) return cmdTaskList();
        if ("task-run".equals(cmd)) return cmdTaskRun(pos);
        if ("task-stop".equals(cmd)) return cmdTaskStop();

        return dispatchHttp(cmd, pos, opts);
    }

    private static boolean isFlagOnly(String k) {
        return "norm".equals(k) || "enter".equals(k) || "clear".equals(k)
                || "no-image".equals(k) || "include-tasks".equals(k)
                || "continue-on-error".equals(k) || "launch-first".equals(k)
                || "no-block-escape".equals(k) || "drop-launch".equals(k)
                || "no-keep-awake".equals(k)
                || "dump-ui".equals(k)
                || "help".equals(k);
    }

    private String resolveToken() {
        if (token != null && !token.isEmpty()) return token;
        String env = System.getenv("XAIBRIDGE_TOKEN");
        if (env != null && !env.trim().isEmpty()) return env.trim();
        try {
            File f = new File(DEFAULT_TOKEN_FILE);
            if (f.canRead()) {
                return readFileString(f).trim();
            }
        } catch (Throwable ignore) {}
        return "";
    }

    private int dispatchHttp(String cmd, List<String> pos, Map<String, String> opts) throws Exception {
        switch (cmd) {
            case "health": return printJsonResult(httpJson("GET", "/health", null, false));
            case "schema": return printJsonResult(httpJson("GET", "/schema", null, false));
            case "doctor": return printJsonResult(httpJson("GET", "/doctor", null, true));
            case "fg": return printJsonResult(httpJson("GET", "/device/foreground", null, true));
            case "dual-apps": return printJsonResult(httpJson("GET", "/device/dual_apps", null, true));
            case "status": return printJsonResult(httpJson("GET", "/xiaoai/status", null, true));
            case "stop": return printJsonResult(httpJson("POST", "/xiaoai/stop", new JSONObject(), true));

            case "screenshot": {
                if (pos.size() < 2) throw new IllegalArgumentException("Usage: xaibridge screenshot <out_path> [--format jpeg|png] [--quality 80] [--scale 1.0]");
                String outPath = pos.get(1);
                String fmt = opts.getOrDefault("format", outPath.toLowerCase(Locale.US).endsWith(".png") ? "png" : "jpeg");
                String q = opts.getOrDefault("quality", "80");
                String s = opts.getOrDefault("scale", "1.0");
                String path = "/device/screenshot?format=" + enc(fmt) + "&quality=" + enc(q) + "&scale=" + enc(s);
                byte[] bytes = httpBytes("GET", path, true);
                writeBytes(new File(outPath), bytes);
                return printJsonResult(new JSONObject().put("ok", true).put("saved_path", outPath)
                        .put("format", fmt).put("bytes_len", bytes.length));
            }
            case "snap": {
                String outPath = pos.size() >= 2 ? pos.get(1) : opts.get("snap");
                boolean dumpUi = opts.containsKey("dump-ui");
                if ((outPath == null || outPath.isEmpty() || "true".equals(outPath)) && !dumpUi) {
                    throw new IllegalArgumentException("Usage: xaibridge snap <out_path> [--scale 0.5] [--quality 75] [--format jpeg|png] [--wait-ms 0] [--dump-ui]");
                }
                JSONObject res = new JSONObject().put("ok", true);
                applyWaitMs(res, opts);
                if (outPath != null && !outPath.isEmpty() && !"true".equals(outPath)) {
                    try {
                        res.put("snap", captureSnap(outPath, opts));
                    } catch (Throwable t) {
                        String msg = t.getMessage() != null ? t.getMessage() : t.toString();
                        res.put("ok", false).put("error", msg).put("snap_error", msg);
                    }
                }
                if (dumpUi) {
                    attachUiDump(res);
                }
                return printJsonResult(res);
            }
            case "observe": {
                String fmt = opts.getOrDefault("format", "jpeg");
                String q = opts.getOrDefault("quality", "75");
                String s = opts.getOrDefault("scale", "0.5");
                StringBuilder sb = new StringBuilder("/device/observe?format=").append(enc(fmt))
                        .append("&quality=").append(enc(q)).append("&scale=").append(enc(s));
                if (opts.containsKey("no-image")) sb.append("&no_image=1");
                if (opts.containsKey("include-tasks")) sb.append("&include_tasks=1");
                JSONObject res = httpJson("GET", sb.toString(), null, true);
                String savePath = opts.get("save");
                if (savePath != null && !savePath.isEmpty() && res.has("image_base64")) {
                    byte[] img = Base64.getDecoder().decode(res.getString("image_base64"));
                    writeBytes(new File(savePath), img);
                    res.remove("image_base64");
                    res.put("saved_path", savePath);
                }
                if (opts.containsKey("dump-ui")) {
                    attachUiDump(res);
                }
                return printJsonResult(res);
            }
            case "tap": {
                if (pos.size() < 3) throw new IllegalArgumentException("Usage: xaibridge tap <x> <y> [--duration 50] [--norm] [--wait-ms N] [--snap PATH] [--scale 0.5] [--quality 75] [--dump-ui]");
                JSONObject body = new JSONObject();
                boolean norm = opts.containsKey("norm");
                body.put(norm ? "nx" : "x", Double.parseDouble(pos.get(1)));
                body.put(norm ? "ny" : "y", Double.parseDouble(pos.get(2)));
                if (opts.containsKey("duration")) body.put("duration_ms", Long.parseLong(opts.get("duration")));
                return printJsonResult(applyPostActionFlags(httpJson("POST", "/device/tap", body, true), opts));
            }
            case "swipe": {
                if (pos.size() < 5) throw new IllegalArgumentException("Usage: xaibridge swipe <x1> <y1> <x2> <y2> [--duration 300] [--steps 20] [--norm] [--wait-ms N] [--snap PATH] [--scale 0.5] [--quality 75] [--dump-ui]");
                JSONObject body = new JSONObject();
                boolean norm = opts.containsKey("norm");
                body.put(norm ? "nx1" : "x1", Double.parseDouble(pos.get(1)));
                body.put(norm ? "ny1" : "y1", Double.parseDouble(pos.get(2)));
                body.put(norm ? "nx2" : "x2", Double.parseDouble(pos.get(3)));
                body.put(norm ? "ny2" : "y2", Double.parseDouble(pos.get(4)));
                if (opts.containsKey("duration")) body.put("duration_ms", Long.parseLong(opts.get("duration")));
                if (opts.containsKey("steps")) body.put("steps", Integer.parseInt(opts.get("steps")));
                return printJsonResult(applyPostActionFlags(httpJson("POST", "/device/swipe", body, true), opts));
            }
            case "key": {
                if (pos.size() < 2) throw new IllegalArgumentException("Usage: xaibridge key <keycode_or_alias> [--meta 0] [--wait-ms N] [--snap PATH] [--scale 0.5] [--quality 75] [--dump-ui]");
                JSONObject body = new JSONObject().put("key", pos.get(1));
                if (opts.containsKey("meta")) body.put("meta", Integer.parseInt(opts.get("meta")));
                return printJsonResult(applyPostActionFlags(httpJson("POST", "/device/key", body, true), opts));
            }
            case "back":
            case "home":
            case "recent": {
                JSONObject body = new JSONObject().put("key", cmd);
                if (opts.containsKey("meta")) body.put("meta", Integer.parseInt(opts.get("meta")));
                return printJsonResult(applyPostActionFlags(httpJson("POST", "/device/key", body, true), opts));
            }
            case "type":
            case "text": {
                if (pos.size() < 2) throw new IllegalArgumentException("Usage: xaibridge " + cmd + " <text> [--enter] [--wait-ms N] [--snap PATH] [--scale 0.5] [--quality 75] [--dump-ui]");
                JSONObject body = new JSONObject().put("text", pos.get(1)).put("enter", opts.containsKey("enter"));
                return printJsonResult(applyPostActionFlags(httpJson("POST", "/device/type", body, true), opts));
            }
            case "launch": {
                if (pos.size() < 2) throw new IllegalArgumentException("Usage: xaibridge launch <pkg> [--activity <act>] [--uri <uri>] [--user 0|999] [--clear] [--wait-ms N] [--snap PATH] [--dump-ui]");
                JSONObject body = new JSONObject().put("pkg", pos.get(1));
                if (opts.containsKey("activity")) body.put("activity", opts.get("activity"));
                if (opts.containsKey("uri")) body.put("uri", opts.get("uri"));
                if (opts.containsKey("user")) body.put("user_id", Integer.parseInt(opts.get("user")));
                if (opts.containsKey("clear")) body.put("clear_task", true);
                return printJsonResult(applyPostActionFlags(httpJson("POST", "/device/launch", body, true), opts));
            }
            case "wait-fg": {
                if (pos.size() < 2) throw new IllegalArgumentException("Usage: xaibridge wait-fg <pkg> [--activity <substr>] [--timeout 15000] [--interval 500]");
                JSONObject body = new JSONObject().put("pkg", pos.get(1));
                if (opts.containsKey("activity")) body.put("activity_contains", opts.get("activity"));
                if (opts.containsKey("timeout-ms")) body.put("timeout_ms", Long.parseLong(opts.get("timeout-ms")));
                if (opts.containsKey("interval-ms")) body.put("interval_ms", Long.parseLong(opts.get("interval-ms")));
                return printJsonResult(applyPostActionFlags(httpJson("POST", "/device/wait_fg", body, true), opts));
            }
            case "act": {
                if (pos.size() < 2) throw new IllegalArgumentException("Usage: xaibridge act <json_array_or_@file> [--continue-on-error] [--wait-ms N] [--snap PATH] [--dump-ui]");
                String raw = loadJsonArg(pos.get(1)).trim();
                JSONObject body = raw.startsWith("{") ? new JSONObject(raw) : new JSONObject().put("actions", new JSONArray(raw));
                if (opts.containsKey("continue-on-error")) body.put("continue_on_error", true);
                return printJsonResult(applyPostActionFlags(httpJson("POST", "/device/act", body, true), opts));
            }
            case "copilot": {
                if (pos.size() < 2) throw new IllegalArgumentException("Usage: xaibridge copilot <goal> [--preset qunar|direct] [--target-pkg <p>] ...");
                JSONObject body = buildMitmOpts(opts);
                body.put("goal", pos.get(1));
                if (opts.containsKey("timeout-ms")) body.put("timeout_ms", Long.parseLong(opts.get("timeout-ms")));
                if (opts.containsKey("launch-first")) body.put("launch_target_first", true);
                return printJsonResult(httpJson("POST", "/xiaoai/run", body, true));
            }
            case "mitm": {
                JSONObject body = opts.containsKey("clear") ? new JSONObject().put("clear", true) : buildMitmOpts(opts);
                return printJsonResult(httpJson("POST", "/xiaoai/mitm", body, true));
            }
            case "workflow": {
                if (pos.size() < 2) throw new IllegalArgumentException("Usage: xaibridge workflow <json_or_@file>");
                JSONObject body = new JSONObject(loadJsonArg(pos.get(1)));
                return printJsonResult(httpJson("POST", "/workflow/run", body, true));
            }
            case "session": {
                if (pos.size() < 2) {
                    throw new IllegalArgumentException("Usage: xaibridge session <begin|status|state|end> [args...]");
                }
                String sub = pos.get(1);
                switch (sub) {
                    case "begin": {
                        JSONObject body = new JSONObject();
                        if (pos.size() >= 3) {
                            StringBuilder sb = new StringBuilder();
                            for (int i = 2; i < pos.size(); i++) {
                                if (i > 2) sb.append(' ');
                                sb.append(pos.get(i));
                            }
                            body.put("status", sb.toString());
                        }
                        if (opts.containsKey("ttl-ms")) body.put("ttl_ms", Long.parseLong(opts.get("ttl-ms")));
                        body.put("keep_awake", !opts.containsKey("no-keep-awake"));
                        return printJsonResult(httpJson("POST", "/session/begin", body, true));
                    }
                    case "status": {
                        if (pos.size() < 3) {
                            throw new IllegalArgumentException("Usage: xaibridge session status <text> [--extend-ttl-ms N] [--session-id ID]");
                        }
                        JSONObject body = new JSONObject().put("status", pos.get(2));
                        if (opts.containsKey("extend-ttl-ms")) body.put("extend_ttl_ms", Long.parseLong(opts.get("extend-ttl-ms")));
                        if (opts.containsKey("session-id")) body.put("session_id", opts.get("session-id"));
                        return printJsonResult(httpJson("POST", "/session/status", body, true));
                    }
                    case "state": {
                        StringBuilder sb = new StringBuilder("/session/state");
                        String sep = "?";
                        if (opts.containsKey("since-seq")) {
                            sb.append(sep).append("since_seq=").append(enc(opts.get("since-seq")));
                            sep = "&";
                        }
                        if (opts.containsKey("wait-ms")) {
                            sb.append(sep).append("wait_change_ms=").append(enc(opts.get("wait-ms")));
                        }
                        return printJsonResult(httpJson("GET", sb.toString(), null, true));
                    }
                    case "end": {
                        JSONObject body = new JSONObject();
                        if (opts.containsKey("reason")) body.put("reason", opts.get("reason"));
                        if (opts.containsKey("session-id")) body.put("session_id", opts.get("session-id"));
                        return printJsonResult(httpJson("POST", "/session/end", body, true));
                    }
                    default:
                        throw new IllegalArgumentException("Unknown session subcommand: " + sub + " (use begin|status|state|end)");
                }
            }
            default:
                throw new IllegalArgumentException("Unknown command: " + cmd + " (run 'xaibridge help')");
        }
    }

    // -------------------------------------------------------------------------
    // Composite post-action flags: --wait-ms, --snap, --scale, --quality, --dump-ui
    // -------------------------------------------------------------------------

    private JSONObject applyPostActionFlags(JSONObject res, Map<String, String> opts) throws Exception {
        if (!res.optBoolean("ok", true)) {
            return res;
        }
        applyWaitMs(res, opts);
        String snapPath = opts.get("snap");
        if (snapPath != null && !snapPath.isEmpty() && !"true".equals(snapPath)) {
            try {
                res.put("snap", captureSnap(snapPath, opts));
            } catch (Throwable t) {
                res.put("snap_error", t.getMessage() != null ? t.getMessage() : t.toString());
            }
        }
        if (opts.containsKey("dump-ui")) {
            attachUiDump(res);
        }
        return res;
    }

    private static void applyWaitMs(JSONObject res, Map<String, String> opts) throws Exception {
        String raw = opts.get("wait-ms");
        if (raw == null || raw.isEmpty()) return;
        int ms = parseClampedInt(raw, 0, 0, MAX_WAIT_MS);
        if (ms > 0) {
            Thread.sleep(ms);
            res.put("waited_ms", ms);
        }
    }

    private JSONObject captureSnap(String outPath, Map<String, String> opts) throws Exception {
        float scale = parseClampedFloat(opts.get("scale"), 0.5f, 0.1f, 1.0f);
        int quality = parseClampedInt(opts.get("quality"), 75, 1, 100);
        String fmt = resolveSnapFormat(outPath, opts.get("format"));

        byte[] outBytes;
        int w = 0, h = 0, origW = 0, origH = 0;

        try {
            String path = "/device/screenshot?format=" + enc(fmt)
                    + "&quality=" + quality
                    + "&scale=" + String.format(Locale.US, "%.3f", scale);
            HttpResponse resp = httpRequestFull("GET", path, null, true);
            outBytes = resp.body;
            origW = parseHeaderInt(resp.headers, "x-orig-width", 0);
            origH = parseHeaderInt(resp.headers, "x-orig-height", 0);
            w = parseHeaderInt(resp.headers, "x-width", 0);
            h = parseHeaderInt(resp.headers, "x-height", 0);
            if (w <= 0 || h <= 0) {
                BitmapFactory.Options bo = new BitmapFactory.Options();
                bo.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(outBytes, 0, outBytes.length, bo);
                w = bo.outWidth;
                h = bo.outHeight;
            }
            if (origW <= 0 || origH <= 0) {
                origW = scale > 0f ? Math.round(w / scale) : w;
                origH = scale > 0f ? Math.round(h / scale) : h;
            }
        } catch (Throwable httpErr) {
            // Fallback to screencap -p + native Bitmap downscaling & compression
            ScreencapResult sc = captureViaScreencap(fmt, quality, scale);
            outBytes = sc.bytes;
            w = sc.width;
            h = sc.height;
            origW = sc.origWidth;
            origH = sc.origHeight;
        }

        writeBytes(new File(outPath), outBytes);
        return new JSONObject()
                .put("path", outPath)
                .put("width", w)
                .put("height", h)
                .put("orig_width", origW)
                .put("orig_height", origH)
                .put("bytes", outBytes.length)
                .put("format", fmt);
    }

    private static final class ScreencapResult {
        final byte[] bytes;
        final int width;
        final int height;
        final int origWidth;
        final int origHeight;

        ScreencapResult(byte[] bytes, int width, int height, int origWidth, int origHeight) {
            this.bytes = bytes;
            this.width = width;
            this.height = height;
            this.origWidth = origWidth;
            this.origHeight = origHeight;
        }
    }

    private static ScreencapResult captureViaScreencap(String fmt, int quality, float scale) throws Exception {
        Process p = new ProcessBuilder("screencap", "-p").start();
        final byte[][] rawHolder = new byte[1][];
        final Exception[] errHolder = new Exception[1];
        Thread reader = new Thread(() -> {
            try {
                rawHolder[0] = readAll(p.getInputStream());
            } catch (Exception e) {
                errHolder[0] = e;
            }
        });
        reader.setDaemon(true);
        reader.start();
        boolean done = p.waitFor(10, TimeUnit.SECONDS);
        if (!done) {
            p.destroyForcibly();
            throw new RuntimeException("screencap -p timed out");
        }
        reader.join(2000);
        if (errHolder[0] != null) throw errHolder[0];
        byte[] raw = rawHolder[0];
        if (raw == null || raw.length == 0) {
            throw new RuntimeException("screencap -p returned empty output (exit=" + p.exitValue() + ")");
        }
        Bitmap bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length);
        if (bmp == null) {
            throw new RuntimeException("BitmapFactory failed to decode screencap PNG");
        }
        try {
            int origW = bmp.getWidth();
            int origH = bmp.getHeight();
            Bitmap out = bmp;
            if (scale < 0.999f) {
                int tw = Math.max(1, Math.round(origW * scale));
                int th = Math.max(1, Math.round(origH * scale));
                out = Bitmap.createScaledBitmap(bmp, tw, th, true);
            }
            try {
                int outW = out.getWidth();
                int outH = out.getHeight();
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                Bitmap.CompressFormat cf = "png".equals(fmt) ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG;
                out.compress(cf, quality, baos);
                return new ScreencapResult(baos.toByteArray(), outW, outH, origW, origH);
            } finally {
                if (out != bmp) out.recycle();
            }
        } finally {
            bmp.recycle();
        }
    }

    private static String resolveSnapFormat(String outPath, String explicitFmt) {
        if (explicitFmt != null && !explicitFmt.trim().isEmpty()) {
            String f = explicitFmt.trim().toLowerCase(Locale.US);
            if ("png".equals(f)) return "png";
            return "jpeg";
        }
        if (outPath != null && outPath.toLowerCase(Locale.US).endsWith(".png")) {
            return "png";
        }
        return "jpeg";
    }

    private static void attachUiDump(JSONObject res) {
        try {
            res.put("ui", dumpCompactUi());
        } catch (Throwable t) {
            try {
                res.put("ui_error", t.getMessage() != null ? t.getMessage() : t.toString());
            } catch (Throwable ignore) {}
        }
    }

    private static final class UiNode {
        int order;
        String text = "";
        String desc = "";
        String id = "";
        String cls = "";
        boolean clickable;
        boolean scrollable;
        boolean checked;
        boolean selected;
        int l, t, r, b;
        int cx, cy;

        int area() {
            return Math.max(0, r - l) * Math.max(0, b - t);
        }

        int score() {
            boolean hasLabel = !text.isEmpty() || !desc.isEmpty();
            if (clickable && hasLabel) return 4;
            if (hasLabel) return 3;
            if (scrollable) return 2;
            if (clickable && !id.isEmpty()) return 1;
            return 0;
        }
    }

    private static JSONArray dumpCompactUi() throws Exception {
        File tmpFile = new File("/data/local/tmp/_xaibridge_ui_"
                + System.currentTimeMillis() + "_" + android.os.Process.myPid() + ".xml");
        try {
            Process p = new ProcessBuilder("uiautomator", "dump", tmpFile.getAbsolutePath())
                    .redirectErrorStream(true).start();
            final StringBuilder procOut = new StringBuilder();
            Thread drainer = new Thread(() -> {
                try {
                    procOut.append(new String(readAll(p.getInputStream()), StandardCharsets.UTF_8));
                } catch (Throwable ignore) {}
            });
            drainer.setDaemon(true);
            drainer.start();
            boolean finished = p.waitFor(10, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                throw new RuntimeException("uiautomator dump timed out");
            }
            drainer.join(1000);
            int rc = p.exitValue();
            if (rc != 0 || !tmpFile.exists() || tmpFile.length() == 0) {
                String msg = procOut.toString().trim();
                throw new RuntimeException("uiautomator dump failed (rc=" + rc + ")"
                        + (msg.isEmpty() ? "" : ": " + msg));
            }
            return parseCompactUiXml(tmpFile);
        } finally {
            try {
                if (tmpFile.exists()) tmpFile.delete();
            } catch (Throwable ignore) {}
        }
    }

    private static JSONArray parseCompactUiXml(File xmlFile) throws Exception {
        LinkedHashMap<String, UiNode> byBounds = new LinkedHashMap<>();
        int seq = 0;

        try (FileInputStream fis = new FileInputStream(xmlFile)) {
            XmlPullParser xp = Xml.newPullParser();
            xp.setInput(fis, "UTF-8");
            int ev = xp.getEventType();
            while (ev != XmlPullParser.END_DOCUMENT) {
                if (ev == XmlPullParser.START_TAG && "node".equals(xp.getName())) {
                    String vis = xp.getAttributeValue(null, "visible-to-user");
                    if (!"false".equalsIgnoreCase(vis)) {
                        String boundsStr = xp.getAttributeValue(null, "bounds");
                        if (boundsStr != null) {
                            Matcher m = BOUNDS_PATTERN.matcher(boundsStr);
                            if (m.matches()) {
                                int l = Integer.parseInt(m.group(1));
                                int t = Integer.parseInt(m.group(2));
                                int r = Integer.parseInt(m.group(3));
                                int b = Integer.parseInt(m.group(4));
                                int w = r - l;
                                int h = b - t;
                                if (w > 0 && h > 0 && r > 0 && b > 0) {
                                    String text = cleanText(xp.getAttributeValue(null, "text"));
                                    String desc = cleanText(xp.getAttributeValue(null, "content-desc"));
                                    boolean clickable = "true".equalsIgnoreCase(xp.getAttributeValue(null, "clickable"));
                                    boolean scrollable = "true".equalsIgnoreCase(xp.getAttributeValue(null, "scrollable"));
                                    boolean checked = "true".equalsIgnoreCase(xp.getAttributeValue(null, "checked"));
                                    boolean selected = "true".equalsIgnoreCase(xp.getAttributeValue(null, "selected"));
                                    String resId = shortenResId(xp.getAttributeValue(null, "resource-id"));
                                    String cls = shortenClass(xp.getAttributeValue(null, "class"));

                                    boolean hasLabel = !text.isEmpty() || !desc.isEmpty();
                                    if (hasLabel || clickable || scrollable) {
                                        // Skip unlabeled non-scrollable giant background containers or tiny slivers
                                        boolean skipGiant = !hasLabel && !scrollable && w > 900 && h > 1600;
                                        boolean skipTiny = !hasLabel && !scrollable && w < 12 && h < 12;
                                        if (!skipGiant && !skipTiny) {
                                            String bKey = l + "," + t + "," + r + "," + b;
                                            UiNode existing = byBounds.get(bKey);
                                            if (existing != null) {
                                                existing.clickable |= clickable;
                                                existing.scrollable |= scrollable;
                                                existing.checked |= checked;
                                                existing.selected |= selected;
                                                if (existing.text.isEmpty() && !text.isEmpty()) existing.text = text;
                                                if (existing.desc.isEmpty() && !desc.isEmpty()) existing.desc = desc;
                                                if (existing.id.isEmpty() && !resId.isEmpty()) existing.id = resId;
                                                if (existing.cls.isEmpty() && !cls.isEmpty()) existing.cls = cls;
                                            } else {
                                                UiNode n = new UiNode();
                                                n.order = seq++;
                                                n.text = text;
                                                n.desc = desc;
                                                n.id = resId;
                                                n.cls = cls;
                                                n.clickable = clickable;
                                                n.scrollable = scrollable;
                                                n.checked = checked;
                                                n.selected = selected;
                                                n.l = l;
                                                n.t = t;
                                                n.r = r;
                                                n.b = b;
                                                n.cx = (l + r) / 2;
                                                n.cy = (t + b) / 2;
                                                byBounds.put(bKey, n);
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                ev = xp.next();
            }
        }

        // Second-pass dedup: merge labeled nodes with identical (text, desc) and centers within 8px
        List<UiNode> deduped = new ArrayList<>();
        for (UiNode n : byBounds.values()) {
            boolean merged = false;
            if (!n.text.isEmpty() || !n.desc.isEmpty()) {
                for (UiNode prev : deduped) {
                    if (prev.text.equals(n.text) && prev.desc.equals(n.desc)
                            && Math.abs(prev.cx - n.cx) <= 8 && Math.abs(prev.cy - n.cy) <= 8) {
                        prev.clickable |= n.clickable;
                        prev.scrollable |= n.scrollable;
                        prev.checked |= n.checked;
                        prev.selected |= n.selected;
                        if (prev.id.isEmpty() && !n.id.isEmpty()) prev.id = n.id;
                        if (n.area() < prev.area()) {
                            prev.l = n.l; prev.t = n.t; prev.r = n.r; prev.b = n.b;
                            prev.cx = n.cx; prev.cy = n.cy;
                        }
                        merged = true;
                        break;
                    }
                }
            }
            if (!merged) deduped.add(n);
        }

        // Cap at MAX_UI_NODES most relevant nodes while preserving reading order
        List<UiNode> selectedNodes = deduped;
        if (deduped.size() > MAX_UI_NODES) {
            List<UiNode> ranked = new ArrayList<>(deduped);
            Collections.sort(ranked, new Comparator<UiNode>() {
                @Override
                public int compare(UiNode a, UiNode b) {
                    int sc = Integer.compare(b.score(), a.score());
                    if (sc != 0) return sc;
                    return Integer.compare(a.order, b.order);
                }
            });
            selectedNodes = new ArrayList<>(ranked.subList(0, MAX_UI_NODES));
            Collections.sort(selectedNodes, new Comparator<UiNode>() {
                @Override
                public int compare(UiNode a, UiNode b) {
                    return Integer.compare(a.order, b.order);
                }
            });
        }

        JSONArray arr = new JSONArray();
        for (UiNode n : selectedNodes) {
            JSONObject o = new JSONObject();
            if (!n.text.isEmpty()) o.put("text", n.text);
            if (!n.desc.isEmpty()) o.put("desc", n.desc);
            if (!n.id.isEmpty()) o.put("id", n.id);
            if ((n.text.isEmpty() && n.desc.isEmpty()) || isNoteworthyWidgetClass(n.cls)) {
                if (!n.cls.isEmpty()) o.put("cls", n.cls);
            }
            if (n.clickable) o.put("clickable", true);
            if (n.scrollable) o.put("scrollable", true);
            if (n.checked) o.put("checked", true);
            if (n.selected) o.put("selected", true);
            o.put("cx", n.cx);
            o.put("cy", n.cy);
            o.put("bounds", new JSONArray().put(n.l).put(n.t).put(n.r).put(n.b));
            arr.put(o);
        }
        return arr;
    }

    private static String cleanText(String s) {
        if (s == null) return "";
        String t = s.replace('\n', ' ').replace('\r', ' ').trim();
        if (t.length() > MAX_TEXT_LEN) {
            return t.substring(0, MAX_TEXT_LEN - 3) + "...";
        }
        return t;
    }

    private static String shortenResId(String resId) {
        if (resId == null || resId.isEmpty()) return "";
        int slash = resId.lastIndexOf('/');
        return slash >= 0 && slash + 1 < resId.length() ? resId.substring(slash + 1) : resId;
    }

    private static String shortenClass(String cls) {
        if (cls == null || cls.isEmpty()) return "";
        int dot = cls.lastIndexOf('.');
        return dot >= 0 && dot + 1 < cls.length() ? cls.substring(dot + 1) : cls;
    }

    private static boolean isNoteworthyWidgetClass(String cls) {
        return "EditText".equals(cls) || "Switch".equals(cls) || "CheckBox".equals(cls)
                || "RadioButton".equals(cls) || "ToggleButton".equals(cls)
                || "Button".equals(cls) || "ImageButton".equals(cls);
    }

    private static int parseClampedInt(String s, int def, int min, int max) {
        if (s == null || s.isEmpty()) return def;
        try {
            int v = Integer.parseInt(s.trim());
            return Math.max(min, Math.min(v, max));
        } catch (Throwable ignore) {
            return def;
        }
    }

    private static float parseClampedFloat(String s, float def, float min, float max) {
        if (s == null || s.isEmpty()) return def;
        try {
            float v = Float.parseFloat(s.trim());
            return Math.max(min, Math.min(v, max));
        } catch (Throwable ignore) {
            return def;
        }
    }

    private static int parseHeaderInt(Map<String, String> headers, String key, int def) {
        if (headers == null) return def;
        String v = headers.get(key);
        if (v == null || v.isEmpty()) return def;
        try { return Integer.parseInt(v.trim()); } catch (Throwable ignore) { return def; }
    }

    private static JSONObject buildMitmOpts(Map<String, String> opts) throws Exception {
        JSONObject b = new JSONObject();
        if (opts.containsKey("preset")) b.put("preset", opts.get("preset"));
        if (opts.containsKey("target-pkg")) b.put("target_pkg", opts.get("target-pkg"));
        if (opts.containsKey("target-name")) b.put("target_name", opts.get("target-name"));
        if (opts.containsKey("stand-in-pkg")) b.put("stand_in_pkg", opts.get("stand-in-pkg"));
        if (opts.containsKey("stand-in-name")) b.put("stand_in_name", opts.get("stand-in-name"));
        if (opts.containsKey("redirect-to")) b.put("redirect_to", opts.get("redirect-to"));
        if (opts.containsKey("user")) b.put("user_id", Integer.parseInt(opts.get("user")));
        if (opts.containsKey("template")) b.put("prompt_template", opts.get("template"));
        if (opts.containsKey("max-wait")) b.put("max_wait", Integer.parseInt(opts.get("max-wait")));
        if (opts.containsKey("no-block-escape")) b.put("block_escape", false);
        if (opts.containsKey("drop-launch")) b.put("drop_launch", true);
        return b;
    }

    private int cmdTaskList() throws Exception {
        File f = new File(TASKS_FILE);
        if (!f.exists()) {
            return printJsonResult(new JSONObject().put("ok", true).put("count", 0).put("tasks", new JSONArray()));
        }
        String raw = readFileString(f).trim();
        JSONArray arr = raw.startsWith("[") ? new JSONArray(raw) : new JSONObject(raw).optJSONArray("tasks");
        if (arr == null) arr = new JSONArray();
        JSONArray out = new JSONArray();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject t = arr.getJSONObject(i);
            JSONArray steps = t.optJSONArray("steps");
            out.put(new JSONObject()
                    .put("id", t.optString("id", ""))
                    .put("name", t.optString("name", ""))
                    .put("steps_count", steps == null ? 0 : steps.length())
                    .put("cron", t.optString("cron", "")));
        }
        return printJsonResult(new JSONObject().put("ok", true).put("count", out.length()).put("tasks", out));
    }

    private int cmdTaskRun(List<String> pos) throws Exception {
        if (pos.size() < 2) throw new IllegalArgumentException("Usage: xaibridge task-run <task_id>");
        String taskId = pos.get(1);
        Process p = new ProcessBuilder("am", "start-foreground-service",
                "-n", "com.dsh.xaibridge/.TaskRunnerService",
                "-a", "com.dsh.xaibridge.TASK_START",
                "--es", "task_id", taskId).redirectErrorStream(true).start();
        String output = new String(readAll(p.getInputStream()), StandardCharsets.UTF_8).trim();
        int rc = p.waitFor();
        return printJsonResult(new JSONObject().put("ok", rc == 0).put("task_id", taskId)
                .put("exit_code", rc).put("output", output));
    }

    private int cmdTaskStop() throws Exception {
        Process p = new ProcessBuilder("am", "startservice",
                "-n", "com.dsh.xaibridge/.TaskRunnerService",
                "-a", "com.dsh.xaibridge.TASK_STOP").redirectErrorStream(true).start();
        String output = new String(readAll(p.getInputStream()), StandardCharsets.UTF_8).trim();
        int rc = p.waitFor();
        return printJsonResult(new JSONObject().put("ok", rc == 0).put("exit_code", rc).put("output", output));
    }

    private static final class HttpResponse {
        final byte[] body;
        final Map<String, String> headers;

        HttpResponse(byte[] body, Map<String, String> headers) {
            this.body = body;
            this.headers = headers;
        }
    }

    private JSONObject httpJson(String method, String path, JSONObject body, boolean auth) throws Exception {
        byte[] resp = httpRequest(method, path, body == null ? null : body.toString().getBytes(StandardCharsets.UTF_8), auth);
        String text = new String(resp, StandardCharsets.UTF_8).trim();
        return text.isEmpty() ? new JSONObject().put("ok", true) : new JSONObject(text);
    }

    private byte[] httpBytes(String method, String path, boolean auth) throws Exception {
        return httpRequest(method, path, null, auth);
    }

    private byte[] httpRequest(String method, String path, byte[] payload, boolean auth) throws Exception {
        return httpRequestFull(method, path, payload, auth).body;
    }

    private HttpResponse httpRequestFull(String method, String path, byte[] payload, boolean auth) throws Exception {
        URL url = new URL("http://" + host + ":" + port + path);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(10_000);
        conn.setReadTimeout(Math.max(15_000, timeoutSec * 1000));
        if (auth) {
            String tok = resolveToken();
            if (!tok.isEmpty()) conn.setRequestProperty("Authorization", "Bearer " + tok);
        }
        if (payload != null) {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            try (OutputStream os = conn.getOutputStream()) { os.write(payload); }
        }
        int code = conn.getResponseCode();
        InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        byte[] data = is != null ? readAll(is) : new byte[0];
        Map<String, String> hdrs = new HashMap<>();
        Map<String, List<String>> rawHdrs = conn.getHeaderFields();
        if (rawHdrs != null) {
            for (Map.Entry<String, List<String>> e : rawHdrs.entrySet()) {
                if (e.getKey() != null && e.getValue() != null && !e.getValue().isEmpty()) {
                    hdrs.put(e.getKey().toLowerCase(Locale.US), e.getValue().get(0));
                }
            }
        }
        if (code == 409 && data.length > 0) {
            return new HttpResponse(data, hdrs);
        }
        if (code >= 400) {
            String errBody = new String(data, StandardCharsets.UTF_8);
            throw new RuntimeException("HTTP " + code + ": " + errBody);
        }
        return new HttpResponse(data, hdrs);
    }

    private int printJsonResult(JSONObject obj) throws Exception {
        System.out.println(compact ? obj.toString() : obj.toString(2));
        return obj.optBoolean("ok", true) ? 0 : 1;
    }

    private static String loadJsonArg(String arg) throws Exception {
        if (arg.startsWith("@")) return readFileString(new File(arg.substring(1)));
        if ("-".equals(arg)) return new String(readAll(System.in), StandardCharsets.UTF_8);
        return arg;
    }

    private static String readFileString(File f) throws Exception {
        try (FileInputStream fis = new FileInputStream(f)) {
            return new String(readAll(fis), StandardCharsets.UTF_8);
        }
    }

    private static void writeBytes(File f, byte[] data) throws Exception {
        File p = f.getParentFile();
        if (p != null && !p.exists()) p.mkdirs();
        try (FileOutputStream fos = new FileOutputStream(f)) { fos.write(data); }
    }

    private static byte[] readAll(InputStream is) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) != -1) baos.write(buf, 0, n);
        return baos.toByteArray();
    }

    private static String enc(String s) throws Exception {
        return URLEncoder.encode(s, "UTF-8");
    }

    private static void printUsage() {
        System.out.println("XiaoAi Bridge Built-in CLI (v" + CLI_VERSION + ", Zero-Python, Pure Java app_process)\n"
                + "Usage: xaibridge [--compact] [--timeout SEC] <command> [args...]\n\n"
                + "Commands:\n"
                + "  doctor | health | schema | fg | dual-apps | status | stop\n"
                + "  screenshot <out.jpg> [--format jpeg|png] [--quality 80] [--scale 1.0]\n"
                + "  snap [out.jpg|out.png] [--scale 0.5] [--quality 75] [--format jpeg|png] [--wait-ms 0] [--dump-ui]\n"
                + "  observe [--save <out.jpg>] [--format jpeg|png] [--quality 75] [--scale 0.5] [--no-image] [--dump-ui]\n"
                + "  tap <x> <y> [--duration 50] [--norm] [composite flags]\n"
                + "  swipe <x1> <y1> <x2> <y2> [--duration 300] [--steps 20] [--norm] [composite flags]\n"
                + "  key <keycode|back|home|enter|recent|...> [--meta 0] [composite flags]\n"
                + "  back | home | recent [composite flags]\n"
                + "  type|text <text> [--enter] [composite flags]\n"
                + "  launch <pkg> [--activity <act>] [--uri <uri>] [--user 0|999] [--clear] [composite flags]\n"
                + "  wait-fg <pkg> [--activity <substr>] [--timeout-ms 15000] [--interval-ms 500] [composite flags]\n"
                + "  act <json_or_@file> [--continue-on-error] [composite flags]\n"
                + "  copilot <goal> [--preset qunar|direct] [--target-pkg <p>] [--target-name <n>] [--user 0|999] [--launch-first]\n"
                + "  mitm [--clear] [--preset qunar|direct] [--target-pkg <p>] ...\n"
                + "  workflow <json_or_@file>\n"
                + "  session begin [status] [--ttl-ms N] [--no-keep-awake]\n"
                + "  session status <text> [--extend-ttl-ms N] [--session-id ID]\n"
                + "  session state [--since-seq N] [--wait-ms N]\n"
                + "  session end [--reason R] [--session-id ID]\n"
                + "  task-list | task-run <task_id> | task-stop\n\n"
                + "Composite Post-Action Flags (tap/swipe/key/back/home/recent/type/text/launch/wait-fg/act):\n"
                + "  --wait-ms <int>     Sleep N ms after action succeeds (0..15000, default 0)\n"
                + "  --snap <path>       Capture scaled screenshot to <path> after action/wait\n"
                + "  --scale <float>     Scale factor 0.1..1.0 (default 0.5 for --snap / snap)\n"
                + "  --quality <int>     JPEG quality 1..100 (default 75)\n"
                + "  --format jpeg|png   Output format (default: png if path ends with .png, else jpeg)\n"
                + "  --dump-ui           Include compact visible/interactive UI node list (up to 60 nodes)");
    }
}
