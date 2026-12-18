package com.dsh.xaibridge;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public final class TaskStore {

    private static final String TASKS_FILE = "xaibridge_tasks.json";
    private static final String LOGS_FILE = "xaibridge_logs.json";
    private static final int MAX_LOGS = 120;
    private static final Object LOCK = new Object();

    private TaskStore() {}

    public static List<TaskModels.AutomationTask> loadTasks(Context ctx) {
        synchronized (LOCK) {
            List<TaskModels.AutomationTask> list = new ArrayList<>();
            String raw = readText(new File(ctx.getFilesDir(), TASKS_FILE));
            if (raw.isEmpty()) return list;
            try {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject obj = arr.optJSONObject(i);
                    if (obj != null) list.add(TaskModels.AutomationTask.fromJson(obj));
                }
            } catch (Exception ignored) {
            }
            return list;
        }
    }

    public static void saveTasks(Context ctx, List<TaskModels.AutomationTask> tasks) {
        synchronized (LOCK) {
            JSONArray arr = new JSONArray();
            for (TaskModels.AutomationTask t : tasks) {
                arr.put(t.toJson());
            }
            writeText(new File(ctx.getFilesDir(), TASKS_FILE), arr.toString());
        }
    }

    public static TaskModels.AutomationTask findTaskById(Context ctx, String id) {
        if (id == null) return null;
        for (TaskModels.AutomationTask t : loadTasks(ctx)) {
            if (id.equals(t.id)) return t;
        }
        return null;
    }

    public static void upsertTask(Context ctx, TaskModels.AutomationTask task) {
        synchronized (LOCK) {
            List<TaskModels.AutomationTask> list = loadTasks(ctx);
            boolean replaced = false;
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).id.equals(task.id)) {
                    list.set(i, task);
                    replaced = true;
                    break;
                }
            }
            if (!replaced) {
                list.add(0, task);
            }
            saveTasks(ctx, list);
        }
    }

    public static void deleteTask(Context ctx, String id) {
        synchronized (LOCK) {
            List<TaskModels.AutomationTask> list = loadTasks(ctx);
            list.removeIf(t -> t.id.equals(id));
            saveTasks(ctx, list);
        }
    }

    public static List<TaskModels.RunRecord> loadLogs(Context ctx) {
        synchronized (LOCK) {
            List<TaskModels.RunRecord> list = new ArrayList<>();
            String raw = readText(new File(ctx.getFilesDir(), LOGS_FILE));
            if (raw.isEmpty()) return list;
            try {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject obj = arr.optJSONObject(i);
                    if (obj != null) list.add(TaskModels.RunRecord.fromJson(obj));
                }
            } catch (Exception ignored) {
            }
            return list;
        }
    }

    public static void appendLog(Context ctx, TaskModels.RunRecord record) {
        synchronized (LOCK) {
            List<TaskModels.RunRecord> list = loadLogs(ctx);
            list.add(0, record);
            while (list.size() > MAX_LOGS) {
                list.remove(list.size() - 1);
            }
            JSONArray arr = new JSONArray();
            for (TaskModels.RunRecord r : list) {
                arr.put(r.toJson());
            }
            writeText(new File(ctx.getFilesDir(), LOGS_FILE), arr.toString());
        }
    }

    public static void clearLogs(Context ctx) {
        synchronized (LOCK) {
            writeText(new File(ctx.getFilesDir(), LOGS_FILE), "[]");
        }
    }

    public static TaskModels.AutomationTask createSampleXiaomiCommunityTask(Context ctx) {
        TaskModels.AutomationTask task = new TaskModels.AutomationTask();
        task.name = "小米社区每日签到（示例）";
        task.description = "无头小爱自动拉起小米社区并等待前台就绪，通过垫背伪装与模板自动发送指令完成签到，完成后返回桌面。";
        task.scheduleEnabled = false;
        task.scheduleHour = 8;
        task.scheduleMinute = 30;

        TaskModels.TaskStep s1 = new TaskModels.TaskStep();
        s1.type = TaskModels.StepType.COPILOT;
        s1.targetPkg = "com.xiaomi.vipaccount";
        s1.targetName = "小米社区";
        s1.useStandIn = true;
        s1.standInPkg = Prefs.getDefaultStandInPkg(ctx);
        s1.standInName = Prefs.getDefaultStandInName(ctx);
        s1.goal = "进入签到页面并完成今日签到，如果已经签到则直接结束";
        s1.promptTemplate = Prefs.getPromptTemplate(ctx);
        s1.userId = 0;
        s1.blockEscape = true;
        s1.launchTargetFirst = true;
        s1.timeoutSec = Prefs.getDefaultTimeoutSec(ctx);
        task.steps.add(s1);

        TaskModels.TaskStep s2 = new TaskModels.TaskStep();
        s2.type = TaskModels.StepType.KEY;
        s2.keycode = 3; // HOME
        task.steps.add(s2);

        return task;
    }

    private static String readText(File file) {
        if (!file.exists()) return "";
        try (FileInputStream fis = new FileInputStream(file)) {
            byte[] buf = new byte[(int) file.length()];
            int read = 0;
            while (read < buf.length) {
                int n = fis.read(buf, read, buf.length - read);
                if (n < 0) break;
                read += n;
            }
            return new String(buf, 0, read, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    private static void writeText(File file, String content) {
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }
}
