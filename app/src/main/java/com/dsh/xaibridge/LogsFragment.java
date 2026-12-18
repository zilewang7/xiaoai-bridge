package com.dsh.xaibridge;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.res.ColorStateList;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.chip.ChipGroup;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputEditText;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public class LogsFragment extends Fragment {

    private TextInputEditText etHost;
    private TextInputEditText etPort;
    private TextView tvStandIn;
    private TextInputEditText etTimeout;

    private String selectedStandInPkg;
    private String selectedStandInName;

    private ChipGroup chipGroupFilter;
    private TextView tvEmpty;
    private RecyclerView rvLogs;

    private final List<TaskModels.RunRecord> allLogs = new ArrayList<>();
    private final List<TaskModels.RunRecord> visibleLogs = new ArrayList<>();
    private final Set<String> expandedIds = new HashSet<>();
    private LogAdapter adapter;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_logs, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View v, @Nullable Bundle savedInstanceState) {
        etHost = v.findViewById(R.id.et_set_host);
        etPort = v.findViewById(R.id.et_set_port);
        tvStandIn = v.findViewById(R.id.tv_set_standin);
        etTimeout = v.findViewById(R.id.et_set_timeout);

        chipGroupFilter = v.findViewById(R.id.chip_group_log_filter);
        tvEmpty = v.findViewById(R.id.tv_logs_empty);
        rvLogs = v.findViewById(R.id.rv_logs);

        loadSettingsIntoUi();

        v.findViewById(R.id.btn_set_pick_standin).setOnClickListener(view ->
                AppPickerDialog.show(requireContext(), "选择默认垫背应用", (pkg, label) -> {
                    selectedStandInPkg = pkg;
                    selectedStandInName = label;
                    tvStandIn.setText(label + " (" + pkg + ")");
                }));

        v.findViewById(R.id.btn_save_settings).setOnClickListener(view -> saveSettings());
        v.findViewById(R.id.btn_copy_logs).setOnClickListener(view -> copyVisibleLogs());
        v.findViewById(R.id.btn_clear_logs).setOnClickListener(view -> confirmClearLogs());

        chipGroupFilter.setOnCheckedStateChangeListener((group, checkedIds) -> applyFilter());

        rvLogs.setLayoutManager(new LinearLayoutManager(requireContext()));
        adapter = new LogAdapter();
        rvLogs.setAdapter(adapter);

        refreshLogs();
    }

    @Override
    public void onResume() {
        super.onResume();
        refreshLogs();
    }

    private void loadSettingsIntoUi() {
        Context ctx = requireContext();
        etHost.setText(Prefs.getHost(ctx));
        etPort.setText(String.valueOf(Prefs.getPort(ctx)));
        selectedStandInPkg = Prefs.getDefaultStandInPkg(ctx);
        selectedStandInName = Prefs.getDefaultStandInName(ctx);
        tvStandIn.setText(selectedStandInName + " (" + selectedStandInPkg + ")");
        etTimeout.setText(String.valueOf(Prefs.getDefaultTimeoutSec(ctx)));
    }

    private void saveSettings() {
        if (!isAdded()) return;
        Context ctx = requireContext();
        String host = etHost.getText() == null ? Prefs.DEFAULT_HOST : etHost.getText().toString().trim();
        int port = Prefs.DEFAULT_PORT;
        try {
            if (etPort.getText() != null) port = Integer.parseInt(etPort.getText().toString().trim());
        } catch (Exception ignored) {
        }
        int timeout = Prefs.DEFAULT_TIMEOUT_SEC;
        try {
            if (etTimeout.getText() != null) timeout = Integer.parseInt(etTimeout.getText().toString().trim());
        } catch (Exception ignored) {
        }
        Prefs.setHost(ctx, host);
        Prefs.setPort(ctx, port);
        Prefs.setDefaultStandIn(ctx, selectedStandInPkg, selectedStandInName);
        Prefs.setDefaultTimeoutSec(ctx, timeout);
        Toast.makeText(ctx, "全局配置已保存", Toast.LENGTH_SHORT).show();
    }

    public void refreshLogs() {
        if (!isAdded()) return;
        allLogs.clear();
        allLogs.addAll(TaskStore.loadLogs(requireContext()));
        applyFilter();
    }

    private void applyFilter() {
        int checkedId = chipGroupFilter.getCheckedChipId();
        visibleLogs.clear();
        for (TaskModels.RunRecord r : allLogs) {
            if (checkedId == R.id.chip_log_ok && !r.success) continue;
            if (checkedId == R.id.chip_log_err && r.success) continue;
            visibleLogs.add(r);
        }
        tvEmpty.setVisibility(visibleLogs.isEmpty() ? View.VISIBLE : View.GONE);
        rvLogs.setVisibility(visibleLogs.isEmpty() ? View.GONE : View.VISIBLE);
        if (adapter != null) adapter.notifyDataSetChanged();
    }

    private void copyVisibleLogs() {
        if (!isAdded()) return;
        if (visibleLogs.isEmpty()) {
            Toast.makeText(requireContext(), "当前没有可复制的日志", Toast.LENGTH_SHORT).show();
            return;
        }
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
        StringBuilder sb = new StringBuilder();
        for (TaskModels.RunRecord r : visibleLogs) {
            sb.append("=== ").append(r.title).append(" [").append(r.statusLabel).append("] ===\n");
            sb.append("时间: ").append(sdf.format(new Date(r.startTimeMs)))
                    .append(" · 耗时: ").append(String.format(Locale.US, "%.1fs", r.durationMs / 1000.0)).append('\n');
            sb.append(r.logText).append("\n\n");
        }
        ClipboardManager cm = (ClipboardManager) requireContext().getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("XiaoAiBridge Logs", sb.toString()));
            Toast.makeText(requireContext(), "已复制 " + visibleLogs.size() + " 条日志", Toast.LENGTH_SHORT).show();
        }
    }

    private void confirmClearLogs() {
        if (!isAdded()) return;
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle("清空运行日志？")
                .setMessage("这将删除本地保存的所有历史执行记录。")
                .setPositiveButton("清空", (d, w) -> {
                    TaskStore.clearLogs(requireContext());
                    expandedIds.clear();
                    refreshLogs();
                    Toast.makeText(requireContext(), "日志已清空", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private final class LogAdapter extends RecyclerView.Adapter<LogVH> {

        private final SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);

        @NonNull
        @Override
        public LogVH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View row = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_log_card, parent, false);
            return new LogVH(row);
        }

        @Override
        public void onBindViewHolder(@NonNull LogVH h, int position) {
            TaskModels.RunRecord r = visibleLogs.get(position);
            h.tvTitle.setText(r.title);
            h.tvMeta.setText(String.format(Locale.US, "%s · %s · 耗时 %.1fs",
                    sdf.format(new Date(r.startTimeMs)), r.source, r.durationMs / 1000.0));

            int bgRes = r.success ? R.color.status_ok_bg : R.color.status_err_bg;
            int fgRes = r.success ? R.color.status_ok_fg : R.color.status_err_fg;
            h.tvStatus.setText(r.statusLabel);
            h.tvStatus.setBackgroundTintList(ColorStateList.valueOf(ContextCompat.getColor(requireContext(), bgRes)));
            h.tvStatus.setTextColor(ContextCompat.getColor(requireContext(), fgRes));

            boolean expanded = expandedIds.contains(r.id);
            h.tvBody.setVisibility(expanded ? View.VISIBLE : View.GONE);
            h.tvBody.setText(r.logText.isEmpty() ? "(无详细输出)" : r.logText);

            h.cardRoot.setOnClickListener(v -> {
                if (expandedIds.contains(r.id)) {
                    expandedIds.remove(r.id);
                } else {
                    expandedIds.add(r.id);
                }
                notifyItemChanged(h.getBindingAdapterPosition());
            });
        }

        @Override
        public int getItemCount() {
            return visibleLogs.size();
        }
    }

    private static final class LogVH extends RecyclerView.ViewHolder {
        final View cardRoot;
        final TextView tvTitle;
        final TextView tvStatus;
        final TextView tvMeta;
        final TextView tvBody;

        LogVH(@NonNull View v) {
            super(v);
            cardRoot = v.findViewById(R.id.card_log_root);
            tvTitle = v.findViewById(R.id.tv_log_title);
            tvStatus = v.findViewById(R.id.tv_log_status);
            tvMeta = v.findViewById(R.id.tv_log_meta);
            tvBody = v.findViewById(R.id.tv_log_body);
        }
    }
}
