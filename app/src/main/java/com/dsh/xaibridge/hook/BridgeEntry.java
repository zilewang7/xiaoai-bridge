package com.dsh.xaibridge.hook;

import android.app.Application;
import android.content.Context;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

/**
 * LSPosed 主入口：注入 com.miui.voiceassist 主进程，拉起双引擎本地 HTTP RPC Daemon。
 */
public class BridgeEntry extends XposedModule {

    private static final String TAG = "XAI-BRIDGE";
    private static final String TOKEN_FILE = "/data/user/0/com.miui.voiceassist/files/xaibridge_token.txt";

    private volatile boolean started = false;

    @Override
    public void onPackageLoaded(XposedModuleInterface.PackageLoadedParam param) {
        if (!"com.miui.voiceassist".equals(param.getPackageName())) return;
        String proc = currentProcName();
        // 只在主进程启动 HTTP Server，避免 :push 等子进程端口冲突
        if (!"com.miui.voiceassist".equals(proc)) return;
        if (started) return;
        started = true;

        ClassLoader cl = param.getDefaultClassLoader();
        log(4, TAG, "Loaded in main process " + proc);

        Thread boot = new Thread(() -> {
            Context ctx = waitForAppContext();
            if (ctx == null) {
                log(6, TAG, "Failed to obtain Application context");
                return;
            }
            try {
                String token = loadOrCreateToken();
                DeviceController device = new DeviceController(ctx);
                AiOverlayController overlay = new AiOverlayController(ctx);
                AiSessionManager sessionManager = new AiSessionManager(ctx, overlay);
                device.setOverlayController(overlay);
                XiaoAiCopilot copilot = new XiaoAiCopilot(this, cl, ctx, device);
                copilot.installHooks();
                LocalHttpServer server = new LocalHttpServer(ctx, device, copilot, sessionManager, token);
                server.start();
                log(4, TAG, "HTTP RPC Daemon listening on 127.0.0.1:" + LocalHttpServer.PORT
                        + " inputReady=" + device.isInputReady()
                        + " hooks=" + copilot.getHookStatus());
            } catch (Throwable t) {
                log(6, TAG, "Bridge boot failed", t);
            }
        }, "xaibridge-boot");
        boot.setDaemon(true);
        boot.start();
    }

    private Context waitForAppContext() {
        for (int i = 0; i < 200; i++) {
            try {
                Context c = (Context) Class.forName("android.app.ActivityThread")
                        .getMethod("currentApplication").invoke(null);
                if (c != null) return c;
            } catch (Throwable ignore) {}
            try { Thread.sleep(150); } catch (InterruptedException ignore) {}
        }
        return null;
    }

    private String loadOrCreateToken() {
        File f = new File(TOKEN_FILE);
        if (f.exists() && f.length() >= 16) {
            try (FileInputStream fis = new FileInputStream(f)) {
                byte[] b = new byte[(int) f.length()];
                int n = fis.read(b);
                if (n >= 16) return new String(b, 0, n, StandardCharsets.UTF_8).trim();
            } catch (Throwable ignore) {}
        }
        byte[] rnd = new byte[24];
        new SecureRandom().nextBytes(rnd);
        StringBuilder sb = new StringBuilder();
        for (byte x : rnd) sb.append(String.format("%02x", x & 0xff));
        String tok = sb.toString();
        try {
            if (f.getParentFile() != null) f.getParentFile().mkdirs();
            try (FileOutputStream fos = new FileOutputStream(f)) {
                fos.write(tok.getBytes(StandardCharsets.UTF_8));
            }
            // 允许同机 root / 调试读取，普通第三方应用受 SELinux 隔离无法直接读 voiceassist 私有目录
            f.setReadable(true, true);
        } catch (Throwable t) {
            log(5, TAG, "Save token failed: " + t);
        }
        return tok;
    }

    private String currentProcName() {
        try {
            return String.valueOf(Application.class.getMethod("getProcessName").invoke(null));
        } catch (Throwable t) {
            return "";
        }
    }
}
