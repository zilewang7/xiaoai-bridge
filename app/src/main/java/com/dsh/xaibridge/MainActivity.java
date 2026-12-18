package com.dsh.xaibridge;

import android.Manifest;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.view.View;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentManager;
import androidx.fragment.app.FragmentTransaction;

import com.google.android.material.bottomnavigation.BottomNavigationView;

public class MainActivity extends AppCompatActivity {

    private static final String TAG_DASH = "tab_dashboard";
    private static final String TAG_TASKS = "tab_tasks";
    private static final String TAG_PLAY = "tab_playground";
    private static final String TAG_LOGS = "tab_logs";
    private static final String STATE_ACTIVE_TAG = "active_tab_tag";

    private String activeTag = TAG_DASH;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        setContentView(R.layout.activity_main);

        View container = findViewById(R.id.fragment_container);
        BottomNavigationView bottomNav = findViewById(R.id.bottom_nav);

        ViewCompat.setOnApplyWindowInsetsListener(container, (v, insets) -> {
            Insets sys = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(0, sys.top, 0, 0);
            return insets;
        });

        if (savedInstanceState != null) {
            activeTag = savedInstanceState.getString(STATE_ACTIVE_TAG, TAG_DASH);
        }

        ensureFragmentsAndShow(activeTag);

        bottomNav.setOnItemSelectedListener(item -> {
            int id = item.getItemId();
            if (id == R.id.nav_dashboard) {
                switchTab(TAG_DASH);
                return true;
            } else if (id == R.id.nav_tasks) {
                switchTab(TAG_TASKS);
                return true;
            } else if (id == R.id.nav_playground) {
                switchTab(TAG_PLAY);
                return true;
            } else if (id == R.id.nav_logs) {
                switchTab(TAG_LOGS);
                return true;
            }
            return false;
        });

        requestNotificationPermissionIfNeeded();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString(STATE_ACTIVE_TAG, activeTag);
    }

    private void ensureFragmentsAndShow(String targetTag) {
        FragmentManager fm = getSupportFragmentManager();
        FragmentTransaction tx = fm.beginTransaction();
        String[] tags = {TAG_DASH, TAG_TASKS, TAG_PLAY, TAG_LOGS};
        for (String tag : tags) {
            Fragment f = fm.findFragmentByTag(tag);
            if (f == null && tag.equals(targetTag)) {
                f = createFragment(tag);
                tx.add(R.id.fragment_container, f, tag);
            }
            if (f != null) {
                if (tag.equals(targetTag)) {
                    tx.show(f);
                } else {
                    tx.hide(f);
                }
            }
        }
        tx.commit();
        activeTag = targetTag;
    }

    private void switchTab(String targetTag) {
        if (targetTag.equals(activeTag)) return;
        FragmentManager fm = getSupportFragmentManager();
        FragmentTransaction tx = fm.beginTransaction();
        Fragment current = fm.findFragmentByTag(activeTag);
        if (current != null) {
            tx.hide(current);
        }
        Fragment next = fm.findFragmentByTag(targetTag);
        if (next == null) {
            next = createFragment(targetTag);
            tx.add(R.id.fragment_container, next, targetTag);
        } else {
            tx.show(next);
        }
        tx.commit();
        activeTag = targetTag;

        if (next instanceof LogsFragment) {
            ((LogsFragment) next).refreshLogs();
        } else if (next instanceof TasksFragment) {
            ((TasksFragment) next).reloadTasks();
        } else if (next instanceof DashboardFragment) {
            ((DashboardFragment) next).refreshHealth();
        }
    }

    private Fragment createFragment(String tag) {
        switch (tag) {
            case TAG_TASKS: return new TasksFragment();
            case TAG_PLAY: return new PlaygroundFragment();
            case TAG_LOGS: return new LogsFragment();
            case TAG_DASH:
            default: return new DashboardFragment();
        }
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this,
                        new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1001);
            }
        }
    }
}
