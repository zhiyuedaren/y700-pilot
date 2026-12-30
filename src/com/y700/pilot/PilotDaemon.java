package com.y700.pilot;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import android.view.Display;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * PilotDaemon：root app_process 常驻守护（与 App 打进同一个 classes.dex，独立进程运行）。
 *
 * 职责（严格边界）：
 *  1) 扫描 /dev/input/event* 并按设备名匹配小米蓝牙遥控器，EVIOCGRAB 独占（失败立即关闭 fd 退出该节点，绝不只读旁路）；
 *  2) 物理键经 KeyMap 映射为逻辑按键，交给 KeyRouter 做长短按状态机；
 *  3) 方向/OK/返回/≡ 定向 setDisplayId 注入目标屏；长按 ≡ 切目标屏（无外屏自动回 0）；
 *     房子短按回目标屏主页；房子长按对目标屏前台 App 注入官方 Win+↑ / Win+↓ 切全屏↔非全屏；
 *     音量/静音/电源全局原样透传；语音键本地消费留空；
 *  4) 配置热加载（config.properties）、状态心跳回执（daemon_status.properties）、单实例 mkdir 锁。
 *
 * M2 起在本进程内接入 PointerEngine 与 SurfaceControl 角标图层。
 */
public class PilotDaemon {
    private static final int EV_SYN = 0;
    private static final int EV_KEY = 1;
    private static final int EVIOCGRAB = 0x40044590;

    private static final int KEYCODE_META_LEFT = 117;
    private static final int IGNORED_TASK_TYPE_VIRTUAL = 5;

    private static final Pattern DISP_HDR_RE = Pattern.compile("^Display #(\\d+)");
    private static final Pattern TOP_PKG_RE = Pattern.compile(
            "topResumedActivity=ActivityRecord\\{[^\\s]+\\s+u\\d+\\s+([a-zA-Z0-9_.]+)/");
    private static final Pattern TASK_HDR_RE = Pattern.compile(
            "^\\* Task\\{[^#]*#(\\d+)\\b.*?\\bmode=(\\w+)");
    private static final Pattern TASK_BOUNDS_RE = Pattern.compile(
            "Rect\\((-?\\d+),\\s*(-?\\d+)\\s*-\\s*(-?\\d+),\\s*(-?\\d+)\\)");

    /** 目标屏当前 top resumed task 的快照（供外接屏桌面沉浸判断/按钮坐标计算）。 */
    private static final class TopTask {
        String pkg;
        int taskId = -1;
        String mode = "";
        int l, t, r, b;
        boolean hasBounds;
    }

    // ==================== 进程级共享状态 ====================
    private static volatile boolean running = false;
    private static final AtomicBoolean cleanupDone = new AtomicBoolean(false);
    private static volatile String stamp = "";
    private static volatile PilotConfig config = PilotConfig.defaults();
    private static volatile String lastError = "";

    private static volatile int targetDisplayId = 0;
    private static volatile int extDisplayId = -1;
    private static volatile String grabState = DaemonStatus.REMOTE_DISCONNECTED;
    private static volatile String grabNode = "";

    private static final Set<String> activeNodes = ConcurrentHashMap.newKeySet();
    private static final Map<String, FileDescriptor> grabFds = new ConcurrentHashMap<>();
    private static final Object GRAB_LOCK = new Object();
    private static boolean grabFailureFlag = false;
    private static boolean grabAbortedByStop = false;

    private static final Map<Integer, String> topPkgs = new ConcurrentHashMap<>();
    private static final Map<Integer, TopTask> topTasks = new ConcurrentHashMap<>();
    static volatile boolean remoteActive = false; // 遥控活跃（任一遥控键按下；触屏后置 false 隐藏光标）

    private static ScheduledExecutorService scheduler;
    private static ScheduledExecutorService actionExecutor;
    private static KeyRouter router;
    private static PointerEngine pointer;
    private static OverlayController overlay;
    private static LayoutPalette layout;

    // Android 隐藏 API 反射句柄
    private static Context sysCtx;
    private static boolean sysCtxErrLogged = false;
    private static Object inputManager;
    private static Method injectMethod;
    private static Method setDisplayMethod;
    private static Object dgmInstance;
    private static Method getDisplayInfoMethod;
    private static Object sysCtxActivityThread;
    private static int sVirtualFlag = Integer.MIN_VALUE;

    private static volatile long lastSwitchMs = 0L;
    private static volatile long lastFullscreenToggleMs = 0L;
    private static volatile long lastHomeLongMs = 0L;
    private static volatile long lastVoiceLogMs = 0L;
    private static volatile long lastInjectErrLogMs = 0L;
    private static volatile int cachedAndroidDeviceId = -2;
    private static volatile int lastDevCheckMs = 0;
    private static final Object STATUS_LOCK = new Object();
    private static volatile boolean statusDirty = true;
    private static volatile long lastStatusWriteMs = 0L;
    private static long lastCfgMtime = Long.MIN_VALUE;
    private static long lastCfgLen = Long.MIN_VALUE;

