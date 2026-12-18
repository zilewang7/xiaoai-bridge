package com.dsh.xaibridge.hook;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 复用小爱原生 UIAgent 视觉层（UIAgentScreenMask PAG 屏幕流光边框）+ 底部磨砂接管控制卡 / 接管态悬浮小胶囊。
 * 所有 WindowManager / View 操作严格在主线程执行，供 AiSessionManager 调度。
 */
public class AiOverlayController {

    public static final String LAYER_SCREEN_MASK = "UIAgentScreenMask";
    public static final String LAYER_TAKEOVER_BAR = "UIAgentTakeoverBar";
    public static final String MODE_NONE = "none";
    public static final String MODE_HYBRID_PAG = "hybrid_pag_custom_bar";
    public static final String MODE_FALLBACK_CUSTOM = "fallback_custom";

    private static final int TYPE_NAVIGATION_MIDDLE = 2060;
    private static final int TYPE_APPLICATION_OVERLAY = 2038;

    private static final int BASE_MASK_FLAGS = 0x01010798;
    private static final int BASE_BAR_FLAGS = 0x010107A8;
    private static final int FLAG_KEEP_SCREEN_ON = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON; // 0x80
    private static final int FLAG_NOT_TOUCHABLE = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;   // 0x10

    public interface Listener {
        void onUserTakeover();
        void onUserResume();
        void onUserStop();
    }

    private final Context ctx;
    private final WindowManager wm;
    private final Handler mainHandler;
    private volatile Listener listener;

    private View maskView;
    private WindowManager.LayoutParams maskLp;
    private Object pagImageView;

    private View barRootView;
    private WindowManager.LayoutParams barLp;
    private LinearLayout activeCardContainer;
    private LinearLayout takeoverPillContainer;
    private TextView statusTextView;
    private AgentStatusOrbView statusOrbView;

    private boolean keepAwakeEnabled = true;
    private boolean showingActive = false;
    private boolean showingTakeover = false;
    private boolean passThroughActive = false;
    private int savedPillX = -1;
    private int savedPillY = -1;

    private volatile String overlayMode = MODE_NONE;
    private volatile Rect lastBarBounds = null;

