package com.y700.pilot;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.RectF;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 模拟鼠标引擎（运行于 PilotDaemon root app_process 进程内，独立单线程执行器串行化所有状态）。
 * 源自 y700-desk PointerEngine.java 精简迁移：
 *  - 去除自家桌面/监视/广播/ModeController 耦合；
 *  - 模式记忆改为 files/modes/<包名>（pointer / native 单文件原子写），文件不存在=跟随默认策略；
 *  - 保留：方向点按精确小步进 + 按住 240ms 后 60fps 连续加速 + 时间常数插值、滚轮与惯性、横滑独立触点、拖动锁（OK 长按 0.45s）、
 *          SOURCE_TOUCHSCREEN 55ms 短点点击 + 涟漪、三色光标几何绘制、5s 空闲隐藏、TRUSTED_OVERLAY、
 *          resetTransient 安全补 UP、SF 隔离/8s 熔断/惰性事务。
 *
 * 鼠标移动用 SOURCE_MOUSE（deviceId=-1，无系统光标重影）；左键点击与拖动/横滑用 SOURCE_TOUCHSCREEN 注入。
 */
final class PointerEngine implements KeyRouter.PointerBridge, LayerGuard.Owner {
    private static final int SUB_NORMAL = 0, SUB_SCROLL = 1, SUB_DRAG = 2;

    private static final long OK_LONG_MS = 450L;
    private static final long CLICK_RIPPLE_MS = 380L;
    private static final long PULSE_RING_MS = 650L;

    // 竖向滚轮：负值向下/后续内容，正值返回上方
    private static final float SCROLL_START = 0.022f;
    private static final float SCROLL_ACC = 0.0032f;
    private static final float SCROLL_MAX = 0.095f;
    private static final float SCROLL_COAST = 0.88f;
    private static final float SCROLL_MIN = 0.004f;
    private static final float POINTER_FOLLOW = 0.48f;
    // 方向键鼠标移动：点按小步进便于精细定位；长按延时后按 60fps 连续加速（按屏幕宽度自适应）
    private static final long DIR_HOLD_DELAY_MS = 240L;
    private static final float DIR_TAP_STEP_MIN = 9f;
    private static final float DIR_TAP_STEP_MAX = 16f;
    private static final float DIR_HOLD_START_RATIO = 0.072f;
    private static final float DIR_HOLD_MAX_RATIO = 0.58f;
    private static final float DIR_HOLD_RAMP_SEC = 0.9f;
    // 横向合成触摸滑动参数
    private static final float HZ_START_SPEED = 650f;
    private static final float HZ_ACC = 2800f;
    private static final float HZ_MAX_SPEED = 3650f;
    private static final float HZ_ANCHOR_LOW = 0.28f;
    private static final float HZ_ANCHOR_HIGH = 0.72f;
    private static final float HZ_EDGE_LOW = 0.12f;
    private static final float HZ_EDGE_HIGH = 0.88f;

    private static final int BUF = 224;
    private static final float TIP_BX = 110f, TIP_BY = 102f;

    private static PointerEngine sInst;

    static synchronized PointerEngine get() {
        if (sInst == null) sInst = new PointerEngine();
        return sInst;
    }

    static void initInstance() {
        get();
    }

    /** 角标用：指定逻辑屏当前前台包是否已开启模拟鼠标（与光标瞬时显隐无关）。 */
    static boolean isPointerModeOnDisp(int disp) {
        try {
            PointerEngine e = sInst;
            return e != null && disp >= 0 && e.isPointerOnDisp(disp);
        } catch (Throwable t) {
            return false;
        }
    }

    static void onSfLayerHandlesInvalidatedExternal(final String why) {
        PointerEngine e = sInst;
        if (e != null) e.submit(() -> e.dropCursorHandlesLocal());
    }

    // ==================== KeyRouter.PointerBridge 实现 ====================

    @Override public boolean isPointerTarget() {
        try {
            int disp = PilotDaemon.resolveTargetDisplayId();
            String pkg = PilotDaemon.getForegroundPkg(disp);
            return pkg != null && isPointerPkg(pkg);
        } catch (Throwable t) {
            return false;
        }
    }

    @Override public void onPointerKey(LogicalKey key, int value, long now) {
        submit(() -> doPointerKey(key, value));
    }

    @Override public void onMenuShortInPointer() {
        submit(this::doToggleScroll);
    }

    @Override public void onBackShortInPointer() {
        submit(this::doBackShort);
    }

    void togglePointerMode() {
        submit(this::doTogglePointerMode);
    }

    void resetTransientExternal(final String why) {
        submit(() -> resetTransient("ext:" + why, true));
    }

    void onPhysicalTouchExternal() {
        submit(this::onPhysicalTouch);
    }

    String currentModeForStatus(int disp) {
        try {
            return isPointerOnDisp(disp) ? "pointer" : "native";
        } catch (Throwable t) {
            return "native";
        }
    }

    // ==================== LayerGuard.Owner ====================

    @Override public void onSfInvalidated(String reason) {
        // LayerGuard 回调发生在 overlay 线程：投递回 ptr 执行器做本地句柄清理
        submit(this::dropCursorHandlesLocal);
    }

