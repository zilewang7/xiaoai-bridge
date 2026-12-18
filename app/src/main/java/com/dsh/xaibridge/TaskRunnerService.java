package com.dsh.xaibridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.graphics.PixelFormat;
import android.os.IBinder;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

public class TaskRunnerService extends Service {

    public static final String ACTION_START = "com.dsh.xaibridge.TASK_START";
    public static final String ACTION_STOP = "com.dsh.xaibridge.TASK_STOP";
    public static final String EXTRA_TASK_ID = "task_id";

    private static final String CHANNEL_ID = "xaibridge_runner";
    private static final int NOTIF_ID = 18321;

    public interface RunListener {
        void onLogLine(String line);
        void onProgress(int currentStep, int totalSteps, String statusText);
        void onFinished(boolean success, String summary, long durationMs);
    }

    private static final CopyOnWriteArrayList<RunListener> LISTENERS = new CopyOnWriteArrayList<>();
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);
    private static final AtomicBoolean CANCELLED = new AtomicBoolean(false);
    private static volatile Thread workerThread;
    private PowerManager.WakeLock wakeLock;
    private View keepAliveOverlay;
    private WindowManager keepAliveWm;

    public static void addListener(RunListener l) {
        if (l != null) LISTENERS.addIfAbsent(l);
    }

    public static void removeListener(RunListener l) {
        if (l != null) LISTENERS.remove(l);
    }

    public static boolean isRunning() {
        return RUNNING.get();
    }

    public static void requestStop(Context ctx) {
        CANCELLED.set(true);
        Thread t = workerThread;
        if (t != null) t.interrupt();
        BridgeApp.runBg(() -> BridgeClient.stopXiaoAi(ctx.getApplicationContext()));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        ensureChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        String action = intent.getAction();
        if (ACTION_STOP.equals(action)) {
            requestStop(this);
            return START_NOT_STICKY;
        }
        String taskId = intent.getStringExtra(EXTRA_TASK_ID);
        TaskModels.AutomationTask task = TaskStore.findTaskById(this, taskId);
        if (task == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!RUNNING.compareAndSet(false, true)) {
            emitLog("已有任务正在运行，忽略重复启动请求");
            return START_NOT_STICKY;
        }
        CANCELLED.set(false);
        startForegroundCompat(buildNotification("准备执行: " + task.name, 0, Math.max(1, task.steps.size())));
        workerThread = new Thread(() -> executeTask(task), "xaibridge-task-runner");
        workerThread.start();
        return START_NOT_STICKY;
    }

    private void executeTask(TaskModels.AutomationTask task) {
        long startMs = System.currentTimeMillis();
        StringBuilder fullLog = new StringBuilder();
        SimpleDateFormat sdf = new SimpleDateFormat("HH:mm:ss", Locale.US);
        boolean allOk = true;
        String finalStatus = "OK";

        acquireKeepAlive();
        List<TaskModels.TaskStep> steps = task.steps;
        int total = steps.size();
        logBoth(fullLog, "[" + sdf.format(new Date()) + "] 开始执行任务: " + task.name + " (共 " + total + " 步)");
        emitProgress(0, Math.max(1, total), "启动中…");

        if (total == 0) {
            logBoth(fullLog, "任务没有任何步骤，已跳过");
            allOk = false;
            finalStatus = "FAILED";
        } else {
            for (int i = 0; i < total; i++) {
                if (CANCELLED.get()) {
                    allOk = false;
                    finalStatus = "STOPPED";
                    logBoth(fullLog, "[" + sdf.format(new Date()) + "] 收到急停指令，任务已中止");
                    break;
                }
                TaskModels.TaskStep step = steps.get(i);
                int idx = i + 1;
                String title = "步骤 " + idx + "/" + total + ": " + step.type.name();
                updateNotification(task.name + " · " + title, idx, total);
                emitProgress(idx, total, title);
                logBoth(fullLog, "[" + sdf.format(new Date()) + "] ▶ " + title + " — " + step.summary().replace('\n', ' '));

                long stepStart = System.currentTimeMillis();
                StepOutcome outcome = runSingleStep(step);
                long stepDur = System.currentTimeMillis() - stepStart;

                if (outcome.ok) {
                    logBoth(fullLog, String.format(Locale.US, "   ✓ 完成 (%.1fs) %s", stepDur / 1000.0, outcome.detail));
                } else {
                    allOk = false;
                    logBoth(fullLog, String.format(Locale.US, "   ✗ 失败 (%.1fs) %s", stepDur / 1000.0, outcome.detail));
                    if (CANCELLED.get()) {
                        finalStatus = "STOPPED";
                        break;
                    }
                    finalStatus = "FAILED";
                    logBoth(fullLog, "   → 继续执行后续步骤");
                }
            }
        }

        long totalDur = System.currentTimeMillis() - startMs;
        logBoth(fullLog, String.format(Locale.US, "[%s] 结束 · 状态=%s · 总耗时 %.1fs",
                sdf.format(new Date()), finalStatus, totalDur / 1000.0));

        task.lastRunTimeMs = startMs;
        task.lastRunDurationMs = totalDur;
        task.lastRunStatus = finalStatus;
        TaskStore.upsertTask(this, task);

        TaskModels.RunRecord rec = new TaskModels.RunRecord();
        rec.title = task.name;
        rec.source = "TASK";
        rec.startTimeMs = startMs;
        rec.durationMs = totalDur;
        rec.success = allOk;
        rec.statusLabel = "OK".equals(finalStatus) ? "成功" : ("STOPPED".equals(finalStatus) ? "已急停" : "失败");
        rec.logText = fullLog.toString();
        TaskStore.appendLog(this, rec);

        releaseKeepAlive();
        RUNNING.set(false);
        workerThread = null;
        emitFinished(allOk, rec.statusLabel, totalDur);
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private StepOutcome runSingleStep(TaskModels.TaskStep step) {
        try {
            switch (step.type) {
                case WAIT: {
                    int ms = Math.max(100, step.waitMs);
                    Thread.sleep(ms);
                    return new StepOutcome(true, "等待 " + ms + "ms");
                }
                case LAUNCH: {
                    JSONObject body = new JSONObject();
                    if (!step.launchUri.isEmpty()) body.put("uri", step.launchUri);
                    if (!step.launchPkg.isEmpty()) body.put("pkg", step.launchPkg);
                    if (!step.launchActivity.isEmpty()) body.put("activity", step.launchActivity);
                    body.put("clear_task", step.clearTask);
                    body.put("user_id", step.userId);
                    BridgeClient.ApiResult res = BridgeClient.launch(this, body);
                    return new StepOutcome(res.ok, res.ok ? "已发送启动指令" : res.error);
                }
                case TAP: {
                    JSONObject body = new JSONObject();
                    if (step.normalized) {
                        body.put("nx", step.x);
                        body.put("ny", step.y);
                    } else {
                        body.put("x", (int) step.x);
                        body.put("y", (int) step.y);
                    }
                    body.put("duration_ms", Math.max(20, step.durationMs));
                    BridgeClient.ApiResult res = BridgeClient.tap(this, body);
                    return new StepOutcome(res.ok, res.ok ? "点击成功" : res.error);
                }
                case SWIPE: {
                    JSONObject body = new JSONObject();
                    body.put("nx1", step.x);
                    body.put("ny1", step.y);
                    body.put("nx2", step.x2);
                    body.put("ny2", step.y2);
                    body.put("duration_ms", Math.max(50, step.durationMs));
                    BridgeClient.ApiResult res = BridgeClient.swipe(this, body);
                    return new StepOutcome(res.ok, res.ok ? "滑动成功" : res.error);
                }
                case KEY: {
                    BridgeClient.ApiResult res = BridgeClient.key(this, step.keycode);
                    return new StepOutcome(res.ok, res.ok ? "按键已发送" : res.error);
                }
                case TYPE: {
                    BridgeClient.ApiResult res = BridgeClient.typeText(this, step.text, step.pressEnter);
                    return new StepOutcome(res.ok, res.ok ? "文本已输入" : res.error);
                }
                case COPILOT: {
                    JSONObject body = new JSONObject();
                    body.put("goal", step.goal);
                    body.put("target_pkg", step.targetPkg);
                    body.put("target_name", step.targetName.isEmpty() ? step.targetPkg : step.targetName);
                    if (step.useStandIn && !step.standInPkg.isEmpty()) {
                        body.put("stand_in_pkg", step.standInPkg);
                        body.put("stand_in_name", step.standInName.isEmpty() ? step.standInPkg : step.standInName);
                    } else {
                        body.put("stand_in_pkg", "");
                        body.put("stand_in_name", "");
                    }
                    String tpl = step.promptTemplate.isEmpty() ? Prefs.getPromptTemplate(this) : step.promptTemplate;
                    body.put("prompt_template", tpl);
                    body.put("user_id", step.userId);
                    body.put("block_escape", step.blockEscape);
                    body.put("launch_target_first", step.launchTargetFirst);
                    int timeoutMs = Math.max(10, step.timeoutSec) * 1000;
                    body.put("timeout_ms", timeoutMs);
                    BridgeClient.ApiResult res = BridgeClient.runXiaoAi(this, body, timeoutMs);
                    if (!res.ok) {
                        return new StepOutcome(false, res.error);
                    }
                    String st = res.json != null ? res.json.optString("status", "ok") : "ok";
                    String sent = res.json != null ? res.json.optString("sent_goal", step.goal) : step.goal;
                    int spoof = res.json != null ? res.json.optInt("upstream_spoof_count", 0) : 0;
                    int rewrite = res.json != null ? res.json.optInt("downstream_rewrite_count", 0) : 0;
                    int blocked = 0;
                    if (res.json != null) {
                        JSONArray blk = res.json.optJSONArray("blocked_actions");
                        blocked = blk != null ? blk.length() : res.json.optInt("blocked_actions", 0);
                    }
                    String info = String.format(Locale.US, "status=%s, sent=\"%s\", spoof=%d, rewrite=%d, blocked=%d",
                            st, sent, spoof, rewrite, blocked);
                    boolean stepOk = !"error".equalsIgnoreCase(st) && !"failed".equalsIgnoreCase(st) && !"timeout".equalsIgnoreCase(st) && !"dialog_only".equalsIgnoreCase(st);
                    return new StepOutcome(stepOk, info);
                }
                default:
                    return new StepOutcome(false, "未知步骤类型");
            }
        } catch (InterruptedException ie) {
            return new StepOutcome(false, "步骤被中断");
        } catch (Exception e) {
            return new StepOutcome(false, e.getMessage() != null ? e.getMessage() : e.toString());
        }
    }

    private static final class StepOutcome {
        final boolean ok;
        final String detail;

        StepOutcome(boolean ok, String detail) {
            this.ok = ok;
            this.detail = detail == null ? "" : detail;
        }
    }

    private void logBoth(StringBuilder sb, String line) {
        if (sb.length() > 0) sb.append('\n');
        sb.append(line);
        emitLog(line);
    }

    private void emitLog(String line) {
        BridgeApp.runUi(() -> {
            for (RunListener l : LISTENERS) l.onLogLine(line);
        });
    }

    private void emitProgress(int cur, int total, String text) {
        BridgeApp.runUi(() -> {
            for (RunListener l : LISTENERS) l.onProgress(cur, total, text);
        });
    }

    private void emitFinished(boolean ok, String summary, long dur) {
        BridgeApp.runUi(() -> {
            for (RunListener l : LISTENERS) l.onFinished(ok, summary, dur);
        });
    }

    private void ensureChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    "自动化任务执行",
                    NotificationManager.IMPORTANCE_LOW
            );
            nm.createNotificationChannel(ch);
        }
    }

    private void startForegroundCompat(Notification n) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    private void updateNotification(String content, int progress, int max) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(NOTIF_ID, buildNotification(content, progress, max));
        }
    }

    private Notification buildNotification(String content, int progress, int max) {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE);

        Intent stopIntent = new Intent(this, TaskRunnerService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stopIntent, PendingIntent.FLAG_IMMUTABLE);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_nav_tasks)
                .setContentTitle("小爱桥接 · 任务运行中")
                .setContentText(content)
                .setOngoing(true)
                .setProgress(max, progress, progress == 0)
                .setContentIntent(openPi)
                .addAction(R.drawable.ic_stop, "急停", stopPi)
                .build();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void acquireKeepAlive() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "xaibridge:task_runner");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire(30 * 60 * 1000L);
            }
        } catch (Throwable ignored) {
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && Settings.canDrawOverlays(this)) {
                BridgeApp.runUi(() -> {
                    try {
                        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                                : WindowManager.LayoutParams.TYPE_PHONE;
                        Context winCtx = this;
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            android.hardware.display.DisplayManager dm =
                                    (android.hardware.display.DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
                            android.view.Display disp = dm != null ? dm.getDisplay(android.view.Display.DEFAULT_DISPLAY) : null;
                            if (disp != null) {
                                winCtx = createDisplayContext(disp).createWindowContext(type, null);
                            }
                        }
                        WindowManager wm = (WindowManager) winCtx.getSystemService(Context.WINDOW_SERVICE);
                        if (wm != null && keepAliveOverlay == null) {
                            View v = new View(winCtx);
                            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                                    1, 1, type,
                                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                                            | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                                    PixelFormat.TRANSLUCENT);
                            lp.gravity = Gravity.TOP | Gravity.START;
                            lp.x = 0;
                            lp.y = 0;
                            wm.addView(v, lp);
                            keepAliveOverlay = v;
                            keepAliveWm = wm;
                        }
                    } catch (Throwable ignored) {
                    }
                });
            }
        } catch (Throwable ignored) {
        }
    }

    private void releaseKeepAlive() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
            wakeLock = null;
        } catch (Throwable ignored) {
        }
        BridgeApp.runUi(() -> {
            try {
                if (keepAliveOverlay != null) {
                    WindowManager wm = keepAliveWm != null ? keepAliveWm : (WindowManager) getSystemService(Context.WINDOW_SERVICE);
                    if (wm != null) wm.removeViewImmediate(keepAliveOverlay);
                    keepAliveWm = null;
                    keepAliveOverlay = null;
                }
            } catch (Throwable ignored) {
            }
        });
    }
}
