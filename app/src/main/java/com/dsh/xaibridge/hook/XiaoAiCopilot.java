package com.dsh.xaibridge.hook;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Handler;
import android.os.Looper;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 引擎 2：无头小爱云端 Copilot 封装 + 双向 MITM + 防逃逸守卫。
 *
 * 相比旧版 xiaoai-task 的核心改进：
 * 1) 纯内存会话状态，平时零激活、零文件残留；
 * 2) 补齐上行伪装（Hook APIUtils.buildContext / buildEvent），把上报给云端的包名/应用名
 *    统一改写为垫背 App，消除云端 VLM「以为在去哪儿、上下文却是小米社区」的认知分裂；
 * 3) 下行防逃逸守卫（blockEscape）：拦截企图退出当前目标 App 的 BACK/HOME/EXIT/重复 LaunchApp；
 * 4) 精确生命周期：监听 UIAgentPhaseStatus (FINISH/FAIL) 与 Dialog.Finish，告别盲等 60 秒；
 * 5) 无界面直投 startQuery，同步返回结构化执行报告。
 */
public class XiaoAiCopilot {

    private static final String TAG = "XAI-BRIDGE";

    public static class MitmConfig {
        public String standInPkg = "";
        public String standInName = "";
        public String targetPkg = "";
        public String targetName = "";
        public String redirectTo = ""; // pkg/activity or pkg
        public int maxWait = 20;
        public boolean blockEscape = true;
        public boolean dropLaunch = false;
        public int userId = 0; // 0=main space, 999=Xiaomi dual app, -1=system default
        public String promptTemplate = "";
        public volatile int launchCount = 0;

