package com.y700.pilot;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.RectF;
import android.view.Surface;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 右上角模式角标（SurfaceControl 顶层图层，纯几何 Path 绘制，绝不 drawText）。
 *
 *  - 位置 = 目标屏（targetDisplayId）右上角，角标在哪块屏，方向/OK/返回就作用在哪块屏；
 *  - 两种图标：原生遥控（白线遥控器）/ 鼠标模式（白遥控 + 白箭头蓝描边组合图标）；
 *  - 透明度用 Transaction.setAlpha 热调节，不重绘位图；缩放变化才重建图层重绘；
 *  - 所有图层字段只在 overlay 单线程执行器读写；SF 死亡/熔断由 LayerGuard 通知后仅本地释放句柄。
 */
final class OverlayController implements LayerGuard.Owner {
    private static final int BASE_BADGE_PX = 112;
    private static final int LAYER_Z = 2000000;
    private static final int LAYER_Z_PALETTE = 3000000;
    private static final int LAYER_Z_TOAST = 3000001;
    private static final long TOAST_SHOW_MS = 1500L;

    private static final class BadgeLayer {
        Object sc;
        Surface surface;
        int px = -1;
        boolean drawn;
        boolean mouseMode;
        boolean shown;
        int lastStack = Integer.MIN_VALUE;
        float lastX = Float.NaN, lastY = Float.NaN, lastAlpha = Float.NaN;
    }

    /** 布局盘 / toast 通用 HUD 图层状态（所有字段只在 overlay 单线程执行器读写）。 */
    private static final class HudLayer {
        Object sc;
        Surface surface;
        int bufW = -1, bufH = -1;
        boolean shown;
        boolean drawn;
        int disp = -999;
        int drawnKey = Integer.MIN_VALUE;
        int lastStack = Integer.MIN_VALUE;
        float lastX = Float.NaN, lastY = Float.NaN;
    }

