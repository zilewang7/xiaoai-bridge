package com.dsh.xaibridge;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import androidx.core.content.ContextCompat;

import java.util.Calendar;
import java.util.List;

public class TaskAlarmReceiver extends BroadcastReceiver {

    public static final String ACTION_RUN_SCHEDULED = "com.dsh.xaibridge.ACTION_RUN_SCHEDULED";
    public static final String EXTRA_TASK_ID = "task_id";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)) {
            rescheduleAll(context);
            return;
        }
        if (ACTION_RUN_SCHEDULED.equals(action)) {
            String taskId = intent.getStringExtra(EXTRA_TASK_ID);
            if (taskId != null && !taskId.isEmpty()) {
                TaskModels.AutomationTask task = TaskStore.findTaskById(context, taskId);
                if (task != null && task.scheduleEnabled) {
                    scheduleTask(context, task);
                    Intent svc = new Intent(context, TaskRunnerService.class);
                    svc.setAction(TaskRunnerService.ACTION_START);
                    svc.putExtra(TaskRunnerService.EXTRA_TASK_ID, taskId);
                    ContextCompat.startForegroundService(context, svc);
                }
            }
        }
    }

    public static void rescheduleAll(Context ctx) {
        List<TaskModels.AutomationTask> tasks = TaskStore.loadTasks(ctx);
        for (TaskModels.AutomationTask t : tasks) {
            if (t.scheduleEnabled) {
                scheduleTask(ctx, t);
            } else {
                cancelTask(ctx, t.id);
            }
        }
    }

    public static void scheduleTask(Context ctx, TaskModels.AutomationTask task) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        PendingIntent pi = buildPendingIntent(ctx, task.id);
        Calendar cal = Calendar.getInstance();
        cal.set(Calendar.HOUR_OF_DAY, task.scheduleHour);
        cal.set(Calendar.MINUTE, task.scheduleMinute);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        if (cal.getTimeInMillis() <= System.currentTimeMillis() + 5000L) {
            cal.add(Calendar.DAY_OF_YEAR, 1);
        }
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, cal.getTimeInMillis(), pi);
    }

    public static void cancelTask(Context ctx, String taskId) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null || taskId == null) return;
        am.cancel(buildPendingIntent(ctx, taskId));
    }

    private static PendingIntent buildPendingIntent(Context ctx, String taskId) {
        Intent i = new Intent(ctx, TaskAlarmReceiver.class);
        i.setAction(ACTION_RUN_SCHEDULED);
        i.putExtra(EXTRA_TASK_ID, taskId);
        int reqCode = Math.abs(taskId.hashCode());
        return PendingIntent.getBroadcast(
                ctx,
                reqCode,
                i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
    }
}
