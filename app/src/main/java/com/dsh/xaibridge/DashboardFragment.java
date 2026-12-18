package com.dsh.xaibridge;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.res.ColorStateList;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.chip.Chip;
import com.google.android.material.chip.ChipGroup;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.progressindicator.LinearProgressIndicator;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;

public class DashboardFragment extends Fragment {

    private TextView tvEndpoint;
    private TextView tvStatusBadge;
    private LinearProgressIndicator progressHealth;
    private TextView tvPid;
    private TextView tvResolution;
    private TextView tvInputReady;
    private TextView tvServiceVersion;
    private TextView tvHealthError;
    private ChipGroup chipGroupHooks;

    private TextView tvTokenValue;
    private MaterialButton btnToggleToken;
    private boolean tokenRevealed = false;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_dashboard, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View v, @Nullable Bundle savedInstanceState) {
        tvEndpoint = v.findViewById(R.id.tv_endpoint);
        tvStatusBadge = v.findViewById(R.id.tv_status_badge);
        progressHealth = v.findViewById(R.id.progress_health);
        tvPid = v.findViewById(R.id.tv_pid);
        tvResolution = v.findViewById(R.id.tv_resolution);
        tvInputReady = v.findViewById(R.id.tv_input_ready);
        tvServiceVersion = v.findViewById(R.id.tv_service_version);
        tvHealthError = v.findViewById(R.id.tv_health_error);
        chipGroupHooks = v.findViewById(R.id.chip_group_hooks);

        tvTokenValue = v.findViewById(R.id.tv_token_value);
        btnToggleToken = v.findViewById(R.id.btn_toggle_token);

        v.findViewById(R.id.btn_refresh_health).setOnClickListener(view -> refreshHealth());
        btnToggleToken.setOnClickListener(view -> {
            tokenRevealed = !tokenRevealed;
            renderToken();
        });
        v.findViewById(R.id.btn_sync_root).setOnClickListener(view -> syncTokenFromRoot(true));
        v.findViewById(R.id.btn_edit_token).setOnClickListener(view -> showManualTokenDialog());
        v.findViewById(R.id.btn_copy_token).setOnClickListener(view -> copyToken());
        v.findViewById(R.id.btn_copy_cli).setOnClickListener(view -> copyCliCommand());
        v.findViewById(R.id.btn_restart_xiaoai).setOnClickListener(view -> confirmRestartXiaoAi());
        v.findViewById(R.id.btn_stop_copilot).setOnClickListener(view -> stopCopilot());

        renderToken();
        autoSyncTokenIfNeeded();
        refreshHealth();
    }

    @Override
    public void onResume() {
        super.onResume();
        if (tvEndpoint != null && isAdded()) {
            tvEndpoint.setText(Prefs.getBaseUrl(requireContext()));
            renderToken();
        }
    }

    private void autoSyncTokenIfNeeded() {
        Context ctx = getContext();
        if (ctx == null) return;
        if (Prefs.getToken(ctx).isEmpty() && !Prefs.isAutoSyncTried(ctx)) {
            Prefs.setAutoSyncTried(ctx, true);
            syncTokenFromRoot(false);
        }
    }

    public void refreshHealth() {
        if (!isAdded()) return;
        Context appCtx = requireContext().getApplicationContext();
        tvEndpoint.setText(Prefs.getBaseUrl(appCtx));
        progressHealth.setVisibility(View.VISIBLE);
        applyBadge(tvStatusBadge, getString(R.string.status_checking), R.color.status_run_bg, R.color.status_run_fg);

        BridgeApp.runBg(() -> {
            BridgeClient.ApiResult res = BridgeClient.getHealth(appCtx);
            BridgeApp.runUi(() -> {
                if (!isAdded()) return;
                progressHealth.setVisibility(View.GONE);
                if (res.ok && res.json != null) {
                    applyBadge(tvStatusBadge, getString(R.string.status_online), R.color.status_ok_bg, R.color.status_ok_fg);
                    tvHealthError.setVisibility(View.GONE);
                    JSONObject j = res.json;
                    tvPid.setText(String.valueOf(j.optInt("pid", -1)));
                    int w = j.optInt("screen_width", 0);
                    int h = j.optInt("screen_height", 0);
                    tvResolution.setText((w > 0 && h > 0) ? (w + "×" + h) : "--");
                    boolean inputReady = j.optBoolean("input_ready", false);
                    tvInputReady.setText(inputReady ? "就绪" : "未就绪");
                    tvInputReady.setTextColor(ContextCompat.getColor(requireContext(),
                            inputReady ? R.color.status_ok_fg : R.color.status_warn_fg));
                    String ver = j.optString("version", "--");
                    tvServiceVersion.setText(ver);
                    renderHookChips(j.optJSONObject("hooks"));
                } else {
                    applyBadge(tvStatusBadge, getString(R.string.status_offline), R.color.status_err_bg, R.color.status_err_fg);
                    tvPid.setText("--");
                    tvResolution.setText("--");
                    tvInputReady.setText("--");
                    tvServiceVersion.setText("--");
                    tvHealthError.setVisibility(View.VISIBLE);
                    tvHealthError.setText("无法连接本地桥接服务：" + (res.error.isEmpty() ? "请确认 LSPosed 模块已启用且小爱已运行" : res.error));
                    renderHookChips(null);
                }
            });
        });
    }

    private void renderHookChips(@Nullable JSONObject hooks) {
        chipGroupHooks.removeAllViews();
        if (!isAdded()) return;
        if (hooks == null || hooks.length() == 0) {
            Chip c = new Chip(requireContext());
            c.setText("暂无 Hook 状态数据");
            c.setClickable(false);
            c.setCheckable(false);
            chipGroupHooks.addView(c);
            return;
        }
        List<String> keys = new ArrayList<>();
        Iterator<String> it = hooks.keys();
        while (it.hasNext()) keys.add(it.next());
        Collections.sort(keys);

        for (String k : keys) {
            boolean ok = hooks.optBoolean(k, false);
            Chip chip = new Chip(requireContext());
            chip.setText(k);
            chip.setClickable(false);
            chip.setCheckable(false);
            chip.setEnsureMinTouchTargetSize(false);
            chip.setChipIconVisible(true);
            chip.setChipIconResource(ok ? R.drawable.ic_check_circle : R.drawable.ic_error_circle);
            int bg = ContextCompat.getColor(requireContext(), ok ? R.color.status_ok_bg : R.color.status_err_bg);
            int fg = ContextCompat.getColor(requireContext(), ok ? R.color.status_ok_fg : R.color.status_err_fg);
            chip.setChipBackgroundColor(ColorStateList.valueOf(bg));
            chip.setTextColor(fg);
            chip.setChipIconTint(ColorStateList.valueOf(fg));
            chip.setChipStrokeWidth(0f);
            chipGroupHooks.addView(chip);
        }
    }

    private void renderToken() {
        if (!isAdded()) return;
        String token = Prefs.getToken(requireContext());
        if (token.isEmpty()) {
            tvTokenValue.setText("未配置 Token（点击「Root 同步」或「手动编辑」）");
            btnToggleToken.setText("显示");
            return;
        }
        if (tokenRevealed) {
            tvTokenValue.setText(token);
            btnToggleToken.setText("隐藏");
        } else {
            String tail = token.length() > 4 ? token.substring(token.length() - 4) : token;
            tvTokenValue.setText("••••••••••••••••" + tail);
            btnToggleToken.setText("显示");
        }
    }

    private void syncTokenFromRoot(boolean showToast) {
        if (!isAdded()) return;
        Context appCtx = requireContext().getApplicationContext();
        BridgeApp.runBg(() -> {
            RootUtil.ExecResult r = RootUtil.readBridgeToken();
            BridgeApp.runUi(() -> {
                if (!isAdded()) return;
                if (r.ok && !r.stdout.trim().isEmpty()) {
                    Prefs.setToken(appCtx, r.stdout.trim());
                    renderToken();
                    if (showToast) toast("已通过 Root 同步 Token");
                    refreshHealth();
                } else if (showToast) {
                    toast("Root 读取失败：" + (r.stderr.isEmpty() ? "请检查 Root 授权或手动粘贴" : r.stderr));
                }
            });
        });
    }

    private void showManualTokenDialog() {
        if (!isAdded()) return;
        EditText et = new EditText(requireContext());
        et.setHint("粘贴 xaibridge_token.txt 内容");
        et.setText(Prefs.getToken(requireContext()));
        int pad = (int) (18 * getResources().getDisplayMetrics().density);
        et.setPadding(pad, pad, pad, pad);

        new MaterialAlertDialogBuilder(requireContext())
                .setTitle("手动设置 Bearer Token")
                .setView(et)
                .setPositiveButton("保存", (d, w) -> {
                    Prefs.setToken(requireContext(), et.getText().toString());
                    renderToken();
                    refreshHealth();
                    toast("Token 已保存");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void copyToken() {
        if (!isAdded()) return;
        String token = Prefs.getToken(requireContext());
        if (token.isEmpty()) {
            toast("尚未配置 Token");
            return;
        }
        copyText("Bearer Token", token);
        toast("已复制 Token");
    }

    private void copyCliCommand() {
        if (!isAdded()) return;
        String token = Prefs.getToken(requireContext());
        String base = Prefs.getBaseUrl(requireContext());
        String cmd = "curl -sS -H \"Authorization: Bearer " + (token.isEmpty() ? "<TOKEN>" : token) + "\" " + base + "/health";
        copyText("CLI Command", cmd);
        toast("已复制 CLI 连接命令");
    }

    private void confirmRestartXiaoAi() {
        if (!isAdded()) return;
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle("重启超级小爱？")
                .setMessage("将通过 Root 执行 `am force-stop com.miui.voiceassist`。这会中断当前运行中的 Copilot 会话，稍后系统会自动拉起进程。")
                .setPositiveButton("确认重启", (d, w) -> {
                    Context appCtx = requireContext().getApplicationContext();
                    BridgeApp.runBg(() -> {
                        RootUtil.ExecResult r = RootUtil.restartXiaoAi();
                        TaskModels.RunRecord rec = new TaskModels.RunRecord();
                        rec.title = "运维：重启超级小爱";
                        rec.source = "OPS";
                        rec.success = r.ok;
                        rec.statusLabel = r.ok ? "成功" : "失败";
                        rec.logText = "cmd: am force-stop com.miui.voiceassist\nexit=" + r.exitCode + "\n" + r.stdout + "\n" + r.stderr;
                        TaskStore.appendLog(appCtx, rec);
                        BridgeApp.runUi(() -> {
                            if (!isAdded()) return;
                            toast(r.ok ? "已发送重启指令，2 秒后刷新状态…" : "重启失败：" + r.stderr);
                            if (r.ok) {
                                BridgeApp.runUiDelayed(this::refreshHealth, 2500L);
                            }
                        });
                    });
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void stopCopilot() {
        if (!isAdded()) return;
        Context appCtx = requireContext().getApplicationContext();
        TaskRunnerService.requestStop(appCtx);
        BridgeApp.runBg(() -> {
            BridgeClient.ApiResult res = BridgeClient.stopXiaoAi(appCtx);
            TaskModels.RunRecord rec = new TaskModels.RunRecord();
            rec.title = "运维：急停当前 Copilot";
            rec.source = "OPS";
            rec.durationMs = res.elapsedMs;
            rec.success = res.ok;
            rec.statusLabel = res.ok ? "已急停" : "失败";
            rec.logText = res.ok ? ("POST /xiaoai/stop -> " + res.rawBody) : res.error;
            TaskStore.appendLog(appCtx, rec);
            BridgeApp.runUi(() -> {
                if (!isAdded()) return;
                toast(res.ok ? "已发送急停指令" : "急停失败：" + res.error);
            });
        });
    }

    private void applyBadge(TextView tv, String text, int bgRes, int fgRes) {
        if (!isAdded()) return;
        tv.setText(text);
        tv.setBackgroundTintList(ColorStateList.valueOf(ContextCompat.getColor(requireContext(), bgRes)));
        tv.setTextColor(ContextCompat.getColor(requireContext(), fgRes));
    }

    private void copyText(String label, String text) {
        ClipboardManager cm = (ClipboardManager) requireContext().getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, text));
        }
    }

    private void toast(String msg) {
        if (isAdded()) Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show();
    }
}