    private final ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "pilot-overlay");
        t.setDaemon(true);
        return t;
    });

    private final BadgeLayer badge = new BadgeLayer();
    private final HudLayer paletteLayer = new HudLayer();
    private final HudLayer toastLayer = new HudLayer();
    private boolean paletteWant = false;
    private int paletteDisp = -1, paletteSel = -1, paletteCur = -1;
    private boolean toastWant = false;
    private int toastDisp = -1, toastZone = -1;
    private long toastGen = 0L;
    private volatile boolean started = false;

    void start() {
        if (started) return;
        started = true;
        LayerGuard.init(exec);
        LayerGuard.addOwner(this);
        exec.scheduleWithFixedDelay(() -> {
            try {
                tick();
            } catch (Throwable t) {
                try { dropLocal("tick_throw"); } catch (Throwable ignored) { }
                LayerGuard.noteFailure("badge tick", t);
            }
        }, 300L, 250L, TimeUnit.MILLISECONDS);
    }

    private void tick() {
        LayerGuard.syncBinderOnExecutor();
        try {
            if (paletteWant) renderPaletteOnExecutor();
        } catch (Throwable t) {
            LayerGuard.noteFailure("palette tick", t);
        }
        try {
            if (toastWant) renderToastOnExecutor();
        } catch (Throwable t) {
            LayerGuard.noteFailure("toast tick", t);
        }
        PilotConfig cfg = PilotDaemon.getConfig();
        int target = PilotDaemon.resolveTargetDisplayId();
        boolean want = cfg.badgeEnabled
                && ("always".equals(cfg.badgeVisibility) || PilotDaemon.remoteActive);
        if (!want) {
            hideBadgeOnExecutor();
            return;
        }
        if (!LayerGuard.isSafe()) return;
        boolean mouseMode = PilotDaemon.isPointerModeOnDisplay(target);
        float alpha = clamp(cfg.badgeOpacity, 0.2f, 1.0f);
        float scale = clamp(cfg.badgeScale, 0.7f, 1.5f);
        try {
            showBadgeOnExecutor(target, mouseMode, alpha, scale);
        } catch (Throwable t) {
            dropLocal("badge_tick_err");
            LayerGuard.noteFailure("badge tick disp=" + target, t);
        }
    }

    // ==================== 外接屏布局盘 / toast HUD ====================

    void showLayoutPalette(int displayId, int selected, int current) {
        postToExec(() -> {
            paletteWant = true;
            paletteDisp = displayId;
            paletteSel = selected;
            paletteCur = current;
            try {
                renderPaletteOnExecutor();
            } catch (Throwable t) {
                LayerGuard.noteFailure("palette show", t);
            }
        });
    }

    void hideLayoutPalette() {
        postToExec(() -> {
            paletteWant = false;
            hideHudOnExecutor(paletteLayer, "hidePalette");
        });
    }

    void showLayoutToast(int displayId, int zone) {
        postToExec(() -> {
            toastWant = true;
            toastDisp = displayId;
            toastZone = zone;
            final long gen = ++toastGen;
            try {
                renderToastOnExecutor();
            } catch (Throwable t) {
                LayerGuard.noteFailure("toast show", t);
            }
            try {
                exec.schedule(() -> {
                    if (gen != toastGen) return;
                    toastWant = false;
                    hideHudOnExecutor(toastLayer, "hideToast");
                }, TOAST_SHOW_MS, TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) { }
        });
    }

    private void postToExec(Runnable r) {
        if (!started) return;
        try {
            if (!exec.isShutdown()) exec.execute(r);
        } catch (Throwable ignored) { }
    }

    private void renderPaletteOnExecutor() {
        if (!paletteWant || !LayerGuard.isSafe()) return;
        int disp = paletteDisp;
        int[] wd = PilotDaemon.getRealDisplaySizeDensity(disp);
        int dispW = wd[0], dispH = wd[1];
        if (dispW <= 0 || dispH <= 0) return;
        int[] sz = LayoutRenderer.paletteLayerSize(dispW);
        int bw = sz[0], bh = sz[1];
        ensureHudLayer(paletteLayer, "y700_pilot_layout_palette", bw, bh);
        if (paletteLayer.sc == null || paletteLayer.surface == null) return;

        int key = (disp * 31 + paletteSel) * 31 + paletteCur;
        if (!paletteLayer.shown || !paletteLayer.drawn
                || paletteLayer.drawnKey != key || paletteLayer.disp != disp) {
            if (!drawPaletteBitmap(paletteLayer, paletteSel, paletteCur)) return;
            paletteLayer.drawn = true;
            paletteLayer.drawnKey = key;
            paletteLayer.disp = disp;
        }
        float x = (dispW - bw) / 2f;
        float y = (dispH - bh) / 2f;
        int stack = PilotDaemon.getLayerStack(disp);
        if (paletteLayer.shown && paletteLayer.lastStack == stack
                && Math.abs(paletteLayer.lastX - x) < 0.5f
                && Math.abs(paletteLayer.lastY - y) < 0.5f) {
            return;
        }
        showHudOnExecutor(paletteLayer, "showPalette", stack, x, y, LAYER_Z_PALETTE);
    }

    private void renderToastOnExecutor() {
        if (!toastWant || !LayerGuard.isSafe()) return;
        int disp = toastDisp;
        int[] wd = PilotDaemon.getRealDisplaySizeDensity(disp);
        int dispW = wd[0], dispH = wd[1];
        if (dispW <= 0 || dispH <= 0) return;
        int[] sz = LayoutRenderer.toastLayerSize(dispW, toastZone);
        int bw = sz[0], bh = sz[1];
        ensureHudLayer(toastLayer, "y700_pilot_layout_toast", bw, bh);
        if (toastLayer.sc == null || toastLayer.surface == null) return;

        int key = disp * 37 + (toastZone + 1);
        if (!toastLayer.shown || !toastLayer.drawn
                || toastLayer.drawnKey != key || toastLayer.disp != disp) {
            if (!drawToastBitmap(toastLayer, toastZone)) return;
            toastLayer.drawn = true;
            toastLayer.drawnKey = key;
            toastLayer.disp = disp;
        }
        float s = LayoutRenderer.scaleForDisplayWidth(dispW);
        int bottomInset = Math.max(30, Math.round(dispH * 61f / 1440f));
        float x = (dispW - bw) / 2f;
        float y = dispH - bottomInset - 16f * s - bh;
        int stack = PilotDaemon.getLayerStack(disp);
        if (toastLayer.shown && toastLayer.lastStack == stack
                && Math.abs(toastLayer.lastX - x) < 0.5f
                && Math.abs(toastLayer.lastY - y) < 0.5f) {
            return;
        }
        showHudOnExecutor(toastLayer, "showToast", stack, x, y, LAYER_Z_TOAST);
    }

    private void ensureHudLayer(HudLayer layer, String name, int bw, int bh) {
        if (layer.sc != null && layer.surface != null && layer.bufW == bw && layer.bufH == bh) return;
        dropHudLocal(layer);
        try {
            Class<?> bCls = Class.forName("android.view.SurfaceControl$Builder");
            Object builder = bCls.getConstructor().newInstance();
            bCls.getMethod("setName", String.class).invoke(builder, name);
            bCls.getMethod("setBufferSize", int.class, int.class).invoke(builder, bw, bh);
            bCls.getMethod("setFormat", int.class).invoke(builder, PixelFormat.RGBA_8888);
            bCls.getMethod("setOpaque", boolean.class).invoke(builder, false);
            Object sc = bCls.getMethod("build").invoke(builder);
            Constructor<Surface> scC = Surface.class.getConstructor(surfaceControlClass());
            scC.setAccessible(true);
            Surface s = scC.newInstance(sc);
            layer.sc = sc;
            layer.surface = s;
            layer.bufW = bw;
            layer.bufH = bh;
            layer.shown = false;
            layer.drawn = false;
            layer.disp = -999;
            layer.drawnKey = Integer.MIN_VALUE;
            layer.lastStack = Integer.MIN_VALUE;
            layer.lastX = Float.NaN;
            layer.lastY = Float.NaN;
        } catch (Throwable t) {
            dropHudLocal(layer);
            LayerGuard.noteFailure("ensureHudLayer:" + name, t);
        }
    }

    private void showHudOnExecutor(HudLayer layer, String where, int stack, float x, float y, int z) {
        try {
            Object tx = newTransaction();
            Class<?> txCls = tx.getClass();
            Class<?> scCls = surfaceControlClass();
            txCls.getMethod("setLayerStack", scCls, int.class).invoke(tx, layer.sc, stack);
            txCls.getMethod("setPosition", scCls, float.class, float.class).invoke(tx, layer.sc, x, y);
            txCls.getMethod("setLayer", scCls, int.class).invoke(tx, layer.sc, z);
            try {
                txCls.getMethod("setTrustedOverlay", scCls, boolean.class).invoke(tx, layer.sc, true);
            } catch (NoSuchMethodException ignored) { }
            txCls.getMethod("show", scCls).invoke(tx, layer.sc);
            txCls.getMethod("apply").invoke(tx);
            layer.shown = true;
            layer.lastStack = stack;
            layer.lastX = x;
            layer.lastY = y;
        } catch (Throwable t) {
            layer.shown = false;
            LayerGuard.noteFailure(where, t);
        }
    }

    private void hideHudOnExecutor(HudLayer layer, String where) {
        if (layer.sc == null || !layer.shown) {
            layer.shown = false;
            layer.drawn = false;
            return;
        }
        if (LayerGuard.isSafe()) {
            try {
                Object tx = newTransaction();
                tx.getClass().getMethod("hide", surfaceControlClass()).invoke(tx, layer.sc);
                tx.getClass().getMethod("apply").invoke(tx);
            } catch (Throwable t) {
                LayerGuard.noteFailure(where, t);
            }
        }
        layer.shown = false;
        layer.drawn = false;
    }

    private boolean drawPaletteBitmap(HudLayer layer, int selected, int current) {
        Throwable lastErr = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                if (!LayerGuard.isSafe()) return false;
                Canvas c = layer.surface.lockCanvas(null);
                if (c == null) {
                    try { Thread.sleep(25); } catch (Throwable ignored) { }
                    continue;
                }
                LayoutRenderer.drawPalette(c, layer.bufW, layer.bufH, selected, current);
                layer.surface.unlockCanvasAndPost(c);
                return true;
            } catch (Throwable t) {
                lastErr = t;
                try { Thread.sleep(25); } catch (Throwable ignored) { }
            }
        }
        if (lastErr != null) LayerGuard.noteFailure("drawPaletteBitmap", lastErr);
        else LayerGuard.noteFailure("drawPaletteBitmap lockCanvas null", new IllegalStateException("lockCanvas null"));
        return false;
    }

    private boolean drawToastBitmap(HudLayer layer, int zone) {
        Throwable lastErr = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                if (!LayerGuard.isSafe()) return false;
                Canvas c = layer.surface.lockCanvas(null);
                if (c == null) {
                    try { Thread.sleep(25); } catch (Throwable ignored) { }
                    continue;
                }
                LayoutRenderer.drawToast(c, layer.bufW, layer.bufH, zone);
                layer.surface.unlockCanvasAndPost(c);
                return true;
            } catch (Throwable t) {
                lastErr = t;
                try { Thread.sleep(25); } catch (Throwable ignored) { }
            }
        }
        if (lastErr != null) LayerGuard.noteFailure("drawToastBitmap", lastErr);
        else LayerGuard.noteFailure("drawToastBitmap lockCanvas null", new IllegalStateException("lockCanvas null"));
        return false;
    }

    /** 仅本地释放 HUD 图层句柄，绝不向旧 SurfaceControl 发事务。 */
    private void dropHudLocal(HudLayer layer) {
        layer.shown = false;
        layer.drawn = false;
        layer.sc = null;
        if (layer.surface != null) {
            try { layer.surface.release(); } catch (Throwable ignored) { }
            layer.surface = null;
        }
        layer.bufW = layer.bufH = -1;
        layer.disp = -999;
        layer.drawnKey = Integer.MIN_VALUE;
        layer.lastStack = Integer.MIN_VALUE;
        layer.lastX = Float.NaN;
        layer.lastY = Float.NaN;
    }

    private void showBadgeOnExecutor(int displayId, boolean mouseMode, float alpha, float scale) throws Exception {
        int px = Math.max(48, Math.round(BASE_BADGE_PX * scale));
        if (badge.px != px) {
            dropLocal("badge_scale_changed");
            badge.px = px;
        }
        if (badge.sc == null || badge.surface == null) {
            createLayer(px);
        }
        if (!badge.drawn || badge.mouseMode != mouseMode) {
            if (!drawBadgeBitmap(badge.surface, mouseMode, px)) return;
            badge.drawn = true;
            badge.mouseMode = mouseMode;
        }
        int layerStack = PilotDaemon.getLayerStack(displayId);
        int dispW = PilotDaemon.getLogicalWidth(displayId);
        float posX = (float) (dispW - px - 56);
        float posY = 96f;
        // 惰性事务：位置 / layerStack / 透明度 / 可见性都没变时绝不向 SF 发事务
        if (badge.shown && badge.lastStack == layerStack && badge.lastX == posX && badge.lastY == posY
                && badge.lastAlpha == alpha) {
            return;
        }
        Object tx = newTransaction();
        Class<?> txCls = tx.getClass();
        Class<?> scCls = surfaceControlClass();
        txCls.getMethod("setLayerStack", scCls, int.class).invoke(tx, badge.sc, layerStack);
        txCls.getMethod("setPosition", scCls, float.class, float.class).invoke(tx, badge.sc, posX, posY);
        txCls.getMethod("setLayer", scCls, int.class).invoke(tx, badge.sc, LAYER_Z);
        try {
            txCls.getMethod("setAlpha", scCls, float.class).invoke(tx, badge.sc, alpha);
        } catch (NoSuchMethodException ignored) { }
        txCls.getMethod("show", scCls).invoke(tx, badge.sc);
        txCls.getMethod("apply").invoke(tx);
        badge.shown = true;
        badge.lastStack = layerStack;
        badge.lastX = posX;
        badge.lastY = posY;
        badge.lastAlpha = alpha;
    }

    private void hideBadgeOnExecutor() {
        if (badge.sc == null || !badge.shown) {
            badge.shown = false;
            return;
        }
        if (!LayerGuard.isSafe()) {
            // SF 不可信期间：本地清 shown，绝不向旧句柄发事务
            badge.shown = false;
            return;
        }
        try {
            Object tx = newTransaction();
            tx.getClass().getMethod("hide", surfaceControlClass()).invoke(tx, badge.sc);
            tx.getClass().getMethod("apply").invoke(tx);
            badge.shown = false;
        } catch (Throwable t) {
            badge.shown = false;
            LayerGuard.noteFailure("hideBadge", t);
        }
    }

    private void createLayer(int px) throws Exception {
        Class<?> bCls = Class.forName("android.view.SurfaceControl$Builder");
        Object builder = bCls.getConstructor().newInstance();
        bCls.getMethod("setName", String.class).invoke(builder, "y700_pilot_badge");
        bCls.getMethod("setBufferSize", int.class, int.class).invoke(builder, px, px);
        bCls.getMethod("setFormat", int.class).invoke(builder, PixelFormat.RGBA_8888);
        bCls.getMethod("setOpaque", boolean.class).invoke(builder, false);
        Object sc = bCls.getMethod("build").invoke(builder);

        Constructor<Surface> scC = Surface.class.getConstructor(surfaceControlClass());
        scC.setAccessible(true);
        Surface s = scC.newInstance(sc);
        badge.sc = sc;
        badge.surface = s;
        badge.px = px;
        badge.drawn = false;
        badge.shown = false;
        badge.lastStack = Integer.MIN_VALUE;
        badge.lastX = Float.NaN;
        badge.lastY = Float.NaN;
        badge.lastAlpha = Float.NaN;
    }

    private static Class<?> surfaceControlClass() throws ClassNotFoundException {
        return Class.forName("android.view.SurfaceControl");
    }

    private static Object newTransaction() throws Exception {
        Class<?> txCls = Class.forName("android.view.SurfaceControl$Transaction");
        return txCls.getConstructor().newInstance();
    }

    private boolean drawBadgeBitmap(Surface s, boolean mouseMode, int px) {
        Throwable lastErr = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                if (!LayerGuard.isSafe()) return false;
                Canvas c = s.lockCanvas(null);
                if (c == null) {
                    try { Thread.sleep(30); } catch (Throwable ignored) { }
                    continue;
                }
                c.drawColor(0, PorterDuff.Mode.CLEAR);
                float cx = px / 2f, cy = px / 2f;
                float k = px / 108f;
                Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
                p.setColor(0xFF2B6BFF);
                c.drawCircle(cx, cy, 52f * k, p);

                if (!mouseMode) {
                    // 原生遥控模式：白线遥控器图标
                    p.setColor(Color.WHITE);
                    p.setStyle(Paint.Style.STROKE);
                    p.setStrokeWidth(5f * k);
                    c.drawRoundRect(new RectF(34f * k, 20f * k, 74f * k, 88f * k), 10f * k, 10f * k, p);
                    c.drawCircle(cx, 45f * k, 13f * k, p);
                    p.setStyle(Paint.Style.FILL);
                    c.drawCircle(cx, 45f * k, 5f * k, p);
                    c.drawRoundRect(new RectF(44f * k, 70f * k, 64f * k, 75f * k), 2f * k, 2f * k, p);
                } else {
                    // 鼠标模式：左后白色小遥控（-12° 微倾，蓝色 OK 环+菜单线） + 右前白色箭头（蓝描边隔离）
                    int blue = 0xFF2B6BFF;
                    c.save();
                    c.rotate(-12f, 42f * k, 54f * k);
                    p.setStyle(Paint.Style.FILL);
                    p.setColor(Color.WHITE);
                    c.drawRoundRect(new RectF(29f * k, 28f * k, 55f * k, 80f * k), 7.5f * k, 7.5f * k, p);
                    p.setColor(blue);
                    p.setStyle(Paint.Style.STROKE);
                    p.setStrokeWidth(2.6f * k);
                    c.drawCircle(42f * k, 44f * k, 6.5f * k, p);
                    p.setStyle(Paint.Style.FILL);
                    c.drawCircle(42f * k, 44f * k, 1.8f * k, p);
                    c.drawRoundRect(new RectF(37f * k, 58f * k, 47f * k, 61f * k), 1.5f * k, 1.5f * k, p);
                    c.drawRoundRect(new RectF(37f * k, 65f * k, 47f * k, 68f * k), 1.5f * k, 1.5f * k, p);
                    c.restore();

                    float[][] pts = {
                            {57f, 49f}, {57f, 81f}, {65f, 73.5f}, {71.5f, 87f},
                            {79f, 83.5f}, {72.5f, 70f}, {84f, 70f}
                    };
                    Path ap = new Path();
                    ap.moveTo(pts[0][0] * k, pts[0][1] * k);
                    for (int i = 1; i < pts.length; i++) ap.lineTo(pts[i][0] * k, pts[i][1] * k);
                    ap.close();
                    p.setColor(blue);
                    p.setStyle(Paint.Style.STROKE);
                    p.setStrokeWidth(6.5f * k);
                    p.setStrokeJoin(Paint.Join.ROUND);
                    p.setStrokeCap(Paint.Cap.ROUND);
                    c.drawPath(ap, p);
                    p.setColor(Color.WHITE);
                    p.setStyle(Paint.Style.FILL);
                    c.drawPath(ap, p);
                }
                s.unlockCanvasAndPost(c);
                return true;
            } catch (Throwable t) {
                lastErr = t;
                try { Thread.sleep(30); } catch (Throwable ignored) { }
            }
        }
        if (lastErr != null) LayerGuard.noteFailure("drawBadgeBitmap", lastErr);
        else LayerGuard.noteFailure("drawBadgeBitmap lockCanvas null x3", new IllegalStateException("lockCanvas null"));
        return false;
    }

    /** 仅本地释放句柄，绝不向旧 SurfaceControl 发任何事务。只在 overlay 执行器线程调用。 */
    private void dropLocal(String reason) {
        badge.shown = false;
        badge.drawn = false;
        badge.sc = null;
        if (badge.surface != null) {
            try { badge.surface.release(); } catch (Throwable ignored) { }
            badge.surface = null;
        }
        badge.lastStack = Integer.MIN_VALUE;
        badge.lastX = Float.NaN;
        badge.lastY = Float.NaN;
        badge.lastAlpha = Float.NaN;
    }

    @Override
    public void onSfInvalidated(String reason) {
        // LayerGuard 保证在 overlay 执行器线程回调：仅本地释放句柄
        dropLocal(reason);
        dropHudLocal(paletteLayer);
        dropHudLocal(toastLayer);
    }

    void shutdown() {
        LayerGuard.removeOwner(this);
        if (started) {
            try {
                java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
                exec.execute(() -> {
                    try {
                        paletteWant = false;
                        toastWant = false;
                        hideBadgeOnExecutor();
                        hideHudOnExecutor(paletteLayer, "shutdownPalette");
                        hideHudOnExecutor(toastLayer, "shutdownToast");
                    } catch (Throwable ignored) { }
                    dropLocal("shutdown");
                    dropHudLocal(paletteLayer);
                    dropHudLocal(toastLayer);
                    latch.countDown();
                });
                latch.await(400, TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) { }
        }
        exec.shutdownNow();
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}