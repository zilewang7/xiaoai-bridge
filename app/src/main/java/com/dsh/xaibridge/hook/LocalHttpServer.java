package com.dsh.xaibridge.hook;

import android.content.Context;
import android.os.Process;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 零外部依赖的本地 HTTP/1.1 RPC Server，仅绑定 127.0.0.1:18321，支持 Bearer Token 鉴权。
 */
public class LocalHttpServer {

    public static final int PORT = 18321;

    private final Context ctx;
    private final DeviceController device;
    private final XiaoAiCopilot copilot;
    private final AiSessionManager sessionManager;
    private final String token;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private volatile ServerSocket serverSocket;
    private volatile boolean alive = false;

    public LocalHttpServer(Context ctx, DeviceController device, XiaoAiCopilot copilot, AiSessionManager sessionManager, String token) {
        this.ctx = ctx;
        this.device = device;
        this.copilot = copilot;
        this.sessionManager = sessionManager;
        this.token = token;
    }

    public void start() throws IOException {
        if (alive) return;
        serverSocket = new ServerSocket(PORT, 32, InetAddress.getByName("127.0.0.1"));
        serverSocket.setReuseAddress(true);
        alive = true;
        Thread acceptThread = new Thread(() -> {
            while (alive) {
                try {
                    Socket sock = serverSocket.accept();
                    pool.execute(() -> handleClient(sock));
                } catch (Throwable t) {
                    if (!alive) break;
                }
            }
        }, "xaibridge-http");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    private void handleClient(Socket sock) {
        try (Socket s = sock) {
            s.setSoTimeout(320_000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();
            try {

            String reqLine = readLine(in);
            if (reqLine == null || reqLine.isEmpty()) return;
            String[] parts = reqLine.split(" ");
            if (parts.length < 2) {
                writeJson(out, 400, err("Malformed request line"));
                return;
            }
            String method = parts[0].toUpperCase(Locale.US);
            String rawTarget = parts[1];
            String path = rawTarget;
            Map<String, String> query = new HashMap<>();
            int qIdx = rawTarget.indexOf('?');
            if (qIdx >= 0) {
                path = rawTarget.substring(0, qIdx);
                parseQuery(rawTarget.substring(qIdx + 1), query);
            }

            Map<String, String> headers = new HashMap<>();
            int contentLength = 0;
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    String k = line.substring(0, colon).trim().toLowerCase(Locale.US);
                    String v = line.substring(colon + 1).trim();
                    headers.put(k, v);
                    if ("content-length".equals(k)) {
                        try { contentLength = Integer.parseInt(v); } catch (Throwable ignore) {}
                    }
                }
            }

            byte[] bodyBytes = new byte[0];
            if (contentLength > 0 && contentLength <= 8 * 1024 * 1024) {
                bodyBytes = readExact(in, contentLength);
            }

            // /health 与 /schema 不需要鉴权，方便健康检查、UI 状态页与 AI 自发现
            if ("GET".equals(method) && "/schema".equals(path)) {
                writeJson(out, 200, BridgePrimitives.buildSchema(PORT));
                return;
            }
            if ("GET".equals(method) && "/health".equals(path)) {
                JSONObject h = new JSONObject();
                h.put("ok", true);
                h.put("service", "xiaoai-bridge");
                h.put("version", BridgePrimitives.VERSION);
                h.put("pid", Process.myPid());
                h.put("port", PORT);
                int[] sz = device.getScreenSize();
                h.put("screen_width", sz[0]);
                h.put("screen_height", sz[1]);
                h.put("input_ready", device.isInputReady());
                h.put("hooks", copilot.getHookStatus());
                h.put("session", sessionManager.snapshot().toJson());
                writeJson(out, 200, h);
                return;
            }

            // 其余全部端点校验 Bearer Token
            if (!checkAuth(headers)) {
                writeJson(out, 401, err("Unauthorized: missing or invalid Bearer token"));
                return;
            }

            JSONObject body = bodyBytes.length > 0
                    ? new JSONObject(new String(bodyBytes, StandardCharsets.UTF_8))
                    : new JSONObject();

            route(method, path, query, body, out);
            } catch (AiSessionManager.SessionInterruptedException sie) {
                try { sendSessionConflict(out, sie.errorCode); } catch (Throwable ignore) {}
            } catch (Throwable t) {
                try { writeJson(out, 500, err(t.toString())); } catch (Throwable ignore) {}
            }
        } catch (Throwable ignore) {}
    }