    // ==================== 状态与执行器 ====================
    private final ScheduledExecutorService ptr = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "pilot-ptr");
        t.setDaemon(true);
        return t;
    });

    private void submit(Runnable r) {
        try {
            if (!ptr.isShutdown()) ptr.execute(r);
        } catch (Throwable ignored) { }
    }

    // 覆盖名单（长按 ‹ 显式指定 / App 写入 modes/<pkg>）
    private final Set<String> ptrOverridePkgs = ConcurrentHashMap.newKeySet();
    private final Set<String> nativeOverridePkgs = ConcurrentHashMap.newKeySet();
    private volatile Set<String> leanbackPkgs = new HashSet<>();
    private volatile long leanbackAtMs = 0L;

    private Object im;
    private Method injectMethod, setDisplayMethod;
    private Object dgmInstance;
    private Method getDisplayInfoMethod;

    // 当前激活跟踪的目标屏与前台包
    private int currentDisp = -1;
    private String currentPkg = null;
    private int W = 1920, H = 1080;

    // 子模式与光标位置
    private int sub = SUB_NORMAL;
    private float x = 960f, y = 540f, targetX = 960f, targetY = 540f;
    private boolean posInitialized = false;
    private final Map<Integer, float[]> lastPosByDisp = new HashMap<>();

    // 方向键按住连续移动
    private boolean dU, dD, dL, dR;
    private long dirPressStartMs = 0L, lastHoldFrameMs = 0L, lastFrameTickMs = 0L;

    // OK 状态
    private boolean okPressed, okLongFired;
    private ScheduledFuture<?> okFuture = null;

    // 拖动锁
    private boolean dragging = false;
    private long dragDownTime = 0L;
    private int touchDisp = -1;

    // 滚动锁定
    private boolean scrollHeld = false;
    private int scrollDirKey = -1;
    private float scrollVel = 0f;
    private long scrollNextTickMs = 0L;

    // 横向滑动
    private boolean hzActive = false, hzHeld = false, hzRestartPending = false;
    private int hzDirKey = -1, hzDisp = -1;
    private long hzDownTime = 0L;
    private float hzX = 0f, hzY = 0f, hzSpeed = 0f, hzDist = 0f;
    private long hzNextTickMs = 0L;

    // 视觉与定时器
    private long lastActivityMs = 0L, clickAtMs = 0L, pulseAtMs = 0L;
    private boolean lastCursorShown = false;

    // 光标 SurfaceControl 图层
    private Object cursorSc = null;
    private Surface cursorSurface = null;
    private boolean cursorLayerShown = false;
    private int cursorLayerDisp = -999, cursorLayerStyle = -1;
    private float lastAppliedCursorX = -99999f, lastAppliedCursorY = -99999f;
    private int lastAppliedLayerStack = Integer.MIN_VALUE;

    private PointerEngine() {
        initReflection();
        refreshModesNow();
        Thread bg = new Thread(() -> {
            try { refreshLeanbackPackages(); } catch (Throwable ignored) { }
            long lastLeanbackMs = SystemClock.uptimeMillis();
            while (PilotDaemon.isDaemonAlive()) {
                try { refreshModesNow(); } catch (Throwable ignored) { }
                long now = SystemClock.uptimeMillis();
                if (now - lastLeanbackMs > 30000L) {
                    lastLeanbackMs = now;
                    try { refreshLeanbackPackages(); } catch (Throwable ignored) { }
                }
                try { Thread.sleep(800L); } catch (InterruptedException ignored) { }
            }
        }, "pilot-ptr-bg");
        bg.setDaemon(true);
        bg.start();

        // 统一 16ms 物理/光标动画循环（仅在鼠标相关活动时执行绘制与位置事务）
        ptr.scheduleAtFixedRate(() -> {
            try {
                frameTick();
            } catch (Throwable t) {
                PilotDaemon.log("ptr frame err " + t);
            }
        }, 120L, 16L, TimeUnit.MILLISECONDS);
    }

    private void initReflection() {
        try {
            Class<?> imgCls = Class.forName("android.hardware.input.InputManagerGlobal");
            im = imgCls.getMethod("getInstance").invoke(null);
            injectMethod = imgCls.getMethod("injectInputEvent", android.view.InputEvent.class, int.class);
        } catch (Throwable t) { PilotDaemon.log("ptr IM err " + t); }
        try {
            setDisplayMethod = android.view.InputEvent.class.getDeclaredMethod("setDisplayId", int.class);
            setDisplayMethod.setAccessible(true);
        } catch (Throwable t) { PilotDaemon.log("ptr setDisp err " + t); }
        try {
            Class<?> dgmCls = Class.forName("android.hardware.display.DisplayManagerGlobal");
            dgmInstance = dgmCls.getMethod("getInstance").invoke(null);
            getDisplayInfoMethod = dgmCls.getMethod("getDisplayInfo", int.class);
        } catch (Throwable t) { PilotDaemon.log("ptr DGM err " + t); }
    }

    // ==================== 模式记忆：files/modes/<包名> ====================

    private void refreshModesNow() {
        Set<String> newPtr = new HashSet<>();
        Set<String> newNative = new HashSet<>();
        try {
            File[] fs = PilotPaths.MODES_DIR.listFiles();
            if (fs != null) {
                for (File f : fs) {
                    String name = f.getName();
                    if (name == null || name.isEmpty() || name.startsWith(".") || name.endsWith(".tmp")
                            || name.indexOf('.') <= 0 || name.indexOf(' ') >= 0) continue;
                    String v = AtomicFiles.readText(f, 64);
                    if (v == null) continue;
                    v = v.trim();
                    if ("pointer".equals(v)) newPtr.add(name);
                    else if ("native".equals(v)) newNative.add(name);
                }
            }
        } catch (Throwable ignored) { }
        if (!newPtr.equals(ptrOverridePkgs) || !newNative.equals(nativeOverridePkgs)) {
            ptrOverridePkgs.clear();
            ptrOverridePkgs.addAll(newPtr);
            nativeOverridePkgs.clear();
            nativeOverridePkgs.addAll(newNative);
            PilotDaemon.log("ptr modes refreshed ptr=" + newPtr.size() + " native=" + newNative.size());
        }
    }

    /** wantPointer == null 表示删除覆盖、回归自动默认。 */
    private void setModeOverride(String pkg, Boolean wantPointer) {
        File f = new File(PilotPaths.MODES_DIR, pkg);
        try {
            if (wantPointer == null) {
                f.delete();
                ptrOverridePkgs.remove(pkg);
                nativeOverridePkgs.remove(pkg);
            } else if (wantPointer) {
                AtomicFiles.writeTextAtomic(f, "pointer\n");
                nativeOverridePkgs.remove(pkg);
                ptrOverridePkgs.add(pkg);
            } else {
                AtomicFiles.writeTextAtomic(f, "native\n");
                ptrOverridePkgs.remove(pkg);
                nativeOverridePkgs.add(pkg);
            }
        } catch (Throwable t) {
            PilotDaemon.log("ptr setModeOverride err " + t);
        }
    }

    /** 仅 Pilot 自家设置页强制原生（保留 D-pad 焦点导航）；其余应用（含 ZUI 桌面、SystemUI）均可自由切换。 */
    private boolean isForcedNativePkg(String pkg) {
        return pkg != null && pkg.equals(PilotPaths.PKG);
    }

    /** 自动默认规则：TV Leanback 原生、其余应用默认鼠标；桌面不再特殊处理。 */
    private boolean defaultPointerFor(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        if (isForcedNativePkg(pkg)) return false;
        PilotConfig c = PilotDaemon.getConfig();
        String mode = c != null ? c.pointerDefaultMode : PilotConfig.DEFAULT_POINTER_MODE;
        if ("all_native".equals(mode)) return false;
        if ("all_pointer".equals(mode)) return true;
        return !leanbackPkgs.contains(pkg);
    }

    private boolean isPointerPkg(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        if (isForcedNativePkg(pkg)) return false;
        if (ptrOverridePkgs.contains(pkg)) return true;
        if (nativeOverridePkgs.contains(pkg)) return false;
        return defaultPointerFor(pkg);
    }

    private boolean isPointerOnDisp(int disp) {
        return isPointerPkg(PilotDaemon.getForegroundPkg(disp));
    }

    private void refreshLeanbackPackages() {
        Process pr = null;
        HashSet<String> set = new HashSet<>();
        try {
            pr = new ProcessBuilder("/system/bin/sh", "-c",
                    "export PATH=/system/bin:/system_ext/bin:$PATH; pm query-activities -a android.intent.action.MAIN -c android.intent.category.LEANBACK_LAUNCHER --brief 2>/dev/null")
                    .redirectErrorStream(true).start();
            BufferedReader br = new BufferedReader(new InputStreamReader(pr.getInputStream(), "UTF-8"));
            String line;
            java.util.regex.Pattern compRe = java.util.regex.Pattern.compile("^([a-zA-Z0-9_.]+)/[^\\s]+$");
            while ((line = br.readLine()) != null) {
                java.util.regex.Matcher m = compRe.matcher(line.trim());
                if (m.matches()) set.add(m.group(1));
            }
            br.close();
            pr.waitFor(3, TimeUnit.SECONDS);
        } catch (Throwable t) {
            PilotDaemon.log("ptr leanback query err " + t);
        } finally {
            if (pr != null) try { pr.destroyForcibly(); } catch (Throwable ignored) { }
        }
        if (!set.isEmpty()) {
            leanbackPkgs = set;
            leanbackAtMs = SystemClock.uptimeMillis();
        }
    }

    private void doTogglePointerMode() {
        int disp = PilotDaemon.resolveTargetDisplayId();
        PilotDaemon.refreshForegroundNow();
        String pkg = PilotDaemon.getForegroundPkg(disp);
        if (pkg == null || pkg.isEmpty()) {
            PilotDaemon.log("ptr toggle ignore: foreground pkg unknown on disp=" + disp);
            return;
        }
        if (isForcedNativePkg(pkg)) {
            PilotDaemon.log("ptr toggle ignore: forced native pkg=" + pkg);
            return;
        }
        resetTransient("toggle_mode", true);
        boolean nowPointer = !isPointerPkg(pkg);
        boolean def = defaultPointerFor(pkg);
        if (nowPointer == def) {
            // 切回自动默认值即移除手动覆盖，后续始终跟随默认策略
            setModeOverride(pkg, null);
        } else {
            setModeOverride(pkg, nowPointer);
        }
        sub = SUB_NORMAL;
        if (nowPointer) {
            resetPositionForDisp(disp, true);
            pulseAtMs = SystemClock.uptimeMillis();
            lastActivityMs = SystemClock.uptimeMillis();
        } else {
            lastPosByDisp.put(disp, new float[]{targetX, targetY});
        }
        PilotDaemon.remoteActive = true;
        PilotDaemon.log("ptr toggle mode pkg=" + pkg + " disp=" + disp + " -> pointer=" + nowPointer
                + (nowPointer == def ? " (auto default)" : " (remembered)"));
        PilotDaemon.requestStatusSoon();
        syncCursorNow();
    }

    // ==================== 几何信息 ====================

    private int[] screenSize(int dispId) {
        int w = dispId == 0 ? 3040 : 2560, h = dispId == 0 ? 1904 : 1440;
        try {
            Object info = getDisplayInfoMethod.invoke(dgmInstance, dispId);
            Field fw = info.getClass().getField("logicalWidth");
            Field fh = info.getClass().getField("logicalHeight");
            int lw = fw.getInt(info), lh = fh.getInt(info);
            if (lw > 0) w = lw;
            if (lh > 0) h = lh;
        } catch (Throwable ignored) { }
        return new int[]{w, h};
    }

    private void resetPositionForDisp(int dispId, boolean center) {
        int[] wh = screenSize(dispId);
        W = wh[0]; H = wh[1];
        float[] last = lastPosByDisp.get(dispId);
        if (center || last == null) {
            targetX = W * 0.5f; targetY = H * 0.44f;
        } else {
            targetX = clamp(last[0], 8f, W - 8f);
            targetY = clamp(last[1], 8f, H - 8f);
        }
        x = targetX; y = targetY;
        posInitialized = true;
    }

    // ==================== 按键状态机入口（全部在 ptr 单线程执行） ====================

    private void doPointerKey(LogicalKey key, int value) {
        noteRemoteActivity();
        if (key == LogicalKey.OK) {
            doOkKey(value);
            return;
        }
        if (key == LogicalKey.DPAD_UP || key == LogicalKey.DPAD_DOWN
                || key == LogicalKey.DPAD_LEFT || key == LogicalKey.DPAD_RIGHT) {
            handleDirKey(key, value);
        }
    }

    private void doOkKey(int value) {
        if (value == 1) {
            if (okPressed) return;
            okPressed = true; okLongFired = false;
            lastActivityMs = SystemClock.uptimeMillis();
            if (okFuture != null) okFuture.cancel(false);
            okFuture = ptr.schedule(() -> {
                try {
                    if (!okPressed || okLongFired) return;
                    okLongFired = true;
                    if (sub == SUB_NORMAL) beginDrag();
                } catch (Throwable t) { PilotDaemon.log("ptr okLong err " + t); }
            }, OK_LONG_MS, TimeUnit.MILLISECONDS);
        } else if (value == 0) {
            if (!okPressed) return;
            okPressed = false;
            if (okFuture != null) { okFuture.cancel(false); okFuture = null; }
            lastActivityMs = SystemClock.uptimeMillis();
            if (okLongFired) { okLongFired = false; return; } // 进入拖动锁后的那次松手绝不放下
            if (sub == SUB_NORMAL) clickNow();
            else if (sub == SUB_DRAG) { endDrag("ok_drop", false); sub = SUB_NORMAL; }
            // SUB_SCROLL 锁定态 OK 禁用点击，防误触
        }
        // value==2 连发忽略，避免按住 OK 连点/连拖
        syncCursorNow();
    }

    /** 鼠标态短按返回：先解锁/取消拖动，普通态才发标准 BACK 到目标屏。 */
    private void doBackShort() {
        long now = SystemClock.uptimeMillis();
        int target = PilotDaemon.resolveTargetDisplayId();
        if (isPointerOnDisp(target)) {
            if (sub == SUB_SCROLL) { exitScroll("back_unlock"); syncCursorNow(); return; }
            if (sub == SUB_DRAG || dragging) {
                endDrag("back_cancel", true);
                sub = SUB_NORMAL;
                noteRemoteActivity();
                syncCursorNow();
                return;
            }
        }
        PilotDaemon.injectKeyEvent(target, KeyEvent.KEYCODE_BACK, now - 40, now, KeyEvent.ACTION_DOWN, 0, 0);
        PilotDaemon.injectKeyEvent(target, KeyEvent.KEYCODE_BACK, now - 40, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, 0, 0);
        noteRemoteActivity();
        syncCursorNow();
    }

    private void doToggleScroll() {
        if (!isPointerTarget()) return;
        noteRemoteActivity();
        if (sub == SUB_SCROLL) exitScroll("menu_toggle");
        else enterScroll();
        syncCursorNow();
    }

    private void handleDirKey(LogicalKey key, int value) {
        if (key == LogicalKey.DPAD_UP) { if (value == 0) dU = false; else dU = true; }
        else if (key == LogicalKey.DPAD_DOWN) { if (value == 0) dD = false; else dD = true; }
        else if (key == LogicalKey.DPAD_LEFT) { if (value == 0) dL = false; else dL = true; }
        else if (key == LogicalKey.DPAD_RIGHT) { if (value == 0) dR = false; else dR = true; }

        if (sub == SUB_SCROLL) {
            if (key == LogicalKey.DPAD_UP || key == LogicalKey.DPAD_DOWN) {
                int dirKey = key == LogicalKey.DPAD_UP ? KeyEvent.KEYCODE_DPAD_UP : KeyEvent.KEYCODE_DPAD_DOWN;
                if (value == 1) startVScroll(key);
                else if (value == 0 && scrollDirKey == dirKey) scrollHeld = false;
            } else {
                if (value == 1) startHzScroll(key);
                else if (value == 0) releaseHzScroll(key);
            }
        } else if (value == 1) {
            long now = SystemClock.uptimeMillis();
            // 单击立即走小步进（精细定位）；按住继续移动由 frameTick 60fps 连续积分推进
            moveTargetInDir(tapStepPx());
            dirPressStartMs = now;
            lastHoldFrameMs = 0L;
        } else if (value == 0 && !(dU || dD || dL || dR)) {
            dirPressStartMs = 0L;
            lastHoldFrameMs = 0L;
        }
        noteRemoteActivity();
    }

    private float currentSpeedScale() {
        PilotConfig c = PilotDaemon.getConfig();
        float s = c != null ? c.pointerSpeedScale : 1.0f;
        if (!(s > 0f)) return 1.0f;
        return clamp(s, 0.5f, 2.0f);
    }

    private float tapStepPx() {
        // 旧版约 W/72（2560 屏 ≈36px）偏大；改为约 W/220（2560 ≈11.6px、3040 ≈13.8px）
        float base = clamp(W / 220f, DIR_TAP_STEP_MIN, DIR_TAP_STEP_MAX);
        return base * currentSpeedScale();
    }

    private void moveTargetInDir(float distPx) {
        if (!(distPx > 0f)) return;
        float vx = (dR ? 1f : 0f) - (dL ? 1f : 0f);
        float vy = (dD ? 1f : 0f) - (dU ? 1f : 0f);
        if (vx == 0f && vy == 0f) return;
        if (vx != 0f && vy != 0f) { vx *= 0.70710678f; vy *= 0.70710678f; }
        targetX = clamp(targetX + vx * distPx, 6f, W - 6f);
        targetY = clamp(targetY + vy * distPx, 6f, H - 6f);
        lastActivityMs = SystemClock.uptimeMillis();
    }

    // ==================== 点击 / 拖动 / 滚轮 / 横滑 ====================

    private void clickNow() {
        settlePointer();
        clickAtMs = SystemClock.uptimeMillis();
        lastActivityMs = clickAtMs;
        int disp = PilotDaemon.resolveTargetDisplayId();
        long t0 = SystemClock.uptimeMillis();
        // 本机 SOURCE_MOUSE 的 DOWN/UP 会被 InputDispatcher 拒收/丢弃，左键点击改用 SOURCE_TOUCHSCREEN 短点注入
        injectMouse(disp, t0, t0, MotionEvent.ACTION_HOVER_MOVE, 0, x, y, 0f, 1);
        boolean okd = injectTouch(disp, MotionEvent.ACTION_DOWN, t0, t0, x, y, 0);
        SystemClock.sleep(55);
        long t2 = SystemClock.uptimeMillis();
        boolean oku = injectTouch(disp, MotionEvent.ACTION_UP, t0, t2, x, y, 0);
        lastActivityMs = SystemClock.uptimeMillis();
        PilotDaemon.log("ptr click touch disp=" + disp + " at=" + (int) x + "," + (int) y + " r=" + okd + "/" + oku);
        syncCursorNow();
    }

    private void beginDrag() {
        if (dragging) return;
        settlePointer();
        dragging = true;
        sub = SUB_DRAG;
        dragDownTime = SystemClock.uptimeMillis();
        touchDisp = PilotDaemon.resolveTargetDisplayId();
        injectTouch(touchDisp, MotionEvent.ACTION_DOWN, dragDownTime, SystemClock.uptimeMillis(), x, y, 0);
        PilotDaemon.log("ptr beginDrag disp=" + touchDisp + " at=" + (int) x + "," + (int) y);
        lastActivityMs = dragDownTime;
    }

    private void endDrag(String why, boolean cancel) {
        if (!dragging) { dragging = false; return; }
        int d = touchDisp >= 0 ? touchDisp : PilotDaemon.resolveTargetDisplayId();
        long now = SystemClock.uptimeMillis();
        injectTouch(d, cancel ? MotionEvent.ACTION_CANCEL : MotionEvent.ACTION_UP, dragDownTime, now, x, y, 0);
        dragging = false;
        dragDownTime = 0L;
        touchDisp = -1;
        lastActivityMs = now;
        PilotDaemon.log("ptr endDrag why=" + why + " cancel=" + cancel + " disp=" + d);
    }

    private void startVScroll(LogicalKey key) {
        if (hzActive || hzRestartPending || hzHeld) abortHz();
        int dirKey = key == LogicalKey.DPAD_UP ? KeyEvent.KEYCODE_DPAD_UP : KeyEvent.KEYCODE_DPAD_DOWN;
        if (!scrollHeld || scrollDirKey != dirKey) scrollVel = SCROLL_START;
        scrollDirKey = dirKey;
        scrollHeld = true;
        scrollNextTickMs = 0L;
        lastActivityMs = SystemClock.uptimeMillis();
    }

    private void startHzScroll(LogicalKey key) {
        int rawDir = key == LogicalKey.DPAD_RIGHT ? KeyEvent.KEYCODE_DPAD_RIGHT : KeyEvent.KEYCODE_DPAD_LEFT;
        if (scrollDirKey == KeyEvent.KEYCODE_DPAD_UP || scrollDirKey == KeyEvent.KEYCODE_DPAD_DOWN) {
            scrollHeld = false;
        }
        if (hzActive || hzRestartPending || (hzHeld && hzDirKey == rawDir)) {
            if (hzHeld && hzDirKey == rawDir) return;
            abortHz();
        }
        hzDirKey = rawDir; hzHeld = true; hzRestartPending = false;
        hzSpeed = HZ_START_SPEED; hzDist = 0f;
        int[] wh = screenSize(PilotDaemon.resolveTargetDisplayId());
        hzY = clamp(y, wh[1] * 0.20f, wh[1] * 0.82f);
        hzBeginGesture(false);
        hzNextTickMs = 0L;
        lastActivityMs = SystemClock.uptimeMillis();
    }

    private void releaseHzScroll(LogicalKey key) {
        int rawDir = key == LogicalKey.DPAD_RIGHT ? KeyEvent.KEYCODE_DPAD_RIGHT : KeyEvent.KEYCODE_DPAD_LEFT;
        if (hzDirKey != rawDir || !hzHeld) return;
        hzHeld = false;
        int td = hzDisp >= 0 ? hzDisp : PilotDaemon.resolveTargetDisplayId();
        if (hzActive) {
            long now = SystemClock.uptimeMillis();
            if (hzDist < 32f) {
                float sign = hzDirKey == KeyEvent.KEYCODE_DPAD_RIGHT ? -1f : 1f;
                hzX += sign * (32f - hzDist);
                hzDist = 32f;
                injectTouch(td, MotionEvent.ACTION_MOVE, hzDownTime, now, hzX, hzY, 1);
            }
            injectTouch(td, MotionEvent.ACTION_UP, hzDownTime, now, hzX, hzY, 0);
        }
        hzActive = false; hzRestartPending = false; hzDirKey = -1;
        lastActivityMs = SystemClock.uptimeMillis();
    }

    private void abortHz() {
        if (hzActive) {
            long now = SystemClock.uptimeMillis();
            int td = hzDisp >= 0 ? hzDisp : PilotDaemon.resolveTargetDisplayId();
            injectTouch(td, MotionEvent.ACTION_UP, hzDownTime, now, hzX, hzY, 0);
        }
        hzActive = false; hzHeld = false; hzRestartPending = false; hzDirKey = -1; hzDisp = -1;
    }

    private void hzBeginGesture(boolean keepSpeed) {
        int disp = PilotDaemon.resolveTargetDisplayId();
        int[] wh = screenSize(disp);
        W = wh[0]; H = wh[1];
        boolean right = hzDirKey == KeyEvent.KEYCODE_DPAD_RIGHT;
        hzX = W * (right ? HZ_ANCHOR_HIGH : HZ_ANCHOR_LOW);
        hzY = clamp(hzY, H * 0.2f, H * 0.82f);
        if (!keepSpeed) hzSpeed = HZ_START_SPEED;
        hzDist = 0f;
        hzDownTime = SystemClock.uptimeMillis();
        hzActive = true;
        hzDisp = disp;
        injectTouch(disp, MotionEvent.ACTION_DOWN, hzDownTime, hzDownTime, hzX, hzY, 1);
    }

    private void enterScroll() {
        if (dragging) endDrag("enter_scroll", false);
        settlePointer();
        sub = SUB_SCROLL;
        okPressed = false; okLongFired = false;
        if (okFuture != null) { okFuture.cancel(false); okFuture = null; }
        scrollVel = 0f; scrollHeld = false; scrollDirKey = -1;
        noteRemoteActivity();
        PilotDaemon.log("ptr enter scroll lock");
    }

    private void exitScroll(String why) {
        abortHz();
        scrollHeld = false; scrollDirKey = -1; scrollVel = 0f;
        dirPressStartMs = 0L; lastHoldFrameMs = 0L;
        sub = SUB_NORMAL;
        noteRemoteActivity();
        PilotDaemon.log("ptr exit scroll lock why=" + why);
    }

    private void resetTransient(String why, boolean releaseTouch) {
        dU = dD = dL = dR = false;
        dirPressStartMs = 0L;
        lastHoldFrameMs = 0L;
        okPressed = false; okLongFired = false;
        if (okFuture != null) { okFuture.cancel(false); okFuture = null; }
        abortHz();
        scrollHeld = false; scrollDirKey = -1; scrollVel = 0f;
        if (dragging) {
            if (releaseTouch) endDrag(why, false);
            dragging = false; touchDisp = -1;
        }
        if (sub != SUB_NORMAL) sub = SUB_NORMAL;
        lastActivityMs = SystemClock.uptimeMillis();
    }

    private void onPhysicalTouch() {
        // 手指触屏：立即释放鼠标遗留触点、隐藏光标
        if (dragging || hzActive) resetTransient("finger_touch", true);
        lastActivityMs = -100000L;
        syncCursorNow();
    }

    // ==================== 16ms 主循环 ====================

    private long idleHideMs() {
        PilotConfig c = PilotDaemon.getConfig();
        return c != null ? c.cursorIdleHideMs : 5000L;
    }

    private void frameTick() {
        long now = SystemClock.uptimeMillis();
        float frameDtMs = lastFrameTickMs > 0L
                ? clamp((float) (now - lastFrameTickMs), 4f, 40f) : 16f;
        lastFrameTickMs = now;
        int disp = PilotDaemon.resolveTargetDisplayId();
        int[] wh = screenSize(disp);
        W = wh[0]; H = wh[1];
        String pkg = PilotDaemon.getForegroundPkg(disp);
        if (disp != currentDisp || (pkg != null && !pkg.equals(currentPkg))) {
            if (currentDisp != -1 && disp != currentDisp) {
                resetTransient("control_disp_change", true);
            } else if (pkg != null && !pkg.equals(currentPkg) && currentPkg != null) {
                resetTransient("top_pkg_change", true);
            }
            currentDisp = disp; currentPkg = pkg;
            PilotDaemon.log("ptr target disp=" + disp + " pkg=" + pkg + " pointer=" + isPointerOnDisp(disp));
        }
        if (!posInitialized || (lastPosByDisp.get(disp) != null && (x < 0 || x > W || y < 0 || y > H))) {
            resetPositionForDisp(disp, lastPosByDisp.get(disp) == null);
        } else {
            targetX = clamp(targetX, 8f, W - 8f); targetY = clamp(targetY, 8f, H - 8f);
            x = clamp(x, 8f, W - 8f); y = clamp(y, 8f, H - 8f);
        }

        boolean modeHere = isPointerOnDisp(disp);
        boolean activeNow = PilotDaemon.remoteActive;
        boolean idleVisible = (now - lastActivityMs < idleHideMs()) || dragging
                || (sub == SUB_SCROLL && (scrollHeld || scrollVel > SCROLL_MIN)) || hzActive;
        boolean wantShown = modeHere && activeNow && idleVisible && posInitialized;
        lastPosByDisp.put(disp, new float[]{targetX, targetY});

        boolean dirMoving = (dU || dD || dL || dR) && sub != SUB_SCROLL;
        if (dirMoving && modeHere) {
            if (dirPressStartMs > 0L && now - dirPressStartMs >= DIR_HOLD_DELAY_MS) {
                float speedScale = currentSpeedScale();
                float startSpeed = Math.max(120f, W * DIR_HOLD_START_RATIO) * speedScale;
                float maxSpeed = Math.max(800f, W * DIR_HOLD_MAX_RATIO) * speedScale;
                if (maxSpeed < startSpeed) maxSpeed = startSpeed;
                float heldMs = (float) (now - dirPressStartMs - DIR_HOLD_DELAY_MS);
                float speed = Math.min(maxSpeed,
                        startSpeed + (maxSpeed - startSpeed) * (heldMs / (DIR_HOLD_RAMP_SEC * 1000f)));
                long dtMs = lastHoldFrameMs > 0L
                        ? Math.max(8L, Math.min(40L, now - lastHoldFrameMs)) : 16L;
                moveTargetInDir(speed * dtMs / 1000f);
                lastHoldFrameMs = now;
            } else {
                lastHoldFrameMs = 0L;
            }
        } else if (!dirMoving) {
            dirPressStartMs = 0L;
            lastHoldFrameMs = 0L;
        }

        float dx = targetX - x, dy = targetY - y;
        if (Math.abs(dx) >= 0.45f || Math.abs(dy) >= 0.45f) {
            float follow = 1f - (float) Math.pow(1f - POINTER_FOLLOW, frameDtMs / 16f);
            x += dx * follow; y += dy * follow;
            lastActivityMs = now;
            if (modeHere) {
                if (dragging) injectTouch(touchDisp >= 0 ? touchDisp : disp, MotionEvent.ACTION_MOVE, dragDownTime, now, x, y, 1);
                else injectMouse(disp, now, now, MotionEvent.ACTION_HOVER_MOVE, 0, x, y, 0f, 1);
            }
            wantShown = modeHere && activeNow;
        } else if (Math.abs(dx) + Math.abs(dy) > 0.001f) {
            x = targetX; y = targetY;
        }

        if (modeHere && sub == SUB_SCROLL) {
            if (scrollDirKey >= 0 && (scrollDirKey == KeyEvent.KEYCODE_DPAD_UP || scrollDirKey == KeyEvent.KEYCODE_DPAD_DOWN)) {
                if (now >= scrollNextTickMs) {
                    if (scrollHeld) scrollVel = Math.min(SCROLL_MAX, scrollVel + SCROLL_ACC);
                    else {
                        scrollVel *= SCROLL_COAST;
                        if (scrollVel < SCROLL_MIN) { scrollVel = 0f; scrollDirKey = -1; }
                    }
                    if (scrollDirKey >= 0) {
                        float v = scrollDirKey == KeyEvent.KEYCODE_DPAD_UP ? scrollVel : -scrollVel;
                        injectMouse(disp, now, now, MotionEvent.ACTION_SCROLL, 0, x, y, v, 1);
                        lastActivityMs = now;
                        scrollNextTickMs = now + 16L;
                        wantShown = true;
                    }
                }
            }
            if (hzRestartPending) {
                hzRestartPending = false;
                hzBeginGesture(true);
                hzNextTickMs = now + 16L;
                wantShown = true;
            } else if (hzActive) {
                if (now >= hzNextTickMs) {
                    if (hzHeld) hzSpeed = Math.min(HZ_MAX_SPEED, hzSpeed + HZ_ACC * 0.016f);
                    float delta = hzSpeed * 0.016f;
                    boolean right = hzDirKey == KeyEvent.KEYCODE_DPAD_RIGHT;
                    float edge = right ? W * HZ_EDGE_LOW : W * HZ_EDGE_HIGH;
                    float nx = hzX + (right ? -delta : delta);
                    boolean hit = right ? nx <= edge : nx >= edge;
                    if (hit) nx = edge;
                    hzDist += Math.abs(nx - hzX); hzX = nx;
                    injectTouch(disp, MotionEvent.ACTION_MOVE, hzDownTime, now, hzX, hzY, 1);
                    lastActivityMs = now;
                    if (hit && hzHeld) {
                        injectTouch(disp, MotionEvent.ACTION_UP, hzDownTime, now, hzX, hzY, 0);
                        hzActive = false; hzRestartPending = true;
                    }
                    hzNextTickMs = now + 16L;
                    wantShown = true;
                }
            }
        }

        boolean anim = (now - clickAtMs < CLICK_RIPPLE_MS) || (now - pulseAtMs < PULSE_RING_MS);
        if (!wantShown) {
            hideCursorLayer();
            lastCursorShown = false;
        } else if (!lastCursorShown || !cursorLayerShown || anim || sub != cursorLayerStyle || disp != cursorLayerDisp) {
            lastCursorShown = drawAndShowCursor(disp, anim, now);
        } else {
            updateCursorPositionOnly(disp);
        }
    }

    private void settlePointer() {
        if (Math.abs(targetX - x) > 0.01f || Math.abs(targetY - y) > 0.01f) {
            x = targetX; y = targetY;
            int disp = PilotDaemon.resolveTargetDisplayId();
            injectMouse(disp, SystemClock.uptimeMillis(), SystemClock.uptimeMillis(), MotionEvent.ACTION_HOVER_MOVE, 0, x, y, 0f, 1);
        }
    }

    private void noteRemoteActivity() {
        lastActivityMs = SystemClock.uptimeMillis();
    }

    private void syncCursorNow() {
        long now = SystemClock.uptimeMillis();
        int disp = PilotDaemon.resolveTargetDisplayId();
        boolean modeHere = isPointerOnDisp(disp);
        boolean idleVisible = (now - lastActivityMs < idleHideMs()) || dragging;
        boolean show = modeHere && PilotDaemon.remoteActive && idleVisible && posInitialized;
        if (show) {
            lastCursorShown = drawAndShowCursor(disp,
                    (now - clickAtMs < CLICK_RIPPLE_MS) || (now - pulseAtMs < PULSE_RING_MS), now);
        } else {
            hideCursorLayer();
            lastCursorShown = false;
        }
    }

    // ==================== 注入实现 ====================

    private boolean injectMouse(int disp, long downTime, long eventTime, int action, int buttonState,
                                float px, float py, float vScroll, int mode) {
        if (injectMethod == null || im == null || setDisplayMethod == null) return false;
        try {
            MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
            pp.id = 0; pp.toolType = MotionEvent.TOOL_TYPE_MOUSE;
            MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
            pc.x = px; pc.y = py; pc.pressure = 1f; pc.size = 1f;
            if (action == MotionEvent.ACTION_SCROLL) pc.setAxisValue(MotionEvent.AXIS_VSCROLL, vScroll);
            MotionEvent ev = MotionEvent.obtain(downTime, eventTime, action, 1,
                    new MotionEvent.PointerProperties[]{pp}, new MotionEvent.PointerCoords[]{pc},
                    0, buttonState, 1f, 1f, -1, 0, InputDevice.SOURCE_MOUSE, 0);
            setDisplayMethod.invoke(ev, disp);
            Object r = injectMethod.invoke(im, ev, mode);
            ev.recycle();
            return Boolean.TRUE.equals(r);
        } catch (Throwable t) {
            PilotDaemon.log("ptr injectMouse err " + t);
            return false;
        }
    }

    private boolean injectTouch(int disp, int action, long downTime, long eventTime, float px, float py, int mode) {
        if (injectMethod == null || im == null || setDisplayMethod == null) return false;
        try {
            long now = SystemClock.uptimeMillis();
            long et = mode == 1 ? now : eventTime; // MOVE 异步且事件时间取注入时刻防 WebView 判定过期
            MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
            pp.id = 0; pp.toolType = MotionEvent.TOOL_TYPE_FINGER;
            MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
            pc.x = px; pc.y = py; pc.pressure = 1f; pc.size = 1f;
            MotionEvent ev = MotionEvent.obtain(downTime, et, action, 1,
                    new MotionEvent.PointerProperties[]{pp}, new MotionEvent.PointerCoords[]{pc},
                    0, 0, 1f, 1f, -1, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
            setDisplayMethod.invoke(ev, disp);
            Object r = injectMethod.invoke(im, ev, mode);
            ev.recycle();
            return Boolean.TRUE.equals(r);
        } catch (Throwable t) {
            PilotDaemon.log("ptr injectTouch err " + t);
            return false;
        }
    }

    // ==================== SurfaceControl 纯几何光标（严禁 drawText） ====================

    private void dropCursorHandlesLocal() {
        cursorLayerShown = false;
        lastCursorShown = false;
        cursorSc = null;
        cursorLayerDisp = -999;
        cursorLayerStyle = -1;
        if (cursorSurface != null) {
            try { cursorSurface.release(); } catch (Throwable ignored) { }
            cursorSurface = null;
        }
    }

    private float cursorScale() {
        return Math.max(1.05f, Math.min(1.85f, W / 1920f));
    }

    private boolean ensureCursorLayer() {
        if (cursorSc != null && cursorSurface != null) return true;
        if (!LayerGuard.isSafe()) return false;
        try {
            Class<?> bCls = Class.forName("android.view.SurfaceControl$Builder");
            Object builder = bCls.getConstructor().newInstance();
            bCls.getMethod("setName", String.class).invoke(builder, "y700_pilot_cursor");
            bCls.getMethod("setBufferSize", int.class, int.class).invoke(builder, BUF, BUF);
            bCls.getMethod("setFormat", int.class).invoke(builder, PixelFormat.RGBA_8888);
            bCls.getMethod("setOpaque", boolean.class).invoke(builder, false);
            Object sc = bCls.getMethod("build").invoke(builder);
            Constructor<Surface> scC = Surface.class.getConstructor(Class.forName("android.view.SurfaceControl"));
            scC.setAccessible(true);
            Surface s = scC.newInstance(sc);
            cursorSc = sc;
            cursorSurface = s;
            cursorLayerShown = false;
            cursorLayerStyle = -1;
            cursorLayerDisp = -999;
            return true;
        } catch (Throwable t) {
            LayerGuard.noteFailure("ensureCursorLayer", t);
            return false;
        }
    }

    private boolean drawAndShowCursor(int disp, boolean anim, long now) {
        if (!LayerGuard.isSafe()) return false;
        if (!ensureCursorLayer() || cursorSc == null || cursorSurface == null) return false;
        boolean needDraw = anim || disp != cursorLayerDisp || cursorLayerStyle != sub || !cursorLayerShown;
        if (needDraw) {
            if (!drawCursorBitmap(disp, now)) return false;
            cursorLayerDisp = disp;
            cursorLayerStyle = sub;
        }
        float px = x - TIP_BX, py = y - TIP_BY;
        int layerStack = PilotDaemon.getLayerStack(disp);
        try {
            Class<?> txCls = Class.forName("android.view.SurfaceControl$Transaction");
            Object tx = txCls.getConstructor().newInstance();
            Class<?> scClass = Class.forName("android.view.SurfaceControl");
            txCls.getMethod("setLayerStack", scClass, int.class).invoke(tx, cursorSc, layerStack);
            txCls.getMethod("setPosition", scClass, float.class, float.class).invoke(tx, cursorSc, px, py);
            txCls.getMethod("setLayer", scClass, int.class).invoke(tx, cursorSc, 2000001);
            // 关键：TRUSTED_OVERLAY，否则光标图层被 InputDispatcher 当不可信遮挡层丢弃下方触摸
            txCls.getMethod("setTrustedOverlay", scClass, boolean.class).invoke(tx, cursorSc, true);
            txCls.getMethod("show", scClass).invoke(tx, cursorSc);
            txCls.getMethod("apply").invoke(tx);
            cursorLayerShown = true;
            lastAppliedCursorX = px; lastAppliedCursorY = py; lastAppliedLayerStack = layerStack;
            return true;
        } catch (Throwable t) {
            cursorLayerShown = false;
            LayerGuard.noteFailure("drawAndShowCursor", t);
            return false;
        }
    }

    private void updateCursorPositionOnly(int disp) {
        if (!cursorLayerShown || cursorSc == null || cursorLayerDisp != disp) return;
        if (!LayerGuard.isSafe()) return;
        float px = x - TIP_BX, py = y - TIP_BY;
        int layerStack = PilotDaemon.getLayerStack(disp);
        // 幂等保护：位置与 layerStack 都没变就不发事务
        if (Math.abs(px - lastAppliedCursorX) < 0.05f && Math.abs(py - lastAppliedCursorY) < 0.05f
                && layerStack == lastAppliedLayerStack) return;
        try {
            Class<?> txCls = Class.forName("android.view.SurfaceControl$Transaction");
            Object tx = txCls.getConstructor().newInstance();
            Class<?> scClass = Class.forName("android.view.SurfaceControl");
            txCls.getMethod("setLayerStack", scClass, int.class).invoke(tx, cursorSc, layerStack);
            txCls.getMethod("setPosition", scClass, float.class, float.class).invoke(tx, cursorSc, px, py);
            txCls.getMethod("setLayer", scClass, int.class).invoke(tx, cursorSc, 2000001);
            txCls.getMethod("setTrustedOverlay", scClass, boolean.class).invoke(tx, cursorSc, true);
            txCls.getMethod("show", scClass).invoke(tx, cursorSc);
            txCls.getMethod("apply").invoke(tx);
            lastAppliedCursorX = px; lastAppliedCursorY = py; lastAppliedLayerStack = layerStack;
        } catch (Throwable t) {
            LayerGuard.noteFailure("updateCursorPositionOnly", t);
        }
    }

    private void hideCursorLayer() {
        if (!cursorLayerShown || cursorSc == null) { cursorLayerShown = false; return; }
        if (LayerGuard.isSafe()) {
            try {
                Class<?> txCls = Class.forName("android.view.SurfaceControl$Transaction");
                Object tx = txCls.getConstructor().newInstance();
                txCls.getMethod("hide", Class.forName("android.view.SurfaceControl")).invoke(tx, cursorSc);
                txCls.getMethod("apply").invoke(tx);
            } catch (Throwable t) {
                LayerGuard.noteFailure("hideCursorLayer", t);
            }
        }
        cursorLayerShown = false;
    }

    private boolean drawCursorBitmap(int disp, long now) {
        float s = cursorScale();
        Throwable lastErr = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                if (!LayerGuard.isSafe()) return false;
                Canvas c = cursorSurface.lockCanvas(null);
                if (c == null) {
                    try { Thread.sleep(20); } catch (Throwable ignored) { }
                    continue;
                }
                c.drawColor(0, PorterDuff.Mode.CLEAR);

                int fillColor = sub == SUB_SCROLL ? 0xFF0D9488 : (sub == SUB_DRAG ? 0xFFF59E0B : 0xFF2B6BFF);
                float cx = TIP_BX, cy = TIP_BY;

                float sinceClick = now - clickAtMs;
                if (sinceClick >= 0f && sinceClick < CLICK_RIPPLE_MS) {
                    float p = sinceClick / CLICK_RIPPLE_MS;
                    int alpha = (int) (200 * (1f - p));
                    Paint rp = new Paint(Paint.ANTI_ALIAS_FLAG);
                    rp.setStyle(Paint.Style.STROKE); rp.setStrokeWidth(3.5f);
                    rp.setColor((alpha << 24) | (fillColor & 0x00FFFFFF));
                    c.drawCircle(cx, cy, (18f + p * 62f), rp);
                    Paint rp2 = new Paint(rp);
                    rp2.setStrokeWidth(2f); rp2.setColor((Math.min(120, alpha) << 24) | (fillColor & 0x00FFFFFF));
                    c.drawCircle(cx, cy, (8f + p * 36f), rp2);
                    Paint rf = new Paint(Paint.ANTI_ALIAS_FLAG);
                    rf.setColor((int) (36 * (1f - p)) << 24 | (fillColor & 0x00FFFFFF));
                    c.drawCircle(cx, cy, (12f + p * 42f), rf);
                }

                float sincePulse = now - pulseAtMs;
                if (sincePulse >= 0f && sincePulse < PULSE_RING_MS) {
                    float p = sincePulse / PULSE_RING_MS;
                    int alpha = (int) (220 * (1f - p));
                    Paint pp = new Paint(Paint.ANTI_ALIAS_FLAG);
                    pp.setStyle(Paint.Style.STROKE); pp.setStrokeWidth(4f);
                    pp.setColor((alpha << 24) | (fillColor & 0x00FFFFFF));
                    c.drawCircle(cx, cy, 20f + p * 56f, pp);
                }

                c.save();
                c.translate(cx, cy);
                c.scale(s, s);

                Path arrow = new Path();
                arrow.moveTo(0f, 0f);
                arrow.lineTo(0f, 43f);
                arrow.lineTo(11f, 33f);
                arrow.lineTo(20f, 54f);
                arrow.lineTo(28f, 50f);
                arrow.lineTo(19f, 29f);
                arrow.lineTo(34f, 29f);
                arrow.close();

                Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
                p.setStyle(Paint.Style.STROKE); p.setStrokeJoin(Paint.Join.ROUND); p.setStrokeCap(Paint.Cap.ROUND);
                p.setStrokeWidth(11f); p.setColor(0xF2FFFFFF); c.drawPath(arrow, p);
                p.setStrokeWidth(6f); p.setColor(0xFF10203E); c.drawPath(arrow, p);

                p.setStyle(Paint.Style.FILL); p.setColor(fillColor); c.drawPath(arrow, p);
                p.setStrokeWidth(1.6f); p.setStyle(Paint.Style.STROKE); p.setColor(fillColor); c.drawPath(arrow, p);

                Path gloss = new Path();
                gloss.moveTo(3.5f, 5f); gloss.lineTo(3.5f, 33f);
                p.setStrokeWidth(2.2f); p.setColor(0x88FFFFFF); c.drawPath(gloss, p);

                if (sub != SUB_NORMAL) {
                    float bx = 29f, by = 46f, br = 14.5f;
                    c.drawCircle(bx, by, br + 3f, paint(0xFF10203E));
                    c.drawCircle(bx, by, br + 1.5f, paint(Color.WHITE));
                    c.drawCircle(bx, by, br, paint(fillColor));
                    if (sub == SUB_SCROLL) {
                        Paint wp = new Paint(Paint.ANTI_ALIAS_FLAG);
                        wp.setColor(Color.WHITE); wp.setStyle(Paint.Style.STROKE); wp.setStrokeWidth(2.4f);
                        wp.setStrokeCap(Paint.Cap.ROUND); wp.setStrokeJoin(Paint.Join.ROUND);
                        Path u = new Path(); u.moveTo(bx - 4.5f, by - 3.5f); u.lineTo(bx, by - 8f); u.lineTo(bx + 4.5f, by - 3.5f);
                        Path dn = new Path(); dn.moveTo(bx - 4.5f, by + 3.5f); dn.lineTo(bx, by + 8f); dn.lineTo(bx + 4.5f, by + 3.5f);
                        c.drawPath(u, wp); c.drawPath(dn, wp);
                    } else {
                        c.drawRoundRect(new RectF(bx - 6f, by - 6f, bx + 6f, by + 6f), 2.5f, 2.5f, paint(Color.WHITE));
                        Paint op = new Paint(Paint.ANTI_ALIAS_FLAG); op.setColor(fillColor); op.setStrokeWidth(2f);
                        c.drawLine(bx - 3f, by - 2f, bx + 3f, by - 2f, op);
                        c.drawLine(bx - 3f, by + 2f, bx + 3f, by + 2f, op);
                    }
                }
                c.restore();
                cursorSurface.unlockCanvasAndPost(c);
                return true;
            } catch (Throwable t) {
                lastErr = t;
                try { Thread.sleep(20); } catch (Throwable ignored) { }
            }
        }
        if (lastErr != null) LayerGuard.noteFailure("drawCursorBitmap", lastErr);
        else LayerGuard.noteFailure("drawCursorBitmap lockCanvas null x3", new IllegalStateException("lockCanvas null"));
        return false;
    }

    private static Paint paint(int color) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(color);
        return p;
    }

    void shutdown() {
        LayerGuard.removeOwner(this);
        try {
            CountDownLatch latch = new CountDownLatch(1);
            if (!ptr.isShutdown()) {
                ptr.execute(() -> {
                    try { resetTransient("shutdown", true); } catch (Throwable ignored) { }
                    dropCursorHandlesLocal();
                    latch.countDown();
                });
                latch.await(400, TimeUnit.MILLISECONDS);
            }
        } catch (Throwable ignored) { }
        ptr.shutdownNow();
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}