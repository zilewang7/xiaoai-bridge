package com.dsh.xaibridge.hook;

import android.os.Process;
import android.util.Base64;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;

public final class BridgePrimitives {
    public static final String VERSION = "2.5.0";
    private static final Map<String, Integer> KEY_ALIASES = new HashMap<>();

    static {
        KEY_ALIASES.put("home", 3); KEY_ALIASES.put("back", 4);
        KEY_ALIASES.put("call", 5); KEY_ALIASES.put("endcall", 6);
        KEY_ALIASES.put("up", 19); KEY_ALIASES.put("down", 20);
        KEY_ALIASES.put("left", 21); KEY_ALIASES.put("right", 22);
        KEY_ALIASES.put("center", 23); KEY_ALIASES.put("volume_up", 24);
        KEY_ALIASES.put("volume_down", 25); KEY_ALIASES.put("power", 26);
        KEY_ALIASES.put("camera", 27); KEY_ALIASES.put("clear", 28);
        KEY_ALIASES.put("tab", 61); KEY_ALIASES.put("space", 62);
        KEY_ALIASES.put("enter", 66); KEY_ALIASES.put("del", 67);
        KEY_ALIASES.put("backspace", 67); KEY_ALIASES.put("menu", 82);
        KEY_ALIASES.put("search", 84); KEY_ALIASES.put("esc", 111);
        KEY_ALIASES.put("escape", 111); KEY_ALIASES.put("recent", 187);
        KEY_ALIASES.put("app_switch", 187); KEY_ALIASES.put("sleep", 223);
        KEY_ALIASES.put("wakeup", 224);
    }

    private BridgePrimitives() {}

    public static int resolveKeyCode(JSONObject obj) throws Exception {
        if (obj.has("keycode")) {
            Object raw = obj.get("keycode");
            return raw instanceof Number ? ((Number) raw).intValue() : parseKeyString(String.valueOf(raw));
        }
        if (obj.has("key")) {
            Object raw = obj.get("key");
            return raw instanceof Number ? ((Number) raw).intValue() : parseKeyString(String.valueOf(raw));
        }
        throw new IllegalArgumentException("keycode or key is required");
    }

    public static int parseKeyString(String s) {
        if (s == null || s.trim().isEmpty()) throw new IllegalArgumentException("Empty key");
        String norm = s.trim().toLowerCase(Locale.US);
        if (KEY_ALIASES.containsKey(norm)) return KEY_ALIASES.get(norm);
        try { return Integer.parseInt(norm); }
        catch (NumberFormatException e) { throw new IllegalArgumentException("Unknown key: " + s); }
    }

