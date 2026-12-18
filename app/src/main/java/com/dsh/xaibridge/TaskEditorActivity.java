package com.dsh.xaibridge;

import android.app.TimePickerDialog;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.textfield.TextInputEditText;

import org.json.JSONArray;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

public class TaskEditorActivity extends AppCompatActivity {

    public static final String EXTRA_TASK_ID = "task_id";

    private TaskModels.AutomationTask task;
    private TextInputEditText etName;
    private TextInputEditText etDesc;
    private MaterialButton btnPickTime;
    private MaterialSwitch swSchedule;
    private TextView tvStepsHeader;
    private StepAdapter stepAdapter;
    private final Set<String> dualAppPkgs = new HashSet<>();

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        setContentView(R.layout.activity_task_editor);

        MaterialToolbar toolbar = findViewById(R.id.toolbar_editor);
        ViewCompat.setOnApplyWindowInsetsListener(toolbar, (v, insets) -> {
            Insets sys = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(0, sys.top, 0, 0);
            return insets;
        });
        toolbar.setNavigationOnClickListener(v -> finish());

        String taskId = getIntent().getStringExtra(EXTRA_TASK_ID);
        TaskModels.AutomationTask existing = TaskStore.findTaskById(this, taskId);
        if (existing != null) {
            task = existing;
            toolbar.setTitle("编辑任务");
        } else {
            task = new TaskModels.AutomationTask();
            toolbar.setTitle("新建任务");
        }

        etName = findViewById(R.id.et_task_name);
        etDesc = findViewById(R.id.et_task_desc);
        btnPickTime = findViewById(R.id.btn_pick_time);
        swSchedule = findViewById(R.id.switch_editor_schedule);
        tvStepsHeader = findViewById(R.id.tv_steps_header);
        RecyclerView rvSteps = findViewById(R.id.rv_steps);

        etName.setText(task.name);
        etDesc.setText(task.description);
        btnPickTime.setText(task.formattedScheduleTime());
        swSchedule.setChecked(task.scheduleEnabled);

        btnPickTime.setOnClickListener(v -> new TimePickerDialog(this, (view, h, m) -> {
            task.scheduleHour = h;
            task.scheduleMinute = m;
            btnPickTime.setText(task.formattedScheduleTime());
        }, task.scheduleHour, task.scheduleMinute, true).show());

        rvSteps.setLayoutManager(new LinearLayoutManager(this));
        stepAdapter = new StepAdapter();
        rvSteps.setAdapter(stepAdapter);
        updateStepsHeader();

        findViewById(R.id.btn_add_step).setOnClickListener(v -> showPickStepTypeDialog());
        findViewById(R.id.btn_save_task).setOnClickListener(v -> saveAndFinish());

