package com.dsh.xaibridge;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.google.android.material.textfield.TextInputEditText;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;

public class PlaygroundFragment extends Fragment {

    private String targetPkg = "com.xiaomi.vipaccount";
    private String targetName = "小米社区";
    private String standInPkg = Prefs.DEFAULT_STANDIN_PKG;
    private String standInName = Prefs.DEFAULT_STANDIN_NAME;

    private TextView tvTargetApp;
    private TextView tvStandInApp;
    private View layoutStandInRow;
    private MaterialSwitch swUseStandIn;
    private MaterialSwitch swDualApp;
    private TextInputEditText etGoal;
    private TextInputEditText etPromptTemplate;
    private TextView tvSentPreview;
    private TextInputEditText etTimeout;
    private MaterialSwitch swBlockEscape;
    private MaterialSwitch swLaunchFirst;
    private LinearProgressIndicator progressRun;
    private MaterialButton btnRun;

    private View cardResult;
    private TextView tvResStatus;
    private TextView tvResMetrics;
    private MaterialButton btnToggleTimeline;
    private TextView tvTimeline;
    private boolean timelineExpanded = false;

    private TextView tvDeviceOut;
    private ImageView ivScreenshot;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_playground, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View v, @Nullable Bundle savedInstanceState) {
        standInPkg = Prefs.getDefaultStandInPkg(requireContext());
        standInName = Prefs.getDefaultStandInName(requireContext());

        tvTargetApp = v.findViewById(R.id.tv_pg_target_app);
        tvStandInApp = v.findViewById(R.id.tv_pg_standin_app);
        layoutStandInRow = v.findViewById(R.id.layout_pg_standin_row);
        swUseStandIn = v.findViewById(R.id.switch_pg_use_standin);
        swDualApp = v.findViewById(R.id.switch_pg_dual_app);
        etGoal = v.findViewById(R.id.et_pg_goal);
        etPromptTemplate = v.findViewById(R.id.et_pg_prompt_template);
        tvSentPreview = v.findViewById(R.id.tv_pg_sent_preview);
        etTimeout = v.findViewById(R.id.et_pg_timeout);
        swBlockEscape = v.findViewById(R.id.switch_pg_block_escape);
        swLaunchFirst = v.findViewById(R.id.switch_pg_launch_first);
        progressRun = v.findViewById(R.id.progress_pg_run);
        btnRun = v.findViewById(R.id.btn_pg_run);

        cardResult = v.findViewById(R.id.card_pg_result);
        tvResStatus = v.findViewById(R.id.tv_pg_res_status);
        tvResMetrics = v.findViewById(R.id.tv_pg_res_metrics);
        btnToggleTimeline = v.findViewById(R.id.btn_pg_toggle_timeline);
        tvTimeline = v.findViewById(R.id.tv_pg_timeline);

        tvDeviceOut = v.findViewById(R.id.tv_pg_device_out);
        ivScreenshot = v.findViewById(R.id.iv_pg_screenshot);

        etTimeout.setText(String.valueOf(Prefs.getDefaultTimeoutSec(requireContext())));
        etPromptTemplate.setText(Prefs.getPromptTemplate(requireContext()));
        renderAppSelections();
        updateSentPreview();

        swUseStandIn.setOnCheckedChangeListener((buttonView, isChecked) -> {
            layoutStandInRow.setVisibility(isChecked ? View.VISIBLE : View.GONE);
            updateSentPreview();
        });

        TextWatcher previewWatcher = new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) { updateSentPreview(); }
        };
        etGoal.addTextChangedListener(previewWatcher);
        etPromptTemplate.addTextChangedListener(previewWatcher);

        v.findViewById(R.id.btn_pg_pick_target).setOnClickListener(view ->
                AppPickerDialog.show(requireContext(), "选择目标应用", (pkg, label) -> {
                    targetPkg = pkg;
                    targetName = label;
                    renderAppSelections();
                    updateSentPreview();
                }));

        v.findViewById(R.id.btn_pg_pick_standin).setOnClickListener(view ->
                AppPickerDialog.show(requireContext(), "选择垫背应用", (pkg, label) -> {
                    standInPkg = pkg;
                    standInName = label;
                    renderAppSelections();
                    updateSentPreview();
                }));

        btnRun.setOnClickListener(view -> runCopilot());
        v.findViewById(R.id.btn_pg_stop).setOnClickListener(view -> stopCopilot());
        btnToggleTimeline.setOnClickListener(view -> {
            timelineExpanded = !timelineExpanded;
            tvTimeline.setVisibility(timelineExpanded ? View.VISIBLE : View.GONE);
            btnToggleTimeline.setText(timelineExpanded ? "收起指令流时间轴" : "展开指令流时间轴");
        });

        v.findViewById(R.id.btn_pg_fg).setOnClickListener(view -> checkForeground());
        v.findViewById(R.id.btn_pg_screenshot).setOnClickListener(view -> captureScreenshot());
        v.findViewById(R.id.btn_pg_key_back).setOnClickListener(view -> sendKey(4, "返回"));
        v.findViewById(R.id.btn_pg_key_home).setOnClickListener(view -> sendKey(3, "主页"));
        v.findViewById(R.id.btn_pg_key_recents).setOnClickListener(view -> sendKey(187, "多任务"));
    }

    private void renderAppSelections() {
        tvTargetApp.setText(targetName + " (" + targetPkg + ")");
        tvStandInApp.setText(standInName + " (" + standInPkg + ")");
    }

    private void updateSentPreview() {
        if (!isAdded()) return;
        TaskModels.TaskStep tmp = new TaskModels.TaskStep();
        tmp.targetPkg = targetPkg;
        tmp.targetName = targetName;
        tmp.useStandIn = swUseStandIn.isChecked();
        tmp.standInPkg = standInPkg;
        tmp.standInName = standInName;
        tmp.goal = etGoal.getText() == null ? "" : etGoal.getText().toString();
        tmp.promptTemplate = etPromptTemplate.getText() == null ? "" : etPromptTemplate.getText().toString();
        String rendered = tmp.renderSentGoal(Prefs.getPromptTemplate(requireContext()));
        tvSentPreview.setText("实际发给小爱：" + (rendered.isEmpty() ? "（请输入目标指令）" : rendered));
    }

    private void runCopilot() {
        if (!isAdded()) return;
        String goal = etGoal.getText() == null ? "" : etGoal.getText().toString().trim();
        if (goal.isEmpty()) {
            Toast.makeText(requireContext(), "请先输入一句话目标指令", Toast.LENGTH_SHORT).show();
            return;
        }
        int timeoutSec = Prefs.getDefaultTimeoutSec(requireContext());
        try {
            if (etTimeout.getText() != null) {
                timeoutSec = Math.max(10, Integer.parseInt(etTimeout.getText().toString().trim()));
            }
        } catch (Exception ignored) {
        }
        final int timeoutMs = timeoutSec * 1000;
        final boolean useStandIn = swUseStandIn.isChecked();
        final int userId = swDualApp.isChecked() ? 999 : 0;
        final String promptTpl = etPromptTemplate.getText() == null ? "" : etPromptTemplate.getText().toString().trim();
        final boolean blockEscape = swBlockEscape.isChecked();
        final boolean launchFirst = swLaunchFirst.isChecked();
        final Context appCtx = requireContext().getApplicationContext();

        progressRun.setVisibility(View.VISIBLE);
        btnRun.setEnabled(false);

        BridgeApp.runBg(() -> {
            JSONObject body = new JSONObject();
            try {
                body.put("goal", goal);
                body.put("target_pkg", targetPkg);
                body.put("target_name", targetName);
                body.put("stand_in_pkg", useStandIn ? standInPkg : "");
                body.put("stand_in_name", useStandIn ? standInName : "");
                if (!promptTpl.isEmpty()) {
                    body.put("prompt_template", promptTpl);
                }
                if (userId != 0) {
                    body.put("user_id", userId);
                }
                body.put("block_escape", blockEscape);
                body.put("launch_target_first", launchFirst);
                body.put("timeout_ms", timeoutMs);
            } catch (Exception ignored) {
            }
            BridgeClient.ApiResult res = BridgeClient.runXiaoAi(appCtx, body, timeoutMs);

            TaskModels.RunRecord rec = new TaskModels.RunRecord();
            rec.title = "试验台：" + targetName + (userId == 999 ? "(分身)" : "") + " · "
                    + (goal.length() > 24 ? goal.substring(0, 24) + "…" : goal);
            rec.source = "PLAYGROUND";
            rec.durationMs = res.elapsedMs;
            rec.success = res.ok;
            rec.statusLabel = res.ok ? "完成" : "失败";
            rec.logText = res.ok ? formatPrettyJson(res.json, res.rawBody) : res.error;
            TaskStore.appendLog(appCtx, rec);

            BridgeApp.runUi(() -> {
                if (!isAdded()) return;
                progressRun.setVisibility(View.GONE);
                btnRun.setEnabled(true);
                renderCopilotResult(res);
            });
        });
    }

    private void renderCopilotResult(BridgeClient.ApiResult res) {
        cardResult.setVisibility(View.VISIBLE);
        if (!res.ok) {
            applyBadge(tvResStatus, "失败", R.color.status_err_bg, R.color.status_err_fg);
            tvResMetrics.setText("请求失败：" + res.error);
            tvTimeline.setText(res.rawBody == null ? "" : res.rawBody);
            return;
        }
        JSONObject j = res.json;
        String status = j != null ? j.optString("status", "ok") : "ok";
        long elapsedMs = j != null ? j.optLong("elapsed_ms", res.elapsedMs) : res.elapsedMs;
        int spoof = j != null ? j.optInt("upstream_spoof_count", 0) : 0;
        int rewrite = j != null ? j.optInt("downstream_rewrite_count", 0) : 0;
        int blocked = 0;
        if (j != null) {
            JSONArray blockedArr = j.optJSONArray("blocked_actions");
            blocked = blockedArr != null ? blockedArr.length() : j.optInt("blocked_actions", 0);
        }
        String sentGoal = j != null ? j.optString("sent_goal", "--") : "--";
        String finalFg = j != null ? j.optString("final_foreground", j.optString("foreground", "--")) : "--";

        boolean isBad = "error".equalsIgnoreCase(status)
                || "failed".equalsIgnoreCase(status)
                || "timeout".equalsIgnoreCase(status)
                || "dialog_only".equalsIgnoreCase(status);
        applyBadge(tvResStatus, status.toUpperCase(Locale.US),
                isBad ? R.color.status_err_bg : R.color.status_ok_bg,
                isBad ? R.color.status_err_fg : R.color.status_ok_fg);

        tvResMetrics.setText(String.format(Locale.US,
                "实际发小爱: %s\n耗时: %.2fs (%dms)\n上行伪装 (upstream_spoof_count): %d\n下行改写 (downstream_rewrite_count): %d\n防逃逸拦截 (blocked_actions): %d\n最终前台: %s",
                sentGoal, elapsedMs / 1000.0, elapsedMs, spoof, rewrite, blocked, finalFg));

        tvTimeline.setText(extractTimeline(j, res.rawBody));
    }

    private String extractTimeline(@Nullable JSONObject j, String rawBody) {
        if (j == null) return rawBody == null ? "" : rawBody;
        JSONArray arr = j.optJSONArray("timeline");
        if (arr == null) arr = j.optJSONArray("events");
        if (arr == null) arr = j.optJSONArray("actions");
        if (arr == null) arr = j.optJSONArray("steps");
        if (arr != null && arr.length() > 0) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.length(); i++) {
                if (i > 0) sb.append('\n');
                Object item = arr.opt(i);
                sb.append(String.format(Locale.US, "[%02d] %s", i + 1, item == null ? "null" : item.toString()));
            }
            return sb.toString();
        }
        return formatPrettyJson(j, rawBody);
    }

    private String formatPrettyJson(@Nullable JSONObject j, String raw) {
        if (j != null) {
            try {
                return j.toString(2);
            } catch (Exception ignored) {
            }
        }
        return raw == null ? "" : raw;
    }

    private void stopCopilot() {
        if (!isAdded()) return;
        Context appCtx = requireContext().getApplicationContext();
        BridgeApp.runBg(() -> {
            BridgeClient.ApiResult res = BridgeClient.stopXiaoAi(appCtx);
            BridgeApp.runUi(() -> {
                if (!isAdded()) return;
                Toast.makeText(requireContext(), res.ok ? "已发送急停指令" : "急停失败：" + res.error, Toast.LENGTH_SHORT).show();
            });
        });
    }

    private void checkForeground() {
        if (!isAdded()) return;
        Context appCtx = requireContext().getApplicationContext();
        tvDeviceOut.setText("正在查询前台应用…");
        BridgeApp.runBg(() -> {
            BridgeClient.ApiResult res = BridgeClient.getForeground(appCtx);
            BridgeApp.runUi(() -> {
                if (!isAdded()) return;
                if (res.ok && res.json != null) {
                    String pkg = res.json.optString("pkg", "--");
                    String act = res.json.optString("activity", "--");
                    tvDeviceOut.setText(String.format(Locale.US, "前台包名: %s\nActivity: %s\n耗时: %dms", pkg, act, res.elapsedMs));
                } else {
                    tvDeviceOut.setText("查询失败：" + res.error);
                }
            });
        });
    }

    private void captureScreenshot() {
        if (!isAdded()) return;
        Context appCtx = requireContext().getApplicationContext();
        tvDeviceOut.setText("正在获取系统级截屏…");
        BridgeApp.runBg(() -> {
            BridgeClient.BytesResult res = BridgeClient.getScreenshot(appCtx, "jpeg", 75, 0.5f);
            Bitmap bmp = (res.ok && res.data != null && res.data.length > 0)
                    ? BitmapFactory.decodeByteArray(res.data, 0, res.data.length) : null;
            BridgeApp.runUi(() -> {
                if (!isAdded()) return;
                if (res.ok && bmp != null) {
                    ivScreenshot.setVisibility(View.VISIBLE);
                    ivScreenshot.setImageBitmap(bmp);
                    tvDeviceOut.setText(String.format(Locale.US, "截屏成功：%dx%d · %.1f KB · 耗时 %dms",
                            bmp.getWidth(), bmp.getHeight(), res.data.length / 1024.0, res.elapsedMs));
                } else {
                    ivScreenshot.setVisibility(View.GONE);
                    tvDeviceOut.setText("截屏失败：" + (res.error.isEmpty() ? "图像解码失败" : res.error));
                }
            });
        });
    }

    private void sendKey(int keycode, String name) {
        if (!isAdded()) return;
        Context appCtx = requireContext().getApplicationContext();
        BridgeApp.runBg(() -> {
            BridgeClient.ApiResult res = BridgeClient.key(appCtx, keycode);
            BridgeApp.runUi(() -> {
                if (!isAdded()) return;
                tvDeviceOut.setText(res.ok
                        ? ("已发送按键：" + name + " (keycode=" + keycode + ") · " + res.elapsedMs + "ms")
                        : ("按键失败：" + res.error));
            });
        });
    }

    private void applyBadge(TextView tv, String text, int bgRes, int fgRes) {
        if (!isAdded()) return;
        tv.setText(text);
        tv.setBackgroundTintList(ColorStateList.valueOf(ContextCompat.getColor(requireContext(), bgRes)));
        tv.setTextColor(ContextCompat.getColor(requireContext(), fgRes));
    }
}
