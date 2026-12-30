package com.y700.pilot;

import android.os.IBinder;
import android.os.SystemClock;

import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;

/**
 * SurfaceFlinger 跨崩溃/重启硬隔离守卫（完整保留 old y700-desk 第 21 条机制）：
 *  1) SF Binder linkToDeath + 定期比对实例；死亡或更换时仅通知各图层持有者「本地释放句柄」，
 *     绝不向旧 SurfaceControl 发任何 Transaction.apply（连 hide 都不发），冷却后在 SF 上重建。
 *  2) 图层异常熔断：5s 内失败 3 次或遇 DeadObjectException/RemoteException/OutOfResourcesException，
 *     立即熔断 8s 并触发本地清理；熔断期间按键路由照常工作。
 *  3) 图层字段只在其所属单一执行器线程读写：SF 守卫状态只在 overlay 执行器线程修改；
 *     Binder 死亡回调线程只投递清理任务到 overlay 执行器，不直接跨线程改图层对象。
 */
final class LayerGuard {
    interface Owner {
        /** 在 overlay 执行器线程回调；持有者如需切换线程请自行投递到自己的执行器。 */
        void onSfInvalidated(String reason);
    }

    private static final long SF_DEATH_COOLDOWN_MS = 2600L;
    private static final long CIRCUIT_OPEN_MS = 8000L;
    private static final long ERROR_WINDOW_MS = 5000L;

    private static volatile ScheduledExecutorService exec;
    private static final List<Owner> owners = new CopyOnWriteArrayList<>();

    private static volatile IBinder sfBinder;
    private static boolean sfEverBound;
    private static boolean sfDeathLinked;
    private static long lastAcquireAttemptMs;
    private static volatile long blockedUntilMs;

    // 以下错误窗口计数只在 overlay 执行器线程访问
    private static int errCount;
    private static long errWindowStartMs;

    private LayerGuard() {}

    static void init(ScheduledExecutorService overlayExecutor) {
        exec = overlayExecutor;
    }

    static void addOwner(Owner owner) {
        if (owner != null && !owners.contains(owner)) owners.add(owner);
    }

    static void removeOwner(Owner owner) {
        owners.remove(owner);
    }

    private static final IBinder.DeathRecipient SF_DEATH_REC = new IBinder.DeathRecipient() {
        @Override public void binderDied() {
            // Binder 回调线程：只投递清理任务到 overlay 执行器
            postToOverlay(() -> handleBinderDied());
        }
    };

    private static void handleBinderDied() {
        sfDeathLinked = false;
        sfBinder = null;
        blockedUntilMs = SystemClock.uptimeMillis() + SF_DEATH_COOLDOWN_MS;
        invalidateAll("sf_binder_died");
        PilotDaemon.log("SurfaceFlinger binder died -> drop all layer handles locally (no old tx), cooldown 2.6s");
    }

    private static void postToOverlay(Runnable r) {
        ScheduledExecutorService e = exec;
        if (e != null && !e.isShutdown()) {
            try { e.execute(r); } catch (Throwable ignored) { }
        }
    }

    /** 只能在 overlay 执行器线程调用：同步 SF Binder、注册死亡监听、检测实例更换。 */
    static void syncBinderOnExecutor() {
        IBinder cur = null;
        try {
            Class<?> smCls = Class.forName("android.os.ServiceManager");
            Method m = smCls.getMethod("getService", String.class);
            cur = (IBinder) m.invoke(null, "SurfaceFlinger");
        } catch (Throwable ignored) { }
        long now = SystemClock.uptimeMillis();
        if (cur != null && cur == sfBinder && cur.isBinderAlive() && sfDeathLinked) return;
        if (cur != sfBinder) {
            if (sfBinder != null || sfEverBound) {
                // binder 更换（SF 已重启）：旧图层句柄立刻作废，绝不再发往新 SF
                invalidateAll("sf_binder_changed");
                blockedUntilMs = Math.max(blockedUntilMs, now + 1500L);
            }
            sfBinder = cur;
        }
        sfEverBound = true;
        sfDeathLinked = false;
        if (cur != null && cur.isBinderAlive()) {
            try {
                cur.linkToDeath(SF_DEATH_REC, 0);
                sfDeathLinked = true;
            } catch (Throwable t) {
                sfBinder = null;
            }
        }
        if (cur != null && now - lastAcquireAttemptMs > 1000L) lastAcquireAttemptMs = now;
    }

    /** 快速无锁检查（可被鼠标引擎高频调用）：冷却期/熔断期/无活 Binder 时一律不允许触碰图层。 */
    static boolean isSafe() {
        long now = SystemClock.uptimeMillis();
        if (now < blockedUntilMs) return false;
        IBinder b = sfBinder;
        return b != null && b.isBinderAlive();
    }

    /** 图层绘制或事务失败时调用（任意线程）：投递到 overlay 线程累计错误并决定是否熔断。 */
    static void noteFailure(String where, Throwable t) {
        Throwable leaf = t == null ? null : rootCause(t);
        String leafStr = leaf == null ? "unknown" : leaf.toString();
        boolean fatal = false;
        Throwable walk = t;
        while (walk != null) {
            String cn = walk.getClass().getName();
            if (cn.contains("DeadObjectException") || cn.contains("RemoteException") || cn.contains("OutOfResourcesException")) {
                fatal = true;
                break;
            }
            walk = walk.getCause();
        }
        final boolean isFatal = fatal;
        postToOverlay(() -> handleFailureOnExecutor(where, leafStr, isFatal));
    }

    private static void handleFailureOnExecutor(String where, String leaf, boolean fatal) {
        long now = SystemClock.uptimeMillis();
        if (now - errWindowStartMs > ERROR_WINDOW_MS) {
            errWindowStartMs = now;
            errCount = 0;
        }
        errCount++;
        if (fatal || errCount >= 3) {
            blockedUntilMs = now + CIRCUIT_OPEN_MS;
            errCount = 0;
            errWindowStartMs = now + CIRCUIT_OPEN_MS;
            invalidateAll("circuit_breaker:" + where);
            PilotDaemon.log("layer circuit breaker OPEN 8s reason=" + where + " err=" + leaf);
        } else {
            PilotDaemon.log("layer err (" + errCount + ") at " + where + ": " + leaf);
        }
    }

    private static void invalidateAll(String reason) {
        for (Owner o : owners) {
            try { o.onSfInvalidated(reason); } catch (Throwable ignored) { }
        }
    }

    private static Throwable rootCause(Throwable t) {
        Throwable c = t;
        while (c != null && c.getCause() != null) c = c.getCause();
        return c;
    }
}