    public static JSONObject buildSchema(int port) throws Exception {
        JSONObject root = new JSONObject();
        root.put("ok", true).put("service", "xiaoai-bridge").put("version", VERSION)
            .put("base_url", "http://127.0.0.1:" + port)
            .put("auth", new JSONObject()
                .put("header", "Authorization: Bearer <token>")
                .put("alt_header", "X-Bridge-Token: <token>")
                .put("token_file", "/data/user/0/com.miui.voiceassist/files/xaibridge_token.txt")
                .put("no_auth_endpoints", new JSONArray().put("GET /health").put("GET /schema")));
        JSONArray eps = new JSONArray();
        eps.put(ep("GET", "/health", false, "Liveness, screen size, input_ready, 8-hook status"));
        eps.put(ep("GET", "/schema", false, "Machine-readable API & CLI schema"));
        eps.put(ep("GET", "/doctor", true, "Full self-diagnosis with issues & fixes"));
        eps.put(ep("GET", "/device/foreground", true, "Current foreground pkg, activity, recent tasks"));
        eps.put(ep("GET", "/device/screenshot", true, "Raw JPEG/PNG bytes (?format&quality&scale)"));
        eps.put(ep("GET", "/device/observe", true, "Foreground + screen size + base64 screenshot"));
        eps.put(ep("GET", "/device/dual_apps", true, "List Xiaomi Dual-App (User 999) packages"));
        eps.put(ep("POST", "/device/tap", true, "Tap ({x,y} or {nx,ny}, duration_ms)"));
        eps.put(ep("POST", "/device/swipe", true, "Swipe ({x1,y1,x2,y2} or {nx1..ny2}, duration_ms, steps)"));
        eps.put(ep("POST", "/device/key", true, "Key event ({keycode} or {key:'back'|'home'|...})"));
        eps.put(ep("POST", "/device/type", true, "Type text ({text, enter})"));
        eps.put(ep("POST", "/device/launch", true, "Launch app ({pkg, activity, uri, clear_task, user_id})"));
        eps.put(ep("POST", "/device/wait_fg", true, "Wait for foreground ({pkg, activity_contains, timeout_ms, interval_ms})"));
        eps.put(ep("POST", "/device/act", true, "Batch atomic actions ({actions:[...], continue_on_error})"));
        eps.put(ep("GET", "/xiaoai/status", true, "XiaoAi copilot status & MITM config"));
        eps.put(ep("POST", "/xiaoai/stop", true, "Stop current XiaoAi copilot run"));
        eps.put(ep("POST", "/xiaoai/mitm", true, "Set or clear MITM stand-in rules"));
        eps.put(ep("POST", "/xiaoai/run", true, "Run XiaoAi UI-Agent goal ({goal, preset, target_pkg, ...})"));
        eps.put(ep("POST", "/workflow/run", true, "Declarative multi-step workflow ({name, variables, steps:[...]})"));
        eps.put(ep("POST", "/session/begin", true, "Begin AI operation session ({status, ttl_ms, keep_awake})"));
        eps.put(ep("POST", "/session/status", true, "Update AI session status ({session_id, status, extend_ttl_ms})"));
        eps.put(ep("GET", "/session/state", true, "Poll/long-poll AI session state (?since_seq&wait_change_ms)"));
        eps.put(ep("POST", "/session/end", true, "End AI session and dismiss overlays ({session_id, reason})"));
        root.put("endpoints", eps);
        root.put("act_types", new JSONArray().put("tap").put("swipe").put("key").put("type")
                .put("launch").put("sleep").put("wait").put("wait_fg").put("observe"));
        root.put("workflow_step_types", new JSONArray().put("copilot").put("launch").put("tap")
                .put("swipe").put("key").put("type").put("sleep").put("wait").put("wait_fg").put("observe").put("stop"));
        JSONObject aliases = new JSONObject();
        for (Map.Entry<String, Integer> e : KEY_ALIASES.entrySet()) aliases.put(e.getKey(), e.getValue());
        root.put("key_aliases", aliases);
        root.put("presets", new JSONObject()
                .put("qunar", new JSONObject().put("stand_in_pkg", "com.Qunar").put("stand_in_name", "去哪儿旅行"))
                .put("direct", new JSONObject().put("stand_in_pkg", "").put("stand_in_name", "")));
        root.put("cli", new JSONObject().put("command", "xaibridge")
                .put("runtime", "Zero-Python pure Java via Android app_process inside com.dsh.xaibridge APK")
                .put("composite_flags", new JSONArray().put("--wait-ms").put("--snap").put("--scale").put("--quality").put("--format").put("--dump-ui"))
                .put("action_shorthands", new JSONArray().put("text").put("back").put("home").put("recent").put("snap")));
        return root;
    }

    private static JSONObject ep(String m, String p, boolean a, String d) throws Exception {
        return new JSONObject().put("method", m).put("path", p).put("auth", a).put("description", d);
    }

    public static JSONObject runDoctor(DeviceController device, XiaoAiCopilot copilot, AiSessionManager sessionManager, int port) throws Exception {
        JSONObject out = new JSONObject();
        JSONArray issues = new JSONArray();
        JSONArray fixes = new JSONArray();

        int[] sz = device.getScreenSize();
        boolean inputReady = device.isInputReady();
        JSONObject hooks = copilot.getHookStatus();
        JSONArray missingHooks = new JSONArray();
        Iterator<String> it = hooks.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (!hooks.optBoolean(k, false)) missingHooks.put(k);
        }
        boolean hooksOk = missingHooks.length() == 0;
        if (!hooksOk) {
            issues.put("Missing hooks: " + missingHooks.toString());
            fixes.put("Check LSPosed scope for com.miui.voiceassist and restart voiceassist");
        }
        if (!inputReady) {
            issues.put("InputManager injection not ready");
            fixes.put("Restart com.miui.voiceassist or check SELinux / permissions");
        }