    public AiOverlayController(Context ctx) {
        this.ctx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        this.wm = (WindowManager) this.ctx.getSystemService(Context.WINDOW_SERVICE);
        this.mainHandler = new Handler(Looper.getMainLooper());
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public String getOverlayMode() {
        return overlayMode;
    }

    public boolean isShowing() {
        return showingActive || showingTakeover;
    }

    public String showActive(String statusText, boolean keepAwake) {
        final String safeStatus = (statusText == null || statusText.trim().isEmpty())
                ? "AI 正在操作手机" : statusText.trim();
        runOnMainSync(() -> showActiveOnMain(safeStatus, keepAwake), 1500);
        return overlayMode;
    }

    public void updateStatusText(String statusText) {
        if (statusText == null) return;
        final String safeStatus = statusText.trim();
        runOnMain(() -> {
            if (statusTextView != null) {
                statusTextView.setText(safeStatus);
            }
        });
    }

    public void showTakeoverPill() {
        runOnMain(this::showTakeoverPillOnMain);
    }

    public void resumeActive(String statusText, boolean keepAwake) {
        final String safeStatus = (statusText == null || statusText.trim().isEmpty())
                ? "AI 正在操作手机" : statusText.trim();
        runOnMain(() -> showActiveOnMain(safeStatus, keepAwake));
    }

    public void dismiss() {
        runOnMainSync(this::dismissOnMain, 1000);
    }

    public void notifyAction(String kind) {
        runOnMain(() -> {
            if (showingActive && statusOrbView != null) {
                statusOrbView.pulseAction(kind);
            }
        });
    }

    public boolean isPointInBar(float x, float y) {
        if (showingActive) return true;
        Rect r = lastBarBounds;
        if (r == null || !showingTakeover) return false;
        int ix = Math.round(x);
        int iy = Math.round(y);
        return ix >= r.left && ix <= r.right && iy >= r.top && iy <= r.bottom;
    }

    public void setPassThrough(boolean passThrough) {
        final boolean[] changed = new boolean[]{false};
        runOnMainSync(() -> {
            if (barRootView == null || barLp == null || wm == null) return;
            if (passThroughActive == passThrough) return;
            passThroughActive = passThrough;
            changed[0] = true;
            if (passThrough) {
                barLp.flags = (barLp.flags & ~WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL) | FLAG_NOT_TOUCHABLE;
            } else {
                barLp.flags = (barLp.flags & ~FLAG_NOT_TOUCHABLE) | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL;
            }
            try {
                wm.updateViewLayout(barRootView, barLp);
            } catch (Throwable ignore) {}
        }, 400);

        if (changed[0] && passThrough && Looper.myLooper() != Looper.getMainLooper()) {
            // Wait for Choreographer frame + SurfaceFlinger/InputDispatcher input window commit
            final java.util.concurrent.CountDownLatch frameLatch = new java.util.concurrent.CountDownLatch(1);
            mainHandler.post(() -> {
                try {
                    Choreographer.getInstance().postFrameCallback(frameTimeNanos -> frameLatch.countDown());
                } catch (Throwable t) {
                    frameLatch.countDown();
                }
            });
            try {
                frameLatch.await(100, java.util.concurrent.TimeUnit.MILLISECONDS);
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void showActiveOnMain(String statusText, boolean keepAwake) {
        if (wm == null) {
            overlayMode = MODE_NONE;
            return;
        }
        this.keepAwakeEnabled = keepAwake;
        this.passThroughActive = false;

        ensureMaskWindowOnMain(keepAwake);
        if (maskView != null) {
            maskView.setVisibility(View.VISIBLE);
            invokePagMethod(pagImageView, "play");
        }

        ensureBarWindowOnMain(keepAwake);
        if (statusTextView != null) {
            statusTextView.setText(statusText);
        }
        if (activeCardContainer != null) activeCardContainer.setVisibility(View.VISIBLE);
        if (statusOrbView != null) statusOrbView.setActive(true);
        if (takeoverPillContainer != null) takeoverPillContainer.setVisibility(View.GONE);

        applyActiveBarLayoutOnMain(keepAwake);
        showingActive = true;
        showingTakeover = false;
        updateBarBoundsOnMain();
    }

    private void showTakeoverPillOnMain() {
        if (wm == null || barRootView == null || barLp == null) return;

        if (maskView != null) {
            invokePagMethod(pagImageView, "pause");
            maskView.setVisibility(View.GONE);
        }
        if (activeCardContainer != null) activeCardContainer.setVisibility(View.GONE);
        if (statusOrbView != null) statusOrbView.setActive(false);
        if (takeoverPillContainer != null) takeoverPillContainer.setVisibility(View.VISIBLE);

        applyTakeoverPillLayoutOnMain();
        showingActive = false;
        showingTakeover = true;
        updateBarBoundsOnMain();
    }

    private void dismissOnMain() {
        if (statusOrbView != null) statusOrbView.setActive(false);
        showingActive = false;
        showingTakeover = false;
        passThroughActive = false;
        lastBarBounds = null;
        overlayMode = MODE_NONE;

        if (pagImageView != null) {
            invokePagMethod(pagImageView, "pause");
            invokePagMethod(pagImageView, "freeCache");
            pagImageView = null;
        }
        if (maskView != null && wm != null) {
            try {
                wm.removeViewImmediate(maskView);
            } catch (Throwable t) {
                try { wm.removeView(maskView); } catch (Throwable ignore) {}
            }
        }
        maskView = null;
        maskLp = null;

        if (barRootView != null && wm != null) {
            try {
                wm.removeViewImmediate(barRootView);
            } catch (Throwable t) {
                try { wm.removeView(barRootView); } catch (Throwable ignore) {}
            }
        }
        barRootView = null;
        barLp = null;
        activeCardContainer = null;
        takeoverPillContainer = null;
        statusTextView = null;
    }

    private void ensureMaskWindowOnMain(boolean keepAwake) {
        int desiredFlags = keepAwake ? BASE_MASK_FLAGS : (BASE_MASK_FLAGS & ~FLAG_KEEP_SCREEN_ON);
        if (maskView != null && maskLp != null) {
            if (maskLp.flags != desiredFlags) {
                maskLp.flags = desiredFlags;
                try { wm.updateViewLayout(maskView, maskLp); } catch (Throwable ignore) {}
            }
            return;
        }

        View content = createPagMaskView();
        boolean usingPag = (content != null);
        if (content == null) {
            content = new FallbackGlowMaskView(ctx);
        }
        overlayMode = usingPag ? MODE_HYBRID_PAG : MODE_FALLBACK_CUSTOM;

        WindowManager.LayoutParams lp = createMaskLayoutParams(TYPE_NAVIGATION_MIDDLE, desiredFlags);
        boolean added = false;
        try {
            wm.addView(content, lp);
            added = true;
        } catch (Throwable t) {
            lp = createMaskLayoutParams(TYPE_APPLICATION_OVERLAY, desiredFlags);
            try {
                wm.addView(content, lp);
                added = true;
            } catch (Throwable ignore) {}
        }

        if (added) {
            maskView = content;
            maskLp = lp;
        } else {
            pagImageView = null;
            overlayMode = MODE_NONE;
        }
    }

    private WindowManager.LayoutParams createMaskLayoutParams(int type, int flags) {
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                type,
                flags,
                PixelFormat.TRANSLUCENT
        );
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.x = 0;
        lp.y = 0;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        } else {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        lp.setTitle(LAYER_SCREEN_MASK);
        applyMiuiAndTrustedFlags(lp);
        return lp;
    }

    private View createPagMaskView() {
        try {
            ClassLoader cl = ctx.getClassLoader();
            Class<?> pagCls = Class.forName("org.libpag.PAGImageView", false, cl);
            Constructor<?> ctor = pagCls.getConstructor(Context.class);
            Object pv = ctor.newInstance(ctx);
            if (!(pv instanceof View)) return null;

            Method setPath = pagCls.getMethod("setPath", String.class);
            Object pathOk = setPath.invoke(pv, "assets://PAG/uiagent_progressing.pag");
            if (pathOk instanceof Boolean && !((Boolean) pathOk)) {
                return null;
            }
            try { pagCls.getMethod("setRepeatCount", int.class).invoke(pv, -1); } catch (Throwable ignore) {}
            try { pagCls.getMethod("setScaleMode", int.class).invoke(pv, 3); } catch (Throwable ignore) {}
            try { pagCls.getMethod("play").invoke(pv); } catch (Throwable ignore) {}

            pagImageView = pv;
            View v = (View) pv;
            v.setClickable(false);
            v.setFocusable(false);
            return v;
        } catch (Throwable t) {
            pagImageView = null;
            return null;
        }
    }

    private void ensureBarWindowOnMain(boolean keepAwake) {
        if (barRootView != null && barLp != null) return;

        FrameLayout root = new FrameLayout(ctx);
        root.setClipToPadding(false);
        root.setClipChildren(false);

        activeCardContainer = buildActiveCard();
        takeoverPillContainer = buildTakeoverPill();
        takeoverPillContainer.setVisibility(View.GONE);

        int[] sz = getScreenSize();
        int cardWidth = Math.max(dp(280), sz[0] - dp(32));
        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                cardWidth,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL
        );
        cardLp.bottomMargin = dp(28);
        root.addView(activeCardContainer, cardLp);
        root.addView(takeoverPillContainer, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
        ));
        // Block user touches outside the bottom card while AI is actively operating
        root.setOnTouchListener((v, event) -> showingActive && !passThroughActive);

        int flags = keepAwake ? BASE_BAR_FLAGS : (BASE_BAR_FLAGS & ~FLAG_KEEP_SCREEN_ON);

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                TYPE_APPLICATION_OVERLAY,
                flags,
                PixelFormat.TRANSLUCENT
        );
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.x = 0;
        lp.y = 0;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        }
        lp.setTitle(LAYER_TAKEOVER_BAR);
        applyMiuiAndTrustedFlags(lp);

