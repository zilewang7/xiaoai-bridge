package com.dsh.xaibridge;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

public final class TaskModels {

    private TaskModels() {}

    public enum StepType {
        COPILOT("无头小爱 (COPILOT)"),
        LAUNCH("启动应用 / URI (LAUNCH)"),
        TAP("屏幕点击 (TAP)"),
        SWIPE("屏幕滑动 (SWIPE)"),
        KEY("系统按键 (KEY)"),
        TYPE("文本输入 (TYPE)"),
        WAIT("等待延时 (WAIT)");

        public final String label;

        StepType(String label) {
            this.label = label;
        }

        public static StepType safeParse(String raw) {
            if (raw == null) return WAIT;
            try {
                return StepType.valueOf(raw.trim().toUpperCase(Locale.US));
            } catch (Exception e) {
                return WAIT;
            }
        }
    }

    public static final class TaskStep {
        public StepType type = StepType.COPILOT;

        // COPILOT
        public String goal = "";
        public String targetPkg = "";
        public String targetName = "";
        public boolean useStandIn = false;
        public String standInPkg = "";
        public String standInName = "";
        public String promptTemplate = "";
        public int userId = 0; // 0=主应用, 999=小米双开分身
        public boolean blockEscape = true;
        public boolean launchTargetFirst = true;
        public int timeoutSec = 90;

        // LAUNCH
        public String launchPkg = "";
        public String launchAppName = "";
        public String launchActivity = "";
        public String launchUri = "";
        public boolean clearTask = false;

        // TAP / SWIPE
        public boolean normalized = true;
        public double x = 0.5;
        public double y = 0.5;
        public double x2 = 0.5;
        public double y2 = 0.25;
        public int durationMs = 120;

        // KEY
        public int keycode = 4;

        // TYPE
        public String text = "";
        public boolean pressEnter = false;

        // WAIT
        public int waitMs = 1500;

        public String summary() {
            switch (type) {
                case COPILOT:
                    String target = !targetName.isEmpty() ? targetName : targetPkg;
                    String modeText;
                    if (useStandIn && !standInPkg.isEmpty()) {
                        modeText = "垫背: " + (!standInName.isEmpty() ? standInName : standInPkg);
                    } else {
                        modeText = "原生直连";
                    }
                    String userTag = userId == 999 ? " · 双开分身" : "";
                    String sent = renderSentGoal(Prefs.DEFAULT_PROMPT_TEMPLATE);
                    return String.format(Locale.US, "目标: %s%s · %s\n展示: %s\n发小爱: %s (%ds%s)",
                            target.isEmpty() ? "未设置" : target,
                            userTag,
                            modeText,
                            goal.isEmpty() ? "未填写" : goal,
                            sent.isEmpty() ? "未填写" : sent,
                            timeoutSec,
                            blockEscape ? " · 防逃逸" : "");
                case LAUNCH:
                    String launchUserTag = userId == 999 ? " [双开分身]" : "";
                    if (!launchUri.isEmpty()) {
                        return "DeepLink: " + launchUri + launchUserTag + (clearTask ? " (清栈)" : "");
                    }
                    String app = !launchAppName.isEmpty() ? launchAppName + " (" + launchPkg + ")" : launchPkg;
                    return "启动 " + (app.isEmpty() ? "未设置" : app) + launchUserTag + (clearTask ? " (清栈)" : "");
                case TAP:
                    return normalized
                            ? String.format(Locale.US, "归一化点击 (%.3f, %.3f) · %dms", x, y, durationMs)
                            : String.format(Locale.US, "像素点击 (%d, %d) · %dms", (int) x, (int) y, durationMs);
                case SWIPE:
                    return String.format(Locale.US, "滑动 (%.2f, %.2f) -> (%.2f, %.2f) · %dms", x, y, x2, y2, durationMs);
                case KEY:
                    return "按键 keycode=" + keycode + " (" + keycodeLabel(keycode) + ")";
                case TYPE:
                    return "输入 \"" + text + "\"" + (pressEnter ? " + 回车" : "");
                case WAIT:
                default:
                    return String.format(Locale.US, "等待 %.1f 秒 (%dms)", waitMs / 1000.0, waitMs);
            }
        }

