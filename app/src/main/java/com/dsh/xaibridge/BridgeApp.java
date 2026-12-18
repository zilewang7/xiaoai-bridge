package com.dsh.xaibridge;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;

import com.google.android.material.color.DynamicColors;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class BridgeApp extends Application {

    private static final ExecutorService IO_EXECUTOR = Executors.newCachedThreadPool();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    @Override
    public void onCreate() {
        super.onCreate();
        DynamicColors.applyToActivitiesIfAvailable(this);
    }

    public static void runBg(Runnable r) {
        IO_EXECUTOR.execute(r);
    }

    public static void runUi(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
        } else {
            MAIN_HANDLER.post(r);
        }
    }

    public static void runUiDelayed(Runnable r, long delayMs) {
        MAIN_HANDLER.postDelayed(r, delayMs);
    }
}