        try {
            wm.addView(root, lp);
            barRootView = root;
            barLp = lp;
        } catch (Throwable ignore) {}
    }

    private void applyActiveBarLayoutOnMain(boolean keepAwake) {
        if (barRootView == null || barLp == null || wm == null) return;
        barLp.width = WindowManager.LayoutParams.MATCH_PARENT;
        barLp.height = WindowManager.LayoutParams.MATCH_PARENT;
        barLp.gravity = Gravity.TOP | Gravity.START;
        barLp.x = 0;
        barLp.y = 0;
        barLp.flags = keepAwake ? BASE_BAR_FLAGS : (BASE_BAR_FLAGS & ~FLAG_KEEP_SCREEN_ON);
        if (passThroughActive) {
            barLp.flags = (barLp.flags & ~WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL) | FLAG_NOT_TOUCHABLE;
        }
        try { wm.updateViewLayout(barRootView, barLp); } catch (Throwable ignore) {}
    }

    private void applyTakeoverPillLayoutOnMain() {
        if (barRootView == null || barLp == null || wm == null) return;
        int[] sz = getScreenSize();
        if (savedPillX < 0 || savedPillY < 0) {
            savedPillX = dp(16);
            savedPillY = Math.max(dp(120), sz[1] - dp(160));
        }
        barLp.width = WindowManager.LayoutParams.WRAP_CONTENT;
        barLp.height = WindowManager.LayoutParams.WRAP_CONTENT;
        barLp.gravity = Gravity.TOP | Gravity.START;
        barLp.x = savedPillX;
        barLp.y = savedPillY;
        barLp.flags = keepAwakeEnabled ? BASE_BAR_FLAGS : (BASE_BAR_FLAGS & ~FLAG_KEEP_SCREEN_ON);
        if (passThroughActive) barLp.flags |= FLAG_NOT_TOUCHABLE;
        try { wm.updateViewLayout(barRootView, barLp); } catch (Throwable ignore) {}
    }

    private LinearLayout buildActiveCard() {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(14), dp(18), dp(14));
        card.setElevation(dp(10));

        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setShape(GradientDrawable.RECTANGLE);
        cardBg.setCornerRadius(dp(28));
        cardBg.setColor(0xECF7F9FC);
        cardBg.setStroke(dp(1), 0x80FFFFFF);
        card.setBackground(cardBg);

        LinearLayout topRow = new LinearLayout(ctx);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        AgentStatusOrbView orb = new AgentStatusOrbView(ctx);
        LinearLayout.LayoutParams orbLp = new LinearLayout.LayoutParams(dp(24), dp(24));
        orbLp.setMarginEnd(dp(10));
        topRow.addView(orb, orbLp);
        statusOrbView = orb;

        TextView tv = new TextView(ctx);
        tv.setText("AI 正在操作手机");
        tv.setTextColor(0xFF1A1D24);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setMaxLines(2);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        topRow.addView(tv, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        statusTextView = tv;

        card.addView(topRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout btnRow = new LinearLayout(ctx);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams btnRowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        btnRowLp.topMargin = dp(12);

        TextView takeoverBtn = makePillButton("接管", 0xFFE8F1FF, 0xFF1A6DFF, dp(40), dp(20));
        takeoverBtn.setOnClickListener(v -> {
            Listener l = listener;
            if (l != null) l.onUserTakeover();
        });
        LinearLayout.LayoutParams b1Lp = new LinearLayout.LayoutParams(0, dp(40), 1f);
        b1Lp.setMarginEnd(dp(10));
        btnRow.addView(takeoverBtn, b1Lp);

        TextView stopBtn = makePillButton("结束", 0xFFFFECEE, 0xFFD93025, dp(40), dp(20));
        stopBtn.setOnClickListener(v -> {
            Listener l = listener;
            if (l != null) l.onUserStop();
        });
        btnRow.addView(stopBtn, new LinearLayout.LayoutParams(0, dp(40), 1f));

        card.addView(btnRow, btnRowLp);
        return card;
    }

    private LinearLayout buildTakeoverPill() {
        LinearLayout pill = new LinearLayout(ctx);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPadding(dp(12), dp(8), dp(10), dp(8));
        pill.setElevation(dp(8));

        GradientDrawable pillBg = new GradientDrawable();
        pillBg.setShape(GradientDrawable.RECTANGLE);
        pillBg.setCornerRadius(dp(24));
        pillBg.setColor(0xF0F7F9FC);
        pillBg.setStroke(dp(1), 0x80FFFFFF);
        pill.setBackground(pillBg);

        View dot = new View(ctx);
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(0xFFFF9800);
        dot.setBackground(dotBg);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(8), dp(8));
        dotLp.setMarginEnd(dp(6));
        pill.addView(dot, dotLp);

        TextView label = new TextView(ctx);
        label.setText("已接管");
        label.setTextColor(0xFF3C4043);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        label.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        labelLp.setMarginEnd(dp(10));
        pill.addView(label, labelLp);

        TextView resumeBtn = makePillButton("继续", 0xFF1A6DFF, 0xFFFFFFFF, dp(32), dp(16));
        resumeBtn.setPadding(dp(14), 0, dp(14), 0);
        resumeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        resumeBtn.setOnClickListener(v -> {
            Listener l = listener;
            if (l != null) l.onUserResume();
        });
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(32));
        rLp.setMarginEnd(dp(6));
        pill.addView(resumeBtn, rLp);

        TextView stopBtn = makePillButton("结束", 0xFFFFECEE, 0xFFD93025, dp(32), dp(16));
        stopBtn.setPadding(dp(14), 0, dp(14), 0);
        stopBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        stopBtn.setOnClickListener(v -> {
            Listener l = listener;
            if (l != null) l.onUserStop();
        });
        pill.addView(stopBtn, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(32)));

        View.OnTouchListener dragListener = createPillDragListener();
        pill.setOnTouchListener(dragListener);
        label.setOnTouchListener(dragListener);
        return pill;
    }

    private View.OnTouchListener createPillDragListener() {
        final int touchSlop = Math.max(dp(6), ViewConfiguration.get(ctx).getScaledTouchSlop());
        return new View.OnTouchListener() {
            private float downRawX, downRawY;
            private int startX, startY;
            private boolean dragging = false;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (barRootView == null || barLp == null || wm == null || !showingTakeover) return false;
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downRawX = event.getRawX();
                        downRawY = event.getRawY();
                        startX = barLp.x;
                        startY = barLp.y;
                        dragging = false;
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        float dx = event.getRawX() - downRawX;
                        float dy = event.getRawY() - downRawY;
                        if (!dragging && (Math.abs(dx) > touchSlop || Math.abs(dy) > touchSlop)) {
                            dragging = true;
                        }
                        if (dragging) {
                            int[] sz = getScreenSize();
                            int w = barRootView.getWidth() > 0 ? barRootView.getWidth() : dp(200);
                            int h = barRootView.getHeight() > 0 ? barRootView.getHeight() : dp(48);
                            int nx = Math.max(0, Math.min(Math.round(startX + dx), Math.max(0, sz[0] - w)));
                            int ny = Math.max(dp(36), Math.min(Math.round(startY + dy), Math.max(dp(36), sz[1] - h - dp(24))));
                            barLp.x = nx;
                            barLp.y = ny;
                            savedPillX = nx;
                            savedPillY = ny;
                            try {
                                wm.updateViewLayout(barRootView, barLp);
                                updateBarBoundsOnMain();
                            } catch (Throwable ignore) {}
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        dragging = false;
                        return true;
                    default:
                        return false;
                }
            }
        };
    }

    private TextView makePillButton(String text, int bgColor, int textColor, int heightPx, int radiusPx) {
        TextView btn = new TextView(ctx);
        btn.setText(text);
        btn.setTextColor(textColor);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setGravity(Gravity.CENTER);
        btn.setMinHeight(heightPx);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(radiusPx);
        bg.setColor(bgColor);
        btn.setBackground(bg);
        btn.setClickable(true);
        return btn;
    }

    private void updateBarBoundsOnMain() {
        if (barRootView == null || barLp == null) {
            lastBarBounds = null;
            return;
        }
        barRootView.post(() -> {
            if (barRootView == null || (!showingActive && !showingTakeover)) {
                lastBarBounds = null;
                return;
            }
            int[] loc = new int[2];
            barRootView.getLocationOnScreen(loc);
            int w = barRootView.getWidth();
            int h = barRootView.getHeight();
            if (w > 0 && h > 0) {
                lastBarBounds = new Rect(loc[0], loc[1], loc[0] + w, loc[1] + h);
            }
        });
    }

    private void applyMiuiAndTrustedFlags(WindowManager.LayoutParams lp) {
        try {
            Field f = WindowManager.LayoutParams.class.getDeclaredField("miuiFlags");
            f.setAccessible(true);
            int cur = f.getInt(lp);
            f.setInt(lp, cur | 0x20 | 0x40);
        } catch (Throwable ignore) {}
        try {
            Method m = WindowManager.LayoutParams.class.getMethod("setTrustedOverlay");
            m.invoke(lp);
        } catch (Throwable ignore) {}
    }

    private void invokePagMethod(Object pv, String methodName) {
        if (pv == null) return;
        try { pv.getClass().getMethod(methodName).invoke(pv); } catch (Throwable ignore) {}
    }

    private int[] getScreenSize() {
        try {
            if (wm != null) {
                Rect b = wm.getMaximumWindowMetrics().getBounds();
                return new int[]{b.width(), b.height()};
            }
        } catch (Throwable ignore) {}
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        return new int[]{dm.widthPixels, dm.heightPixels};
    }

    private int dp(int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    private void runOnMain(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
        } else {
            mainHandler.post(r);
        }
    }

    private void runOnMainSync(Runnable r, long timeoutMs) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
            return;
        }
        CountDownLatch latch = new CountDownLatch(1);
        mainHandler.post(() -> {
            try { r.run(); } finally { latch.countDown(); }
        });
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class FallbackGlowMaskView extends View {
        private final Paint outerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint innerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final float density;

        FallbackGlowMaskView(Context context) {
            super(context);
            this.density = context.getResources().getDisplayMetrics().density;
            outerPaint.setStyle(Paint.Style.STROKE);
            innerPaint.setStyle(Paint.Style.STROKE);
            setClickable(false);
            setFocusable(false);
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            if (w <= 0 || h <= 0) return;
            Shader sweep = new SweepGradient(
                    w / 2f, h / 2f,
                    new int[]{0x9929C8FF, 0x995B7CFF, 0x99B55CFF, 0x9929C8FF},
                    new float[]{0f, 0.35f, 0.7f, 1f}
            );
            Shader linear = new LinearGradient(
                    0, 0, w, h,
                    new int[]{0xD936D1FF, 0xD96C7BFF, 0xD9B55CFF},
                    null,
                    Shader.TileMode.CLAMP
            );
            outerPaint.setShader(sweep);
            outerPaint.setStrokeWidth(14f * density);
            innerPaint.setShader(linear);
            innerPaint.setStrokeWidth(4f * density);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            float corner = 32f * density;
            float padOuter = 7f * density;
            rect.set(padOuter, padOuter, w - padOuter, h - padOuter);
            canvas.drawRoundRect(rect, corner, corner, outerPaint);
            float padInner = 2f * density;
            rect.set(padInner, padInner, w - padInner, h - padInner);
            canvas.drawRoundRect(rect, corner, corner, innerPaint);
        }
    }
}