        public String renderSentGoal(String defaultTemplate) {
            String raw = goal == null ? "" : goal.trim();
            if (raw.isEmpty()) return "";
            boolean spoof = useStandIn && standInPkg != null && !standInPkg.isEmpty() && !standInPkg.equals(targetPkg);
            String tName = targetName != null ? targetName.trim() : "";
            String sName = standInName != null ? standInName.trim() : "";
            String effectiveApp = spoof ? (!sName.isEmpty() ? sName : tName) : tName;
            String tpl = (promptTemplate != null && !promptTemplate.trim().isEmpty())
                    ? promptTemplate.trim()
                    : (defaultTemplate != null ? defaultTemplate.trim() : Prefs.DEFAULT_PROMPT_TEMPLATE);
            String out;
            if (raw.contains("{app}") || raw.contains("{target_name}") || raw.contains("{stand_in_name}")) {
                out = raw.replace("{app}", effectiveApp)
                        .replace("{target_name}", tName)
                        .replace("{stand_in_name}", sName);
            } else if (!tpl.isEmpty() && !"{goal}".equals(tpl) && !"raw".equalsIgnoreCase(tpl) && !effectiveApp.isEmpty()) {
                boolean alreadyHasApp = raw.startsWith("打开" + effectiveApp) || raw.startsWith("在" + effectiveApp)
                        || (!tName.isEmpty() && (raw.startsWith("打开" + tName) || raw.startsWith("在" + tName)));
                out = alreadyHasApp ? raw : tpl.replace("{app}", effectiveApp)
                        .replace("{target_name}", tName)
                        .replace("{stand_in_name}", sName)
                        .replace("{goal}", raw);
            } else if (!effectiveApp.isEmpty() && !raw.contains(effectiveApp) && (tName.isEmpty() || !raw.contains(tName))) {
                out = "打开" + effectiveApp + "，" + raw;
            } else {
                out = raw;
            }
            if (spoof && !tName.isEmpty() && !sName.isEmpty()) {
                out = out.replace(tName, sName);
            }
            return out;
        }

        public static String keycodeLabel(int code) {
            switch (code) {
                case 3: return "主页";
                case 4: return "返回";
                case 66: return "回车";
                case 67: return "退格";
                case 187: return "最近任务";
                default: return "自定义";
            }
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("type", type.name());
                o.put("goal", goal);
                o.put("targetPkg", targetPkg);
                o.put("targetName", targetName);
                o.put("useStandIn", useStandIn);
                o.put("standInPkg", standInPkg);
                o.put("standInName", standInName);
                o.put("promptTemplate", promptTemplate);
                o.put("userId", userId);
                o.put("blockEscape", blockEscape);
                o.put("launchTargetFirst", launchTargetFirst);
                o.put("timeoutSec", timeoutSec);
                o.put("launchPkg", launchPkg);
                o.put("launchAppName", launchAppName);
                o.put("launchActivity", launchActivity);
                o.put("launchUri", launchUri);
                o.put("clearTask", clearTask);
                o.put("normalized", normalized);
                o.put("x", x);
                o.put("y", y);
                o.put("x2", x2);
                o.put("y2", y2);
                o.put("durationMs", durationMs);
                o.put("keycode", keycode);
                o.put("text", text);
                o.put("pressEnter", pressEnter);
                o.put("waitMs", waitMs);
            } catch (Exception ignored) {
            }
            return o;
        }

