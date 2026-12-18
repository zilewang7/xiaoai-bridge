package com.dsh.xaibridge.hook;

import android.app.ActivityManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.hardware.input.InputManager;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.os.UserHandle;
import android.content.pm.LauncherApps;
import android.content.pm.PackageInfo;
import org.json.JSONArray;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.WindowManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 引擎 1：系统级「手 + 眼」原子底座。
 * 运行在 com.miui.voiceassist 进程内，直接复用其平台特权：
 *   - INJECT_EVENTS (点击/滑动/按键/输入)
 *   - READ_FRAME_BUFFER / CAPTURE_SECURE_VIDEO_OUTPUT (系统级截屏)
 *   - REAL_GET_TASKS / START_ACTIVITIES_FROM_BACKGROUND (查真实前台/后台直启)
 * 零混淆类依赖，抗小爱 OTA。
 */
public class DeviceController {

    public static final ThreadLocal<Boolean> BYPASS_SPOOF = ThreadLocal.withInitial(() -> Boolean.FALSE);

    private final Context ctx;
    private final Handler mainHandler;
    private static final String[] EXCLUDED_OVERLAY_LAYERS = new String[]{
            AiOverlayController.LAYER_SCREEN_MASK,
            AiOverlayController.LAYER_TAKEOVER_BAR
    };

    private volatile Object inputManager;
    private volatile Method injectMethod;
    private volatile AiOverlayController overlayController;

    public void setOverlayController(AiOverlayController overlayController) {
        this.overlayController = overlayController;
    }

    public DeviceController(Context ctx) {
        this.ctx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        this.mainHandler = new Handler(Looper.getMainLooper());
        initInput();
    }

    private void initInput() {
        try {
            Method getInst = InputManager.class.getMethod("getInstance");
            inputManager = getInst.invoke(null);
        } catch (Throwable ignore) {
            try {
                inputManager = ctx.getSystemService(Context.INPUT_SERVICE);
            } catch (Throwable ignore2) {}
        }
        if (inputManager != null) {
            try {
                injectMethod = inputManager.getClass().getMethod("injectInputEvent", InputEvent.class, int.class);
                injectMethod.setAccessible(true);
            } catch (Throwable ignore) {}
        }
    }

    public boolean isInputReady() {
        if (injectMethod == null) initInput();
        return inputManager != null && injectMethod != null;
    }

