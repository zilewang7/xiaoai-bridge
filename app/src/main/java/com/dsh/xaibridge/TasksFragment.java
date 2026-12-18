package com.dsh.xaibridge;

import android.app.TimePickerDialog;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.progressindicator.LinearProgressIndicator;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class TasksFragment extends Fragment {

    private RecyclerView rvTasks;
    private View cardEmpty;
    private TextView tvCount;
    private final List<TaskModels.AutomationTask> tasks = new ArrayList<>();
    private TaskAdapter adapter;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_tasks, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View v, @Nullable Bundle savedInstanceState) {
        rvTasks = v.findViewById(R.id.rv_tasks);
        cardEmpty = v.findViewById(R.id.card_tasks_empty);
        tvCount = v.findViewById(R.id.tv_tasks_count);

        rvTasks.setLayoutManager(new LinearLayoutManager(requireContext()));
        adapter = new TaskAdapter();
        rvTasks.setAdapter(adapter);

        v.findViewById(R.id.btn_import_sample).setOnClickListener(view -> importSampleTask());
        v.findViewById(R.id.btn_empty_import).setOnClickListener(view -> importSampleTask());
        v.findViewById(R.id.fab_new_task).setOnClickListener(view -> openEditor(null));

        reloadTasks();
    }

    @Override
    public void onResume() {
        super.onResume();
        reloadTasks();
    }

    public void reloadTasks() {
        if (!isAdded()) return;
        tasks.clear();
        tasks.addAll(TaskStore.loadTasks(requireContext()));
        tvCount.setText("共 " + tasks.size() + " 个任务");
        cardEmpty.setVisibility(tasks.isEmpty() ? View.VISIBLE : View.GONE);
        rvTasks.setVisibility(tasks.isEmpty() ? View.GONE : View.VISIBLE);
        if (adapter != null) adapter.notifyDataSetChanged();
    }

    private void importSampleTask() {
        if (!isAdded()) return;
        TaskModels.AutomationTask sample = TaskStore.createSampleXiaomiCommunityTask(requireContext());
        TaskStore.upsertTask(requireContext(), sample);
        reloadTasks();
        Toast.makeText(requireContext(), "已导入「小米社区每日签到」示例任务", Toast.LENGTH_SHORT).show();
    }

    private void openEditor(@Nullable String taskId) {
        if (!isAdded()) return;
        Intent i = new Intent(requireContext(), TaskEditorActivity.class);
        if (taskId != null) i.putExtra(TaskEditorActivity.EXTRA_TASK_ID, taskId);
        startActivity(i);
    }

    private void runTaskWithLiveDialog(TaskModels.AutomationTask task) {
        if (!isAdded()) return;
        if (TaskRunnerService.isRunning()) {
            Toast.makeText(requireContext(), "已有任务正在运行中", Toast.LENGTH_SHORT).show();
            return;
        }
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        LinearLayout box = new LinearLayout(requireContext());
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad, pad, pad);

        TextView tvProgress = new TextView(requireContext());
        tvProgress.setText("正在启动任务…");
        box.addView(tvProgress);

        LinearProgressIndicator bar = new LinearProgressIndicator(requireContext());
        bar.setIndeterminate(true);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        barLp.topMargin = pad / 2;
        barLp.bottomMargin = pad / 2;
        box.addView(bar, barLp);

        ScrollView scroll = new ScrollView(requireContext());
        TextView tvLog = new TextView(requireContext());
        tvLog.setTypeface(android.graphics.Typeface.MONOSPACE);
        tvLog.setTextSize(11f);
        tvLog.setTextIsSelectable(true);
        scroll.addView(tvLog);
        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) (240 * getResources().getDisplayMetrics().density));
        box.addView(scroll, scLp);

        final StringBuilder logBuf = new StringBuilder();
        TaskRunnerService.RunListener[] listenerHolder = new TaskRunnerService.RunListener[1];

        AlertDialog dialog = new MaterialAlertDialogBuilder(requireContext())
                .setTitle("执行中：" + task.name)
                .setView(box)
                .setCancelable(false)
                .setNegativeButton("急停", (d, w) -> TaskRunnerService.requestStop(requireContext()))
                .setPositiveButton("后台/关闭", null)
                .create();

        TaskRunnerService.RunListener listener = new TaskRunnerService.RunListener() {
            @Override
            public void onLogLine(String line) {
                if (logBuf.length() > 0) logBuf.append('\n');
                logBuf.append(line);
                tvLog.setText(logBuf.toString());
                scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
            }

            @Override
            public void onProgress(int currentStep, int totalSteps, String statusText) {
                tvProgress.setText(statusText);
                bar.setIndeterminate(false);
                bar.setMax(Math.max(1, totalSteps));
                bar.setProgressCompat(currentStep, true);
            }

            @Override
            public void onFinished(boolean success, String summary, long durationMs) {
                bar.setIndeterminate(false);
                bar.setProgressCompat(bar.getMax(), true);
                tvProgress.setText(String.format(Locale.US, "执行完成 · %s · 耗时 %.1fs", summary, durationMs / 1000.0));
                if (dialog.getButton(AlertDialog.BUTTON_NEGATIVE) != null) {
                    dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(false);
                }
                reloadTasks();
            }
        };
        listenerHolder[0] = listener;
        TaskRunnerService.addListener(listener);
        dialog.setOnDismissListener(d -> TaskRunnerService.removeListener(listenerHolder[0]));
        dialog.show();

        Intent svc = new Intent(requireContext(), TaskRunnerService.class);
        svc.setAction(TaskRunnerService.ACTION_START);
        svc.putExtra(TaskRunnerService.EXTRA_TASK_ID, task.id);
        ContextCompat.startForegroundService(requireContext(), svc);
    }

    private final class TaskAdapter extends RecyclerView.Adapter<TaskVH> {

        private final SimpleDateFormat sdf = new SimpleDateFormat("MM-dd HH:mm", Locale.US);

        @NonNull
        @Override
        public TaskVH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View row = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_task_card, parent, false);
            return new TaskVH(row);
        }

        @Override
        public void onBindViewHolder(@NonNull TaskVH h, int position) {
            TaskModels.AutomationTask t = tasks.get(position);
            h.tvName.setText(t.name);

            String lastInfo;
            if (t.lastRunTimeMs > 0) {
                lastInfo = String.format(Locale.US, "%d 个步骤 · 上次 %s (%.1fs)",
                        t.steps.size(), sdf.format(new Date(t.lastRunTimeMs)), t.lastRunDurationMs / 1000.0);
            } else {
                lastInfo = t.steps.size() + " 个步骤 · 尚未运行";
            }
            h.tvMeta.setText(lastInfo);

            bindStatusPill(h.tvStatus, t.lastRunStatus);

            h.tvScheduleTime.setText("每日 " + t.formattedScheduleTime());
            h.tvScheduleTime.setOnClickListener(v -> {
                new TimePickerDialog(requireContext(), (view, hourOfDay, minute) -> {
                    t.scheduleHour = hourOfDay;
                    t.scheduleMinute = minute;
                    TaskStore.upsertTask(requireContext(), t);
                    if (t.scheduleEnabled) {
                        TaskAlarmReceiver.scheduleTask(requireContext(), t);
                    }
                    notifyItemChanged(h.getBindingAdapterPosition());
                }, t.scheduleHour, t.scheduleMinute, true).show();
            });

            h.swSchedule.setOnCheckedChangeListener(null);
            h.swSchedule.setChecked(t.scheduleEnabled);
            h.swSchedule.setOnCheckedChangeListener((buttonView, isChecked) -> {
                t.scheduleEnabled = isChecked;
                TaskStore.upsertTask(requireContext(), t);
                if (isChecked) {
                    TaskAlarmReceiver.scheduleTask(requireContext(), t);
                    Toast.makeText(requireContext(), "已开启每日 " + t.formattedScheduleTime() + " 定时执行", Toast.LENGTH_SHORT).show();
                } else {
                    TaskAlarmReceiver.cancelTask(requireContext(), t.id);
                }
            });

            h.cardRoot.setOnClickListener(v -> openEditor(t.id));
            h.btnRun.setOnClickListener(v -> runTaskWithLiveDialog(t));
            h.btnDelete.setOnClickListener(v -> new MaterialAlertDialogBuilder(requireContext())
                    .setTitle("删除任务？")
                    .setMessage("确定要删除「" + t.name + "」吗？")
                    .setPositiveButton("删除", (d, w) -> {
                        TaskAlarmReceiver.cancelTask(requireContext(), t.id);
                        TaskStore.deleteTask(requireContext(), t.id);
                        reloadTasks();
                    })
                    .setNegativeButton("取消", null)
                    .show());
        }

        private void bindStatusPill(TextView tv, String status) {
            int bgRes = R.color.status_neutral_bg;
            int fgRes = R.color.status_neutral_fg;
            String label = "未运行";
            if ("OK".equals(status)) {
                bgRes = R.color.status_ok_bg;
                fgRes = R.color.status_ok_fg;
                label = "成功";
            } else if ("FAILED".equals(status)) {
                bgRes = R.color.status_err_bg;
                fgRes = R.color.status_err_fg;
                label = "失败";
            } else if ("STOPPED".equals(status)) {
                bgRes = R.color.status_warn_bg;
                fgRes = R.color.status_warn_fg;
                label = "已急停";
            }
            tv.setText(label);
            tv.setBackgroundTintList(ColorStateList.valueOf(ContextCompat.getColor(requireContext(), bgRes)));
            tv.setTextColor(ContextCompat.getColor(requireContext(), fgRes));
        }

        @Override
        public int getItemCount() {
            return tasks.size();
        }
    }

    private static final class TaskVH extends RecyclerView.ViewHolder {
        final View cardRoot;
        final TextView tvName;
        final TextView tvStatus;
        final TextView tvMeta;
        final TextView tvScheduleTime;
        final MaterialSwitch swSchedule;
        final View btnRun;
        final View btnDelete;

        TaskVH(@NonNull View v) {
            super(v);
            cardRoot = v.findViewById(R.id.card_task_root);
            tvName = v.findViewById(R.id.tv_task_name);
            tvStatus = v.findViewById(R.id.tv_task_status);
            tvMeta = v.findViewById(R.id.tv_task_meta);
            tvScheduleTime = v.findViewById(R.id.tv_schedule_time);
            swSchedule = v.findViewById(R.id.switch_schedule);
            btnRun = v.findViewById(R.id.btn_run_task);
            btnDelete = v.findViewById(R.id.btn_delete_task);
        }
    }
}