    // ==================== 入口 ====================
    public static void main(String[] args) {
        if (!acquireLock()) {
            System.out.println("PilotDaemon already running (pid alive, cmdline PilotDaemon), exit.");
            return;
        }
        stamp = (args != null && args.length > 0 && args[0] != null) ? args[0] : "";
        if (args != null && args.length > 1 && args[1] != null) LayoutAssets.setApkPath(args[1]);
        try {
            AtomicFiles.writeTextAtomic(PilotPaths.PID_FILE, String.valueOf(android.os.Process.myPid()));
            AtomicFiles.writeTextAtomic(PilotPaths.STAMP_FILE, stamp);
        } catch (Throwable ignored) { }
        running = true;
        try { android.os.Looper.prepareMainLooper(); } catch (Throwable ignored) { }
        initReflection();
        ensureSysCtx();
        PilotPaths.ensureAppDirs();
        config = PilotConfig.readFrom(PilotPaths.CONFIG_FILE);

        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "pilot-sched");
            t.setDaemon(true);
            return t;
        });
        actionExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "pilot-action");
            t.setDaemon(true);
            return t;
        });

        pointer = PointerEngine.get();
        overlay = new OverlayController();
        overlay.start();
        LayerGuard.addOwner(pointer);

        layout = new LayoutPalette();
        router = new KeyRouter(KeyMap.defaults(), new DaemonHost());
        router.setPointerBridge(pointer);
        router.setLayoutBridge(layout);

        System.out.println("PilotDaemon started pid=" + android.os.Process.myPid() + " stamp=" + stamp + " config=" + configSummary());

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { cleanupOnExit(); } catch (Throwable ignored) { }
        }, "pilot-shutdown"));

        // 周期任务：配置热加载、外屏枚举/目标屏校验、状态心跳
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                tick();
            } catch (Throwable t) {
                log("tick err " + t);
            }
        }, 100L, 500L, TimeUnit.MILLISECONDS);

        // 节点扫描器（仅遥控器；每 2s 扫一次，节点掉线由节点线程自行收尾后重扫）
        Thread scanner = new Thread(() -> {
            while (running) {
                try { scanOnce(); } catch (Throwable t) { log("scan err " + t); }
                sleepQuiet(2000L);
            }
        }, "pilot-scan");
        scanner.setDaemon(true);
        scanner.start();

        // 前台包轮询线程（每 1s 解析 dumpsys activity activities，每 Display 取第一条 topResumedActivity）
        Thread fg = new Thread(() -> {
            while (running) {
                try { pollForegroundNow(); } catch (Throwable ignored) { }
                sleepQuiet(1000L);
            }
        }, "pilot-fg");
        fg.setDaemon(true);
        fg.start();

        // 主循环：锁目录被移除 = 请求优雅退出（App 关闭总开关 / 脚本停止）
        while (running && PilotPaths.LOCK_DIR.exists()) {
            sleepQuiet(150L);
        }
        System.out.println("PilotDaemon stop requested (lock removed=" + !PilotPaths.LOCK_DIR.exists() + "), exiting");
        shutdownNow(0);
    }

    private static boolean acquireLock() {
        for (int attempt = 0; attempt < 3; attempt++) {
            if (PilotPaths.LOCK_DIR.mkdir()) return true;
            int pid = readPidFile();
            if (pid > 0 && isPilotDaemonProcess(pid)) return false;
            // 锁内 pid 已死或不是 PilotDaemon：属残留，安全清理后重试
            try { PilotPaths.PID_FILE.delete(); } catch (Throwable ignored) { }
            try { PilotPaths.STAMP_FILE.delete(); } catch (Throwable ignored) { }
            try { PilotPaths.LOCK_DIR.delete(); } catch (Throwable ignored) { }
        }
        return PilotPaths.LOCK_DIR.mkdir();
    }

    private static int readPidFile() {
        String s = AtomicFiles.readText(PilotPaths.PID_FILE, 64);
        if (s == null) return -1;
        try { return Integer.parseInt(s.trim()); } catch (Throwable t) { return -1; }
    }

    private static boolean isPilotDaemonProcess(int pid) {
        if (pid <= 0 || !new File("/proc/" + pid).exists()) return false;
        String cmd = AtomicFiles.readText(new File("/proc/" + pid + "/cmdline"), 4096);
        return cmd != null && cmd.contains("PilotDaemon");
    }

    private static String configSummary() {
        PilotConfig c = config;
        return "route_enabled=" + c.routeEnabled
                + ", menu_long=" + c.menuLongAction
                + ", back_long=" + c.backLongAction
                + ", house_short=" + c.houseShortAction
                + ", pointer_default=" + c.pointerDefaultMode
                + ", badge=" + c.badgeEnabled + "/" + c.badgeOpacity;
    }

    // ==================== 周期 tick ====================
    private static void tick() {
        ensureSysCtx();
        checkConfig();
        refreshExternalDisplay();
        validateTargetDisplay();
        long now = SystemClock.uptimeMillis();
        LayoutPalette lp = layout;
        if (lp != null) {
            lp.tickTimeout(now);
            if (lp.isOpen()) {
                int t = resolveTargetDisplayId();
                if (t == 0 || t != extDisplayId) lp.closeQuietly("target_lost");
            }
        }
        if (statusDirty || now - lastStatusWriteMs >= 1000L) {
            writeStatusNow();
        }
    }

    private static void checkConfig() {
        File f = PilotPaths.CONFIG_FILE;
        boolean exists = f.exists();
        long m = exists ? f.lastModified() : 0L;
        long len = exists ? f.length() : -1L;
        if (m == lastCfgMtime && len == lastCfgLen) return;
        lastCfgMtime = m;
        lastCfgLen = len;
        PilotConfig nc = PilotConfig.readFrom(f);
        config = nc;
        log("config reloaded: " + configSummary());
    }

    private static void refreshExternalDisplay() {
        int ext = findExternalDisplayId();
        if (ext != extDisplayId) {
            extDisplayId = ext;
            log("external display changed: " + ext);
        }
    }

    private static void validateTargetDisplay() {
        int target = targetDisplayId;
        if (target != 0 && target != extDisplayId) {
            // 外屏被拔掉 / displayId 变化：先安全复位鼠标子态，再回落主屏 0
            resetPointerTransient("ext_lost");
            targetDisplayId = 0;
            log("target display fallback to 0 (external gone)");
            requestStatusSoon();
        }
    }

    // ==================== 输入设备扫描与独占 ====================
    private static void scanOnce() {
        File dir = new File("/dev/input");
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            String name = f.getName();
            if (!name.startsWith("event")) continue;
            String label = readNodeLabel(name);
            boolean remote = isRemoteDevice(label);
            boolean touch = isTouchDevice(label);
            if (!remote && !touch) continue;
            final String path = f.getAbsolutePath();
            if (!activeNodes.add(path)) continue;
            if (remote) {
                Thread t = new Thread(() -> monitorRemoteNode(path, label), "pilot-node-" + name);
                t.setDaemon(true);
                t.start();
            } else {
                Thread t = new Thread(() -> monitorTouchNode(path, label), "pilot-touch-" + name);
                t.setDaemon(true);
                t.start();
            }
        }
    }

    private static boolean isTouchDevice(String label) {
        if (label == null) return false;
        String l = label.toLowerCase(Locale.ROOT);
        return l.contains("touchscreen") || label.contains("触摸屏");
    }

    /** 只读旁路监听触摸屏 BTN_TOUCH：手指触屏立即隐藏自绘光标并释放鼠标遗留触点（绝不 grab）。 */
    private static void monitorTouchNode(String path, String label) {
        FileDescriptor fd = null;
        try {
            fd = Os.open(path, OsConstants.O_RDONLY, 0);
            PilotDaemon.log("touch node attached readonly " + path + " label=" + label);
            byte[] b = new byte[24];
            while (running) {
                int off = 0;
                while (off < 24) {
                    int n = Os.read(fd, b, off, 24 - off);
                    if (n < 0) throw new IOException("eof");
                    off += n;
                }
                int type = (b[16] & 0xFF) | ((b[17] & 0xFF) << 8);
                int code = (b[18] & 0xFF) | ((b[19] & 0xFF) << 8);
                int value = (b[20] & 0xFF) | ((b[21] & 0xFF) << 8)
                        | ((b[22] & 0xFF) << 16) | (b[23] << 24);
                if (type == EV_KEY && code == 330 /* BTN_TOUCH */ && value == 1) {
                    remoteActive = false;
                    if (pointer != null) pointer.onPhysicalTouchExternal();
                }
            }
        } catch (Throwable t) {
            if (running) log("touch node detached " + path + " err=" + t);
        } finally {
            if (fd != null) try { Os.close(fd); } catch (Throwable ignored) { }
            activeNodes.remove(path);
        }
    }

    private static boolean isRemoteDevice(String label) {
        if (label == null) return false;
        String l = label.toLowerCase(Locale.ROOT);
        return label.contains("遥控") || l.contains("remote");
    }

    private static String readNodeLabel(String eventName) {
        try (FileInputStream in = new FileInputStream("/sys/class/input/" + eventName + "/device/name")) {
            byte[] b = new byte[256];
            int n = in.read(b);
            return n <= 0 ? "" : new String(b, 0, n, "UTF-8").trim();
        } catch (Throwable t) {
            return "";
        }
    }

    private static void monitorRemoteNode(String path, String label) {
        FileDescriptor fd = null;
        boolean grabbed = false;
        try {
            fd = Os.open(path, OsConstants.O_RDONLY, 0);
            int r;
            try {
                Method m = Class.forName("android.system.Os")
                        .getMethod("ioctlInt", FileDescriptor.class, int.class);
                r = (Integer) m.invoke(null, fd, EVIOCGRAB);
            } catch (Throwable t) {
                // grab 失败：关闭 fd 立即退出，绝不降级成只读旁路监听（否则遥控器双触发/吞键）
                noteGrabFailure(path, "EVIOCGRAB failed: " + rootCause(t));
                try { Os.close(fd); } catch (Throwable ignored) { }
                fd = null;
                return;
            }
            if (r != 0) {
                noteGrabFailure(path, "EVIOCGRAB result=" + r);
                try { Os.close(fd); } catch (Throwable ignored) { }
                fd = null;
                return;
            }
            grabbed = true;
            synchronized (GRAB_LOCK) {
                grabFds.put(path, fd);
                grabFailureFlag = false;
                grabNode = path;
                grabState = DaemonStatus.GRABBED;
            }
            log("EVIOCGRAB ok node=" + path + " label=" + label);
            requestStatusSoon();

            byte[] b = new byte[24];
            while (running) {
                int off = 0;
                while (off < 24) {
                    int n = Os.read(fd, b, off, 24 - off);
                    if (n < 0) throw new IOException("eof");
                    off += n;
                }
                int type = (b[16] & 0xFF) | ((b[17] & 0xFF) << 8);
                int code = (b[18] & 0xFF) | ((b[19] & 0xFF) << 8);
                int value = (b[20] & 0xFF) | ((b[21] & 0xFF) << 8)
                        | ((b[22] & 0xFF) << 16) | (b[23] << 24);
                if (type == EV_KEY) {
                    if (value == 1 || value == 2) remoteActive = true;
                    if (router != null) router.onRawKey(code, value, SystemClock.uptimeMillis());
                } else if (type == EV_SYN) {
                    // 忽略同步事件
                }
            }
        } catch (Throwable t) {
            if (running) log("node detached " + path + " err=" + t);
        } finally {
            if (fd != null) {
                try { Os.close(fd); } catch (Throwable ignored) { }
            }
            if (grabbed) {
                synchronized (GRAB_LOCK) {
                    grabFds.remove(path);
                }
            }
            activeNodes.remove(path);
            if (running && router != null) router.resetPressedState();
            if (layout != null) layout.closeQuietly("remote_detached");
            remoteActive = false;
            refreshGrabStateAfterDetach();
        }
    }

    private static void noteGrabFailure(String path, String err) {
        synchronized (GRAB_LOCK) {
            grabFailureFlag = true;
        }
        lastError = err;
        System.out.println("PilotDaemon grab failed node=" + path + " " + err);
        refreshGrabStateAfterDetach();
    }

    private static void refreshGrabStateAfterDetach() {
        synchronized (GRAB_LOCK) {
            if (!grabFds.isEmpty()) {
                grabState = DaemonStatus.GRABBED;
                grabNode = grabFds.keySet().iterator().next();
            } else if (grabFailureFlag) {
                grabState = DaemonStatus.GRAB_FAILED;
                grabNode = "";
            } else {
                grabState = DaemonStatus.REMOTE_DISCONNECTED;
                grabNode = "";
            }
        }
        if (running) {
            requestStatusSoon();
        }
    }

    // ==================== 目标屏 ====================
    static int resolveTargetDisplayId() {
        int t = targetDisplayId;
        if (t != 0) {
            int ext = extDisplayId;
            if (ext <= 0) ext = findExternalDisplayId();
            if (ext != t) return 0;
        }
        return t;
    }

    static boolean isDaemonAlive() {
        return running && PilotPaths.LOCK_DIR.exists();
    }

    private static void switchTarget() {
        long now = SystemClock.uptimeMillis();
        if (now - lastSwitchMs < 800L) return;
        lastSwitchMs = now;
        resetPointerTransient("target_switch");
        int ext = findExternalDisplayId();
        extDisplayId = ext;
        int next;
        if (targetDisplayId == 0) next = (ext > 0 ? ext : 0);
        else next = 0;
        targetDisplayId = next;
        log("switch target -> " + next + " (ext=" + ext + ")");
        requestStatusSoon();
    }

    private static int findExternalDisplayId() {
        try {
            Context ctx = sysCtx;
            if (ctx == null) return -1;
            DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
            if (dm == null) return -1;
            Display[] ds = dm.getDisplays();
            if (ds == null) return -1;
            for (Display d : ds) {
                if (d == null || d.getDisplayId() == 0) continue;
                if (isVirtualDisplay(d)) continue;
                return d.getDisplayId();
            }
        } catch (Throwable ignored) { }
        return -1;
    }

    private static boolean isVirtualDisplay(Display d) {
        try {
            if (sVirtualFlag == Integer.MIN_VALUE) {
                int v = 0;
                try {
                    Field f = Display.class.getField("FLAG_VIRTUAL");
                    v = f.getInt(null);
                } catch (Throwable ignored) { }
                sVirtualFlag = v;
            }
            if (sVirtualFlag != 0 && (d.getFlags() & sVirtualFlag) != 0) return true;
            try {
                Method gt = Display.class.getMethod("getType");
                int type = (Integer) gt.invoke(d);
                return type == IGNORED_TASK_TYPE_VIRTUAL;
            } catch (Throwable ignored) { }
        } catch (Throwable ignored) { }
        return false;
    }

    static int getLayerStack(int displayId) {
        try {
            Object info = getDisplayInfoMethod.invoke(dgmInstance, displayId);
            Field f = info.getClass().getField("layerStack");
            return f.getInt(info);
        } catch (Throwable t) {
            return displayId == 0 ? 0 : displayId;
        }
    }

    static int getLogicalWidth(int displayId) {
        try {
            Object info = getDisplayInfoMethod.invoke(dgmInstance, displayId);
            Field f = info.getClass().getField("logicalWidth");
            return f.getInt(info);
        } catch (Throwable t) {
            return displayId == 0 ? 3040 : 2560;
        }
    }

    // ==================== 房子键短按：回目标屏主页 ====================
    private static void homeShort() {
        if ("NONE".equals(config.houseShortAction)) return;
        resetPointerTransient("house_short");
        int target = resolveTargetDisplayId();
        long now = SystemClock.uptimeMillis();
        boolean d = injectKeyEvent(target, KeyEvent.KEYCODE_HOME, now, now, KeyEvent.ACTION_DOWN, 0, 0);
        boolean u = injectKeyEvent(target, KeyEvent.KEYCODE_HOME, now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, 0, 0);
        log("home short -> display " + target + " ok=" + d + "/" + u);
    }

    // ==================== 房子键长按：外接屏布局盘 / 内置屏沿用全屏切换 ====================

    private static void homeLongAsync() {
        long now = SystemClock.uptimeMillis();
        if (now - lastHomeLongMs < 400L) return;
        lastHomeLongMs = now;
        if (actionExecutor == null) return;
        actionExecutor.execute(() -> {
            try {
                handleHomeLong();
            } catch (Throwable t) {
                noteError("home long err " + rootCause(t));
            }
        });
    }

    private static void handleHomeLong() {
        int target = resolveTargetDisplayId();
        if (target == 0) {
            // 内置屏保持原有长按房子 = 全屏↔非全屏
            log("home long builtin display -> legacy fullscreen toggle");
            toggleFullscreenAsync();
            return;
        }
        if (target != extDisplayId) {
            int ext = findExternalDisplayId();
            extDisplayId = ext;
            if (target != ext) {
                toggleFullscreenAsync();
                return;
            }
        }
        pollForegroundNow();
        TopTask tt = topTasks.get(target);
        String pkg = tt != null ? tt.pkg : topPkgs.get(target);
        if (pkg == null || pkg.isEmpty() || isIgnoredFullscreenPkg(pkg)) {
            log("home long ignore pkg=" + pkg + " display=" + target);
            return;
        }
        if (tt == null || !"freeform".equalsIgnoreCase(tt.mode)) {
            // 非自由窗口维持原有全屏切换行为
            log("layout palette skip non-freeform pkg=" + pkg + " mode=" + (tt == null ? "null" : tt.mode));
            toggleFullscreenAsync();
            return;
        }
        int cur = detectCurrentZone(tt, target);
        if (layout == null) layout = new LayoutPalette();
        layout.open(target, cur);
    }

    // ==================== 外接屏自由窗口预设布局 ====================

    static void showLayoutPaletteHud(int displayId, int selected, int current) {
        OverlayController o = overlay;
        if (o != null) o.showLayoutPalette(displayId, selected, current);
    }

    static void hideLayoutPaletteHud() {
        OverlayController o = overlay;
        if (o != null) o.hideLayoutPalette();
    }

    static void showLayoutToastHud(int displayId, int zone) {
        OverlayController o = overlay;
        if (o != null) o.showLayoutToast(displayId, zone);
    }

    static void applyLayoutSelectionAsync(int displayId, int selected) {
        if (actionExecutor == null) return;
        actionExecutor.execute(() -> {
            try {
                doApplyLayoutSelection(displayId, selected);
            } catch (Throwable t) {
                noteError("layout apply err " + rootCause(t));
                showLayoutToastHud(displayId, -1);
            }
        });
    }

    /** 与外接屏桌面实测一致的安全工作区：2560×1440 下为 (5,34)-(2555,1379)。 */
    private static int[] computeLayoutWorkArea(int displayId) {
        int[] wd = getRealDisplaySizeDensity(displayId);
        int w = wd[0], h = wd[1];
        if (w <= 0 || h <= 0) return new int[]{0, 0, 0, 0};
        int side = Math.max(4, Math.round(w * 5f / 2560f));
        int top = Math.max(20, Math.round(h * 34f / 1440f));
        int bottomInset = Math.max(30, Math.round(h * 61f / 1440f));
        return new int[]{side, top, w - side, h - bottomInset};
    }

    private static int[] computeZoneBounds(int displayId, int zone) {
        int[] wa = computeLayoutWorkArea(displayId);
        int l = wa[0], t = wa[1], r = wa[2], b = wa[3];
        int mx = l + (r - l) / 2;
        int my = t + (b - t) / 2;
        switch (zone) {
            case 0: return new int[]{l, t, mx, my};      // 左上 1/4
            case 1: return new int[]{l, t, r, my};       // 上半屏
            case 2: return new int[]{mx, t, r, my};      // 右上 1/4
            case 3: return new int[]{l, t, mx, b};       // 左半屏
            case 5: return new int[]{mx, t, r, b};       // 右半屏
            case 6: return new int[]{l, my, mx, b};      // 左下 1/4
            case 7: return new int[]{l, my, r, b};       // 下半屏
            case 8: return new int[]{mx, my, r, b};      // 右下 1/4
            default: return new int[]{l, t, r, b};
        }
    }

    private static int detectCurrentZone(TopTask tt, int displayId) {
        if (tt == null || !tt.hasBounds) return LayoutRenderer.ZONE_CENTER;
        int[] wd = getRealDisplaySizeDensity(displayId);
        if (isDesktopImmersiveBounds(tt, wd[0], wd[1])) return LayoutRenderer.ZONE_CENTER;
        for (int z = 0; z < LayoutRenderer.ZONE_COUNT; z++) {
            if (z == LayoutRenderer.ZONE_CENTER) continue;
            int[] want = computeZoneBounds(displayId, z);
            if (Math.abs(tt.l - want[0]) <= 12 && Math.abs(tt.t - want[1]) <= 12
                    && Math.abs(tt.r - want[2]) <= 12 && Math.abs(tt.b - want[3]) <= 12) {
                return z;
            }
        }
        return LayoutRenderer.ZONE_CENTER;
    }

    private static void doApplyLayoutSelection(int displayId, int selected) {
        int target = resolveTargetDisplayId();
        if (displayId <= 0 || target != displayId) {
            log("layout apply abort: target changed requested=" + displayId + " current=" + target);
            showLayoutToastHud(displayId, -1);
            return;
        }
        if (selected == LayoutRenderer.ZONE_CENTER) {
            log("layout apply center -> fullscreen/restore display=" + displayId);
            doToggleFullscreen();
            showLayoutToastHud(displayId, LayoutRenderer.ZONE_CENTER);
            return;
        }

        pollForegroundNow();
        TopTask tt = topTasks.get(displayId);
        String pkg = tt != null ? tt.pkg : topPkgs.get(displayId);
        if (tt == null || pkg == null || pkg.isEmpty() || isIgnoredFullscreenPkg(pkg)) {
            log("layout apply fail: no adjustable foreground pkg=" + pkg + " display=" + displayId);
            showLayoutToastHud(displayId, -1);
            return;
        }

        int[] wd = getRealDisplaySizeDensity(displayId);
        boolean wasImmersive = tt.hasBounds && isDesktopImmersiveBounds(tt, wd[0], wd[1]);
        if (wasImmersive) {
            // 实测结论：桌面沉浸态直接 resize 会残留沉浸状态，退出沉浸时 bounds 会被恢复；先退出再设置。
            log("layout apply exit desktop immersive first display=" + displayId);
            injectFullscreenShortcut(displayId, KeyEvent.KEYCODE_DPAD_DOWN);
            for (int i = 0; i < 6; i++) {
                sleepQuiet(150L);
                pollForegroundNow();
                TopTask nt = topTasks.get(displayId);
                if (nt != null && nt.hasBounds && !isDesktopImmersiveBounds(nt, wd[0], wd[1])) break;
            }
        }

        pollForegroundNow();
        tt = topTasks.get(displayId);
        if (tt == null || tt.taskId < 0 || tt.pkg == null || isIgnoredFullscreenPkg(tt.pkg)) {
            log("layout apply fail: task unavailable after immersive exit display=" + displayId);
            showLayoutToastHud(displayId, -1);
            return;
        }
        int taskId = tt.taskId;
        String taskPkg = tt.pkg;
        int[] bounds = computeZoneBounds(displayId, selected);

        boolean cmdOk = runAmTaskResize(taskId, bounds);
        log("layout apply resize task=" + taskId + " pkg=" + taskPkg + " sel=" + selected
                + " bounds=" + boundsStr(bounds) + " cmdOk=" + cmdOk);

        boolean matched = false;
        TopTask after = null;
        if (cmdOk) {
            for (int i = 0; i < 6; i++) {
                sleepQuiet(120L);
                pollForegroundNow();
                after = topTasks.get(displayId);
                if (after != null && taskPkg.equals(after.pkg) && after.hasBounds && boundsMatch(after, bounds)) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                // 个别过渡态首条命令未生效，原地重试一次并再轮询
                sleepQuiet(120L);
                boolean retryOk = runAmTaskResize(taskId, bounds);
                log("layout apply retry task=" + taskId + " cmdOk=" + retryOk);
                for (int i = 0; i < 5; i++) {
                    sleepQuiet(120L);
                    pollForegroundNow();
                    after = topTasks.get(displayId);
                    if (after != null && taskPkg.equals(after.pkg) && after.hasBounds && boundsMatch(after, bounds)) {
                        matched = true;
                        break;
                    }
                }
            }
        }

        if (matched) {
            log("layout apply OK task=" + taskId + " pkg=" + taskPkg + " bounds=" + boundsStr(bounds));
            showLayoutToastHud(displayId, selected);
        } else {
            log("layout apply FAILED task=" + taskId + " want=" + boundsStr(bounds)
                    + " actual=" + (after != null && after.hasBounds ? boundsStr(new int[]{after.l, after.t, after.r, after.b}) : "unknown"));
            showLayoutToastHud(displayId, -1);
        }
    }

    private static boolean boundsMatch(TopTask tt, int[] want) {
        return Math.abs(tt.l - want[0]) <= 12 && Math.abs(tt.t - want[1]) <= 12
                && Math.abs(tt.r - want[2]) <= 12 && Math.abs(tt.b - want[3]) <= 12;
    }

    private static String boundsStr(int[] b) {
        return b[0] + "," + b[1] + "," + b[2] + "," + b[3];
    }

    /** 实测可用的系统隐藏调试命令：am task resize <taskId> <l> <t> <r> <b>（仅 freeform 任务有效）。 */
    private static boolean runAmTaskResize(int taskId, int[] bounds) {
        String cmd = "export PATH=/system/bin:/system_ext/bin:$PATH; am task resize "
                + taskId + " " + bounds[0] + " " + bounds[1] + " " + bounds[2] + " " + bounds[3];
        Process p = null;
        try {
            p = new ProcessBuilder("/system/bin/sh", "-c", cmd).redirectErrorStream(true).start();
            boolean done = p.waitFor(3, TimeUnit.SECONDS);
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (sb.length() > 0) sb.append(' ');
                    sb.append(line);
                }
            }
            if (!done) {
                p.destroyForcibly();
                log("am task resize timeout task=" + taskId);
                return false;
            }
            int exit = p.exitValue();
            String out = sb.toString().trim();
            boolean hasErr = out.contains("Exception") || out.contains("Error") || out.contains("Unknown command")
                    || out.contains("No such") || out.contains("Can't");
            if (!out.isEmpty()) log("am task resize task=" + taskId + " exit=" + exit + " out=" + out);
            return exit == 0 && !hasErr;
        } catch (Throwable t) {
            noteError("am task resize err " + rootCause(t));
            return false;
        } finally {
            if (p != null) try { p.destroy(); } catch (Throwable ignored) { }
        }
    }

    // ==================== 房子键长按：目标屏前台 App 全屏 <-> 非全屏（§5.1） ====================
    static void toggleFullscreenAsync() {
        long now = SystemClock.uptimeMillis();
        if (now - lastFullscreenToggleMs < 500L) return;
        lastFullscreenToggleMs = now;
        if (actionExecutor == null) return;
        actionExecutor.execute(() -> {
            try { doToggleFullscreen(); } catch (Throwable t) { noteError("fullscreen toggle err " + rootCause(t)); }
        });
    }

    private static void doToggleFullscreen() {
        // 鼠标子态先安全复位（防触点残留）
        resetPointerTransient("house_long");
        int target = resolveTargetDisplayId();
        pollForegroundNow();
        String pkg = topPkgs.get(target);
        if (pkg == null || pkg.isEmpty()) {
            log("fullscreen ignore: no foreground pkg on display " + target);
            return;
        }
        if (isIgnoredFullscreenPkg(pkg)) {
            log("fullscreen ignore: launcher/system pkg=" + pkg + " display=" + target);
            return;
        }
        // ZUI 外接屏桌面自由窗口：真全屏 = Desktop Immersive（隐藏标题栏/状态栏/任务栏）。
        // 唯一官方入口是标题栏右上角「全屏/桌面沉浸」按钮（onImmersiveOrRestore），
        // Win+↑ 只走 maximized freeform（保留上下条），因此这里点击该按钮进入，沉浸态用 Win+↓ 退出。
        TopTask tt = topTasks.get(target);
        if (target != 0 && tt != null && pkg.equals(tt.pkg) && tt.hasBounds) {
            if (tryExternalDesktopImmersive(target, pkg, tt)) return;
        }
        Object atm = atmService();
        if (atm == null) {
            noteError("fullscreen: ActivityTaskManager service unavailable");
            return;
        }
        List<?> matched = findPkgTasks(atm, target, pkg);
        if (matched.isEmpty()) {
            log("fullscreen ignore: no task for pkg=" + pkg + " display=" + target);
            return;
        }
        Object task = matched.get(0);
        int taskId = readIntField(task, "taskId", -1);
        boolean moved = moveTaskToFront(taskId);
        log("fullscreen focus pkg=" + pkg + " task=" + taskId + " moved=" + moved + " display=" + target);
        sleepQuiet(140L);

        Boolean fs = isFullscreenTask(task);
        int dpad = (fs != null && fs) ? KeyEvent.KEYCODE_DPAD_DOWN : KeyEvent.KEYCODE_DPAD_UP;
        boolean ok = injectFullscreenShortcut(target, dpad);
        log("fullscreen toggle pkg=" + pkg + " fullscreenBefore=" + fs + " inject=" + (dpad == KeyEvent.KEYCODE_DPAD_UP ? "Win+UP" : "Win+DOWN") + " ok=" + ok);
    }

    /** 外接屏桌面自由窗口的全屏切换：进入走标题栏官方沉浸按钮，退出走 Win+↓。返回 true 表示已处理。 */
    private static boolean tryExternalDesktopImmersive(int target, String pkg, TopTask tt) {
        if (!"freeform".equalsIgnoreCase(tt.mode)) return false;
        int[] wd = getRealDisplaySizeDensity(target);
        int dispW = wd[0], dispH = wd[1], dpi = wd[2];
        if (dispW <= 0 || dispH <= 0) return false;

        if (isDesktopImmersiveBounds(tt, dispW, dispH)) {
            log("fullscreen immersive exit pkg=" + pkg + " task=" + tt.taskId
                    + " bounds=" + tt.l + "," + tt.t + "," + tt.r + "," + tt.b + " display=" + target);
            boolean ok = injectFullscreenShortcut(target, KeyEvent.KEYCODE_DPAD_DOWN);
            log("fullscreen immersive exit result inject=Win+DOWN ok=" + ok);
            return true;
        }
        // 非沉浸的自由窗口若已覆盖整屏（异常/过渡态），不按标题栏按钮坐标乱点，回落旧逻辑。
        if (tt.b - tt.t >= dispH - 1 && tt.r - tt.l >= dispW - 1) return false;

        float scale = dpi > 0 ? dpi / 160f : 1f;
        // ZUI 标题栏右侧按钮自右向左：关闭(26dp) / 最大化(62dp) / 桌面沉浸全屏(98dp) / 最小化(134dp)；
        // 垂直中心约在标题栏中部（约 20dp）。坐标相对任务窗口左上角。
        int tx = Math.round(tt.r - 98f * scale);
        int ty = Math.round(tt.t + 20f * scale);
        if (tx <= tt.l || tx >= tt.r || ty <= tt.t || ty >= tt.b) return false;
        log("fullscreen immersive enter pkg=" + pkg + " task=" + tt.taskId
                + " bounds=" + tt.l + "," + tt.t + "," + tt.r + "," + tt.b
                + " tap=" + tx + "," + ty + " display=" + target);
        boolean ok = injectTapOnDisplay(target, tx, ty);
        sleepQuiet(500L);
        pollForegroundNow();
        TopTask after = topTasks.get(target);
        boolean nowImmersive = after != null && after.hasBounds && isDesktopImmersiveBounds(after, dispW, dispH);
        log("fullscreen immersive enter result tap=" + ok + " nowImmersive=" + nowImmersive);
        return true;
    }

    private static boolean isDesktopImmersiveBounds(TopTask tt, int dispW, int dispH) {
        return tt.hasBounds && tt.l <= 1 && tt.t <= 1
                && tt.r - tt.l >= dispW - 2 && tt.b - tt.t >= dispH - 2;
    }

    static int[] getRealDisplaySizeDensity(int displayId) {
        try {
            Context ctx = sysCtx;
            if (ctx != null) {
                DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
                if (dm != null) {
                    Display d = dm.getDisplay(displayId);
                    if (d != null) {
                        android.util.DisplayMetrics m = new android.util.DisplayMetrics();
                        d.getRealMetrics(m);
                        if (m.widthPixels > 0 && m.heightPixels > 0) {
                            return new int[]{m.widthPixels, m.heightPixels, m.densityDpi};
                        }
                    }
                }
            }
        } catch (Throwable ignored) { }
        try {
            if (getDisplayInfoMethod != null && dgmInstance != null) {
                Object info = getDisplayInfoMethod.invoke(dgmInstance, displayId);
                int w = readIntField(info, "logicalWidth", 0);
                int h = readIntField(info, "logicalHeight", 0);
                int dpi = readIntField(info, "logicalDensityDpi", 0);
                if (dpi <= 0) dpi = readIntField(info, "densityDpi", 0);
                if (w > 0 && h > 0) return new int[]{w, h, dpi > 0 ? dpi : 160};
            }
        } catch (Throwable ignored) { }
        return new int[]{0, 0, 160};
    }

    /** 仅向目标屏注入标题栏按钮的触摸点击（不改焦点注入假点击）。 */
    private static boolean injectTapOnDisplay(int disp, float x, float y) {
        if (inputManager == null || injectMethod == null || setDisplayMethod == null) return false;
        try {
            long down = SystemClock.uptimeMillis();
            boolean d = sendTouchEvent(disp, MotionEvent.ACTION_DOWN, down, down, x, y);
            sleepQuiet(55L);
            boolean u = sendTouchEvent(disp, MotionEvent.ACTION_UP, down, SystemClock.uptimeMillis(), x, y);
            return d && u;
        } catch (Throwable t) {
            noteError("fullscreen tap err " + rootCause(t));
            return false;
        }
    }

    private static boolean sendTouchEvent(int disp, int action, long downTime, long eventTime, float x, float y) {
        try {
            MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
            pp.id = 0;
            pp.toolType = MotionEvent.TOOL_TYPE_FINGER;
            MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
            pc.x = x;
            pc.y = y;
            pc.pressure = 1f;
            pc.size = 1f;
            MotionEvent ev = MotionEvent.obtain(downTime, eventTime, action, 1,
                    new MotionEvent.PointerProperties[]{pp}, new MotionEvent.PointerCoords[]{pc},
                    0, 0, 1f, 1f, -1, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
            setDisplayMethod.invoke(ev, disp);
            Object r = injectMethod.invoke(inputManager, ev, 0);
            ev.recycle();
            return Boolean.TRUE.equals(r);
        } catch (Throwable t) {
            noteError("fullscreen touch err " + rootCause(t));
            return false;
        }
    }

    private static boolean isIgnoredFullscreenPkg(String pkg) {
        if (pkg == null) return true;
        return pkg.equals("com.zui.launcher")
                || pkg.equals("com.zui.desktoplauncher")
                || pkg.startsWith("com.android.systemui")
                || pkg.startsWith("com.android.launcher")
                || pkg.equals(PilotPaths.PKG);
    }

    private static boolean moveTaskToFront(int taskId) {
        if (taskId < 0) return false;
        try {
            Object am = Class.forName("android.app.ActivityManager")
                    .getDeclaredMethod("getService").invoke(null);
            if (am == null) return false;
            for (Method m : am.getClass().getMethods()) {
                if (!"moveTaskToFront".equals(m.getName())) continue;
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length < 2 || pt[0] != int.class || pt[1] != int.class) continue;
                Object[] args = new Object[pt.length];
                args[0] = taskId;
                args[1] = 0;
                for (int i = 2; i < pt.length; i++) args[i] = defaultValue(pt[i]);
                m.invoke(am, args);
                return true;
            }
        } catch (Throwable t) {
            noteError("moveTaskToFront err " + rootCause(t));
        }
        return false;
    }

    private static Object defaultValue(Class<?> c) {
        if (c == int.class) return 0;
        if (c == long.class) return 0L;
        if (c == boolean.class) return false;
        if (c == float.class) return 0f;
        return null;
    }

    private static Object atmService() {
        try {
            Method m = Class.forName("android.app.ActivityTaskManager").getDeclaredMethod("getService");
            m.setAccessible(true);
            return m.invoke(null);
        } catch (Throwable t) {
            noteError("atm service err " + rootCause(t));
            return null;
        }
    }

    private static List<?> findPkgTasks(Object atm, int displayId, String pkg) {
        java.util.List<Object> out = new java.util.ArrayList<>();
        try {
            for (Method m : atm.getClass().getMethods()) {
                if (m.getName().equals("getAllRootTaskInfosOnDisplay")
                        && m.getParameterTypes().length == 1
                        && m.getParameterTypes()[0] == int.class) {
                    List<?> list = (List<?>) m.invoke(atm, displayId);
                    if (list == null) break;
                    for (Object item : list) {
                        if (pkg.equals(taskPkg(item))) out.add(item);
                    }
                    break;
                }
            }
        } catch (Throwable t) {
            noteError("findPkgTasks err " + rootCause(t));
        }
        return out;
    }

    private static String taskPkg(Object t) {
        android.content.ComponentName top = readFieldObj(t, "topActivity", android.content.ComponentName.class);
        if (top != null) return top.getPackageName();
        android.content.Intent bi = readFieldObj(t, "baseIntent", android.content.Intent.class);
        if (bi != null && bi.getComponent() != null) return bi.getComponent().getPackageName();
        return null;
    }

    private static Boolean isFullscreenTask(Object t) {
        try {
            Object cfg = readFieldObj(t, "configuration", null);
            if (cfg != null) {
                Object wc = readFieldObj(cfg, "windowConfiguration", null);
                Object wm = wc != null ? readFieldObj(wc, "mWindowingMode", null) : null;
                if (!(wm instanceof Integer) && wc != null) wm = readFieldObj(wc, "windowingMode", null);
                if (wm instanceof Integer) return ((Integer) wm) == 1;
            }
        } catch (Throwable ignored) { }
        String s = String.valueOf(t);
        if (s.contains("mWindowingMode=fullscreen")) return Boolean.TRUE;
        if (s.contains("mWindowingMode=freeform") || s.contains("mWindowingMode=undefined")) return Boolean.FALSE;
        return null;
    }

    private static <T> T readFieldObj(Object o, String name, Class<T> type) {
        try {
            if (o == null) return null;
            Field f = findField(o.getClass(), name);
            if (f == null) return null;
            f.setAccessible(true);
            Object v = f.get(o);
            return type == null || type.isInstance(v) ? (T) v : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static int readIntField(Object o, String name, int def) {
        Object v = readFieldObj(o, name, null);
        return v instanceof Integer ? (Integer) v : def;
    }

    private static Field findField(Class<?> c, String name) {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            try { return k.getDeclaredField(name); } catch (NoSuchFieldException ignored) { }
        }
        return null;
    }

    /** 注入联想官方 Win+↑ / Win+↓ 组合键（Meta 117 + DPAD_UP 19 / DPAD_DOWN 20），严格按时序成组发送。 */
    private static boolean injectFullscreenShortcut(int dispId, int dpadKeyCode) {
        if (inputManager == null || injectMethod == null || setDisplayMethod == null) return false;
        try {
            int devId = findKeyboardDeviceId();
            long down = SystemClock.uptimeMillis();
            int meta = KeyEvent.META_META_ON | KeyEvent.META_META_LEFT_ON;
            sendRawKey(dispId, KEYCODE_META_LEFT, down, down, KeyEvent.ACTION_DOWN, 0, meta, devId);
            sleepQuiet(40L);
            sendRawKey(dispId, dpadKeyCode, down, SystemClock.uptimeMillis(), KeyEvent.ACTION_DOWN, 0, meta, devId);
            sleepQuiet(70L);
            sendRawKey(dispId, dpadKeyCode, down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, 0, meta, devId);
            sleepQuiet(40L);
            sendRawKey(dispId, KEYCODE_META_LEFT, down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, 0, 0, devId);
            return true;
        } catch (Throwable t) {
            noteError("fullscreen shortcut err " + rootCause(t));
            return false;
        }
    }

    private static boolean sendRawKey(int targetDisp, int keyCode, long downTime, long eventTime,
                                      int action, int repeat, int metaState, int devId) {
        try {
            KeyEvent ev = new KeyEvent(downTime, eventTime, action, keyCode, repeat, metaState,
                    devId, 0, 0, InputDevice.SOURCE_KEYBOARD);
            if (targetDisp >= 0 && setDisplayMethod != null) setDisplayMethod.invoke(ev, targetDisp);
            Object r = injectMethod.invoke(inputManager, ev, 0);
            return Boolean.TRUE.equals(r);
        } catch (Throwable t) {
            noteError("inject key=" + keyCode + " err " + rootCause(t));
            return false;
        }
    }

    // ==================== 按键注入 ====================
    static boolean injectKeyEvent(int targetDisp, int keyCode, long downTime, long eventTime,
                                  int action, int repeat, int metaState) {
        if (inputManager == null || injectMethod == null) return false;
        try {
            int devId = findAndroidRemoteDeviceId();
            KeyEvent ev = new KeyEvent(downTime, eventTime, action, keyCode, repeat, metaState,
                    devId, 0, 0, InputDevice.SOURCE_KEYBOARD);
            if (targetDisp >= 0 && setDisplayMethod != null) setDisplayMethod.invoke(ev, targetDisp);
            Object r = injectMethod.invoke(inputManager, ev, 0);
            return Boolean.TRUE.equals(r);
        } catch (Throwable t) {
            long now = SystemClock.uptimeMillis();
            if (now - lastInjectErrLogMs > 5000L) {
                lastInjectErrLogMs = now;
                noteError("inject key=" + keyCode + " disp=" + targetDisp + " err " + rootCause(t));
            }
            return false;
        }
    }

    private static int findAndroidRemoteDeviceId() {
        if (inputManager == null) return -1;
        int now = (int) (SystemClock.uptimeMillis() % Integer.MAX_VALUE);
        if (cachedAndroidDeviceId != -2 && Math.abs(now - lastDevCheckMs) < 3000) return cachedAndroidDeviceId;
        lastDevCheckMs = now;
        try {
            Method mIds = inputManager.getClass().getMethod("getInputDeviceIds");
            Method mGet = inputManager.getClass().getMethod("getInputDevice", int.class);
            int[] ids = (int[]) mIds.invoke(inputManager);
            if (ids != null) {
                for (int id : ids) {
                    InputDevice d = (InputDevice) mGet.invoke(inputManager, id);
                    if (d != null && isRemoteDevice(d.getName()) && !d.isVirtual()) {
                        cachedAndroidDeviceId = id;
                        return id;
                    }
                }
            }
        } catch (Throwable t) {
            log("findRemoteDevId err root=" + rootCause(t));
        }
        cachedAndroidDeviceId = -1;
        return -1;
    }

    private static int findKeyboardDeviceId() {
        try {
            Object im = inputManager;
            if (im == null) return -1;
            Method mIds = im.getClass().getMethod("getInputDeviceIds");
            Method mGet = im.getClass().getMethod("getInputDevice", int.class);
            int[] ids = (int[]) mIds.invoke(im);
            int fallback = -1;
            if (ids != null) {
                for (int id : ids) {
                    InputDevice d = (InputDevice) mGet.invoke(im, id);
                    if (d == null || d.isVirtual()) continue;
                    if (!d.supportsSource(InputDevice.SOURCE_KEYBOARD)) continue;
                    if (isRemoteDevice(d.getName())) return id;
                    if (fallback < 0) fallback = id;
                }
            }
            return fallback;
        } catch (Throwable t) {
            return -1;
        }
    }

    // ==================== 前台包轮询 ====================
    private static Map<Integer, String> pollForegroundNow() {
        Map<Integer, String> out = new HashMap<>();
        Map<Integer, TopTask> tasks = new HashMap<>();
        Process p = null;
        BufferedReader br = null;
        try {
            p = new ProcessBuilder("/system/bin/sh", "-c",
                    "export PATH=/system/bin:/system_ext/bin:$PATH; dumpsys activity activities 2>/dev/null").start();
            br = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"), 8192);
            int curDisp = -1;
            int curTaskId = -1;
            String curTaskMode = "";
            int curL = 0, curT = 0, curR = 0, curB = 0;
            boolean curHasBounds = false;
            boolean curTopCaptured = false;
            String line;
            while ((line = br.readLine()) != null) {
                String s = line.trim();
                Matcher dm = DISP_HDR_RE.matcher(s);
                if (dm.find()) {
                    try { curDisp = Integer.parseInt(dm.group(1)); } catch (Throwable ignored) { curDisp = -1; }
                    curTaskId = -1;
                    curTaskMode = "";
                    curHasBounds = false;
                    curTopCaptured = false;
                    continue;
                }
                if (curDisp < 0) continue;
                if (s.startsWith("* Task{")) {
                    Matcher tm = TASK_HDR_RE.matcher(s);
                    if (tm.find()) {
                        try { curTaskId = Integer.parseInt(tm.group(1)); } catch (Throwable ignored) { curTaskId = -1; }
                        curTaskMode = tm.group(2);
                    } else {
                        curTaskId = -1;
                        curTaskMode = "";
                    }
                    curHasBounds = false;
                    continue;
                }
                if (curTaskId >= 0 && !curHasBounds && s.startsWith("mBounds=Rect(")) {
                    Matcher bm = TASK_BOUNDS_RE.matcher(s);
                    if (bm.find()) {
                        try {
                            curL = Integer.parseInt(bm.group(1));
                            curT = Integer.parseInt(bm.group(2));
                            curR = Integer.parseInt(bm.group(3));
                            curB = Integer.parseInt(bm.group(4));
                            curHasBounds = true;
                        } catch (Throwable ignored) { }
                    }
                }
                if (!curTopCaptured && s.contains("topResumedActivity=ActivityRecord{")) {
                    Matcher pm = TOP_PKG_RE.matcher(line);
                    if (pm.find()) {
                        String pkg = pm.group(1);
                        if (!out.containsKey(curDisp)) out.put(curDisp, pkg);
                        TopTask tt = new TopTask();
                        tt.pkg = pkg;
                        tt.taskId = curTaskId;
                        tt.mode = curTaskMode;
                        tt.l = curL; tt.t = curT; tt.r = curR; tt.b = curB;
                        tt.hasBounds = curHasBounds;
                        tasks.put(curDisp, tt);
                        curTopCaptured = true;
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (br != null) try { br.close(); } catch (Throwable ignored) { }
            if (p != null) try { p.destroyForcibly(); } catch (Throwable ignored) { }
        }
        if (!out.isEmpty()) {
            topPkgs.clear();
            topPkgs.putAll(out);
            topTasks.clear();
            topTasks.putAll(tasks);
        }
        return out;
    }

    // ==================== 反射初始化 ====================
    private static void initReflection() {
        try {
            Class<?> imgCls = Class.forName("android.hardware.input.InputManagerGlobal");
            inputManager = imgCls.getMethod("getInstance").invoke(null);
            injectMethod = imgCls.getMethod("injectInputEvent", android.view.InputEvent.class, int.class);
        } catch (Throwable t) {
            System.out.println("init IM err " + rootCause(t));
        }
        try {
            Class<?> ie = Class.forName("android.view.InputEvent");
            setDisplayMethod = ie.getDeclaredMethod("setDisplayId", int.class);
            setDisplayMethod.setAccessible(true);
        } catch (Throwable t) {
            System.out.println("init setDisplayId err " + t);
        }
        try {
            Class<?> dgmCls = Class.forName("android.hardware.display.DisplayManagerGlobal");
            dgmInstance = dgmCls.getMethod("getInstance").invoke(null);
            getDisplayInfoMethod = dgmCls.getMethod("getDisplayInfo", int.class);
        } catch (Throwable t) {
            System.out.println("init DGM err " + rootCause(t));
        }
    }

    private static void ensureSysCtx() {
        if (sysCtx != null) return;
        try {
            if (android.os.Looper.myLooper() == null) android.os.Looper.prepare();
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object atObj = sysCtxActivityThread;
            if (atObj == null) {
                atObj = at.getMethod("systemMain").invoke(null);
                sysCtxActivityThread = atObj;
            }
            sysCtx = (Context) at.getMethod("getSystemContext").invoke(atObj);
            System.out.println("sysCtx ready pkg=" + sysCtx.getPackageName());
        } catch (Throwable t) {
            if (!sysCtxErrLogged) {
                sysCtxErrLogged = true;
                System.out.println("sysCtx init err " + rootCause(t));
            }
        }
    }

    private static Throwable rootCause(Throwable t) {
        Throwable c = t;
        while (c != null && c.getCause() != null) c = c.getCause();
        return c == null ? t : c;
    }

    // ==================== 状态回执 ====================
    static void requestStatusSoon() {
        statusDirty = true;
        ScheduledExecutorService s = scheduler;
        if (s != null && running) {
            try {
                s.execute(() -> {
                    try { writeStatusNow(); } catch (Throwable ignored) { }
                });
            } catch (Throwable ignored) { }
        }
    }

    private static void writeStatusNow() {
        synchronized (STATUS_LOCK) {
            try {
                DaemonStatus st = new DaemonStatus();
                st.pid = android.os.Process.myPid();
                st.stamp = stamp;
                st.heartbeatMs = System.currentTimeMillis();
                st.grabState = grabState;
                st.grabNode = grabNode;
                st.targetDisplayId = resolveTargetDisplayId();
                String pkg = topPkgs.get(st.targetDisplayId);
                st.targetPkg = pkg == null ? "" : pkg;
                st.pointerMode = pointer != null ? pointer.currentModeForStatus(st.targetDisplayId) : "native";
                st.lastError = lastError;
                st.extDisplayId = extDisplayId;
                st.write();
                statusDirty = false;
                lastStatusWriteMs = SystemClock.uptimeMillis();
            } catch (Throwable ignored) { }
        }
    }

    private static void noteError(String err) {
        if (err == null) return;
        if (err.length() > 240) err = err.substring(0, 240);
        lastError = err;
        System.out.println("PilotDaemon error: " + err);
    }

    static void log(String msg) {
        System.out.println("PilotDaemon " + msg);
    }

    // ==================== 退出清理 ====================
    private static void shutdownNow(int code) {
        running = false;
        cleanupOnExit();
        try { PilotPaths.PID_FILE.delete(); } catch (Throwable ignored) { }
        try { PilotPaths.STAMP_FILE.delete(); } catch (Throwable ignored) { }
        // 锁目录由触发退出的一方移除（App 停守护 / 脚本停止），这里不重复删
        System.exit(code);
    }

    private static void cleanupOnExit() {
        if (!cleanupDone.compareAndSet(false, true)) return;
        try { if (layout != null) layout.closeQuietly("daemon_exit"); } catch (Throwable ignored) { }
        try { if (router != null) router.shutdown(); } catch (Throwable ignored) { }
        try { if (pointer != null) pointer.shutdown(); } catch (Throwable ignored) { }
        try { if (overlay != null) overlay.shutdown(); } catch (Throwable ignored) { }
        try { if (scheduler != null) scheduler.shutdownNow(); } catch (Throwable ignored) { }
        try { if (actionExecutor != null) actionExecutor.shutdownNow(); } catch (Throwable ignored) { }
        // 关闭所有被 grab 的 fd：内核立即释放独占，遥控器恢复原生通路
        for (Map.Entry<String, FileDescriptor> e : grabFds.entrySet()) {
            try { Os.close(e.getValue()); } catch (Throwable ignored) { }
        }
        grabFds.clear();
    }

    /** 安全复位鼠标子态（释放遗留触点、退出滚动/拖动锁）。 */
    static void resetPointerTransient(String why) {
        if (pointer != null) pointer.resetTransientExternal(why);
    }

    static PilotConfig getConfig() {
        return config;
    }

    static String getForegroundPkg(int displayId) {
        return displayId >= 0 ? topPkgs.get(displayId) : null;
    }

    static void refreshForegroundNow() {
        try { pollForegroundNow(); } catch (Throwable ignored) { }
    }

    static boolean isPointerModeOnDisplay(int displayId) {
        PointerEngine p = pointer;
        return p != null && p.isPointerModeOnDisp(displayId);
    }

    static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    // ==================== Host 实现 ====================
    private static final class DaemonHost implements KeyRouter.Host {
        @Override public void injectTargeted(LogicalKey key, int action, int repeat, long downTime) {
            int disp = resolveTargetDisplayId();
            injectKeyEvent(disp, key.androidKeyCode, downTime, SystemClock.uptimeMillis(), action, repeat, 0);
        }

        @Override public void injectGlobal(LogicalKey key, int action, int repeat, long downTime) {
            injectKeyEvent(-1, key.androidKeyCode, downTime, SystemClock.uptimeMillis(), action, repeat, 0);
        }

        @Override public void onSwitchTarget() {
            if ("NONE".equals(config.menuLongAction)) return;
            switchTarget();
        }

        @Override public void onTogglePointer() {
            if ("NONE".equals(config.backLongAction)) return;
            if (pointer != null) pointer.togglePointerMode();
            else log("long-press back TOGGLE_POINTER ignored (pointer engine not ready)");
        }

        @Override public void onHomeShort() {
            homeShort();
        }

        @Override public void onHomeLong() {
            homeLongAsync();
        }

        @Override public void onVoice() {
            long now = SystemClock.uptimeMillis();
            if (now - lastVoiceLogMs > 2000L) {
                lastVoiceLogMs = now;
                log("voice key consumed locally (first version empty)");
            }
        }

        @Override public void log(String msg) {
            PilotDaemon.log(msg);
        }
    }
}