        public static TaskStep fromJson(JSONObject o) {
            TaskStep s = new TaskStep();
            if (o == null) return s;
            s.type = StepType.safeParse(o.optString("type", "WAIT"));
            s.goal = o.optString("goal", "");
            s.targetPkg = o.optString("targetPkg", "");
            s.targetName = o.optString("targetName", "");
            s.standInPkg = o.optString("standInPkg", "");
            s.standInName = o.optString("standInName", "");
            s.useStandIn = o.has("useStandIn") ? o.optBoolean("useStandIn", false) : !s.standInPkg.isEmpty();
            s.promptTemplate = o.optString("promptTemplate", "");
            s.userId = o.optInt("userId", 0);
            s.blockEscape = o.optBoolean("blockEscape", true);
            s.launchTargetFirst = o.optBoolean("launchTargetFirst", true);
            s.timeoutSec = o.optInt("timeoutSec", 90);
            s.launchPkg = o.optString("launchPkg", "");
            s.launchAppName = o.optString("launchAppName", "");
            s.launchActivity = o.optString("launchActivity", "");
            s.launchUri = o.optString("launchUri", "");
            s.clearTask = o.optBoolean("clearTask", false);
            s.normalized = o.optBoolean("normalized", true);
            s.x = o.optDouble("x", 0.5);
            s.y = o.optDouble("y", 0.5);
            s.x2 = o.optDouble("x2", 0.5);
            s.y2 = o.optDouble("y2", 0.25);
            s.durationMs = o.optInt("durationMs", 120);
            s.keycode = o.optInt("keycode", 4);
            s.text = o.optString("text", "");
            s.pressEnter = o.optBoolean("pressEnter", false);
            s.waitMs = o.optInt("waitMs", 1500);
            return s;
        }
    }

    public static final class AutomationTask {
        public String id = UUID.randomUUID().toString();
        public String name = "";
        public String description = "";
        public boolean scheduleEnabled = false;
        public int scheduleHour = 8;
        public int scheduleMinute = 30;
        public List<TaskStep> steps = new ArrayList<>();
        public long lastRunTimeMs = 0L;
        public long lastRunDurationMs = 0L;
        public String lastRunStatus = ""; // "", "OK", "FAILED", "STOPPED"

        public String formattedScheduleTime() {
            return String.format(Locale.US, "%02d:%02d", scheduleHour, scheduleMinute);
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id);
                o.put("name", name);
                o.put("description", description);
                o.put("scheduleEnabled", scheduleEnabled);
                o.put("scheduleHour", scheduleHour);
                o.put("scheduleMinute", scheduleMinute);
                o.put("lastRunTimeMs", lastRunTimeMs);
                o.put("lastRunDurationMs", lastRunDurationMs);
                o.put("lastRunStatus", lastRunStatus);
                JSONArray arr = new JSONArray();
                for (TaskStep s : steps) {
                    arr.put(s.toJson());
                }
                o.put("steps", arr);
            } catch (Exception ignored) {
            }
            return o;
        }

        public static AutomationTask fromJson(JSONObject o) {
            AutomationTask t = new AutomationTask();
            if (o == null) return t;
            t.id = o.optString("id", UUID.randomUUID().toString());
            t.name = o.optString("name", "未命名任务");
            t.description = o.optString("description", "");
            t.scheduleEnabled = o.optBoolean("scheduleEnabled", false);
            t.scheduleHour = o.optInt("scheduleHour", 8);
            t.scheduleMinute = o.optInt("scheduleMinute", 30);
            t.lastRunTimeMs = o.optLong("lastRunTimeMs", 0L);
            t.lastRunDurationMs = o.optLong("lastRunDurationMs", 0L);
            t.lastRunStatus = o.optString("lastRunStatus", "");
            t.steps = new ArrayList<>();
            JSONArray arr = o.optJSONArray("steps");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    t.steps.add(TaskStep.fromJson(arr.optJSONObject(i)));
                }
            }
            return t;
        }
    }

    public static final class RunRecord {
        public String id = UUID.randomUUID().toString();
        public String title = "";
        public String source = "TASK"; // TASK / PLAYGROUND / OPS
        public long startTimeMs = System.currentTimeMillis();
        public long durationMs = 0L;
        public boolean success = true;
        public String statusLabel = "成功";
        public String logText = "";

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id);
                o.put("title", title);
                o.put("source", source);
                o.put("startTimeMs", startTimeMs);
                o.put("durationMs", durationMs);
                o.put("success", success);
                o.put("statusLabel", statusLabel);
                o.put("logText", logText);
            } catch (Exception ignored) {
            }
            return o;
        }

        public static RunRecord fromJson(JSONObject o) {
            RunRecord r = new RunRecord();
            if (o == null) return r;
            r.id = o.optString("id", UUID.randomUUID().toString());
            r.title = o.optString("title", "执行记录");
            r.source = o.optString("source", "TASK");
            r.startTimeMs = o.optLong("startTimeMs", System.currentTimeMillis());
            r.durationMs = o.optLong("durationMs", 0L);
            r.success = o.optBoolean("success", false);
            r.statusLabel = o.optString("statusLabel", r.success ? "成功" : "失败");
            r.logText = o.optString("logText", "");
            return r;
        }
    }
}