    private void route(String method, String path, Map<String, String> query, JSONObject body, OutputStream out) throws Exception {
        // ---- AI 会话与悬浮窗生命周期：/session/* ----
        if ("POST".equals(method) && "/session/begin".equals(path)) {
            String status = body.optString("status", "");
            long ttlMs = body.optLong("ttl_ms", AiSessionManager.DEFAULT_TTL_MS);
            boolean keepAwake = body.optBoolean("keep_awake", true);
            AiSessionManager.SessionSnapshot snap = sessionManager.begin(status, ttlMs, keepAwake);
            writeJson(out, 200, new JSONObject().put("ok", true).put("session", snap.toJson()));
            return;
        }
        if ("POST".equals(method) && "/session/status".equals(path)) {
            String sessionId = body.optString("session_id", "");
            String status = body.optString("status", "");
            Long extendTtlMs = body.has("extend_ttl_ms") ? body.optLong("extend_ttl_ms", 0L) : null;
            AiSessionManager.UpdateResult ur = sessionManager.updateStatus(sessionId, status, extendTtlMs);
            if (!ur.ok) {
                JSONObject conflict = new JSONObject()
                        .put("ok", false)
                        .put("error", "Session status update rejected (" + ur.errorCode + ")")
                        .put("error_code", ur.errorCode)
                        .put("session", ur.snapshot.toJson());
                writeJson(out, 409, conflict);
                return;
            }
            writeJson(out, 200, new JSONObject().put("ok", true).put("session", ur.snapshot.toJson()));
            return;
        }
        if ("GET".equals(method) && "/session/state".equals(path)) {
            long sinceSeq = parseLong(query.get("since_seq"), 0L);
            long waitChangeMs = parseLong(query.get("wait_change_ms"), 0L);
            AiSessionManager.SessionSnapshot snap = sessionManager.waitState(sinceSeq, waitChangeMs);
            writeJson(out, 200, new JSONObject().put("ok", true).put("session", snap.toJson()));
            return;
        }
        if ("POST".equals(method) && "/session/end".equals(path)) {
            String sessionId = body.optString("session_id", "");
            String reason = body.optString("reason", "client_end");
            AiSessionManager.SessionSnapshot snap = sessionManager.end(sessionId, reason);
            writeJson(out, 200, new JSONObject().put("ok", true).put("session", snap.toJson()));
            return;
        }

        // ---- 诊断与高阶原语 ----
        if ("GET".equals(method) && "/doctor".equals(path)) {
            writeJson(out, 200, BridgePrimitives.runDoctor(device, copilot, sessionManager, PORT));
            return;
        }
        if ("POST".equals(method) && "/workflow/run".equals(path)) {
            if (!gateMutation(out)) return;
            sessionManager.notifyAction(AgentStatusOrbView.ACTION_ACT);
            writeJson(out, 200, BridgePrimitives.executeWorkflow(device, copilot, sessionManager, body));
            return;
        }

        // ---- 引擎 1：/device/* ----
        if ("GET".equals(method) && "/device/observe".equals(path)) {
            sessionManager.notifyAction(AgentStatusOrbView.ACTION_OBSERVE);
            writeJson(out, 200, BridgePrimitives.observe(device, sessionManager, query));
            return;
        }
        if ("POST".equals(method) && "/device/wait_fg".equals(path)) {
            writeJson(out, 200, BridgePrimitives.waitForeground(
                    device,
                    body.optString("pkg", ""),
                    body.optString("activity_contains", ""),
                    body.optLong("timeout_ms", 15_000),
                    body.optLong("interval_ms", 500)));
            return;
        }
        if ("POST".equals(method) && "/device/act".equals(path)) {
            if (!gateMutation(out)) return;
            sessionManager.notifyAction(AgentStatusOrbView.ACTION_ACT);
            writeJson(out, 200, BridgePrimitives.executeActBatch(device, sessionManager, body));
            return;
        }
        if ("GET".equals(method) && "/device/foreground".equals(path)) {
            JSONObject r = device.getForeground();
            r.put("ok", true);
            writeJson(out, 200, r);
            return;
        }
        if ("GET".equals(method) && "/device/screenshot".equals(path)) {
            String fmt = query.containsKey("format") ? query.get("format") : "jpeg";
            int q = parseInt(query.get("quality"), 80);
            float scale = parseFloat(query.get("scale"), 1.0f);
            sessionManager.notifyAction(AgentStatusOrbView.ACTION_OBSERVE);
            DeviceController.ScreenshotResult sr = device.captureScreenshotWithMeta(fmt, q, scale);
            String ct = "png".equalsIgnoreCase(sr.format) ? "image/png" : "image/jpeg";
            Map<String, String> extraHeaders = new HashMap<>();
            extraHeaders.put("X-Orig-Width", String.valueOf(sr.origWidth));
            extraHeaders.put("X-Orig-Height", String.valueOf(sr.origHeight));
            extraHeaders.put("X-Width", String.valueOf(sr.width));
            extraHeaders.put("X-Height", String.valueOf(sr.height));
            writeBytes(out, 200, ct, sr.bytes, extraHeaders);
            return;
        }
        if ("POST".equals(method) && "/device/tap".equals(path)) {
            if (!gateMutation(out)) return;
            int[] sz = device.getScreenSize();
            float x = body.has("nx") ? (float) (body.getDouble("nx") * sz[0]) : (float) body.getDouble("x");
            float y = body.has("ny") ? (float) (body.getDouble("ny") * sz[1]) : (float) body.getDouble("y");
            long dur = body.optLong("duration_ms", 50);
            sessionManager.notifyAction(AgentStatusOrbView.ACTION_TOUCH);
            device.tap(x, y, dur);
            JSONObject r = new JSONObject();
            r.put("ok", true).put("x", x).put("y", y).put("duration_ms", dur);
            writeJson(out, 200, r);
            return;
        }
        if ("POST".equals(method) && "/device/swipe".equals(path)) {
            if (!gateMutation(out)) return;
            int[] sz = device.getScreenSize();
            float x1 = body.has("nx1") ? (float) (body.getDouble("nx1") * sz[0]) : (float) body.getDouble("x1");
            float y1 = body.has("ny1") ? (float) (body.getDouble("ny1") * sz[1]) : (float) body.getDouble("y1");
            float x2 = body.has("nx2") ? (float) (body.getDouble("nx2") * sz[0]) : (float) body.getDouble("x2");
            float y2 = body.has("ny2") ? (float) (body.getDouble("ny2") * sz[1]) : (float) body.getDouble("y2");
            long dur = body.optLong("duration_ms", 300);
            int steps = body.optInt("steps", 20);
            sessionManager.notifyAction(AgentStatusOrbView.ACTION_TOUCH);
            device.swipe(x1, y1, x2, y2, dur, steps);
            writeJson(out, 200, new JSONObject().put("ok", true));
            return;
        }
        if ("POST".equals(method) && "/device/key".equals(path)) {
            if (!gateMutation(out)) return;
            int keyCode = BridgePrimitives.resolveKeyCode(body);
            int meta = body.optInt("meta", 0);
            sessionManager.notifyAction(AgentStatusOrbView.ACTION_INPUT);
            device.key(keyCode, meta);
            writeJson(out, 200, new JSONObject().put("ok", true).put("keycode", keyCode));
            return;
        }
        if ("POST".equals(method) && "/device/type".equals(path)) {
            if (!gateMutation(out)) return;
            String text = body.optString("text", "");
            boolean enter = body.optBoolean("enter", false);
            sessionManager.notifyAction(AgentStatusOrbView.ACTION_INPUT);
            String mode = device.typeText(text, enter);
            writeJson(out, 200, new JSONObject().put("ok", true).put("mode", mode));
            return;
        }
        if ("GET".equals(method) && "/device/dual_apps".equals(path)) {
            writeJson(out, 200, device.getDualApps());
            return;
        }
        if ("POST".equals(method) && "/device/launch".equals(path)) {
            if (!gateMutation(out)) return;
            String pkg = body.optString("pkg", "");
            String act = body.optString("activity", "");
            String uri = body.optString("uri", "");
            boolean clearTask = body.optBoolean("clear_task", false);
            int userId = body.optInt("user_id", -1);
            sessionManager.notifyAction(AgentStatusOrbView.ACTION_LAUNCH);
            writeJson(out, 200, device.launchApp(pkg, act, uri, clearTask, userId));
            return;
        }

        // ---- 引擎 2：/xiaoai/* ----
        if ("GET".equals(method) && "/xiaoai/status".equals(path)) {
            JSONObject r = copilot.getStatus();
            r.put("ok", true);
            writeJson(out, 200, r);
            return;
        }
        if ("POST".equals(method) && "/xiaoai/stop".equals(path)) {
            copilot.stopCurrent();
            writeJson(out, 200, new JSONObject().put("ok", true));
            return;
        }
        if ("POST".equals(method) && "/xiaoai/mitm".equals(path)) {
            if (body.optBoolean("clear", false)) {
                copilot.setMitm(null);
            } else {
                copilot.setMitm(parseMitm(body));
            }
            writeJson(out, 200, copilot.getStatus().put("ok", true));
            return;
        }
        if ("POST".equals(method) && "/xiaoai/run".equals(path)) {
            String goal = body.optString("goal", "");
            if (goal.isEmpty()) {
                writeJson(out, 400, err("goal is required"));
                return;
            }
            XiaoAiCopilot.MitmConfig mitm = parseMitm(body);
            long timeoutMs = body.optLong("timeout_ms", 90_000);
            boolean launchFirst = body.optBoolean("launch_target_first", false);
            JSONObject res = copilot.runGoal(goal, mitm, timeoutMs, launchFirst);
            writeJson(out, 200, res);
            return;
        }

        writeJson(out, 404, err("Unknown endpoint: " + method + " " + path));
    }

