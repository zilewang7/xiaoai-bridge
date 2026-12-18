package com.dsh.xaibridge.hook;

import android.content.Context;
import android.os.PowerManager;

import org.json.JSONObject;

import java.security.SecureRandom;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 单一同步状态机管理 AI 操作会话生命周期：
 *   IDLE -> ACTIVE <-> USER_TAKEN_OVER -> USER_ENDED -> IDLE
 * 统一协调悬浮窗（AiOverlayController）、Partial WakeLock 亮屏保活、TTL 看门狗、长轮询等待与 409 门控。
 */
public class AiSessionManager implements AiOverlayController.Listener {

    public static final String DEFAULT_STATUS = "AI 正在操作手机";
    public static final long DEFAULT_TTL_MS = 120_000L;
    public static final long MIN_TTL_MS = 5_000L;
    public static final long MAX_TTL_MS = 1_800_000L;
    public static final long MAX_WAIT_CHANGE_MS = 30_000L;
    private static final long WAKELOCK_SAFETY_BUFFER_MS = 15_000L;
    private static final String WAKELOCK_TAG = "xaibridge:ai_session";

    public enum State {
        IDLE("idle"),
        ACTIVE("active"),
        USER_TAKEN_OVER("user_taken_over"),
        USER_ENDED("user_ended");

        public final String wireName;

        State(String wireName) {
            this.wireName = wireName;
        }
    }

    public static final class SessionInterruptedException extends RuntimeException {
        public final String errorCode;

        public SessionInterruptedException(String errorCode) {
            super("AI session interrupted by user (" + errorCode + ")");
            this.errorCode = errorCode;
        }
    }

    public static final class SessionSnapshot {
        public final String sessionId;
        public final State state;
        public final long seq;
        public final String status;
        public final String reason;
        public final boolean keepAwake;
        public final String overlayMode;
        public final long startedAtMs;
        public final long updatedAtMs;
        public final long expiresAtMs;
        public final long ttlMs;