    public int[] getScreenSize() {
        try {
            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) {
                Rect b = wm.getMaximumWindowMetrics().getBounds();
                return new int[]{b.width(), b.height()};
            }
        } catch (Throwable ignore) {}
        android.util.DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        return new int[]{dm.widthPixels, dm.heightPixels};
    }

    private boolean inject(InputEvent ev) throws Exception {
        return injectWithMode(ev, 0);
    }

    private boolean injectSync(InputEvent ev) throws Exception {
        try {
            return injectWithMode(ev, 2); // INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH
        } catch (Throwable t) {
            return injectWithMode(ev, 0);
        }
    }

    private boolean injectWithMode(InputEvent ev, int mode) throws Exception {
        if (!isInputReady()) throw new IllegalStateException("InputManager.injectInputEvent unavailable");
        Object r = injectMethod.invoke(inputManager, ev, mode);
        return !(r instanceof Boolean) || (Boolean) r;
    }

    public void tap(float x, float y, long durationMs) throws Exception {
        AiOverlayController ov = this.overlayController;
        boolean passThrough = ov != null && ov.isPointInBar(x, y);
        if (passThrough) ov.setPassThrough(true);
        try {
        long down = SystemClock.uptimeMillis();
        MotionEvent eDown = MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x, y, 0);
        eDown.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        try {
            inject(eDown);
        } finally {
            eDown.recycle();
        }
        if (durationMs > 0) Thread.sleep(Math.min(durationMs, 5000));
        long up = SystemClock.uptimeMillis();
        MotionEvent eUp = MotionEvent.obtain(down, up, MotionEvent.ACTION_UP, x, y, 0);
        eUp.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        try {
            if (passThrough) injectSync(eUp); else inject(eUp);
        } finally {
            eUp.recycle();
        }
        if (passThrough) Thread.sleep(25);
        } finally {
            if (passThrough) ov.setPassThrough(false);
        }
    }

    public void swipe(float x1, float y1, float x2, float y2, long durationMs, int steps) throws Exception {
        AiOverlayController ov = this.overlayController;
        boolean passThrough = ov != null && (ov.isPointInBar(x1, y1) || ov.isPointInBar(x2, y2));
        if (passThrough) ov.setPassThrough(true);
        try {
        long dur = Math.max(50, Math.min(durationMs, 5000));
        int n = Math.max(2, Math.min(steps > 0 ? steps : (int) (dur / 16), 120));
        long down = SystemClock.uptimeMillis();

        MotionEvent eDown = MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x1, y1, 0);
        eDown.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        try { inject(eDown); } finally { eDown.recycle(); }

        long stepSleep = Math.max(4, dur / n);
        for (int i = 1; i < n; i++) {
            Thread.sleep(stepSleep);
            float t = (float) i / (float) n;
            float cx = x1 + (x2 - x1) * t;
            float cy = y1 + (y2 - y1) * t;
            long now = SystemClock.uptimeMillis();
            MotionEvent eMove = MotionEvent.obtain(down, now, MotionEvent.ACTION_MOVE, cx, cy, 0);
            eMove.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            try { inject(eMove); } finally { eMove.recycle(); }
        }

        Thread.sleep(stepSleep);
        long up = SystemClock.uptimeMillis();
        MotionEvent eUp = MotionEvent.obtain(down, up, MotionEvent.ACTION_UP, x2, y2, 0);
        eUp.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        try { if (passThrough) injectSync(eUp); else inject(eUp); } finally { eUp.recycle(); }
        if (passThrough) Thread.sleep(25);
        } finally {
            if (passThrough) ov.setPassThrough(false);
        }
    }

    public void key(int keyCode, int metaState) throws Exception {
        long now = SystemClock.uptimeMillis();
        KeyEvent down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, metaState,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
        KeyEvent up = new KeyEvent(now, now + 30, KeyEvent.ACTION_UP, keyCode, 0, metaState,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
        inject(down);
        Thread.sleep(30);
        inject(up);
    }

    public String typeText(String text, boolean pressEnter) throws Exception {
        if (text == null) text = "";
        boolean pureAscii = true;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 0x20 || c > 0x7E) { pureAscii = false; break; }
        }
        String mode;
        if (pureAscii && !text.isEmpty()) {
            KeyCharacterMap kcm = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);
            KeyEvent[] events = kcm.getEvents(text.toCharArray());
            if (events != null) {
                for (KeyEvent ev : events) {
                    inject(ev);
                    Thread.sleep(8);
                }
                mode = "keyevents";
            } else {
                pasteViaClipboard(text);
                mode = "clipboard_paste";
            }
        } else {
            pasteViaClipboard(text);
            mode = "clipboard_paste";
        }
        if (pressEnter) {
            Thread.sleep(60);
            key(KeyEvent.KEYCODE_ENTER, 0);
        }
        return mode;
    }

    private void pasteViaClipboard(String text) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        final Throwable[] err = new Throwable[1];
        mainHandler.post(() -> {
            try {
                ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("xaibridge", text));
                }
            } catch (Throwable t) {
                err[0] = t;
            } finally {
                latch.countDown();
            }
        });
        latch.await(3, TimeUnit.SECONDS);
        if (err[0] != null) throw new RuntimeException("clipboard failed: " + err[0], err[0]);
        Thread.sleep(60);
        key(KeyEvent.KEYCODE_PASTE, 0);
    }

    public JSONObject getForeground() {
        JSONObject res = new JSONObject();
        BYPASS_SPOOF.set(Boolean.TRUE);
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            JSONArray tasksArr = new JSONArray();
            if (am != null) {
                @SuppressWarnings("deprecation")
                List<ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(5);
                if (tasks != null) {
                    for (int i = 0; i < tasks.size(); i++) {
                        ActivityManager.RunningTaskInfo ti = tasks.get(i);
                        JSONObject o = new JSONObject();
                        ComponentName top = ti.topActivity;
                        ComponentName base = ti.baseActivity;
                        o.put("task_id", ti.taskId);
                        o.put("pkg", top != null ? top.getPackageName() : "");
                        o.put("activity", top != null ? top.getClassName() : "");
                        o.put("base_pkg", base != null ? base.getPackageName() : "");
                        o.put("num_activities", ti.numActivities);
                        tasksArr.put(o);
                        if (i == 0 && top != null) {
                            res.put("pkg", top.getPackageName());
                            res.put("activity", top.getClassName());
                        }
                    }
                }
            }
            res.put("tasks", tasksArr);
        } catch (Throwable t) {
            try { res.put("error", t.toString()); } catch (Throwable ignore) {}
        } finally {
            BYPASS_SPOOF.set(Boolean.FALSE);
        }
        return res;
    }

    public String getForegroundPkg() {
        BYPASS_SPOOF.set(Boolean.TRUE);
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                @SuppressWarnings("deprecation")
                List<ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(1);
                if (tasks != null && !tasks.isEmpty() && tasks.get(0).topActivity != null) {
                    return tasks.get(0).topActivity.getPackageName();
                }
            }
        } catch (Throwable ignore) {
        } finally {
            BYPASS_SPOOF.set(Boolean.FALSE);
        }
        return "";
    }

    public JSONObject launchApp(String pkg, String activity, String uri, boolean clearTask) throws Exception {
        return launchApp(pkg, activity, uri, clearTask, -1);
    }

    public JSONObject launchApp(String pkg, String activity, String uri, boolean clearTask, int userId) throws Exception {
        BYPASS_SPOOF.set(Boolean.TRUE);
        try {
            Intent intent;
            if (uri != null && !uri.isEmpty()) {
                intent = new Intent(Intent.ACTION_VIEW, Uri.parse(uri));
                if (pkg != null && !pkg.isEmpty()) {
                    if (activity != null && !activity.isEmpty()) {
                        intent.setComponent(new ComponentName(pkg, activity));
                    } else {
                        intent.setPackage(pkg);
                    }
                }
            } else if (pkg != null && !pkg.isEmpty() && activity != null && !activity.isEmpty()) {
                intent = new Intent(Intent.ACTION_MAIN);
                intent.setComponent(new ComponentName(pkg, activity));
            } else if (pkg != null && !pkg.isEmpty()) {
                intent = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
                if (intent == null) {
                    throw new IllegalArgumentException("No launch intent for package: " + pkg);
                }
            } else {
                throw new IllegalArgumentException("pkg or uri is required");
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (clearTask) {
                intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK);
            }
            boolean launchedAsUser = false;
            String launchMethod = "startActivity";
            if (userId >= 0) {
                // Tell HyperOS XSpaceManagerServiceImpl that the target userId is already explicitly chosen
                intent.putExtra("android.intent.extra.xspace_userid_selected", true);
                intent.putExtra("android.intent.extra.auth_to_call_xspace", true);
                try {
                    Method ofMethod = UserHandle.class.getMethod("of", int.class);
                    UserHandle uh = (UserHandle) ofMethod.invoke(null, userId);
                    Method startAsUser = Context.class.getMethod("startActivityAsUser", Intent.class, UserHandle.class);
                    startAsUser.invoke(ctx, intent, uh);
                    launchedAsUser = true;
                    launchMethod = "start_activity_as_user";
                } catch (Throwable ignored) {
                }
            }
            if (!launchedAsUser) {
                ctx.startActivity(intent);
            }
            JSONObject r = new JSONObject();
            r.put("ok", true);
            r.put("intent", intent.toUri(0));
            r.put("user_id", userId);
            r.put("launched_as_user", launchedAsUser);
            r.put("launch_method", launchMethod);
            return r;
        } finally {
            BYPASS_SPOOF.set(Boolean.FALSE);
        }
    }

    @SuppressWarnings("unchecked")
    public JSONObject getDualApps() {
        JSONObject r = new JSONObject();
        JSONArray arr = new JSONArray();
        try {
            Method m = ctx.getPackageManager().getClass().getMethod("getInstalledPackagesAsUser", int.class, int.class);
            java.util.List<PackageInfo> list = (java.util.List<PackageInfo>) m.invoke(ctx.getPackageManager(), 0, 999);
            if (list != null) {
                for (PackageInfo pi : list) {
                    if (pi != null && pi.packageName != null) {
                        arr.put(pi.packageName);
                    }
                }
            }
            r.put("ok", true);
            r.put("user_id", 999);
            r.put("packages", arr);
        } catch (Throwable t) {
            try {
                r.put("ok", false);
                r.put("error", String.valueOf(t));
                r.put("packages", arr);
            } catch (Exception ignored) {
            }
        }
        return r;
    }

    public static final class ScreenshotResult {
        public final byte[] bytes;
        public final String format;
        public final int width;
        public final int height;
        public final int origWidth;
        public final int origHeight;

        public ScreenshotResult(byte[] bytes, String format, int width, int height, int origWidth, int origHeight) {
            this.bytes = bytes;
            this.format = format;
            this.width = width;
            this.height = height;
            this.origWidth = origWidth;
            this.origHeight = origHeight;
        }
    }

    public byte[] captureScreenshot(String format, int quality, float scale) throws Exception {
        return captureScreenshotWithMeta(format, quality, scale).bytes;
    }

    public ScreenshotResult captureScreenshotWithMeta(String format, int quality, float scale) throws Exception {
        Bitmap bmp = captureBitmap();
        if (bmp == null) throw new IllegalStateException("ScreenCapture returned null bitmap");
        try {
            int origW = bmp.getWidth();
            int origH = bmp.getHeight();
            float s = (scale <= 0f) ? 1.0f : Math.max(0.1f, Math.min(scale, 1.0f));
            Bitmap out = bmp;
            if (s < 0.999f) {
                int w = Math.max(1, Math.round(origW * s));
                int h = Math.max(1, Math.round(origH * s));
                out = Bitmap.createScaledBitmap(bmp, w, h, true);
            }
            try {
                int outW = out.getWidth();
                int outH = out.getHeight();
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                boolean isPng = "png".equalsIgnoreCase(format);
                Bitmap.CompressFormat cf = isPng ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG;
                int q = Math.max(1, Math.min(quality, 100));
                out.compress(cf, q, baos);
                return new ScreenshotResult(baos.toByteArray(), isPng ? "png" : "jpeg", outW, outH, origW, origH);
            } finally {
                if (out != bmp) out.recycle();
            }
        } finally {
            bmp.recycle();
        }
    }

    private Bitmap captureBitmap() throws Exception {
        Bitmap excluded = captureWithLayerExclusion();
        if (excluded != null) return excluded;
        Throwable lastErr = null;
        // 0) Android 17 (SDK 37): android.window.ScreenCapture.capture(ScreenCaptureParams, Executor, OutcomeReceiver)
        try {
            Class<?> scCls = Class.forName("android.window.ScreenCapture");
            Class<?> paramsCls = Class.forName("android.window.ScreenCapture$ScreenCaptureParams");
            Class<?> builderCls = Class.forName("android.window.ScreenCapture$ScreenCaptureParams$Builder");
            Object builder = builderCls.getConstructor(int.class).newInstance(0);
            Object params = builderCls.getMethod("build").invoke(builder);

            final CountDownLatch latch = new CountDownLatch(1);
            final Bitmap[] outBmp = new Bitmap[1];
            final Throwable[] outErr = new Throwable[1];

            android.os.OutcomeReceiver<Object, Throwable> receiver = new android.os.OutcomeReceiver<Object, Throwable>() {
                @Override
                public void onResult(Object result) {
                    try {
                        android.hardware.HardwareBuffer hb = (android.hardware.HardwareBuffer)
                                result.getClass().getMethod("getHardwareBuffer").invoke(result);
                        android.graphics.ColorSpace cs = (android.graphics.ColorSpace)
                                result.getClass().getMethod("getColorSpace").invoke(result);
                        if (hb != null) {
                            try {
                                Bitmap hw = Bitmap.wrapHardwareBuffer(hb, cs);
                                if (hw != null) {
                                    outBmp[0] = hw.copy(Bitmap.Config.ARGB_8888, false);
                                    hw.recycle();
                                }
                            } finally {
                                hb.close();
                            }
                        }
                    } catch (Throwable t) {
                        outErr[0] = t;
                    } finally {
                        latch.countDown();
                    }
                }

                @Override
                public void onError(Throwable error) {
                    outErr[0] = error;
                    latch.countDown();
                }
            };

            java.util.concurrent.Executor directExec = Runnable::run;
            scCls.getMethod("capture", paramsCls, java.util.concurrent.Executor.class, android.os.OutcomeReceiver.class)
                    .invoke(null, params, directExec, receiver);
            if (latch.await(5, TimeUnit.SECONDS) && outBmp[0] != null) {
                return outBmp[0];
            }
            if (outErr[0] != null) lastErr = outErr[0];
        } catch (Throwable t) {
            lastErr = t;
        }
        // 1) Android 17 (ScreenCaptureInternal) & Android 14-16 (ScreenCapture)
        IBinder token = getPrimaryDisplayToken();
        if (token != null) {
            for (String baseName : new String[]{"android.window.ScreenCaptureInternal", "android.window.ScreenCapture"}) {
                try {
                    Class<?> scCls = Class.forName(baseName);
                    Class<?> argsCls = Class.forName(baseName + "$DisplayCaptureArgs");
                    Class<?> builderCls = Class.forName(baseName + "$DisplayCaptureArgs$Builder");
                    Constructor<?> ctor = builderCls.getConstructor(IBinder.class);
                    Object builder = ctor.newInstance(token);
                    try {
                        builderCls.getMethod("setCaptureSecureLayers", boolean.class).invoke(builder, true);
                    } catch (Throwable ignore) {}
                    Object args = builderCls.getMethod("build").invoke(builder);
                    Object buf = scCls.getMethod("captureDisplay", argsCls).invoke(null, args);
                    if (buf != null) {
                        Bitmap b = (Bitmap) buf.getClass().getMethod("asBitmap").invoke(buf);
                        if (b != null) {
                            if (b.getConfig() == Bitmap.Config.HARDWARE) {
                                Bitmap sw = b.copy(Bitmap.Config.ARGB_8888, false);
                                b.recycle();
                                return sw;
                            }
                            return b;
                        }
                    }
                } catch (Throwable t) {
                    lastErr = t;
                }
            }
        }

        // 2) Fallback: SurfaceControl.screenshot(width, height)
        try {
            int[] sz = getScreenSize();
            Class<?> sc = Class.forName("android.view.SurfaceControl");
            Method m = sc.getMethod("screenshot", int.class, int.class);
            Bitmap b = (Bitmap) m.invoke(null, sz[0], sz[1]);
            if (b != null) return b;
        } catch (Throwable t) {
            lastErr = t;
        }

        throw new RuntimeException("All screenshot methods failed: " + lastErr, lastErr);
    }


    private Bitmap captureWithLayerExclusion() {
        IBinder token = getPrimaryDisplayToken();
        if (token != null) {
            for (String baseName : new String[]{"android.window.ScreenCaptureInternal", "android.window.ScreenCapture"}) {
                try {
                    Class<?> scCls = Class.forName(baseName);
                    Class<?> argsCls = Class.forName(baseName + "$DisplayCaptureArgs");
                    Class<?> builderCls = Class.forName(baseName + "$DisplayCaptureArgs$Builder");
                    Object builder = builderCls.getConstructor(IBinder.class).newInstance(token);
                    if (!applyLayerExclusion(builder)) continue;
                    try { builderCls.getMethod("setCaptureSecureLayers", boolean.class).invoke(builder, true); } catch (Throwable ignore) {}
                    Object args = builderCls.getMethod("build").invoke(builder);
                    Object buf = scCls.getMethod("captureDisplay", argsCls).invoke(null, args);
                    Bitmap b = bufferToSoftwareBitmap(buf);
                    if (b != null) return b;
                } catch (Throwable ignore) {}
            }
        }
        try {
            Object iwm = Class.forName("android.view.WindowManagerGlobal").getMethod("getWindowManagerService").invoke(null);
            if (iwm != null) {
                for (String baseName : new String[]{"android.window.ScreenCaptureInternal", "android.window.ScreenCapture"}) {
                    try {
                        Class<?> scCls = Class.forName(baseName);
                        Class<?> caCls = Class.forName(baseName + "$CaptureArgs");
                        Class<?> bCls = Class.forName(baseName + "$CaptureArgs$Builder");
                        Object builder = bCls.getConstructor().newInstance();
                        if (!applyLayerExclusion(builder)) continue;
                        Object captureArgs = bCls.getMethod("build").invoke(builder);
                        Object syncListener = scCls.getMethod("createSyncCaptureListener").invoke(null);
                        if (syncListener == null) continue;
                        for (Method m : iwm.getClass().getMethods()) {
                            if ("captureDisplay".equals(m.getName()) && m.getParameterCount() == 3) {
                                Class<?>[] pt = m.getParameterTypes();
                                if (pt[0] == int.class && pt[1].isAssignableFrom(caCls) && pt[2].isAssignableFrom(syncListener.getClass())) {
                                    m.invoke(iwm, 0, captureArgs, syncListener);
                                    Object buf = syncListener.getClass().getMethod("getBuffer").invoke(syncListener);
                                    Bitmap b = bufferToSoftwareBitmap(buf);
                                    if (b != null) return b;
                                    break;
                                }
                            }
                        }
                    } catch (Throwable ignore) {}
                }
            }
        } catch (Throwable ignore) {}
        return null;
    }

    private boolean applyLayerExclusion(Object builder) {
        if (builder == null) return false;
        for (String name : new String[]{"setExcludeOrIncludeLayerNames", "setExcludeLayerNames"}) {
            try {
                Method m = findMethodInHierarchy(builder.getClass(), name, String[].class);
                if (m != null) {
                    m.setAccessible(true);
                    m.invoke(builder, (Object) EXCLUDED_OVERLAY_LAYERS);
                    return true;
                }
            } catch (Throwable ignore) {}
        }
        return false;
    }

    private Method findMethodInHierarchy(Class<?> cls, String name, Class<?>... params) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try { return c.getDeclaredMethod(name, params); } catch (NoSuchMethodException ignore) {}
        }
        return null;
    }

    private Bitmap bufferToSoftwareBitmap(Object buf) throws Exception {
        if (buf == null) return null;
        Bitmap b = (Bitmap) buf.getClass().getMethod("asBitmap").invoke(buf);
        if (b == null) return null;
        if (b.getConfig() == Bitmap.Config.HARDWARE) {
            Bitmap sw = b.copy(Bitmap.Config.ARGB_8888, false);
            b.recycle();
            return sw;
        }
        return b;
    }

    private IBinder getPrimaryDisplayToken() {
        // Android 14+: com.android.server.display.DisplayControl or android.view.DisplayControl
        for (String cn : new String[]{"android.view.DisplayControl", "com.android.server.display.DisplayControl"}) {
            try {
                Class<?> dc = Class.forName(cn);
                long[] ids = (long[]) dc.getMethod("getPhysicalDisplayIds").invoke(null);
                if (ids != null && ids.length > 0) {
                    return (IBinder) dc.getMethod("getPhysicalDisplayToken", long.class).invoke(null, ids[0]);
                }
            } catch (Throwable ignore) {}
        }
        try {
            Class<?> sc = Class.forName("android.view.SurfaceControl");
            try {
                return (IBinder) sc.getMethod("getInternalDisplayToken").invoke(null);
            } catch (Throwable ignore) {}
            long[] ids = (long[]) sc.getMethod("getPhysicalDisplayIds").invoke(null);
            if (ids != null && ids.length > 0) {
                return (IBinder) sc.getMethod("getPhysicalDisplayToken", long.class).invoke(null, ids[0]);
            }
        } catch (Throwable ignore) {}
        return null;
    }
}