    private XiaoAiCopilot.MitmConfig parseMitm(JSONObject body) {
        return BridgePrimitives.parseMitmWithPreset(body);
    }

    private boolean checkAuth(Map<String, String> headers) {
        if (token == null || token.isEmpty()) return true;
        String auth = headers.get("authorization");
        if (auth != null && auth.startsWith("Bearer ")) {
            return token.equals(auth.substring(7).trim());
        }
        String xTok = headers.get("x-bridge-token");
        return token.equals(xTok);
    }

    private static JSONObject err(String msg) {
        JSONObject o = new JSONObject();
        try { o.put("ok", false).put("error", msg); } catch (Throwable ignore) {}
        return o;
    }

    private static void writeJson(OutputStream out, int code, JSONObject obj) throws IOException {
        writeBytes(out, code, "application/json; charset=utf-8", obj.toString().getBytes(StandardCharsets.UTF_8));
    }

    private boolean gateMutation(OutputStream out) throws IOException {
        String blocked = sessionManager.checkMutationAllowed();
        if (blocked != null) {
            sendSessionConflict(out, blocked);
            return false;
        }
        return true;
    }

    private void sendSessionConflict(OutputStream out, String code) throws IOException {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", "AI session interrupted by user (" + code + ")");
            o.put("error_code", code);
            o.put("session", sessionManager.snapshot().toJson());
        } catch (Throwable ignore) {}
        writeJson(out, 409, o);
    }

    private static void writeBytes(OutputStream out, int code, String contentType, byte[] data) throws IOException {
        writeBytes(out, code, contentType, data, null);
    }

    private static void writeBytes(OutputStream out, int code, String contentType, byte[] data, Map<String, String> extraHeaders) throws IOException {
        String statusText = code == 200 ? "OK" : code == 400 ? "Bad Request"
                : code == 401 ? "Unauthorized" : code == 404 ? "Not Found"
                : code == 409 ? "Conflict" : "Internal Server Error";
        StringBuilder hdr = new StringBuilder();
        hdr.append("HTTP/1.1 ").append(code).append(" ").append(statusText).append("\r\n")
                .append("Content-Type: ").append(contentType).append("\r\n")
                .append("Content-Length: ").append(data.length).append("\r\n");
        if (extraHeaders != null) {
            for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                hdr.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
        }
        hdr.append("Connection: close\r\n\r\n");
        out.write(hdr.toString().getBytes(StandardCharsets.US_ASCII));
        out.write(data);
        out.flush();
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') baos.write(b);
        }
        if (b == -1 && baos.size() == 0) return null;
        return new String(baos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static byte[] readExact(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) break;
            off += n;
        }
        return buf;
    }

    private static void parseQuery(String qs, Map<String, String> map) {
        for (String pair : qs.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                try {
                    String k = URLDecoder.decode(pair.substring(0, eq), "UTF-8");
                    String v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                    map.put(k, v);
                } catch (Throwable ignore) {}
            }
        }
    }

    private static int parseInt(String s, int def) {
        if (s == null) return def;
        try { return Integer.parseInt(s); } catch (Throwable ignore) { return def; }
    }

    private static float parseFloat(String s, float def) {
        if (s == null) return def;
        try { return Float.parseFloat(s); } catch (Throwable ignore) { return def; }
    }

    private static long parseLong(String s, long def) {
        if (s == null) return def;
        try { return Long.parseLong(s); } catch (Throwable ignore) { return def; }
    }
}