        public SessionSnapshot(
                String sessionId, State state, long seq, String status, String reason,
                boolean keepAwake, String overlayMode,
                long startedAtMs, long updatedAtMs, long expiresAtMs, long ttlMs
        ) {
            this.sessionId = sessionId;
            this.state = state;
            this.seq = seq;
            this.status = status;
            this.reason = reason;
            this.keepAwake = keepAwake;
            this.overlayMode = overlayMode;
            this.startedAtMs = startedAtMs;
            this.updatedAtMs = updatedAtMs;
            this.expiresAtMs = expiresAtMs;
            this.ttlMs = ttlMs;
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("session_id", sessionId);
                o.put("state", state.wireName);
                o.put("seq", seq);
                o.put("status", status);
                o.put("reason", reason);
                o.put("keep_awake", keepAwake);
                o.put("overlay_mode", overlayMode);
                o.put("started_at_ms", startedAtMs);
                o.put("updated_at_ms", updatedAtMs);
                o.put("expires_at_ms", expiresAtMs);
                o.put("ttl_ms", ttlMs);
            } catch (Throwable ignore) {}
            return o;
        }
    }

    public static final class UpdateResult {
        public final boolean ok;
        public final String errorCode;
        public final SessionSnapshot snapshot;

        public UpdateResult(boolean ok, String errorCode, SessionSnapshot snapshot) {
            this.ok = ok;
            this.errorCode = errorCode;
            this.snapshot = snapshot;
        }
    }

    private final Context ctx;
    private final AiOverlayController overlay;
    private final Object stateLock = new Object();
    private final Object wakeLockMutex = new Object();
    private final SecureRandom random = new SecureRandom();
    private final ScheduledExecutorService watchdogExecutor;

    private PowerManager.WakeLock wakeLock;
    private ScheduledFuture<?> watchdogFuture;

    // Guarded by stateLock
    private String sessionId = "";
    private State state = State.IDLE;
    private long seq = 0L;
    private String status = "";
    private String reason = "";
    private boolean keepAwake = false;
    private String overlayMode = AiOverlayController.MODE_NONE;
    private long startedAtMs = 0L;
    private long updatedAtMs = 0L;
    private long expiresAtMs = 0L;
    private long ttlMs = DEFAULT_TTL_MS;

    public AiSessionManager(Context ctx, AiOverlayController overlay) {
        this.ctx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        this.overlay = overlay;
        this.overlay.setListener(this);
        this.watchdogExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "xaibridge-session-watchdog");
            t.setDaemon(true);
            return t;
        });
    }

    public AiOverlayController getOverlayController() {
        return overlay;
    }

    public SessionSnapshot snapshot() {
        synchronized (stateLock) {
            return buildSnapshotLocked();
        }
    }

    public SessionSnapshot begin(String statusText, long requestedTtlMs, boolean keepAwakeFlag) {
        String safeStatus = (statusText == null || statusText.trim().isEmpty())
                ? DEFAULT_STATUS : statusText.trim();
        long clampedTtl = clampTtl(requestedTtlMs > 0 ? requestedTtlMs : DEFAULT_TTL_MS);
        long now = System.currentTimeMillis();
        String newSessionId = generateSessionId();

        synchronized (stateLock) {
            this.sessionId = newSessionId;
            this.state = State.ACTIVE;
            this.status = safeStatus;
            this.reason = "client_begin";
            this.keepAwake = keepAwakeFlag;
            this.startedAtMs = now;
            this.updatedAtMs = now;
            this.ttlMs = clampedTtl;
            this.expiresAtMs = now + clampedTtl;
            this.seq++;
            stateLock.notifyAll();
        }

        // Perform UI, WakeLock, and watchdog setup outside stateLock to prevent deadlocks
        String actualMode = overlay.showActive(safeStatus, keepAwakeFlag);
        if (keepAwakeFlag) {
            acquireOrRefreshWakeLock(clampedTtl + WAKELOCK_SAFETY_BUFFER_MS);
        } else {
            releaseWakeLock();
        }
        startWatchdog();

        synchronized (stateLock) {
            if (newSessionId.equals(this.sessionId) && this.state == State.ACTIVE) {
                this.overlayMode = actualMode != null ? actualMode : AiOverlayController.MODE_NONE;
            }
            return buildSnapshotLocked();
        }
    }

    public UpdateResult updateStatus(String reqSessionId, String newStatus, Long extendTtlMs) {
        boolean shouldRefreshWakeLock = false;
        long wakeLockDurationMs = 0L;
        String textToApply = null;
        SessionSnapshot snap;

        synchronized (stateLock) {
            if (state == State.USER_TAKEN_OVER) {
                return new UpdateResult(false, "USER_TAKEN_OVER", buildSnapshotLocked());
            }
            if (state == State.USER_ENDED) {
                return new UpdateResult(false, "USER_ENDED", buildSnapshotLocked());
            }
            if (state != State.ACTIVE) {
                return new UpdateResult(false, "NO_ACTIVE_SESSION", buildSnapshotLocked());
            }
            if (reqSessionId != null && !reqSessionId.isEmpty() && !reqSessionId.equals(this.sessionId)) {
                return new UpdateResult(false, "NO_ACTIVE_SESSION", buildSnapshotLocked());
            }

            long now = System.currentTimeMillis();
            if (newStatus != null && !newStatus.trim().isEmpty()) {
                this.status = newStatus.trim();
                textToApply = this.status;
            }
            if (extendTtlMs != null && extendTtlMs > 0) {
                this.ttlMs = clampTtl(extendTtlMs);
            }
            this.updatedAtMs = now;
            this.expiresAtMs = now + this.ttlMs;
            this.reason = "client_status";
            this.seq++;
            shouldRefreshWakeLock = this.keepAwake;
            wakeLockDurationMs = this.ttlMs + WAKELOCK_SAFETY_BUFFER_MS;
            stateLock.notifyAll();
            snap = buildSnapshotLocked();
        }

        if (textToApply != null) {
            overlay.updateStatusText(textToApply);
        }
        if (shouldRefreshWakeLock) {
            acquireOrRefreshWakeLock(wakeLockDurationMs);
        }
        return new UpdateResult(true, null, snap);
    }

    public void touchHeartbeat() {
        boolean shouldRefreshWakeLock = false;
        long wakeLockDurationMs = 0L;
        synchronized (stateLock) {
            if (state != State.ACTIVE) return;
            long now = System.currentTimeMillis();
            this.expiresAtMs = now + this.ttlMs;
            this.updatedAtMs = now;
            shouldRefreshWakeLock = this.keepAwake;
            wakeLockDurationMs = this.ttlMs + WAKELOCK_SAFETY_BUFFER_MS;
        }
        if (shouldRefreshWakeLock) {
            acquireOrRefreshWakeLock(wakeLockDurationMs);
        }
    }

    public SessionSnapshot waitState(long sinceSeq, long waitChangeMs) {
        long clampedWait = Math.max(0L, Math.min(waitChangeMs, MAX_WAIT_CHANGE_MS));
        long deadline = System.currentTimeMillis() + clampedWait;
        synchronized (stateLock) {
            while (clampedWait > 0 && this.seq <= sinceSeq) {
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) break;
                try {
                    stateLock.wait(remain);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            return buildSnapshotLocked();
        }
    }

    public SessionSnapshot end(String reqSessionId, String endReason) {
        String safeReason = (endReason == null || endReason.trim().isEmpty())
                ? "client_end" : endReason.trim();
        boolean shouldDismiss = false;
        SessionSnapshot snap;

        synchronized (stateLock) {
            if (reqSessionId != null && !reqSessionId.isEmpty()
                    && !this.sessionId.isEmpty() && !reqSessionId.equals(this.sessionId)) {
                return buildSnapshotLocked();
            }
            long now = System.currentTimeMillis();
            this.state = State.IDLE;
            this.status = "";
            this.reason = safeReason;
            this.keepAwake = false;
            this.overlayMode = AiOverlayController.MODE_NONE;
            this.updatedAtMs = now;
            this.expiresAtMs = 0L;
            this.seq++;
            shouldDismiss = true;
            stateLock.notifyAll();
            snap = buildSnapshotLocked();
        }

        if (shouldDismiss) {
            stopWatchdog();
            releaseWakeLock();
            overlay.dismiss();
        }
        return snap;
    }

    /**
     * 检查是否允许执行设备写操作。
     * 返回 null 表示允许（ACTIVE 时顺带续期心跳）；否则返回 409 错误码（USER_TAKEN_OVER 或 USER_ENDED）。
     */
    public void notifyAction(String kind) {
        if (overlay != null) {
            overlay.notifyAction(kind);
        }
    }

    public String checkMutationAllowed() {
        boolean shouldRefreshWakeLock = false;
        long wakeLockDurationMs = 0L;
        synchronized (stateLock) {
            if (state == State.USER_TAKEN_OVER) return "USER_TAKEN_OVER";
            if (state == State.USER_ENDED) return "USER_ENDED";
            if (state == State.ACTIVE) {
                long now = System.currentTimeMillis();
                this.expiresAtMs = now + this.ttlMs;
                this.updatedAtMs = now;
                shouldRefreshWakeLock = this.keepAwake;
                wakeLockDurationMs = this.ttlMs + WAKELOCK_SAFETY_BUFFER_MS;
            }
        }
        if (shouldRefreshWakeLock) {
            acquireOrRefreshWakeLock(wakeLockDurationMs);
        }
        return null;
    }

    @Override
    public void onUserTakeover() {
        boolean transitioned = false;
        synchronized (stateLock) {
            if (state == State.ACTIVE) {
                state = State.USER_TAKEN_OVER;
                reason = "user_takeover";
                updatedAtMs = System.currentTimeMillis();
                seq++;
                transitioned = true;
                stateLock.notifyAll();
            }
        }
        if (transitioned) {
            overlay.showTakeoverPill();
        }
    }

    @Override
    public void onUserResume() {
        boolean transitioned = false;
        String currentStatus = DEFAULT_STATUS;
        boolean currentKeepAwake = false;
        long wakeLockDurationMs = 0L;
        synchronized (stateLock) {
            if (state == State.USER_TAKEN_OVER) {
                long now = System.currentTimeMillis();
                state = State.ACTIVE;
                reason = "user_resume";
                updatedAtMs = now;
                expiresAtMs = now + ttlMs;
                seq++;
                currentStatus = (status == null || status.isEmpty()) ? DEFAULT_STATUS : status;
                currentKeepAwake = keepAwake;
                wakeLockDurationMs = ttlMs + WAKELOCK_SAFETY_BUFFER_MS;
                transitioned = true;
                stateLock.notifyAll();
            }
        }
        if (transitioned) {
            overlay.resumeActive(currentStatus, currentKeepAwake);
            if (currentKeepAwake) {
                acquireOrRefreshWakeLock(wakeLockDurationMs);
            }
        }
    }

    @Override
    public void onUserStop() {
        boolean transitioned = false;
        synchronized (stateLock) {
            if (state == State.ACTIVE || state == State.USER_TAKEN_OVER) {
                state = State.USER_ENDED;
                reason = "user_stop";
                overlayMode = AiOverlayController.MODE_NONE;
                keepAwake = false;
                updatedAtMs = System.currentTimeMillis();
                expiresAtMs = 0L;
                seq++;
                transitioned = true;
                stateLock.notifyAll();
            }
        }
        if (transitioned) {
            stopWatchdog();
            releaseWakeLock();
            overlay.dismiss();
        }
    }

    private void checkWatchdogTick() {
        boolean expired = false;
        synchronized (stateLock) {
            if ((state == State.ACTIVE || state == State.USER_TAKEN_OVER)
                    && expiresAtMs > 0L
                    && System.currentTimeMillis() >= expiresAtMs) {
                state = State.IDLE;
                status = "";
                reason = "ttl_expired";
                keepAwake = false;
                overlayMode = AiOverlayController.MODE_NONE;
                updatedAtMs = System.currentTimeMillis();
                expiresAtMs = 0L;
                seq++;
                expired = true;
                stateLock.notifyAll();
            }
        }
        if (expired) {
            stopWatchdog();
            releaseWakeLock();
            overlay.dismiss();
        }
    }

    private void startWatchdog() {
        synchronized (wakeLockMutex) {
            if (watchdogFuture != null && !watchdogFuture.isCancelled()) {
                return;
            }
            watchdogFuture = watchdogExecutor.scheduleAtFixedRate(() -> {
                try {
                    checkWatchdogTick();
                } catch (Throwable ignore) {}
            }, 1000L, 1000L, TimeUnit.MILLISECONDS);
        }
    }

    private void stopWatchdog() {
        synchronized (wakeLockMutex) {
            if (watchdogFuture != null) {
                watchdogFuture.cancel(false);
                watchdogFuture = null;
            }
        }
    }

    private void acquireOrRefreshWakeLock(long timeoutMs) {
        synchronized (wakeLockMutex) {
            try {
                PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
                if (pm == null) return;
                if (wakeLock == null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG);
                    wakeLock.setReferenceCounted(false);
                }
                wakeLock.acquire(Math.max(10_000L, timeoutMs));
            } catch (Throwable ignore) {}
        }
    }

    private void releaseWakeLock() {
        synchronized (wakeLockMutex) {
            try {
                if (wakeLock != null && wakeLock.isHeld()) {
                    wakeLock.release();
                }
            } catch (Throwable ignore) {}
        }
    }

    private SessionSnapshot buildSnapshotLocked() {
        return new SessionSnapshot(
                sessionId, state, seq, status, reason,
                keepAwake, overlayMode,
                startedAtMs, updatedAtMs, expiresAtMs, ttlMs
        );
    }

    private long clampTtl(long ms) {
        return Math.max(MIN_TTL_MS, Math.min(ms, MAX_TTL_MS));
    }

    private String generateSessionId() {
        byte[] b = new byte[4];
        random.nextBytes(b);
        return String.format("s_%02x%02x%02x%02x", b[0] & 0xff, b[1] & 0xff, b[2] & 0xff, b[3] & 0xff);
    }
}
