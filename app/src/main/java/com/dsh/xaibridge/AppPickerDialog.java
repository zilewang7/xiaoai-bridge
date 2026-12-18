package com.dsh.xaibridge;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.google.android.material.textfield.TextInputEditText;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

public final class AppPickerDialog {

    public interface OnAppSelected {
        void onSelected(String pkg, String label);
    }

    private static final class AppItem {
        final String pkg;
        final String label;
        final boolean isSystem;
        final Drawable icon;

        AppItem(String pkg, String label, boolean isSystem, Drawable icon) {
            this.pkg = pkg;
            this.label = label;
            this.isSystem = isSystem;
            this.icon = icon;
        }
    }

    private AppPickerDialog() {}

    public static void show(Context ctx, String title, OnAppSelected callback) {
        View view = LayoutInflater.from(ctx).inflate(R.layout.dialog_app_picker, null);
        TextInputEditText etSearch = view.findViewById(R.id.et_app_search);
        TextView tvCount = view.findViewById(R.id.tv_app_count);
        MaterialSwitch swSystem = view.findViewById(R.id.switch_show_system);
        LinearProgressIndicator progress = view.findViewById(R.id.progress_apps);
        RecyclerView rv = view.findViewById(R.id.rv_apps);

        rv.setLayoutManager(new LinearLayoutManager(ctx));

        final List<AppItem> allApps = new ArrayList<>();
        final List<AppItem> filtered = new ArrayList<>();
        final AlertDialog[] dialogHolder = new AlertDialog[1];

        RecyclerView.Adapter<AppVH> adapter = new RecyclerView.Adapter<AppVH>() {
            @NonNull
            @Override
            public AppVH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
                View row = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_app_row, parent, false);
                return new AppVH(row);
            }

            @Override
            public void onBindViewHolder(@NonNull AppVH holder, int position) {
                AppItem item = filtered.get(position);
                holder.tvLabel.setText(item.label);
                holder.tvPkg.setText(item.pkg);
                holder.ivIcon.setImageDrawable(item.icon);
                holder.itemView.setOnClickListener(v -> {
                    if (dialogHolder[0] != null) dialogHolder[0].dismiss();
                    if (callback != null) callback.onSelected(item.pkg, item.label);
                });
            }

            @Override
            public int getItemCount() {
                return filtered.size();
            }
        };
        rv.setAdapter(adapter);

        Runnable applyFilter = () -> {
            String q = etSearch.getText() == null ? "" : etSearch.getText().toString().trim().toLowerCase(Locale.ROOT);
            boolean showSys = swSystem.isChecked();
            filtered.clear();
            for (AppItem a : allApps) {
                if (!showSys && a.isSystem) continue;
                if (!q.isEmpty()) {
                    boolean match = a.label.toLowerCase(Locale.ROOT).contains(q)
                            || a.pkg.toLowerCase(Locale.ROOT).contains(q);
                    if (!match) continue;
                }
                filtered.add(a);
            }
            tvCount.setText("已匹配 " + filtered.size() + " 个应用");
            adapter.notifyDataSetChanged();
        };

        etSearch.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { applyFilter.run(); }
            @Override public void afterTextChanged(Editable s) {}
        });
        swSystem.setOnCheckedChangeListener((buttonView, isChecked) -> applyFilter.run());

        AlertDialog dialog = new MaterialAlertDialogBuilder(ctx)
                .setTitle(title)
                .setView(view)
                .setNegativeButton("取消", null)
                .create();
        dialogHolder[0] = dialog;
        dialog.show();

        BridgeApp.runBg(() -> {
            PackageManager pm = ctx.getPackageManager();
            List<ApplicationInfo> installed = pm.getInstalledApplications(0);
            List<AppItem> loaded = new ArrayList<>();
            for (ApplicationInfo ai : installed) {
                boolean isSys = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                boolean launchable = pm.getLaunchIntentForPackage(ai.packageName) != null;
                if (isSys && !launchable) {
                    // Still include when user enables system apps, skip pure overlays without label
                    if (ai.packageName.startsWith("com.android.theme")) continue;
                }
                CharSequence cs = pm.getApplicationLabel(ai);
                String label = cs != null ? cs.toString() : ai.packageName;
                Drawable icon = pm.getApplicationIcon(ai);
                loaded.add(new AppItem(ai.packageName, label, isSys && !launchable, icon));
            }
            Collections.sort(loaded, (a, b) -> {
                if (a.isSystem != b.isSystem) return a.isSystem ? 1 : -1;
                return a.label.compareToIgnoreCase(b.label);
            });
            BridgeApp.runUi(() -> {
                if (!dialog.isShowing()) return;
                allApps.clear();
                allApps.addAll(loaded);
                progress.setVisibility(View.GONE);
                applyFilter.run();
            });
        });
    }

    private static final class AppVH extends RecyclerView.ViewHolder {
        final ImageView ivIcon;
        final TextView tvLabel;
        final TextView tvPkg;

        AppVH(@NonNull View itemView) {
            super(itemView);
            ivIcon = itemView.findViewById(R.id.iv_app_icon);
            tvLabel = itemView.findViewById(R.id.tv_app_label);
            tvPkg = itemView.findViewById(R.id.tv_app_pkg);
        }
    }
}