        JSONObject fg = device.getForeground();
        JSONObject dual = device.getDualApps();
        JSONObject xiaoai = copilot.getStatus();

        out.put("ok", issues.length() == 0)
            .put("service", "xiaoai-bridge")
            .put("version", VERSION)
            .put("pid", Process.myPid())
            .put("port", port)
            .put("screen_width", sz[0])
            .put("screen_height", sz[1])
            .put("input_ready", inputReady)
            .put("hooks_ok", hooksOk)
            .put("hooks", hooks)
            .put("missing_hooks", missingHooks)
            .put("foreground", fg)
            .put("dual_apps_count", dual.optJSONArray("packages") != null ? dual.optJSONArray("packages").length() : 0)
            .put("xiaoai", xiaoai)
            .put("session", sessionManager != null ? sessionManager.snapshot().toJson() : new JSONObject())
            .put("issues", issues)
            .put("fixes", fixes);
        return out;
    }

    public static JSONObject observe(DeviceController device, Map<String, String> query) throws Exception {
        return observe(device, null, query);
    }

    public static JSONObject observe(DeviceController device, AiSessionManager sessionManager, Map<String, String> query) throws Exception {
        String fmt = query.containsKey("format") ? query.get("format") : "jpeg";
        int quality = parseInt(query.get("quality"), 75);
        float scale = parseFloat(query.get("scale"), 0.5f);
        boolean noImage = "1".equals(query.get("no_image")) || "true".equalsIgnoreCase(query.get("no_image"));
        String savePath = query.get("save_path");
        boolean includeBase64 = "1".equals(query.get("include_base64")) || "true".equalsIgnoreCase(query.get("include_base64"));

        int[] sz = device.getScreenSize();
        JSONObject fg = device.getForeground();

        JSONObject r = new JSONObject();
        r.put("ok", true)
            .put("ts_ms", System.currentTimeMillis())
            .put("pkg", fg.optString("pkg", ""))
            .put("activity", fg.optString("activity", ""))
            .put("screen_width", sz[0])
            .put("screen_height", sz[1]);
        if ("1".equals(query.get("include_tasks")) || "true".equalsIgnoreCase(query.get("include_tasks"))) {
            r.put("tasks", fg.optJSONArray("tasks"));
        }

        if (!noImage) {
            byte[] img = device.captureScreenshot(fmt, quality, scale);
            String normFmt = "png".equalsIgnoreCase(fmt) ? "png" : "jpeg";
            r.put("format", normFmt)
                .put("mime_type", "png".equals(normFmt) ? "image/png" : "image/jpeg")
                .put("bytes_len", img.length);

            if (savePath != null && !savePath.isEmpty()) {
                try {
                    File f = new File(savePath);
                    File p = f.getParentFile();
                    if (p != null && !p.exists()) p.mkdirs();
                    try (FileOutputStream fos = new FileOutputStream(f)) { fos.write(img); }
                    r.put("saved_path", savePath);
                } catch (Throwable t) {
                    r.put("save_error", t.toString());
                    includeBase64 = true;
                }
            }
            if (savePath == null || savePath.isEmpty() || includeBase64) {
                r.put("image_base64", Base64.encodeToString(img, Base64.NO_WRAP));
            }
        }
        if (sessionManager != null) {
            r.put("session", sessionManager.snapshot().toJson());
        }
        return r;
    }

    public static JSONObject waitForeground(
            DeviceController device, String pkg, String activityContains, long timeoutMs, long intervalMs
    ) throws Exception {
        if ((pkg == null || pkg.isEmpty()) && (activityContains == null || activityContains.isEmpty())) {
            throw new IllegalArgumentException("pkg or activity_contains is required");
        }
        long start = System.currentTimeMillis();
        long deadline = start + Math.max(200, timeoutMs);
        long step = Math.max(100, Math.min(intervalMs, 5000));
        int attempts = 0;
        String lastPkg = "";
        String lastAct = "";
        boolean matched = false;

        while (true) {
            attempts++;
            JSONObject fg = device.getForeground();
            lastPkg = fg.optString("pkg", "");
            lastAct = fg.optString("activity", "");
            boolean pkgOk = (pkg == null || pkg.isEmpty()) || pkg.equals(lastPkg);
            boolean actOk = (activityContains == null || activityContains.isEmpty()) || lastAct.contains(activityContains);
            if (pkgOk && actOk) { matched = true; break; }
            long remain = deadline - System.currentTimeMillis();
            if (remain <= 0) break;
            Thread.sleep(Math.min(step, remain));
        }

        return new JSONObject()
                .put("ok", matched)
                .put("matched", matched)
                .put("pkg", lastPkg)
                .put("activity", lastAct)
                .put("expected_pkg", pkg == null ? "" : pkg)
                .put("expected_activity_contains", activityContains == null ? "" : activityContains)
                .put("attempts", attempts)
                .put("elapsed_ms", System.currentTimeMillis() - start);
    }

    public static JSONObject executeAction(DeviceController device, JSONObject action) throws Exception {
        String type = action.optString("type", "").trim().toLowerCase(Locale.US);
        long start = System.currentTimeMillis();
        JSONObject res;

        switch (type) {
            case "tap": {
                int[] sz = device.getScreenSize();
                float x = action.has("nx") ? (float) (action.getDouble("nx") * sz[0]) : (float) action.getDouble("x");
                float y = action.has("ny") ? (float) (action.getDouble("ny") * sz[1]) : (float) action.getDouble("y");
                long dur = action.optLong("duration_ms", 50);
                device.tap(x, y, dur);
                res = new JSONObject().put("ok", true).put("x", x).put("y", y).put("duration_ms", dur);
                break;
            }
            case "swipe": {
                int[] sz = device.getScreenSize();
                float x1 = action.has("nx1") ? (float) (action.getDouble("nx1") * sz[0]) : (float) action.getDouble("x1");
                float y1 = action.has("ny1") ? (float) (action.getDouble("ny1") * sz[1]) : (float) action.getDouble("y1");
                float x2 = action.has("nx2") ? (float) (action.getDouble("nx2") * sz[0]) : (float) action.getDouble("x2");
                float y2 = action.has("ny2") ? (float) (action.getDouble("ny2") * sz[1]) : (float) action.getDouble("y2");
                long dur = action.optLong("duration_ms", 300);
                int steps = action.optInt("steps", 20);
                device.swipe(x1, y1, x2, y2, dur, steps);
                res = new JSONObject().put("ok", true);
                break;
            }
            case "key": {
                int keyCode = resolveKeyCode(action);
                int meta = action.optInt("meta", 0);
                device.key(keyCode, meta);
                res = new JSONObject().put("ok", true).put("keycode", keyCode);
                break;
            }
            case "type": {
                String text = action.optString("text", "");
                boolean enter = action.optBoolean("enter", false);
                String mode = device.typeText(text, enter);
                res = new JSONObject().put("ok", true).put("mode", mode);
                break;
            }
            case "launch": {
                res = device.launchApp(
                        action.optString("pkg", ""), action.optString("activity", ""),
                        action.optString("uri", ""), action.optBoolean("clear_task", false),
                        action.optInt("user_id", -1));
                break;
            }
            case "sleep":
            case "wait": {
                long ms = action.has("ms") ? action.optLong("ms", 1000)
                        : action.has("duration_ms") ? action.optLong("duration_ms", 1000)
                        : (long) (action.optDouble("seconds", 1.0) * 1000);
                if (ms > 0) Thread.sleep(Math.min(ms, 300_000));
                res = new JSONObject().put("ok", true).put("slept_ms", ms);
                break;
            }
            case "wait_fg": {
                res = waitForeground(device,
                        action.optString("pkg", ""), action.optString("activity_contains", ""),
                        action.optLong("timeout_ms", 15_000), action.optLong("interval_ms", 500));
                break;
            }
            case "observe": {
                Map<String, String> q = new HashMap<>();
                if (action.has("format")) q.put("format", action.optString("format", "jpeg"));
                if (action.has("quality")) q.put("quality", String.valueOf(action.optInt("quality", 75)));
                if (action.has("scale")) q.put("scale", String.valueOf(action.optDouble("scale", 0.5)));
                if (action.optBoolean("no_image", false)) q.put("no_image", "1");
                if (action.has("save_path")) q.put("save_path", action.optString("save_path", ""));
                res = observe(device, q);
                break;
            }
            default:
                throw new IllegalArgumentException("Unsupported action type: " + type);
        }

        long delayAfter = action.optLong("delay_after_ms", 0);
        if (delayAfter > 0) Thread.sleep(Math.min(delayAfter, 60_000));
        res.put("type", type);
        res.put("elapsed_ms", System.currentTimeMillis() - start);
        return res;
    }

    public static JSONObject executeActBatch(DeviceController device, AiSessionManager sessionManager, JSONObject body) throws Exception {
        JSONArray actions = body.optJSONArray("actions");
        if (actions == null) throw new IllegalArgumentException("actions array is required");
        boolean continueOnError = body.optBoolean("continue_on_error", false);
        long start = System.currentTimeMillis();
        JSONArray results = new JSONArray();
        int succeeded = 0, failed = 0;

        for (int i = 0; i < actions.length(); i++) {
            if (sessionManager != null) {
                String blocked = sessionManager.checkMutationAllowed();
                if (blocked != null) throw new AiSessionManager.SessionInterruptedException(blocked);
            }
            JSONObject act = actions.getJSONObject(i);
            JSONObject item = new JSONObject().put("index", i);
            try {
                JSONObject r = executeAction(device, act);
                boolean ok = r.optBoolean("ok", true);
                item.put("ok", ok).put("result", r);
                results.put(item);
                if (ok) succeeded++;
                else {
                    failed++;
                    if (!continueOnError && !act.optBoolean("continue_on_error", false)) break;
                }
            } catch (AiSessionManager.SessionInterruptedException sie) {
                throw sie;
            } catch (Throwable t) {
                failed++;
                item.put("ok", false).put("type", act.optString("type", ""))
                    .put("error", t.getMessage() != null ? t.getMessage() : t.toString());
                results.put(item);
                if (!continueOnError && !act.optBoolean("continue_on_error", false)) break;
            }
        }
        return new JSONObject().put("ok", failed == 0).put("total", actions.length())
                .put("executed", results.length()).put("succeeded", succeeded).put("failed", failed)
                .put("elapsed_ms", System.currentTimeMillis() - start).put("results", results);
    }

    public static XiaoAiCopilot.MitmConfig parseMitmWithPreset(JSONObject body) {
        XiaoAiCopilot.MitmConfig m = new XiaoAiCopilot.MitmConfig();
        String preset = body.optString("preset", "").trim().toLowerCase(Locale.US);
        if ("qunar".equals(preset)) { m.standInPkg = "com.Qunar"; m.standInName = "去哪儿旅行"; }
        else if ("direct".equals(preset)) { m.standInPkg = ""; m.standInName = ""; }
        if (body.has("stand_in_pkg")) m.standInPkg = body.optString("stand_in_pkg", "");
        if (body.has("stand_in_name")) m.standInName = body.optString("stand_in_name", "");
        m.targetPkg = body.optString("target_pkg", "");
        m.targetName = body.optString("target_name", "");
        m.redirectTo = body.optString("redirect_to", "");
        m.maxWait = body.optInt("max_wait", 20);
        m.blockEscape = body.optBoolean("block_escape", true);
        m.dropLaunch = body.optBoolean("drop_launch", false);
        m.userId = body.optInt("user_id", 0);
        m.promptTemplate = body.optString("prompt_template", "");
        return m;
    }

    public static JSONObject executeWorkflow(DeviceController device, XiaoAiCopilot copilot, AiSessionManager sessionManager, JSONObject body) throws Exception {
        JSONArray steps = body.optJSONArray("steps");
        if (steps == null) throw new IllegalArgumentException("steps array is required");
        String name = body.optString("name", "workflow");
        boolean continueOnError = body.optBoolean("continue_on_error", false);
        JSONObject vars = body.optJSONObject("variables");

        long start = System.currentTimeMillis();
        JSONArray results = new JSONArray();
        int succeeded = 0, failed = 0;

        for (int i = 0; i < steps.length(); i++) {
            if (sessionManager != null) {
                String blocked = sessionManager.checkMutationAllowed();
                if (blocked != null) throw new AiSessionManager.SessionInterruptedException(blocked);
            }
            JSONObject step = interpolateObject(steps.getJSONObject(i), vars);
            String stepType = step.optString("type", "").trim().toLowerCase(Locale.US);
            String stepName = step.optString("name", step.optString("id", "step_" + (i + 1)));
            long stepStart = System.currentTimeMillis();
            JSONObject item = new JSONObject().put("index", i).put("name", stepName).put("type", stepType);

            try {
                JSONObject res;
                if ("copilot".equals(stepType)) {
                    String goal = step.optString("goal", "");
                    if (goal.isEmpty()) throw new IllegalArgumentException("copilot step requires goal");
                    res = copilot.runGoal(goal, parseMitmWithPreset(step),
                            step.optLong("timeout_ms", 90_000), step.optBoolean("launch_target_first", false));
                    long delayAfter = step.optLong("delay_after_ms", 0);
                    if (delayAfter > 0) Thread.sleep(Math.min(delayAfter, 60_000));
                } else if ("stop".equals(stepType)) {
                    copilot.stopCurrent();
                    res = new JSONObject().put("ok", true);
                } else {
                    res = executeAction(device, step);
                }
                boolean ok = res.optBoolean("ok", true);
                item.put("ok", ok).put("elapsed_ms", System.currentTimeMillis() - stepStart).put("result", res);
                results.put(item);
                if (ok) succeeded++;
                else {
                    failed++;
                    if (!continueOnError && !step.optBoolean("continue_on_error", false)) break;
                }
            } catch (AiSessionManager.SessionInterruptedException sie) {
                throw sie;
            } catch (Throwable t) {
                failed++;
                item.put("ok", false).put("elapsed_ms", System.currentTimeMillis() - stepStart)
                    .put("error", t.getMessage() != null ? t.getMessage() : t.toString());
                results.put(item);
                if (!continueOnError && !step.optBoolean("continue_on_error", false)) break;
            }
        }
        return new JSONObject().put("ok", failed == 0).put("name", name).put("total", steps.length())
                .put("executed", results.length()).put("succeeded", succeeded).put("failed", failed)
                .put("elapsed_ms", System.currentTimeMillis() - start).put("steps", results);
    }

    private static JSONObject interpolateObject(JSONObject src, JSONObject vars) throws Exception {
        if (vars == null || vars.length() == 0) return src;
        JSONObject dst = new JSONObject();
        Iterator<String> it = src.keys();
        while (it.hasNext()) {
            String k = it.next();
            Object v = src.get(k);
            if (v instanceof String) dst.put(k, interpolateString((String) v, vars));
            else if (v instanceof JSONObject) dst.put(k, interpolateObject((JSONObject) v, vars));
            else dst.put(k, v);
        }
        return dst;
    }

    private static String interpolateString(String s, JSONObject vars) {
        String out = s;
        Iterator<String> it = vars.keys();
        while (it.hasNext()) {
            String k = it.next();
            out = out.replace("${" + k + "}", vars.optString(k, ""));
        }
        return out;
    }

    private static int parseInt(String s, int def) {
        if (s == null) return def;
        try { return Integer.parseInt(s); } catch (Throwable ignore) { return def; }
    }

    private static float parseFloat(String s, float def) {
        if (s == null) return def;
        try { return Float.parseFloat(s); } catch (Throwable ignore) { return def; }
    }
}