        loadDualAppsAsync();
    }

    private void loadDualAppsAsync() {
        BridgeApp.runBg(() -> {
            BridgeClient.ApiResult res = BridgeClient.getDualApps(getApplicationContext());
            if (res.ok && res.json != null) {
                JSONArray arr = res.json.optJSONArray("packages");
                if (arr != null) {
                    Set<String> found = new HashSet<>();
                    for (int i = 0; i < arr.length(); i++) {
                        String p = arr.optString(i, "");
                        if (!p.isEmpty()) found.add(p);
                    }
                    BridgeApp.runUi(() -> {
                        dualAppPkgs.clear();
                        dualAppPkgs.addAll(found);
                    });
                }
            }
        });
    }

    private void updateStepsHeader() {
        tvStepsHeader.setText("执行步骤 (" + task.steps.size() + ")");
    }

    private void saveAndFinish() {
        String name = etName.getText() == null ? "" : etName.getText().toString().trim();
        if (name.isEmpty()) {
            Toast.makeText(this, "请填写任务名称", Toast.LENGTH_SHORT).show();
            return;
        }
        task.name = name;
        task.description = etDesc.getText() == null ? "" : etDesc.getText().toString().trim();
        task.scheduleEnabled = swSchedule.isChecked();
        TaskStore.upsertTask(this, task);
        if (task.scheduleEnabled) {
            TaskAlarmReceiver.scheduleTask(this, task);
        } else {
            TaskAlarmReceiver.cancelTask(this, task.id);
        }
        Toast.makeText(this, "任务已保存", Toast.LENGTH_SHORT).show();
        finish();
    }

    private void showPickStepTypeDialog() {
        TaskModels.StepType[] types = TaskModels.StepType.values();
        String[] labels = new String[types.length];
        for (int i = 0; i < types.length; i++) labels[i] = types[i].label;

        new MaterialAlertDialogBuilder(this)
                .setTitle("选择步骤类型")
                .setItems(labels, (d, which) -> {
                    TaskModels.TaskStep s = new TaskModels.TaskStep();
                    s.type = types[which];
                    s.useStandIn = false;
                    s.standInPkg = Prefs.getDefaultStandInPkg(this);
                    s.standInName = Prefs.getDefaultStandInName(this);
                    s.promptTemplate = Prefs.getPromptTemplate(this);
                    s.timeoutSec = Prefs.getDefaultTimeoutSec(this);
                    showStepEditorDialog(s, -1);
                })
                .show();
    }

    private void showStepEditorDialog(TaskModels.TaskStep step, int editIndex) {
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        ScrollView sv = new ScrollView(this);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(pad, pad, pad, pad);
        sv.addView(form);

        switch (step.type) {
            case COPILOT:
                buildCopilotForm(form, step, editIndex, sv);
                break;
            case LAUNCH:
                buildLaunchForm(form, step, editIndex, sv);
                break;
            case TAP:
                buildTapForm(form, step, editIndex, sv);
                break;
            case SWIPE:
                buildSwipeForm(form, step, editIndex, sv);
                break;
            case KEY:
                buildKeyForm(form, step, editIndex, sv);
                break;
            case TYPE:
                buildTypeForm(form, step, editIndex, sv);
                break;
            case WAIT:
            default:
                buildWaitForm(form, step, editIndex, sv);
                break;
        }
    }

    private void buildCopilotForm(LinearLayout form, TaskModels.TaskStep step, int editIndex, ScrollView sv) {
        final String[] selTargetPkg = {step.targetPkg == null ? "" : step.targetPkg};
        final String[] selTargetName = {step.targetName == null ? "" : step.targetName};
        final String[] selStandInPkg = {step.standInPkg == null || step.standInPkg.isEmpty()
                ? Prefs.getDefaultStandInPkg(this) : step.standInPkg};
        final String[] selStandInName = {step.standInName == null || step.standInName.isEmpty()
                ? Prefs.getDefaultStandInName(this) : step.standInName};

        TextView tvTarget = addFieldLabel(form, "目标 App：" + formatApp(selTargetName[0], selTargetPkg[0]));
        TextView tvDualHint = addHintLabel(form, "");
        CheckBox cbDualApp = addCheck(form, "启动小米双开分身 (User 999，跳过双开弹窗)", step.userId == 999);

        Runnable refreshDualHint = () -> {
            if (!selTargetPkg[0].isEmpty() && dualAppPkgs.contains(selTargetPkg[0])) {
                tvDualHint.setText("✓ 检测到该应用已开启双开分身，可勾选直接启动分身");
                tvDualHint.setVisibility(View.VISIBLE);
            } else {
                tvDualHint.setVisibility(View.GONE);
            }
        };
        refreshDualHint.run();

        CheckBox cbUseStandIn = addCheck(form, "启用垫背伪装 (MITM，关闭则原生直连小爱)", step.useStandIn);
        TextView tvStandIn = addFieldLabel(form, "垫背 App：" + formatApp(selStandInName[0], selStandInPkg[0]));
        MaterialButton btnStandIn = new MaterialButton(this);
        btnStandIn.setText("选择垫背应用（默认去哪儿）");

        EditText etGoal = addInput(form, "用户侧目标指令（如：进入签到页并完成签到）", step.goal,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        EditText etTemplate = addInput(form, "发小爱模板（默认：打开{app}，{goal}）",
                step.promptTemplate == null || step.promptTemplate.isEmpty()
                        ? Prefs.getPromptTemplate(this) : step.promptTemplate,
                InputType.TYPE_CLASS_TEXT);
        TextView tvPreview = addHintLabel(form, "");
        tvPreview.setTextIsSelectable(true);

        Runnable refreshPreview = () -> {
            TaskModels.TaskStep tmp = new TaskModels.TaskStep();
            tmp.targetPkg = selTargetPkg[0];
            tmp.targetName = selTargetName[0];
            tmp.useStandIn = cbUseStandIn.isChecked();
            tmp.standInPkg = selStandInPkg[0];
            tmp.standInName = selStandInName[0];
            tmp.goal = etGoal.getText().toString();
            tmp.promptTemplate = etTemplate.getText().toString();
            String rendered = tmp.renderSentGoal(Prefs.getPromptTemplate(this));
            tvPreview.setText("实际发给小爱：" + (rendered.isEmpty() ? "（请输入指令）" : rendered));
        };

        Runnable syncStandInVis = () -> {
            int vis = cbUseStandIn.isChecked() ? View.VISIBLE : View.GONE;
            tvStandIn.setVisibility(vis);
            btnStandIn.setVisibility(vis);
            refreshPreview.run();
        };

        MaterialButton btnTarget = new MaterialButton(this);
        btnTarget.setText("选择目标应用");
        btnTarget.setOnClickListener(v -> AppPickerDialog.show(this, "选择目标应用", (pkg, label) -> {
            selTargetPkg[0] = pkg;
            selTargetName[0] = label;
            tvTarget.setText("目标 App：" + formatApp(label, pkg));
            refreshDualHint.run();
            refreshPreview.run();
        }));
        form.addView(btnTarget, 1);

        btnStandIn.setOnClickListener(v -> AppPickerDialog.show(this, "选择垫背应用", (pkg, label) -> {
            selStandInPkg[0] = pkg;
            selStandInName[0] = label;
            tvStandIn.setText("垫背 App：" + formatApp(label, pkg));
            refreshPreview.run();
        }));
        int standInIdx = form.indexOfChild(tvStandIn) + 1;
        form.addView(btnStandIn, standInIdx);

        cbUseStandIn.setOnCheckedChangeListener((buttonView, isChecked) -> syncStandInVis.run());
        TextWatcher watcher = new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) { refreshPreview.run(); }
        };
        etGoal.addTextChangedListener(watcher);
        etTemplate.addTextChangedListener(watcher);
        syncStandInVis.run();

        EditText etTimeout = addInput(form, "超时时间（秒）", String.valueOf(step.timeoutSec), InputType.TYPE_CLASS_NUMBER);
        CheckBox cbEscape = addCheck(form, "防逃逸保护 (block_escape)", step.blockEscape);
        CheckBox cbLaunchFirst = addCheck(form, "先启动目标 App 并等待就绪 (launch_target_first)", step.launchTargetFirst);

        showFormDialog("配置无头小爱步骤", sv, () -> {
            step.targetPkg = selTargetPkg[0];
            step.targetName = selTargetName[0];
            step.useStandIn = cbUseStandIn.isChecked();
            step.standInPkg = step.useStandIn ? selStandInPkg[0] : "";
            step.standInName = step.useStandIn ? selStandInName[0] : "";
            step.userId = cbDualApp.isChecked() ? 999 : 0;
            step.goal = etGoal.getText().toString().trim();
            step.promptTemplate = etTemplate.getText().toString().trim();
            step.timeoutSec = parseIntSafe(etTimeout.getText().toString(), Prefs.getDefaultTimeoutSec(this));
            step.blockEscape = cbEscape.isChecked();
            step.launchTargetFirst = cbLaunchFirst.isChecked();
            commitStep(step, editIndex);
        });
    }

    private void buildLaunchForm(LinearLayout form, TaskModels.TaskStep step, int editIndex, ScrollView sv) {
        TextView tvApp = addFieldLabel(form, "目标 App：" + formatApp(step.launchAppName, step.launchPkg));
        MaterialButton btnPick = new MaterialButton(this);
        btnPick.setText("选择应用");
        EditText etPkg = addInput(form, "包名 (pkg)", step.launchPkg, InputType.TYPE_CLASS_TEXT);
        btnPick.setOnClickListener(v -> AppPickerDialog.show(this, "选择启动应用", (pkg, label) -> {
            step.launchPkg = pkg;
            step.launchAppName = label;
            etPkg.setText(pkg);
            tvApp.setText("目标 App：" + formatApp(label, pkg));
        }));
        form.addView(btnPick, 1);

        CheckBox cbDualApp = addCheck(form, "启动小米双开分身 (User 999)", step.userId == 999);
        EditText etAct = addInput(form, "Activity 类名（可选）", step.launchActivity, InputType.TYPE_CLASS_TEXT);
        EditText etUri = addInput(form, "DeepLink URI（可选，如 snssdk1128://...）", step.launchUri, InputType.TYPE_CLASS_TEXT);
        CheckBox cbClear = addCheck(form, "清理旧任务栈 (clear_task)", step.clearTask);

        showFormDialog("配置启动步骤", sv, () -> {
            step.launchPkg = etPkg.getText().toString().trim();
            step.userId = cbDualApp.isChecked() ? 999 : 0;
            step.launchActivity = etAct.getText().toString().trim();
            step.launchUri = etUri.getText().toString().trim();
            step.clearTask = cbClear.isChecked();
            commitStep(step, editIndex);
        });
    }

    private void buildTapForm(LinearLayout form, TaskModels.TaskStep step, int editIndex, ScrollView sv) {
        CheckBox cbNorm = addCheck(form, "使用归一化坐标 (0.0 ~ 1.0)", step.normalized);
        EditText etX = addInput(form, "X / nx", String.valueOf(step.x), InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        EditText etY = addInput(form, "Y / ny", String.valueOf(step.y), InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        EditText etDur = addInput(form, "按压时长 (ms)", String.valueOf(step.durationMs), InputType.TYPE_CLASS_NUMBER);

        showFormDialog("配置点击步骤", sv, () -> {
            step.normalized = cbNorm.isChecked();
            step.x = parseDoubleSafe(etX.getText().toString(), 0.5);
            step.y = parseDoubleSafe(etY.getText().toString(), 0.5);
            step.durationMs = parseIntSafe(etDur.getText().toString(), 80);
            commitStep(step, editIndex);
        });
    }

    private void buildSwipeForm(LinearLayout form, TaskModels.TaskStep step, int editIndex, ScrollView sv) {
        EditText etX1 = addInput(form, "起点 nx1 (0~1)", String.valueOf(step.x), InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        EditText etY1 = addInput(form, "起点 ny1 (0~1)", String.valueOf(step.y), InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        EditText etX2 = addInput(form, "终点 nx2 (0~1)", String.valueOf(step.x2), InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        EditText etY2 = addInput(form, "终点 ny2 (0~1)", String.valueOf(step.y2), InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        EditText etDur = addInput(form, "滑动耗时 (ms)", String.valueOf(step.durationMs), InputType.TYPE_CLASS_NUMBER);

        showFormDialog("配置滑动步骤", sv, () -> {
            step.x = parseDoubleSafe(etX1.getText().toString(), 0.5);
            step.y = parseDoubleSafe(etY1.getText().toString(), 0.75);
            step.x2 = parseDoubleSafe(etX2.getText().toString(), 0.5);
            step.y2 = parseDoubleSafe(etY2.getText().toString(), 0.25);
            step.durationMs = parseIntSafe(etDur.getText().toString(), 320);
            commitStep(step, editIndex);
        });
    }

    private void buildKeyForm(LinearLayout form, TaskModels.TaskStep step, int editIndex, ScrollView sv) {
        addFieldLabel(form, "常用键值：3=主页, 4=返回, 66=回车, 67=退格, 187=多任务");
        EditText etCode = addInput(form, "KeyCode", String.valueOf(step.keycode), InputType.TYPE_CLASS_NUMBER);

        showFormDialog("配置系统按键步骤", sv, () -> {
            step.keycode = parseIntSafe(etCode.getText().toString(), 4);
            commitStep(step, editIndex);
        });
    }

    private void buildTypeForm(LinearLayout form, TaskModels.TaskStep step, int editIndex, ScrollView sv) {
        EditText etText = addInput(form, "要输入的文本", step.text, InputType.TYPE_CLASS_TEXT);
        CheckBox cbEnter = addCheck(form, "输入后自动按回车 (enter)", step.pressEnter);

        showFormDialog("配置文本输入步骤", sv, () -> {
            step.text = etText.getText().toString();
            step.pressEnter = cbEnter.isChecked();
            commitStep(step, editIndex);
        });
    }

    private void buildWaitForm(LinearLayout form, TaskModels.TaskStep step, int editIndex, ScrollView sv) {
        EditText etMs = addInput(form, "等待时长（毫秒 ms）", String.valueOf(step.waitMs), InputType.TYPE_CLASS_NUMBER);

        showFormDialog("配置等待步骤", sv, () -> {
            step.waitMs = Math.max(100, parseIntSafe(etMs.getText().toString(), 1500));
            commitStep(step, editIndex);
        });
    }

    private void showFormDialog(String title, View content, Runnable onSave) {
        new MaterialAlertDialogBuilder(this)
                .setTitle(title)
                .setView(content)
                .setPositiveButton("确定", (d, w) -> onSave.run())
                .setNegativeButton("取消", null)
                .show();
    }

    private void commitStep(TaskModels.TaskStep step, int editIndex) {
        if (editIndex >= 0 && editIndex < task.steps.size()) {
            task.steps.set(editIndex, step);
        } else {
            task.steps.add(step);
        }
        updateStepsHeader();
        stepAdapter.notifyDataSetChanged();
    }

    private TextView addFieldLabel(LinearLayout parent, String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setPadding(0, 12, 0, 6);
        parent.addView(tv);
        return tv;
    }

    private TextView addHintLabel(LinearLayout parent, String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(12f);
        tv.setAlpha(0.75f);
        tv.setPadding(0, 4, 0, 8);
        parent.addView(tv);
        return tv;
    }

    private EditText addInput(LinearLayout parent, String hint, String value, int inputType) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setText(value);
        et.setInputType(inputType);
        parent.addView(et);
        return et;
    }

    private CheckBox addCheck(LinearLayout parent, String text, boolean checked) {
        CheckBox cb = new CheckBox(this);
        cb.setText(text);
        cb.setChecked(checked);
        parent.addView(cb);
        return cb;
    }

    private static String formatApp(String name, String pkg) {
        if (pkg == null || pkg.isEmpty()) return "未选择";
        if (name == null || name.isEmpty() || name.equals(pkg)) return pkg;
        return name + " (" + pkg + ")";
    }

    private static int parseIntSafe(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return def;
        }
    }

    private static double parseDoubleSafe(String s, double def) {
        try {
            return Double.parseDouble(s.trim());
        } catch (Exception e) {
            return def;
        }
    }

    private final class StepAdapter extends RecyclerView.Adapter<StepVH> {

        @NonNull
        @Override
        public StepVH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View v = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_step_card, parent, false);
            return new StepVH(v);
        }

        @Override
        public void onBindViewHolder(@NonNull StepVH h, int position) {
            TaskModels.TaskStep s = task.steps.get(position);
            h.tvIndex.setText(String.valueOf(position + 1));
            h.tvType.setText(s.type.name());
            h.tvSummary.setText(s.summary());

            h.cardRoot.setOnClickListener(v -> {
                int idx = h.getBindingAdapterPosition();
                if (idx >= 0) showStepEditorDialog(task.steps.get(idx), idx);
            });
            h.btnUp.setOnClickListener(v -> {
                int idx = h.getBindingAdapterPosition();
                if (idx > 0) {
                    Collections.swap(task.steps, idx, idx - 1);
                    notifyDataSetChanged();
                }
            });
            h.btnDown.setOnClickListener(v -> {
                int idx = h.getBindingAdapterPosition();
                if (idx >= 0 && idx < task.steps.size() - 1) {
                    Collections.swap(task.steps, idx, idx + 1);
                    notifyDataSetChanged();
                }
            });
            h.btnDelete.setOnClickListener(v -> {
                int idx = h.getBindingAdapterPosition();
                if (idx >= 0) {
                    task.steps.remove(idx);
                    updateStepsHeader();
                    notifyDataSetChanged();
                }
            });
        }

        @Override
        public int getItemCount() {
            return task.steps.size();
        }
    }

    private static final class StepVH extends RecyclerView.ViewHolder {
        final View cardRoot;
        final TextView tvIndex;
        final TextView tvType;
        final TextView tvSummary;
        final View btnUp;
        final View btnDown;
        final View btnDelete;

        StepVH(@NonNull View v) {
            super(v);
            cardRoot = v.findViewById(R.id.card_step_root);
            tvIndex = v.findViewById(R.id.tv_step_index);
            tvType = v.findViewById(R.id.tv_step_type);
            tvSummary = v.findViewById(R.id.tv_step_summary);
            btnUp = v.findViewById(R.id.btn_step_up);
            btnDown = v.findViewById(R.id.btn_step_down);
            btnDelete = v.findViewById(R.id.btn_step_delete);
        }
    }
}