        public boolean isSpoofActive() {
            return standInPkg != null && !standInPkg.isEmpty()
                    && targetPkg != null && !targetPkg.isEmpty()
                    && !standInPkg.equals(targetPkg);
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("stand_in_pkg", standInPkg);
                o.put("stand_in_name", standInName);
                o.put("target_pkg", targetPkg);
                o.put("target_name", targetName);
                o.put("redirect_to", redirectTo);
                o.put("max_wait", maxWait);
                o.put("block_escape", blockEscape);
                o.put("drop_launch", dropLaunch);
                o.put("launch_count", launchCount);
            } catch (Throwable ignore) {}
            return o;
        }
    }

    public static class RunSession {
        public final long startMs = System.currentTimeMillis();
        public final CountDownLatch doneLatch = new CountDownLatch(1);
        public final List<String> instructions = Collections.synchronizedList(new ArrayList<>());
        public final List<String> blockedActions = Collections.synchronizedList(new ArrayList<>());
        public volatile long lastInstrMs = startMs;
        public volatile boolean uiAgentEntered = false;
        public volatile boolean dialogFinished = false;
        public volatile String terminalStatus = "running"; // FINISH, FAIL, DIALOG_ONLY, TIMEOUT, STOPPED
        public volatile String lastPhase = "";
        public volatile int upstreamSpoofCount = 0;
        public volatile int downstreamRewriteCount = 0;
        public volatile int redirectCount = 0;
    }

    private final XposedModule module;
    private final ClassLoader cl;
    private final Context ctx;
    private final DeviceController device;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private final Map<String, Boolean> hookStatus = Collections.synchronizedMap(new LinkedHashMap<>());
    private volatile MitmConfig activeMitm = null;
    private volatile RunSession activeSession = null;
    private final AtomicBoolean running = new AtomicBoolean(false);

    public XiaoAiCopilot(XposedModule module, ClassLoader cl, Context ctx, DeviceController device) {
        this.module = module;
        this.cl = cl;
        this.ctx = ctx;
        this.device = device;
    }

    private void logI(String msg) {
        try { module.log(4, TAG, msg); } catch (Throwable ignore) {}
    }

    private void logW(String msg, Throwable t) {
        try {
            if (t != null) module.log(5, TAG, msg, t);
            else module.log(5, TAG, msg);
        } catch (Throwable ignore) {}
    }

    public void installHooks() {
        hookProcessed();
        hookUpstreamContext();
        hookGetRunningTasks();
        hookCheckDependence();
        hookStartActivity();
        hookIntentParseUri();
        hookUIAgentMeta();
        checkSubmitQueryAvailable();
    }

    public JSONObject getHookStatus() {
        JSONObject o = new JSONObject();
        synchronized (hookStatus) {
            for (Map.Entry<String, Boolean> e : hookStatus.entrySet()) {
                try { o.put(e.getKey(), e.getValue()); } catch (Throwable ignore) {}
            }
        }
        return o;
    }

    public JSONObject getStatus() {
        JSONObject o = new JSONObject();
        try {
            o.put("running", running.get());
            o.put("hooks", getHookStatus());
            o.put("mitm", activeMitm != null ? activeMitm.toJson() : JSONObject.NULL);
            RunSession s = activeSession;
            if (s != null) {
                JSONObject so = new JSONObject();
                so.put("elapsed_ms", System.currentTimeMillis() - s.startMs);
                so.put("last_instr_age_ms", System.currentTimeMillis() - s.lastInstrMs);
                so.put("ui_agent_entered", s.uiAgentEntered);
                so.put("last_phase", s.lastPhase);
                so.put("terminal_status", s.terminalStatus);
                so.put("instruction_count", s.instructions.size());
                so.put("blocked_count", s.blockedActions.size());
                so.put("upstream_spoof_count", s.upstreamSpoofCount);
                so.put("downstream_rewrite_count", s.downstreamRewriteCount);
                so.put("redirect_count", s.redirectCount);
                o.put("session", so);
            }
        } catch (Throwable ignore) {}
        return o;
    }

    public void setMitm(MitmConfig cfg) {
        this.activeMitm = cfg;
        logI("MITM updated: " + (cfg == null ? "CLEARED" : cfg.toJson().toString()));
    }

    public void stopCurrent() {
        RunSession s = activeSession;
        if (s != null) {
            s.terminalStatus = "STOPPED";
            s.doneLatch.countDown();
        }
        activeMitm = null;
        running.set(false);
    }

    /**
     * 无头执行一条小爱云端任务，并等待其完成（精确监听 UIAgentPhaseStatus / Dialog.Finish）。
     */
    public JSONObject runGoal(String goal, MitmConfig mitm, long timeoutMs, boolean launchTargetFirst) throws Exception {
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException("Another XiaoAi copilot session is already running");
        }
        RunSession session = new RunSession();
        this.activeSession = session;
        this.activeMitm = mitm;
        try {
            if (launchTargetFirst && mitm != null && mitm.targetPkg != null && !mitm.targetPkg.isEmpty()) {
                String[] parts = (mitm.redirectTo != null && !mitm.redirectTo.isEmpty())
                        ? mitm.redirectTo.split("/", 2) : new String[]{mitm.targetPkg};
                device.launchApp(parts[0], parts.length > 1 ? parts[1] : null, null, false, mitm.userId);
                mitm.launchCount++;
                // Poll until target package actually reaches foreground (up to 4s), then settle 600ms
                long waitEnd = System.currentTimeMillis() + 4000;
                while (System.currentTimeMillis() < waitEnd) {
                    if (mitm.targetPkg.equals(device.getForegroundPkg())) break;
                    Thread.sleep(200);
                }
                Thread.sleep(600);
            }

            String sentGoal = buildSentGoal(goal, mitm);

            boolean submitted = submitQueryOnMain(sentGoal);
            if (!submitted) {
                throw new IllegalStateException("submitQuery failed (check submit_query hook status)");
            }

            long maxMs = Math.max(10_000, Math.min(timeoutMs > 0 ? timeoutMs : 90_000, 300_000));
            long deadline = System.currentTimeMillis() + maxMs;

            while (System.currentTimeMillis() < deadline) {
                if (session.doneLatch.await(1, TimeUnit.SECONDS)) {
                    break;
                }
                long idleMs = System.currentTimeMillis() - session.lastInstrMs;
                // 如果从未进入 UIAgent 且 Dialog.Finish 已收到超过 2.5s，快速结束
                if (session.dialogFinished && !session.uiAgentEntered && idleMs > 2500) {
                    session.terminalStatus = "DIALOG_ONLY";
                    break;
                }
                // 进入了 UIAgent 但连续 35s 没有任何云端指令，判定静默收工
                if (session.uiAgentEntered && idleMs > 35_000) {
                    session.terminalStatus = "IDLE_TIMEOUT";
                    break;
                }
            }
            if ("running".equals(session.terminalStatus)) {
                session.terminalStatus = "TIMEOUT";
            }

            JSONObject res = new JSONObject();
            res.put("ok", "FINISH".equals(session.terminalStatus));
            res.put("status", session.terminalStatus);
            res.put("display_goal", goal);
            res.put("sent_goal", sentGoal);
            res.put("elapsed_ms", System.currentTimeMillis() - session.startMs);
            res.put("ui_agent_entered", session.uiAgentEntered);
            res.put("last_phase", session.lastPhase);
            res.put("upstream_spoof_count", session.upstreamSpoofCount);
            res.put("downstream_rewrite_count", session.downstreamRewriteCount);
            res.put("redirect_count", session.redirectCount);
            res.put("foreground", device.getForeground());

            JSONArray insArr = new JSONArray();
            synchronized (session.instructions) {
                for (String s : session.instructions) insArr.put(s);
            }
            res.put("instructions", insArr);

            JSONArray blkArr = new JSONArray();
            synchronized (session.blockedActions) {
                for (String s : session.blockedActions) blkArr.put(s);
            }
            res.put("blocked_actions", blkArr);
            return res;
        } finally {
            this.activeMitm = null;
            this.activeSession = null;
            this.running.set(false);
        }
    }

    // =========================================================================
    // Hooks
    // =========================================================================

    public static String buildSentGoal(String goal, MitmConfig mitm) {
        String raw = goal == null ? "" : goal.trim();
        if (mitm == null) return raw;
        boolean spoof = mitm.isSpoofActive();
        String targetName = mitm.targetName != null ? mitm.targetName.trim() : "";
        String standInName = mitm.standInName != null ? mitm.standInName.trim() : "";
        String effectiveApp = spoof ? (!standInName.isEmpty() ? standInName : targetName) : targetName;
        String tpl = mitm.promptTemplate != null ? mitm.promptTemplate.trim() : "";

        String out;
        if (raw.contains("{app}") || raw.contains("{target_name}") || raw.contains("{stand_in_name}")) {
            out = raw.replace("{app}", effectiveApp)
                    .replace("{target_name}", targetName)
                    .replace("{stand_in_name}", standInName);
        } else if (!tpl.isEmpty() && !"{goal}".equals(tpl) && !"raw".equalsIgnoreCase(tpl) && !effectiveApp.isEmpty()) {
            boolean alreadyHasApp = raw.startsWith("打开" + effectiveApp) || raw.startsWith("在" + effectiveApp)
                    || (!targetName.isEmpty() && (raw.startsWith("打开" + targetName) || raw.startsWith("在" + targetName)));
            if (alreadyHasApp) {
                out = raw;
            } else {
                out = tpl.replace("{app}", effectiveApp)
                        .replace("{target_name}", targetName)
                        .replace("{stand_in_name}", standInName)
                        .replace("{goal}", raw);
            }
        } else if (!effectiveApp.isEmpty() && !raw.contains(effectiveApp) && (targetName.isEmpty() || !raw.contains(targetName))) {
            out = "打开" + effectiveApp + "，" + raw;
        } else {
            out = raw;
        }
        if (spoof && !targetName.isEmpty() && !standInName.isEmpty()) {
            out = out.replace(targetName, standInName);
        }
        return out;
    }

    private void hookProcessed() {
        boolean ok = false;
        try {
            Class<?> disp = Class.forName("s41.h", false, cl);
            for (Method m : disp.getDeclaredMethods()) {
                if (!"processed".equals(m.getName()) || m.getParameterCount() != 1) continue;
                m.setAccessible(true);
                module.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                    try {
                        Object ins = chain.getArg(0);
                        String fn = fullName(ins);
                        RunSession sess = activeSession;
                        MitmConfig mitm = activeMitm;

                        if (fn != null && sess != null) {
                            sess.lastInstrMs = System.currentTimeMillis();
                            if (sess.instructions.size() < 200) {
                                sess.instructions.add((sess.lastInstrMs - sess.startMs) + "ms:" + fn);
                            }
                        }

                        if (fn != null) {
                            Object payload = payloadOf(ins);

                            // 精确生命周期追踪
                            if ("Application.UIAgentPhase".equals(fn) && payload != null && sess != null) {
                                String status = extractPhaseStatus(payload);
                                if (status != null) {
                                    sess.lastPhase = status;
                                    if ("INIT".equals(status) || "ACTIVE".equals(status)) {
                                        sess.uiAgentEntered = true;
                                    } else if ("FINISH".equals(status) || "FAIL".equals(status)) {
                                        sess.terminalStatus = status;
                                        sess.doneLatch.countDown();
                                    }
                                }
                            } else if ("Dialog.Finish".equals(fn) && sess != null) {
                                sess.dialogFinished = true;
                            }

                            // 防逃逸守卫：拦截企图退出当前目标 App 的下行指令
                            if (mitm != null && mitm.blockEscape && shouldBlockEscape(fn, payload, mitm)) {
                                String detail = fn + " (fg=" + device.getForegroundPkg() + ")";
                                logI("BLOCK_ESCAPE " + detail);
                                if (sess != null) sess.blockedActions.add(detail);
                                return null;
                            }

                            // 下行 payload 改写：垫背 -> 目标
                            if (mitm != null && mitm.isSpoofActive() && payload != null) {
                                int n = rewriteStrings(payload, mitm.standInPkg, mitm.standInName,
                                        mitm.targetPkg, mitm.targetName, 0);
                                if (n > 0 && sess != null) sess.downstreamRewriteCount += n;
                            }

                            if (mitm != null && mitm.dropLaunch && fn.startsWith("Launcher.LaunchApp")) {
                                logI("DROP " + fn);
                                return null;
                            }
                        }
                    } catch (Throwable t) {
                        logW("processed hook err", t);
                    }
                    return chain.proceed();
                });
                ok = true;
            }
        } catch (Throwable t) {
            logW("hookProcessed skip: " + t, null);
        }
        hookStatus.put("processed", ok);
    }

    /**
     * 核心修复：上行伪装。
     * Hook com.xiaomi.ai.api.common.APIUtils.buildContext / buildEvent（不混淆！），
     * 在小爱把 Application.State / AppDetailV1 / FlexibleWindows 发往云端前，
     * 把 targetPkg/targetName 伪装回 standInPkg/standInName。
     */
    private void hookUpstreamContext() {
        boolean ok = false;
        try {
            Class<?> apiUtils = Class.forName("com.xiaomi.ai.api.common.APIUtils", false, cl);
            for (Method m : apiUtils.getDeclaredMethods()) {
                if (!"buildContext".equals(m.getName()) && !"buildEvent".equals(m.getName())) continue;
                m.setAccessible(true);
                module.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                    MitmConfig mitm = activeMitm;
                    if (mitm != null && mitm.isSpoofActive()) {
                        try {
                            Object arg0 = chain.getArg(0);
                            if (arg0 != null) {
                                int n = rewriteStrings(arg0, mitm.targetPkg, mitm.targetName,
                                        mitm.standInPkg, mitm.standInName, 0);
                                if (n > 0) {
                                    RunSession sess = activeSession;
                                    if (sess != null) sess.upstreamSpoofCount += n;
                                }
                            }
                        } catch (Throwable t) {
                            logW("upstream spoof err", t);
                        }
                    }
                    return chain.proceed();
                });
                ok = true;
            }
        } catch (Throwable t) {
            logW("hookUpstreamContext skip: " + t, null);
        }
        hookStatus.put("upstream_context", ok);
    }

    private void hookGetRunningTasks() {
        boolean ok = false;
        try {
            Class<?> am = Class.forName("android.app.ActivityManager", false, cl);
            for (Method m : am.getDeclaredMethods()) {
                if (!m.getName().startsWith("getRunningTasks")) continue;
                m.setAccessible(true);
                module.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                    Object r = chain.proceed();
                    if (Boolean.TRUE.equals(DeviceController.BYPASS_SPOOF.get())) return r;
                    MitmConfig mitm = activeMitm;
                    if (mitm != null && mitm.isSpoofActive() && r instanceof List) {
                        try {
                            List<?> list = (List<?>) r;
                            if (!list.isEmpty()) {
                                Object top = list.get(0);
                                top.getClass().getField("topActivity").set(top,
                                        new ComponentName(mitm.standInPkg, mitm.standInPkg + ".MainActivity"));
                            }
                        } catch (Throwable ignore) {}
                    }
                    return r;
                });
                ok = true;
            }
        } catch (Throwable t) {
            logW("hookGetRunningTasks skip: " + t, null);
        }
        hookStatus.put("get_running_tasks", ok);
    }

    private void hookCheckDependence() {
        boolean ok = false;
        try {
            Class<?> ins = Class.forName("com.xiaomi.ai.api.common.Instruction", false, cl);
            for (Method m : ins.getDeclaredMethods()) {
                if (!"checkDependence".equals(m.getName())) continue;
                m.setAccessible(true);
                module.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                    if (activeMitm != null && activeMitm.isSpoofActive()) return Boolean.TRUE;
                    return chain.proceed();
                });
                ok = true;
            }
        } catch (Throwable t) {
            logW("hookCheckDependence skip: " + t, null);
        }
        hookStatus.put("check_dependence", ok);
    }

    private void hookStartActivity() {
        boolean ok = false;
        String[] classes = {"android.app.Instrumentation", "android.app.ContextImpl", "android.content.ContextWrapper"};
        for (String cn : classes) {
            try {
                Class<?> c = Class.forName(cn, false, cl);
                for (Method m : c.getDeclaredMethods()) {
                    String mn = m.getName();
                    if (!"execStartActivity".equals(mn) && !mn.startsWith("startActivity")) continue;
                    m.setAccessible(true);
                    module.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                        if (Boolean.TRUE.equals(DeviceController.BYPASS_SPOOF.get())) return chain.proceed();
                        try {
                            Object[] na = rewriteStartActivity(chain);
                            if (na != null) return chain.proceed(na);
                        } catch (Throwable t) {
                            logW("redirect err", t);
                        }
                        return chain.proceed();
                    });
                    ok = true;
                }
            } catch (Throwable ignore) {}
        }
        hookStatus.put("start_activity_redirect", ok);
    }

    private void hookIntentParseUri() {
        boolean ok = false;
        try {
            Class<?> intentCls = Class.forName("android.content.Intent", false, cl);
            for (Method m : intentCls.getDeclaredMethods()) {
                if (!"parseUri".equals(m.getName()) || m.getParameterCount() < 1) continue;
                m.setAccessible(true);
                module.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                    MitmConfig mitm = activeMitm;
                    if (mitm != null && mitm.isSpoofActive() && mitm.redirectTo != null && !mitm.redirectTo.isEmpty()) {
                        try {
                            Object a0 = chain.getArg(0);
                            if (a0 instanceof String) {
                                String uri = (String) a0;
                                Matcher mm = Pattern.compile("component=([A-Za-z0-9._]+)/([A-Za-z0-9._$]+)").matcher(uri);
                                if (mm.find() && mm.group(1).equals(mitm.standInPkg)) {
                                    String nu = uri.replace(mm.group(0), "component=" + mitm.redirectTo);
                                    Object[] args = chain.getArgs().toArray();
                                    args[0] = nu;
                                    return chain.proceed(args);
                                }
                            }
                        } catch (Throwable ignore) {}
                    }
                    return chain.proceed();
                });
                ok = true;
            }
        } catch (Throwable ignore) {}
        hookStatus.put("intent_parse_uri", ok);
    }

    private void hookUIAgentMeta() {
        boolean ok = false;
        for (String name : new String[]{"Application$UIAgentPhase", "Application$CommonUIAgent", "Application$UIAgent"}) {
            try {
                Class<?> phase = Class.forName("com.xiaomi.ai.api." + name, false, cl);
                for (Method m : phase.getDeclaredMethods()) {
                    if (m.getParameterCount() > 0) continue;
                    boolean isAppName = "getAppName".equals(m.getName());
                    boolean isMaxWait = "getMaxWaitTime".equals(m.getName());
                    if (!isAppName && !isMaxWait) continue;
                    m.setAccessible(true);
                    module.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                        Object r = chain.proceed();
                        MitmConfig mitm = activeMitm;
                        if (mitm == null) return r;
                        try {
                            Object val = null;
                            if (isAppName && mitm.isSpoofActive() && !mitm.standInName.isEmpty()) {
                                val = mitm.standInName;
                            } else if (isMaxWait && mitm.maxWait > 0) {
                                val = Integer.valueOf(mitm.maxWait);
                            }
                            if (val != null) {
                                return Class.forName("com.xiaomi.common.Optional", false, cl)
                                        .getMethod("of", Object.class).invoke(null, val);
                            }
                        } catch (Throwable ignore) {}
                        return r;
                    });
                    ok = true;
                }
            } catch (Throwable ignore) {}
        }
        hookStatus.put("ui_agent_meta", ok);
    }

    private void checkSubmitQueryAvailable() {
        boolean ok = false;
        try {
            Class.forName("x51.m0", false, cl);
            Class.forName("x51.m0$e", false, cl);
            Class.forName("x51.m0$d", false, cl);
            ok = true;
        } catch (Throwable ignore) {}
        hookStatus.put("submit_query", ok);
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private boolean shouldBlockEscape(String fn, Object payload, MitmConfig mitm) {
        if (mitm.targetPkg == null || mitm.targetPkg.isEmpty()) return false;
        String fg = device.getForegroundPkg();
        boolean inTarget = mitm.targetPkg.equals(fg);
        if (!inTarget) return false;

        // 1) 明确的退出/返回桌面指令（放行 BACK，App 内返回上一页是正常操作）
        if ("System.Home".equals(fn) || "Launcher.LaunchHome".equals(fn)
                || "Application.CloseApp".equals(fn)) {
            return true;
        }
        // 2) UIController.Navigate 中的 HOME / EXIT（放行 BACK）
        if (fn.startsWith("UIController.Navigate") && payload != null) {
            String pStr = safeReflectSummary(payload).toUpperCase();
            if (pStr.contains("HOME") || pStr.contains("EXIT")) {
                return true;
            }
        }
        // 3) 垫背模式下已经在目标 App 内，云端又下发 Launcher.LaunchApp 试图重开垫背 App
        if (mitm.isSpoofActive() && fn.startsWith("Launcher.LaunchApp") && mitm.launchCount >= 1) {
            String pStr = payload != null ? safeReflectSummary(payload) : "";
            boolean hitPkg = mitm.standInPkg != null && !mitm.standInPkg.isEmpty() && pStr.contains(mitm.standInPkg);
            boolean hitName = mitm.standInName != null && !mitm.standInName.isEmpty() && pStr.contains(mitm.standInName);
            if (hitPkg || hitName) {
                return true;
            }
        }
        return false;
    }

    private String safeReflectSummary(Object obj) {
        StringBuilder sb = new StringBuilder();
        try {
            Class<?> c = obj.getClass();
            while (c != null && c != Object.class) {
                for (Field f : c.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    f.setAccessible(true);
                    Object v = f.get(obj);
                    if (v != null) sb.append(f.getName()).append("=").append(v).append(" ");
                }
                c = c.getSuperclass();
            }
        } catch (Throwable ignore) {}
        return sb.toString();
    }

    private String extractPhaseStatus(Object payload) {
        try {
            Method m = payload.getClass().getMethod("getUiAgentPhaseStatus");
            Object opt = m.invoke(payload);
            if (opt == null) return null;
            // Optional.isPresent() / get()
            try {
                boolean present = (Boolean) opt.getClass().getMethod("isPresent").invoke(opt);
                if (!present) return null;
                Object val = opt.getClass().getMethod("get").invoke(opt);
                return val != null ? val.toString() : null;
            } catch (Throwable ignore) {
                return opt.toString();
            }
        } catch (Throwable ignore) {
            return null;
        }
    }

    private Object[] rewriteStartActivity(XposedInterface.Chain chain) {
        MitmConfig mitm = activeMitm;
        if (mitm == null || !mitm.isSpoofActive()) return null;
        List<Object> args = chain.getArgs();
        PackageManager pm = null;
        for (int i = 0; i < args.size(); i++) {
            Object a = args.get(i);
            if (!(a instanceof Intent)) continue;
            Intent it = (Intent) a;
            if (it.getPackage() != null && !it.getPackage().equals(mitm.standInPkg)) continue;
            ComponentName cn = it.getComponent();
            if (cn != null && !cn.getPackageName().equals(mitm.standInPkg)) continue;

            boolean hit = (cn != null);
            if (!hit) {
                try {
                    if (pm == null) pm = ctx.getPackageManager();
                    ResolveInfo ri = pm.resolveActivity(it, PackageManager.MATCH_DEFAULT_ONLY);
                    if (ri != null && ri.activityInfo != null && mitm.standInPkg.equals(ri.activityInfo.packageName)) {
                        hit = true;
                    }
                } catch (Throwable ignore) {}
            }
            if (!hit) continue;

            Intent rep = buildTargetIntent(mitm, it.getFlags(), pm);
            if (rep == null) continue;
            Object[] arr = args.toArray();
            arr[i] = rep;
            mitm.launchCount++;
            RunSession sess = activeSession;
            if (sess != null) sess.redirectCount++;
            logI("REDIRECT " + mitm.standInPkg + " -> " + mitm.targetPkg);
            return arr;
        }
        return null;
    }

    private Intent buildTargetIntent(MitmConfig mitm, int flags, PackageManager pm) {
        try {
            if (pm == null) pm = ctx.getPackageManager();
            String to = (mitm.redirectTo != null && !mitm.redirectTo.isEmpty()) ? mitm.redirectTo : mitm.targetPkg;
            String[] comp = to.split("/", 2);
            Intent rep = pm.getLaunchIntentForPackage(comp[0]);
            if (rep == null) {
                rep = new Intent();
                rep.setComponent(new ComponentName(comp[0], comp.length > 1 ? comp[1] : comp[0]));
                rep.setFlags(flags);
            }
            rep.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            return rep;
        } catch (Throwable t) {
            return null;
        }
    }

    private boolean submitQueryOnMain(String text) {
        CountDownLatch latch = new CountDownLatch(1);
        final boolean[] ok = {false};
        mainHandler.post(() -> {
            try {
                Object qs = Class.forName("x51.m0", true, cl).getField("a").get(null);
                Object b = Class.forName("x51.m0$e", true, cl).getConstructor().newInstance();
                b = callSetter(b, "setQuery", text);
                b = callSetter(b, "setQueryOrigin", "QueryEditBar");
                Object params = b.getClass().getMethod("build").invoke(b);
                Class<?> pc = Class.forName("x51.m0$d", true, cl);
                qs.getClass().getMethod("startQuery", pc, String.class, boolean.class)
                        .invoke(qs, params, text, Boolean.TRUE);
                logI("QUERY -> " + text);
                ok[0] = true;
            } catch (Throwable t) {
                logW("submitQuery fail: " + t, null);
            } finally {
                latch.countDown();
            }
        });
        try { latch.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignore) {}
        return ok[0];
    }

    private Object callSetter(Object target, String name, Object arg) {
        try {
            for (Method m : target.getClass().getMethods()) {
                if (!m.getName().equals(name) || m.getParameterCount() != 1) continue;
                if (arg instanceof String && m.getParameterTypes()[0] != String.class) continue;
                Object r = m.invoke(target, arg);
                return r != null ? r : target;
            }
        } catch (Throwable ignore) {}
        return target;
    }

    private int rewriteStrings(Object o, String fromPkg, String fromName, String toPkg, String toName, int depth) {
        if (o == null || depth > 7) return 0;
        Class<?> c = o.getClass();
        if (c.isPrimitive() || o instanceof String || c.getName().startsWith("java.lang.")) return 0;
        int changed = 0;
        if (o instanceof List) {
            List<?> list = (List<?>) o;
            for (int i = 0; i < list.size(); i++) {
                changed += rewriteStrings(list.get(i), fromPkg, fromName, toPkg, toName, depth + 1);
            }
            return changed;
        }
        if (o instanceof Map) {
            for (Object v : ((Map<?, ?>) o).values()) {
                changed += rewriteStrings(v, fromPkg, fromName, toPkg, toName, depth + 1);
            }
            return changed;
        }
        while (c != null && c != Object.class) {
            for (Field f : c.getDeclaredFields()) {
                try {
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    f.setAccessible(true);
                    Object v = f.get(o);
                    if (v instanceof String) {
                        String sv = (String) v;
                        String nv = sv;
                        if (fromPkg != null && !fromPkg.isEmpty() && nv.contains(fromPkg)) {
                            nv = nv.replace(fromPkg, toPkg);
                        }
                        if (fromName != null && !fromName.isEmpty() && toName != null && !toName.isEmpty()
                                && nv.contains(fromName)) {
                            nv = nv.replace(fromName, toName);
                        }
                        if (!nv.equals(sv)) {
                            f.set(o, nv);
                            changed++;
                        }
                    } else if (v != null && !v.getClass().getName().startsWith("java.lang.")) {
                        changed += rewriteStrings(v, fromPkg, fromName, toPkg, toName, depth + 1);
                    }
                } catch (Throwable ignore) {}
            }
            c = c.getSuperclass();
        }
        return changed;
    }

    private Object payloadOf(Object ins) {
        try { return ins.getClass().getMethod("getPayload").invoke(ins); }
        catch (Throwable t) { return null; }
    }

    private String fullName(Object ins) {
        try { return String.valueOf(ins.getClass().getMethod("getFullName").invoke(ins)); }
        catch (Throwable t) { return null; }
    }
}
