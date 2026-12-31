package com.y700.pilot;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.hardware.display.DisplayManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * y700-pilot 第一版极简 App UI（严格按 ui/app-design.html 定稿稿实现）：
 *   ① 跨屏路由总开关（大开关卡）
 *   ② 守护进程存活状态（运行状态 / 当前目标屏 / 当前模式 + 重启/重新拉起）
 *   ③ 模式角标透明度滑杆（20%～100%）+ 模式角标预览
 *   ④ 「更多配置 · 后续开放」只读预留卡
 * 顶部栏只读胶囊：外屏已连接 / 未接外屏、Root 已授权 / Root 未授权。
 * 横屏两栏（左：开关+守护；右：模式角标）、竖屏单列；旋转不重启 Activity、不重启守护、配置不丢。
 * 守护生命周期四铁律：只跟 route_enabled 总开关走，不跟 App 窗口生命周期走；所有 su 操作在后台线程。
 */
public class MainActivity extends Activity implements DisplayManager.DisplayListener {
    private static final int ICON_VIRTUAL = 5;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService powerWorker = Executors.newSingleThreadExecutor();
    private final Object configLock = new Object();
    private final AtomicBoolean opRunning = new AtomicBoolean(false);
    private final AtomicBoolean rootCheckInFlight = new AtomicBoolean(false);
    private final AtomicBoolean powerPollInFlight = new AtomicBoolean(false);
    private final AtomicBoolean bypassPending = new AtomicBoolean(false);
    private final AtomicBoolean hangupPending = new AtomicBoolean(false);

    private PilotConfig config = PilotConfig.defaults();
    private DisplayManager dm;
    private FrameLayout container;
    private boolean resumed;
    private boolean displayListenerRegistered;
    private boolean portrait;

    private volatile boolean rootGranted = false;
    private volatile boolean extByApp = false;
    private volatile boolean extByDaemon = false;
    private volatile String lastOpError = "";
    private boolean liveAlive = false;
    private int livePid = -1;
    private int liveTarget = 0;
    private String liveMode = "native";
    private int liveExtId = -1;
    private int tickCount = 0;

    // 视图引用
    private Widgets.PillView extPill, rootPill, daemonBadge;
    private LinearLayout heroCard;
    private TextView heroKicker, heroState, heroDesc;
    private Widgets.SwitchView heroSwitch;
    private TextView mLabel1, mLabel2, mLabel3;
    private TextView mVal1, mVal2, mVal3, mSub1, mSub2, mSub3;
    private TextView hintText, alertText, noteText;
    private Widgets.ActionButton actionBtn;
    private Widgets.BadgeIconView iconNative, iconPointer;
    private TextView opacityValue, tipText;
    private Widgets.SliderView slider;
    private int heroMode = -1;

    // 电源与挂机卡片
    private volatile PowerMonitor.State powerState = new PowerMonitor.State();
    private int powerBoxOnMode = -1;
    private Widgets.PrimaryButton hangBtn;
    private TextView hangTip;
    private Widgets.SwitchView bypassSwitch;
    private Widgets.PillView bypassBadge, chargeBadge;
    private LinearLayout powerBox;
    private TextView powerVal, powerSub;
    private TextView bypassTip;
    private static final String BYPASS_TIP = "未接电源时也能打开开关，接通充电器后生效；拔掉电源系统会自动关闭旁路。";

    // 隔空手势卡片（正式 App 接入：张掌暂停/播放 + 食指转圈调音量）
    private static final int REQ_GESTURE_CAMERA = 7101;
    private LinearLayout gestureCard;
    private Widgets.SwitchView gestureSwitch;
    private Widgets.PillView gestureBadge;
    private LinearLayout gestureStatusRow;
    private TextView gestureTip;
    private int gestureCardMode = -1;
    private boolean gesturePendingEnable = false;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!resumed) return;
            refreshStatus();
            main.postDelayed(this, 1000L);
        }
    };

    private final Runnable powerTick = new Runnable() {
        @Override public void run() {
            if (!resumed) return;
            pollPowerAsync();
            main.postDelayed(this, 2500L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            getWindow().setStatusBarColor(Color.TRANSPARENT);
            getWindow().setNavigationBarColor(Widgets.BG);
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        } catch (Throwable ignored) { }

        container = new FrameLayout(this);
        container.setBackgroundColor(Widgets.BG);
        container.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                int l = insets.getSystemWindowInsetLeft();
                int t = insets.getSystemWindowInsetTop();
                int r = insets.getSystemWindowInsetRight();
                int b = insets.getSystemWindowInsetBottom();
                if (Build.VERSION.SDK_INT >= 30) {
                    Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                    l = bars.left; t = bars.top; r = bars.right; b = bars.bottom;
                }
                v.setPadding(l, t, r, b);
                return insets;
            }
        });
        setContentView(container);

        synchronized (configLock) {
            config = PilotConfig.readFrom(PilotPaths.CONFIG_FILE);
        }
        dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        refreshExtByApp();
        buildUi();
        applyState();

        if (!PilotPaths.CONFIG_FILE.exists()) {
            queueSaveConfig();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (!displayListenerRegistered && dm != null) {
            try {
                dm.registerDisplayListener(this, main);
                displayListenerRegistered = true;
            } catch (Throwable ignored) { }
        }
        refreshExtByApp();
        refreshStatus();
        applyState();
        checkRootAsync(true);
        boolean enabled;
        synchronized (configLock) { enabled = config.routeEnabled; }
        if (enabled && !isHealthyNow()) {
            autoStartDaemon();
        }
        main.removeCallbacks(tick);
        main.postDelayed(tick, 1000L);
        main.removeCallbacks(powerTick);
        pollPowerAsync();
        main.postDelayed(powerTick, 2500L);
        syncGestureOnResume();
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        main.removeCallbacks(tick);
        main.removeCallbacks(powerTick);
        if (displayListenerRegistered && dm != null) {
            try { dm.unregisterDisplayListener(this); } catch (Throwable ignored) { }
            displayListenerRegistered = false;
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        resumed = false;
        main.removeCallbacks(tick);
        main.removeCallbacks(powerTick);
        // 不停止守护进程：守护只跟 route_enabled 总开关走
        worker.shutdownNow();
        powerWorker.shutdownNow();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        buildUi();
        applyState();
    }

    // ---------- DisplayListener（只读外屏插拔） ----------
    @Override public void onDisplayAdded(int displayId) { refreshExtByApp(); applyState(); }
    @Override public void onDisplayRemoved(int displayId) { refreshExtByApp(); applyState(); }
    @Override public void onDisplayChanged(int displayId) { refreshExtByApp(); applyState(); }

    private void refreshExtByApp() {
        boolean found = false;
        try {
            if (dm != null) {
                Display[] ds = dm.getDisplays();
                if (ds != null) {
                    for (Display d : ds) {
                        if (d == null || d.getDisplayId() == 0) continue;
                        if (isVirtualDisplay(d)) continue;
                        found = true;
                        break;
                    }
                }
            }
        } catch (Throwable ignored) { }
        extByApp = found;
    }

    private static boolean isVirtualDisplay(Display d) {
        try {
            try {
                Field f = Display.class.getField("FLAG_VIRTUAL");
                int v = f.getInt(null);
                if (v != 0 && (d.getFlags() & v) != 0) return true;
            } catch (Throwable ignored) { }
            try {
                Method gt = Display.class.getMethod("getType");
                int type = (Integer) gt.invoke(d);
                return type == ICON_VIRTUAL;
            } catch (Throwable ignored) { }
        } catch (Throwable ignored) { }
        return false;
    }

    // ---------- 状态与配置 ----------
    private boolean isHealthyNow() {
        try {
            DaemonStatus ds = DaemonController.readStatus(this);
            return ds.isHealthy(System.currentTimeMillis(), DaemonController.apkStamp(this));
        } catch (Throwable t) {
            return false;
        }
    }

    private void refreshStatus() {
        DaemonStatus ds;
        boolean alive;
        try {
            ds = DaemonController.readStatus(this);
            alive = ds.isHealthy(System.currentTimeMillis(), DaemonController.apkStamp(this));
        } catch (Throwable t) {
            ds = new DaemonStatus();
            alive = false;
        }
        final boolean routeEnabledNow;
        synchronized (configLock) { routeEnabledNow = config.routeEnabled; }
        liveAlive = routeEnabledNow && alive;
        if (alive && routeEnabledNow) {
            livePid = ds.pid;
            liveTarget = ds.targetDisplayId;
            liveMode = ds.pointerMode == null ? "native" : ds.pointerMode;
            liveExtId = ds.extDisplayId;
        } else {
            livePid = -1;
        }
        extByDaemon = alive && ds.extDisplayId > 0;
        applyState();
    }

    private String snapshotConfig() {
        synchronized (configLock) {
            return config.toText();
        }
    }

    private void queueSaveConfig() {
        final String text = snapshotConfig();
        try {
            worker.execute(new Runnable() {
                @Override public void run() {
                    AtomicFiles.writeTextAtomic(PilotPaths.CONFIG_FILE, text);
                }
            });
        } catch (RejectedExecutionException ignored) { }
    }

    private void checkRootAsync(final boolean resetProbe) {
        if (!rootCheckInFlight.compareAndSet(false, true)) return;
        try {
            worker.execute(new Runnable() {
                @Override public void run() {
                    if (resetProbe) RootExec.resetProbe();
                    final boolean ok = RootExec.isRootAvailable();
                    main.post(new Runnable() {
                        @Override public void run() {
                            rootCheckInFlight.set(false);
                            if (ok != rootGranted) {
                                rootGranted = ok;
                                applyState();
                                if (ok) pollPowerAsync();
                            }
                        }
                    });
                }
            });
        } catch (RejectedExecutionException e) {
            rootCheckInFlight.set(false);
        }
    }

    /** 铁律 2：App 启动/回前台时，仅当 route_enabled=true 且守护不健康才自动补拉（最多 1~2 次）。 */
    private void autoStartDaemon() {
        if (!opRunning.compareAndSet(false, true)) return;
        try {
            worker.execute(new Runnable() {
                @Override public void run() {
                    RootExec.resetProbe();
                    DaemonController.Result r = DaemonController.ensureRunning(MainActivity.this, 2);
                    final boolean ok = r.ok;
                    final String msg = r.message;
                    main.post(new Runnable() {
                        @Override public void run() {
                            opRunning.set(false);
                            if (ok) lastOpError = ""; else lastOpError = msg == null ? "" : msg;
                            refreshStatus();
                            checkRootAsync(false);
                        }
                    });
                }
            });
        } catch (RejectedExecutionException e) {
            opRunning.set(false);
        }
    }

    private void onSwitchClicked() {
        if (opRunning.get()) return;
        final boolean target;
        synchronized (configLock) {
            target = !config.routeEnabled;
            config.routeEnabled = target;
        }
        final String cfgText = snapshotConfig();
        lastOpError = "";
        opRunning.set(true);
        if (!target) liveAlive = false;
        applyState();
        try {
            worker.execute(new Runnable() {
                @Override public void run() {
                    // 铁律 3：关闭总开关先原子写 route_enabled=false 防误补拉，再优雅停守护
                    AtomicFiles.writeTextAtomic(PilotPaths.CONFIG_FILE, cfgText);
                    RootExec.resetProbe();
                    DaemonController.Result r = target
                            ? DaemonController.ensureRunning(MainActivity.this, 2)
                            : DaemonController.stopDaemon(MainActivity.this);
                    final boolean ok = r.ok;
                    final String msg = r.message;
                    main.post(new Runnable() {
                        @Override public void run() {
                            opRunning.set(false);
                            if (ok) {
                                if (target) lastOpError = "";
                            } else {
                                lastOpError = msg == null ? "" : msg;
                            }
                            refreshStatus();
                            checkRootAsync(false);
                        }
                    });
                }
            });
        } catch (RejectedExecutionException e) {
            opRunning.set(false);
        }
    }

    private void onActionClicked() {
        boolean enabled;
        synchronized (configLock) { enabled = config.routeEnabled; }
        if (!enabled || opRunning.get()) return;
        lastOpError = "";
        opRunning.set(true);
        applyState();
        try {
            worker.execute(new Runnable() {
                @Override public void run() {
                    RootExec.resetProbe();
                    if (isHealthyNow()) {
                        DaemonController.stopDaemon(MainActivity.this);
                    }
                    DaemonController.Result r = DaemonController.ensureRunning(MainActivity.this, 2);
                    final boolean ok = r.ok;
                    final String msg = r.message;
                    main.post(new Runnable() {
                        @Override public void run() {
                            opRunning.set(false);
                            if (ok) lastOpError = ""; else lastOpError = msg == null ? "" : msg;
                            refreshStatus();
                            checkRootAsync(false);
                        }
                    });
                }
            });
        } catch (RejectedExecutionException e) {
            opRunning.set(false);
        }
    }

    // ---------- 息屏挂机 / 旁路充电 ----------
    private void toast(String msg) {
        try { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) { }
    }

    private void pollPowerAsync() {
        if (!powerPollInFlight.compareAndSet(false, true)) return;
        try {
            powerWorker.execute(new Runnable() {
                @Override public void run() {
                    final PowerMonitor.State fresh = PowerMonitor.read(MainActivity.this);
                    final PowerMonitor.State prev = powerState;
                    final PowerMonitor.State merged = mergePowerState(prev, fresh);
                    main.post(new Runnable() {
                        @Override public void run() {
                            powerPollInFlight.set(false);
                            if (!resumed) return;
                            powerState = merged;
                            applyPowerState();
                        }
                    });
                }
            });
        } catch (RejectedExecutionException e) {
            powerPollInFlight.set(false);
        }
    }

    /** 单次 root 读取偶发失败时沿用 10s 内上一次权威旁路数据，避免状态胶囊闪烁。 */
    private static PowerMonitor.State mergePowerState(PowerMonitor.State prev, PowerMonitor.State fresh) {
        if (fresh.rootOk && fresh.bypassKnown) return fresh;
        if (prev != null && prev.bypassKnown && fresh.atMs - prev.atMs <= 10000L) {
            PowerMonitor.State m = new PowerMonitor.State();
            m.rootOk = true;
            m.bypassKnown = prev.bypassKnown;
            m.bypass = prev.bypass;
            m.inputW = prev.inputW;
            m.batteryW = prev.batteryW;
            m.chargingKnown = fresh.chargingKnown ? fresh.chargingKnown : prev.chargingKnown;
            m.charging = fresh.chargingKnown ? fresh.charging : prev.charging;
            m.plugged = fresh.plugged;
            m.atMs = fresh.atMs;
            return m;
        }
        return fresh;
    }

    /** 一次性触发联想系统息屏挂机（只触发，不做状态反显；亮屏恢复由系统电源键负责）。 */
    private void onHangupClicked() {
        if (!rootGranted || hangupPending.get() || !hangupPending.compareAndSet(false, true)) return;
        applyPowerState();
        try {
            powerWorker.execute(new Runnable() {
                @Override public void run() {
                    final boolean ok = PowerMonitor.triggerHangup(MainActivity.this);
                    main.post(new Runnable() {
                        @Override public void run() {
                            hangupPending.set(false);
                            applyPowerState();
                            if (!ok) toast("触发息屏挂机失败，请确认系统接口可用");
                        }
                    });
                }
            });
        } catch (RejectedExecutionException e) {
            hangupPending.set(false);
            applyPowerState();
        }
    }

    /** 切换旁路充电：只发写请求，开关显示始终以系统实时反显状态为准。 */
    private void onBypassClicked() {
        if (!rootGranted || bypassPending.get() || !bypassPending.compareAndSet(false, true)) return;
        final PowerMonitor.State st = powerState;
        final boolean target = st.bypassKnown ? !st.bypass : true;
        applyPowerState();
        try {
            powerWorker.execute(new Runnable() {
                @Override public void run() {
                    boolean apiOk = PowerMonitor.setBypass(MainActivity.this, target);
                    if (apiOk) sleepQuiet(650L); else sleepQuiet(200L);
                    PowerMonitor.State s1 = PowerMonitor.read(MainActivity.this);
                    for (int i = 0; i < 3 && !(s1.bypassKnown && s1.bypass == target); i++) {
                        if (i == 0) {
                            PowerMonitor.setBypass(MainActivity.this, target);
                            sleepQuiet(300L);
                        }
                        sleepQuiet(600L);
                        s1 = PowerMonitor.read(MainActivity.this);
                    }
                    final boolean confirmed = s1.bypassKnown && s1.bypass == target;
                    final PowerMonitor.State result = mergePowerState(powerState, s1);
                    main.post(new Runnable() {
                        @Override public void run() {
                            bypassPending.set(false);
                            if (!resumed) return;
                            powerState = result;
                            applyPowerState();
                            if (!confirmed) toast("旁路充电切换失败，已按系统实际状态显示");
                        }
                    });
                }
            });
        } catch (RejectedExecutionException e) {
            bypassPending.set(false);
            applyPowerState();
        }
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    /** 刷新息屏挂机/旁路充电卡片：旁路状态、充电状态、当前耗电功率全部按系统实时返回反显。 */
    private void applyPowerState() {
        if (hangBtn == null || bypassSwitch == null || bypassBadge == null || chargeBadge == null
                || powerBox == null || powerVal == null || powerSub == null) return;
        final PowerMonitor.State st = powerState;
        final boolean bypassOn = st.bypassKnown && st.bypass;
        final boolean pendingB = bypassPending.get();
        final boolean pendingH = hangupPending.get();

        // 息屏挂机卡（一次性触发按钮，无状态反显）
        hangBtn.setEnabled(rootGranted && !pendingH);
        if (!rootGranted) {
            hangTip.setText("需要 Root 授权后才能触发；请先在 KernelSU 授权并重开本应用。");
            hangTip.setTextColor(Widgets.AMBER);
        } else {
            hangTip.setText(pendingH ? "正在触发息屏挂机…" : "一次性触发，不反显挂机状态；触发后按电源键亮屏恢复。");
            hangTip.setTextColor(Widgets.SUB);
        }

        // 旁路充电开关
        bypassSwitch.setChecked(bypassOn);
        bypassSwitch.setEnabled(rootGranted && !pendingB);
        bypassSwitch.setAlpha(pendingB ? 0.65f : 1f);

        // 状态胶囊：旁路是否开启 + 当前是否处于充电中
        if (st.bypassKnown) {
            bypassBadge.setPill(st.bypass ? "旁路已开启" : "旁路未开启",
                    st.bypass ? Widgets.BLUE : 0xFF94A3B8,
                    st.bypass ? 0xFFEAF2FF : 0xFFF1F5F9,
                    st.bypass ? Widgets.BLUE_LINE : 0xFFE2E8F0,
                    st.bypass ? Widgets.BLUE_DEEP : 0xFF64748B);
        } else {
            bypassBadge.setPill(rootGranted ? "旁路检测中…" : "旁路状态未知",
                    0xFF94A3B8, 0xFFF1F5F9, 0xFFE2E8F0, 0xFF64748B);
        }
        if (st.chargingKnown) {
            if (st.charging) {
                chargeBadge.setPill("充电中", Widgets.GREEN, Widgets.GREEN_BG, 0xFFBBF7D0, Widgets.GREEN);
            } else {
                chargeBadge.setPill("未充电", 0xFF94A3B8, 0xFFF1F5F9, 0xFFE2E8F0, 0xFF64748B);
            }
        } else {
            chargeBadge.setPill("充电检测中…", 0xFF94A3B8, 0xFFF1F5F9, 0xFFE2E8F0, 0xFF64748B);
        }

        // 功率读数框
        final int onMode = bypassOn ? 1 : 0;
        if (onMode != powerBoxOnMode) {
            powerBoxOnMode = onMode;
            float radius = portrait ? 16f : 14f;
            if (bypassOn) {
                powerBox.setBackground(Widgets.gradient(this, 0xFFEAF2FF, 0xFFF6FAFF, radius, 0xFFB7CEFF, 1.5f));
            } else {
                powerBox.setBackground(Widgets.stroked(this, 0xFFF8FAFF, 0xFFE8EFFB, 1f, radius));
            }
        }
        final boolean adapterSupply = st.plugged && st.inputW > 0.05f;
        float w;
        String top, bottom;
        if (adapterSupply) {
            w = st.inputW;
            top = "适配器输入";
            bottom = bypassOn ? "旁路直供主板" : (st.charging ? "充电中" : "未充电");
        } else {
            // 未插电，或插电但适配器未向主板供电（如电池保护暂停充电）：按电池放电功率显示当前耗电
            w = st.batteryW;
            top = "电池放电";
            bottom = st.plugged ? "已插电未充电" : "未接电源";
        }
        if (w >= 0f) {
            powerVal.setText(String.format(Locale.US, "%.1f", w));
        } else {
            powerVal.setText("--");
        }
        powerVal.setTextColor(bypassOn ? Widgets.BLUE_DEEP : Widgets.INK);
        powerSub.setText(top + "\n" + bottom);
        bypassTip.setText(BYPASS_TIP + (rootGranted ? "" : " Root 未授权时开关不可操作。"));
    }

    // ---------- 界面构建 ----------
    private int d(float v) { return Widgets.dp(this, v); }

    private TextView tv(String s, float sp, int color, boolean bold) {
        TextView t = Widgets.text(this, s, sp, color, bold);
        t.setLineSpacing(0f, 1.12f);
        return t;
    }

    private TextView featTag(String text) {
        TextView tag = tv(text, portrait ? 13 : 12, 0xFF64748B, true);
        tag.setBackground(Widgets.solid(this, 0xFFEEF2F8, 999f));
        tag.setPadding(d(portrait ? 11 : 10), d(portrait ? 4 : 3), d(portrait ? 11 : 10), d(portrait ? 4 : 3));
        return tag;
    }

    /** 息屏挂机卡：一次性触发联想系统息屏挂机（只触发，无状态反显）。 */
    private LinearLayout buildHangupCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Widgets.stroked(this, Widgets.CARD, Widgets.LINE, 1.5f, 20f));
        int padH = portrait ? 24 : 22, padV = portrait ? 24 : 20;
        card.setPadding(d(padH), d(padV), d(padH), d(padV));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(tv("息屏挂机", portrait ? 22 : 18, Widgets.INK, true));
        LinearLayout.LayoutParams tagLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tagLp.leftMargin = d(portrait ? 10 : 9);
        head.addView(featTag("联想系统"), tagLp);
        card.addView(head, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView desc = tv("触发联想系统「息屏挂机」：只熄灭内置屏面板，系统与后台任务继续保持运行，外接屏不受影响；按电源键亮屏即可回到原界面。",
                portrait ? 15.5f : 13.5f, Widgets.SUB, false);
        desc.setLineSpacing(0f, 1.28f);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = d(portrait ? 10 : 8);
        card.addView(desc, dlp);

        if (!portrait) {
            // 横屏与旁路卡等高：弹性留白把底部触发行推到卡片底部
            card.addView(new View(this), new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        }

        LinearLayout foot = new LinearLayout(this);
        foot.setOrientation(LinearLayout.HORIZONTAL);
        foot.setGravity(Gravity.CENTER_VERTICAL);
        hangTip = tv("", portrait ? 14.5f : 12.5f, Widgets.SUB, false);
        hangTip.setLineSpacing(0f, 1.25f);
        foot.addView(hangTip, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        hangBtn = new Widgets.PrimaryButton(this, "触发息屏挂机", portrait ? 16.5f : 14.5f,
                portrait ? 24 : 22, portrait ? 15 : 12, portrait ? 16 : 14);
        hangBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { onHangupClicked(); }
        });
        LinearLayout.LayoutParams hblp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hblp.leftMargin = d(14);
        foot.addView(hangBtn, hblp);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        flp.topMargin = d(portrait ? 16 : 14);
        card.addView(foot, flp);
        return card;
    }

    /** 旁路充电卡：开关反显旁路状态，同时显示旁路与否、是否充电与当前耗电功率。 */
    private LinearLayout buildBypassCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Widgets.stroked(this, Widgets.CARD, Widgets.LINE, 1.5f, 20f));
        int padH = portrait ? 24 : 22, padV = portrait ? 24 : 20;
        card.setPadding(d(padH), d(padV), d(padH), d(padV));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(tv("旁路充电", portrait ? 22 : 18, Widgets.INK, true));
        LinearLayout.LayoutParams tagLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tagLp.leftMargin = d(portrait ? 10 : 9);
        head.addView(featTag("联想自带"), tagLp);
        head.addView(new View(this), new LinearLayout.LayoutParams(0, d(1), 1f));

        LinearLayout badges = new LinearLayout(this);
        badges.setOrientation(LinearLayout.HORIZONTAL);
        badges.setGravity(Gravity.CENTER_VERTICAL);
        bypassBadge = new Widgets.PillView(this, true, portrait ? 15 : 12.5f,
                portrait ? 13 : 11, portrait ? 5.5f : 4.5f);
        chargeBadge = new Widgets.PillView(this, true, portrait ? 15 : 12.5f,
                portrait ? 13 : 11, portrait ? 5.5f : 4.5f);
        badges.addView(bypassBadge);
        LinearLayout.LayoutParams cblp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cblp.leftMargin = d(8);
        badges.addView(chargeBadge, cblp);
        head.addView(badges);
        card.addView(head, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView desc = tv("开启后充电器绕过电池直接为主板供电，减少电池充电发热；开关与状态按系统实时返回反显。",
                portrait ? 15.5f : 13.5f, Widgets.SUB, false);
        desc.setLineSpacing(0f, 1.28f);
        row.addView(desc, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bypassSwitch = new Widgets.SwitchView(this, portrait ? 96 : 86, portrait ? 54 : 48);
        bypassSwitch.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { onBypassClicked(); }
        });
        LinearLayout.LayoutParams swlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        swlp.leftMargin = d(14);
        row.addView(bypassSwitch, swlp);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = d(portrait ? 8 : 6);
        card.addView(row, rowLp);

        powerBox = new LinearLayout(this);
        powerBox.setOrientation(LinearLayout.HORIZONTAL);
        powerBox.setGravity(Gravity.CENTER_VERTICAL);
        powerBox.setPadding(d(portrait ? 16 : 14), d(portrait ? 13 : 10),
                d(portrait ? 16 : 14), d(portrait ? 13 : 10));
        powerBox.setBackground(Widgets.stroked(this, 0xFFF8FAFF, 0xFFE8EFFB, 1f, portrait ? 16f : 14f));
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        left.addView(tv("当前耗电功率", portrait ? 14 : 12, Widgets.MUTED, false),
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout valRow = new LinearLayout(this);
        valRow.setOrientation(LinearLayout.HORIZONTAL);
        valRow.setGravity(Gravity.BOTTOM);
        powerVal = tv("--", portrait ? 30 : 24, Widgets.INK, true);
        powerVal.setSingleLine(true);
        powerVal.setLineSpacing(0f, 1.0f);
        valRow.addView(powerVal, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView unit = tv("W", portrait ? 16 : 13, Widgets.SUB, true);
        unit.setSingleLine(true);
        LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ulp.leftMargin = d(4);
        ulp.bottomMargin = d(portrait ? 5 : 3);
        valRow.addView(unit, ulp);
        LinearLayout.LayoutParams vrlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        vrlp.topMargin = d(portrait ? 4 : 2);
        left.addView(valRow, vrlp);
        powerBox.addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        powerSub = tv("--", portrait ? 14.5f : 12.5f, Widgets.SUB, true);
        powerSub.setGravity(Gravity.END);
        powerSub.setLineSpacing(0f, 1.25f);
        powerBox.addView(powerSub, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams pblp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pblp.topMargin = d(portrait ? 14 : 12);
        card.addView(powerBox, pblp);

        bypassTip = tv("", portrait ? 14.5f : 12, Widgets.SUB, false);
        bypassTip.setLineSpacing(0f, 1.3f);
        LinearLayout.LayoutParams btplp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btplp.topMargin = d(portrait ? 12 : 10);
        card.addView(bypassTip, btplp);
        return card;
    }

    // ---------- 隔空手势卡片（总开关 + 两条手势 + 权限 / 服务启停） ----------
    private LinearLayout buildGestureCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        int padH = d(portrait ? 24 : 22);
        card.setPadding(padH, d(portrait ? 22 : 18), padH, d(portrait ? 22 : 18));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        int iconSize = d(portrait ? 58 : 52);
        FrameLayout iconWrap = new FrameLayout(this);
        iconWrap.setBackground(Widgets.gradient(this, 0xFF2B6BFF, 0xFF5B96FF, 18f, 0, 0f));
        GestureGlyphView glyph = new GestureGlyphView(this);
        int glyphSize = d(portrait ? 36 : 32);
        iconWrap.addView(glyph, new FrameLayout.LayoutParams(glyphSize, glyphSize, Gravity.CENTER));
        head.addView(iconWrap, new LinearLayout.LayoutParams(iconSize, iconSize));

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = tv("隔空手势", portrait ? 23 : 19, Widgets.INK, true);
        titleRow.addView(title);
        TextView tag = tv("前置手势 · 试验版", portrait ? 13 : 11.5f, Widgets.BLUE_DEEP, true);
        tag.setBackground(Widgets.solid(this, 0xFFEAF2FF, 999f));
        tag.setPadding(d(portrait ? 6 : 7), d(portrait ? 4 : 3), d(portrait ? 10 : 9), d(portrait ? 4 : 3));
        LinearLayout.LayoutParams tagLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tagLp.leftMargin = d(9);
        titleRow.addView(tag, tagLp);
        gestureBadge = new Widgets.PillView(this, true, portrait ? 13 : 11.5f, portrait ? 10 : 9, portrait ? 7 : 6);
        LinearLayout.LayoutParams gblp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gblp.leftMargin = d(8);
        titleRow.addView(gestureBadge, gblp);
        titleCol.addView(titleRow);
        TextView sub = tv("共用一颗前置摄像头，同时监听两个手势。", portrait ? 15.5f : 12.5f, Widgets.SUB, false);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = d(portrait ? 5 : 4);
        titleCol.addView(sub, subLp);
        LinearLayout.LayoutParams tclp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tclp.leftMargin = d(portrait ? 13 : 12);
        head.addView(titleCol, tclp);

        gestureSwitch = new Widgets.SwitchView(this, portrait ? 96 : 88, portrait ? 54 : 50);
        gestureSwitch.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { onGestureSwitchClicked(); }
        });
        LinearLayout.LayoutParams swlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        swlp.leftMargin = d(portrait ? 12 : 14);
        head.addView(gestureSwitch, swlp);
        card.addView(head);

        // 两条手势：横屏并排、竖屏上下
        LinearLayout items = new LinearLayout(this);
        items.setOrientation(portrait ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        items.setBaselineAligned(false);
        LinearLayout item1 = buildGestureItem("1", "播放 / 暂停", "张开手掌",
                "五指张开、掌心朝向平板，保持约 0.6 秒 → 播放 / 暂停");
        LinearLayout item2 = buildGestureItem("2", "媒体音量", "食指转圈",
                "食指以指根为轴转圈：顺时针 → 音量 +，逆时针 → 音量 −，约一圈一档");
        if (portrait) {
            items.addView(item1, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            LinearLayout.LayoutParams i2lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            i2lp.topMargin = d(11);
            items.addView(item2, i2lp);
        } else {
            LinearLayout.LayoutParams i1lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            items.addView(item1, i1lp);
            LinearLayout.LayoutParams i2lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            i2lp.leftMargin = d(12);
            items.addView(item2, i2lp);
        }
        LinearLayout.LayoutParams itemsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        itemsLp.topMargin = d(portrait ? 16 : 13);
        card.addView(items, itemsLp);

        // 分隔线
        View divider = new View(this);
        divider.setBackgroundColor(0xFFDCE8FF);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, d(1));
        dlp.topMargin = d(portrait ? 16 : 12);
        card.addView(divider, dlp);

        // 底部：口径 chips + 状态
        LinearLayout foot = new LinearLayout(this);
        foot.setOrientation(LinearLayout.HORIZONTAL);
        foot.setGravity(Gravity.CENTER_VERTICAL);
        Widgets.FlowLayout chips = new Widgets.FlowLayout(this, portrait ? 8 : 7, portrait);
        chips.addView(gestureChip("无需校准"));
        chips.addView(gestureChip("本地识别 · 不保存画面"));
        chips.addView(gestureChip("数字音量 · 不弹系统音量条"));
        foot.addView(chips, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        gestureStatusRow = new LinearLayout(this);
        gestureStatusRow.setOrientation(LinearLayout.HORIZONTAL);
        gestureStatusRow.setGravity(Gravity.CENTER_VERTICAL);
        GestureRingView ring = new GestureRingView(this);
        int ringSize = d(portrait ? 18 : 16);
        gestureStatusRow.addView(ring, new LinearLayout.LayoutParams(ringSize, ringSize));
        TextView st = tv("等待手势", portrait ? 13.5f : 12, Widgets.SUB, true);
        LinearLayout.LayoutParams stlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stlp.leftMargin = d(6);
        gestureStatusRow.addView(st, stlp);
        LinearLayout.LayoutParams srLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        srLp.leftMargin = d(10);
        foot.addView(gestureStatusRow, srLp);
        LinearLayout.LayoutParams footLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        footLp.topMargin = d(portrait ? 14 : 11);
        card.addView(foot, footLp);

        gestureTip = tv("", portrait ? 14 : 12, 0xFFB45309, false);
        gestureTip.setLineSpacing(0f, 1.25f);
        gestureTip.setVisibility(View.GONE);
        LinearLayout.LayoutParams tipLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tipLp.topMargin = d(8);
        card.addView(gestureTip, tipLp);
        gestureCard = card;
        return card;
    }

    private LinearLayout buildGestureItem(String num, String title, String mini, String desc) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(Widgets.stroked(this, 0xFFF8FAFF, 0xFFE4EDFF, 1f, 14f));
        row.setPadding(d(portrait ? 12 : 12), d(portrait ? 11 : 9), d(portrait ? 12 : 12), d(portrait ? 11 : 9));

        int ns = d(portrait ? 30 : 27);
        TextView n = tv(num, portrait ? 15 : 13.5f, Widgets.BLUE, true);
        n.setGravity(Gravity.CENTER);
        n.setBackground(Widgets.solid(this, 0xFFEAF2FF, 999f));
        row.addView(n, new LinearLayout.LayoutParams(ns, ns));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(tv(title, portrait ? 17 : 14.5f, Widgets.INK, true));
        TextView miniTv = tv(mini, portrait ? 12.5f : 11, Widgets.BLUE_DEEP, true);
        miniTv.setBackground(Widgets.solid(this, 0xFFEAF2FF, 999f));
        miniTv.setPadding(d(portrait ? 7 : 6), d(3), d(portrait ? 7 : 6), d(3));
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.leftMargin = d(8);
        top.addView(miniTv, mlp);
        col.addView(top);
        TextView dTv = tv(desc, portrait ? 15f : 12.5f, Widgets.SUB, false);
        dTv.setLineSpacing(0f, 1.22f);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = d(portrait ? 5 : 4);
        col.addView(dTv, dlp);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        clp.leftMargin = d(portrait ? 11 : 10);
        row.addView(col, clp);
        return row;
    }

    private TextView gestureChip(String text) {
        TextView chip = tv(text, portrait ? 12.5f : 11, Widgets.BLUE_DEEP, true);
        chip.setBackground(Widgets.solid(this, 0xFFEFF5FF, 999f));
        chip.setPadding(d(portrait ? 9 : 8), d(portrait ? 5 : 4), d(portrait ? 9 : 8), d(portrait ? 5 : 4));
        return chip;
    }

    private boolean hasCameraPermission() {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasOverlayPermission() {
        return Settings.canDrawOverlays(this);
    }

    private void setGestureEnabled(boolean enabled) {
        synchronized (configLock) {
            config.gestureEnabled = enabled;
        }
        queueSaveConfig();
    }

    private void startGestureService() {
        try {
            startForegroundService(new Intent(this, GestureControlService.class));
        } catch (Throwable t) {
            toast("隔空手势启动失败：" + trimMsg(String.valueOf(t.getMessage())));
        }
    }

    private void stopGestureService() {
        try {
            stopService(new Intent(this, GestureControlService.class));
        } catch (Throwable ignored) { }
    }

    private void openOverlaySettings() {
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Throwable t) {
            toast("无法打开悬浮窗权限页，请在系统设置中手动授予");
            gesturePendingEnable = false;
        }
    }

    private void onGestureSwitchClicked() {
        final boolean want;
        synchronized (configLock) {
            want = !config.gestureEnabled;
        }
        if (!want) {
            gesturePendingEnable = false;
            setGestureEnabled(false);
            stopGestureService();
            applyGestureState();
            return;
        }
        if (!hasCameraPermission()) {
            gesturePendingEnable = true;
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_GESTURE_CAMERA);
            applyGestureState();
            return;
        }
        if (!hasOverlayPermission()) {
            gesturePendingEnable = true;
            openOverlaySettings();
            applyGestureState();
            return;
        }
        gesturePendingEnable = false;
        setGestureEnabled(true);
        startGestureService();
        applyGestureState();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_GESTURE_CAMERA) return;
        boolean granted = hasCameraPermission();
        if (granted) {
            if (!hasOverlayPermission()) {
                gesturePendingEnable = true;
                openOverlaySettings();
            } else {
                gesturePendingEnable = false;
                setGestureEnabled(true);
                startGestureService();
            }
        } else {
            gesturePendingEnable = false;
            toast("未授予相机权限，隔空手势未开启");
        }
        applyGestureState();
    }

    private void syncGestureOnResume() {
        final boolean enabled;
        synchronized (configLock) {
            enabled = config.gestureEnabled;
        }
        if (gesturePendingEnable) {
            if (hasCameraPermission() && hasOverlayPermission()) {
                gesturePendingEnable = false;
                setGestureEnabled(true);
                startGestureService();
            } else if (hasCameraPermission() && !hasOverlayPermission()) {
                gesturePendingEnable = false;
                toast("未授予悬浮窗权限，隔空手势未开启");
            }
            applyGestureState();
            return;
        }
        if (enabled && !GestureControlService.isRunning()
                && hasCameraPermission() && hasOverlayPermission()) {
            startGestureService();
        }
        applyGestureState();
    }

    private void applyGestureState() {
        if (gestureCard == null || gestureSwitch == null || gestureBadge == null) return;
        final boolean enabled;
        synchronized (configLock) {
            enabled = config.gestureEnabled;
        }
        final boolean running = GestureControlService.isRunning();
        final int mode = enabled ? (running ? 0 : 1) : 2;
        if (mode != gestureCardMode) {
            gestureCardMode = mode;
            if (enabled) {
                gestureCard.setBackground(Widgets.gradient(this, 0xFFF6FAFF, 0xFFFFFFFF, 20f, 0xFFA9C6FF, 1.5f));
                gestureCard.setElevation(d(2));
            } else {
                gestureCard.setBackground(Widgets.stroked(this, Widgets.CARD, Widgets.LINE, 1.5f, 20f));
                gestureCard.setElevation(0f);
            }
        }
        gestureSwitch.setChecked(enabled);
        if (running) {
            gestureBadge.setPill("监听中", Widgets.GREEN, Widgets.GREEN_BG, 0xFFBBF7D0, 0xFF047857);
        } else if (enabled) {
            gestureBadge.setPill("启动中", Widgets.AMBER, Widgets.AMBER_BG, 0xFFFDE68A, Widgets.AMBER);
        } else {
            gestureBadge.setPill("未开启", 0xFF94A3B8, 0xFFF1F5F9, 0xFFE2E8F0, 0xFF64748B);
        }
        if (gestureStatusRow != null) {
            gestureStatusRow.setVisibility(enabled ? View.VISIBLE : View.GONE);
        }
        String tip = null;
        String err = GestureControlService.lastError();
        if (enabled && !running && err != null && !err.isEmpty()) {
            tip = "启动失败：" + trimMsg(err);
        } else if (gesturePendingEnable) {
            tip = "请授予相机与悬浮窗权限，返回后自动开启。";
        }
        if (gestureTip != null) {
            if (tip == null) {
                gestureTip.setVisibility(View.GONE);
            } else {
                gestureTip.setText(tip);
                gestureTip.setVisibility(View.VISIBLE);
            }
        }
    }

    /** 卡片图标：手掌线条（蓝底白线，路径绘制，无需字体资源）。 */
    private static class GestureGlyphView extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path palm = new Path();

        GestureGlyphView(Context c) {
            super(c);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            p.setColor(Color.WHITE);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int w = getWidth(), h = getHeight();
            float s = Math.min(w, h) / 48f;
            canvas.save();
            canvas.translate((w - 48f * s) / 2f, (h - 48f * s) / 2f);
            canvas.scale(s, s);
            p.setStrokeWidth(3.2f);
            canvas.drawLine(18f, 22f, 18f, 12f, p);
            canvas.drawLine(23f, 20f, 23f, 9.5f, p);
            canvas.drawLine(28f, 20f, 28f, 11f, p);
            canvas.drawLine(33f, 23f, 33f, 16f, p);
            palm.reset();
            palm.moveTo(18f, 23f);
            palm.lineTo(33f, 23f);
            palm.cubicTo(38f, 23f, 38.5f, 29f, 38f, 34f);
            palm.cubicTo(37.5f, 40f, 33.8f, 45f, 27.5f, 45f);
            palm.lineTo(26f, 45f);
            palm.cubicTo(22f, 45f, 19.5f, 43f, 17.5f, 40f);
            palm.lineTo(12.5f, 32f);
            palm.cubicTo(11.5f, 30f, 13.8f, 28f, 15.8f, 29.8f);
            canvas.drawPath(palm, p);
            canvas.restore();
        }
    }

    /** 底部状态环：等待手势的细环（蓝色弧线）。 */
    private static class GestureRingView extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        GestureRingView(Context c) {
            super(c);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeCap(Paint.Cap.ROUND);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float d = getResources().getDisplayMetrics().density;
            float w = getWidth(), h = getHeight();
            float r = Math.min(w, h) / 2f - 2.2f * d;
            float cx = w / 2f, cy = h / 2f;
            p.setStrokeWidth(2.4f * d);
            p.setColor(0xFFDCE9FF);
            canvas.drawCircle(cx, cy, r, p);
            p.setColor(Widgets.BLUE);
            canvas.drawArc(new RectF(cx - r, cy - r, cx + r, cy + r), -90f, 250f, false, p);
        }
    }
    private void rebuildUi() {
        if (container == null) return;
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setBackgroundColor(Widgets.BG);
        scroll.setFocusable(false);
        scroll.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int padH = portrait ? 26 : 34;
        root.setPadding(d(padH), d(8), d(padH), d(26));

        root.addView(buildAppBar(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 大开关卡
        heroCard = new LinearLayout(this);
        heroCard.setOrientation(LinearLayout.HORIZONTAL);
        heroCard.setGravity(Gravity.CENTER_VERTICAL);
        heroCard.setPadding(d(portrait ? 26 : 24), d(portrait ? 24 : 22), d(portrait ? 24 : 24), d(portrait ? 24 : 22));
        heroCard.setMinimumHeight(d(portrait ? 176 : 162));
        LinearLayout heroLeft = new LinearLayout(this);
        heroLeft.setOrientation(LinearLayout.VERTICAL);
        heroKicker = tv("跨屏路由总开关", portrait ? 16 : 14, Widgets.SUB, true);
        heroState = tv("已开启", portrait ? 46 : 38, Widgets.BLUE_DEEP, true);
        heroState.setLineSpacing(0f, 1.02f);
        LinearLayout.LayoutParams hsp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hsp.topMargin = d(4);
        heroDesc = tv("", portrait ? 16 : 14, Widgets.SUB, false);
        heroDesc.setLineSpacing(0f, 1.28f);
        LinearLayout.LayoutParams hdp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hdp.topMargin = d(6);
        heroLeft.addView(heroKicker);
        heroLeft.addView(heroState, hsp);
        heroLeft.addView(heroDesc, hdp);
        heroCard.addView(heroLeft, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        heroSwitch = new Widgets.SwitchView(this, portrait);
        LinearLayout.LayoutParams swlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        swlp.leftMargin = d(18);
        heroSwitch.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { onSwitchClicked(); }
        });
        heroCard.addView(heroSwitch, swlp);

        // 守护进程卡
        LinearLayout daemonCard = new LinearLayout(this);
        daemonCard.setOrientation(LinearLayout.VERTICAL);
        daemonCard.setBackground(Widgets.stroked(this, Widgets.CARD, Widgets.LINE, 1.5f, 20f));
        daemonCard.setPadding(d(portrait ? 24 : 22), d(portrait ? 24 : 20), d(portrait ? 24 : 22), d(portrait ? 24 : 20));
        LinearLayout dHead = new LinearLayout(this);
        dHead.setOrientation(LinearLayout.HORIZONTAL);
        dHead.setGravity(Gravity.CENTER_VERTICAL);
        TextView dTitle = tv("守护进程", portrait ? 22 : 18, Widgets.INK, true);
        dHead.addView(dTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        daemonBadge = new Widgets.PillView(this, true, portrait ? 15 : 12.5f, portrait ? 14 : 12, portrait ? 6 : 4.5f);
        dHead.addView(daemonBadge);
        daemonCard.addView(dHead, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout metrics = new LinearLayout(this);
        metrics.setOrientation(LinearLayout.HORIZONTAL);
        metrics.setBaselineAligned(false);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = d(portrait ? 16 : 14);
        LinearLayout[] boxes = new LinearLayout[3];
        TextView[] labels = new TextView[3];
        TextView[] vals = new TextView[3];
        TextView[] subs = new TextView[3];
        String[] labelTexts = {"运行状态", "当前目标屏", "当前模式"};
        for (int i = 0; i < 3; i++) {
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setBackground(Widgets.stroked(this, 0xFFF8FAFF, 0xFFE8EFFB, 1f, 14f));
            box.setPadding(d(portrait ? 14 : 11), d(portrait ? 13 : 11), d(portrait ? 12 : 10), d(portrait ? 13 : 11));
            TextView lb = tv(labelTexts[i], portrait ? 14 : 12, Widgets.MUTED, false);
            box.addView(lb, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            LinearLayout vrow = new LinearLayout(this);
            vrow.setOrientation(LinearLayout.HORIZONTAL);
            vrow.setGravity(Gravity.BOTTOM);
            TextView val = tv("—", portrait ? 22 : 18, Widgets.INK, true);
            val.setSingleLine(true);
            TextView sub = tv("", portrait ? 13 : 11.5f, Widgets.BLUE, false);
            sub.setSingleLine(true);
            LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            vlp.topMargin = d(5);
            vrow.addView(val, vlp);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            slp.leftMargin = d(4);
            slp.bottomMargin = d(3);
            vrow.addView(sub, slp);
            box.addView(vrow, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            boxes[i] = box; labels[i] = lb; vals[i] = val; subs[i] = sub;
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) blp.leftMargin = d(portrait ? 10 : 10);
            metrics.addView(box, blp);
        }
        mLabel1 = labels[0]; mLabel2 = labels[1]; mLabel3 = labels[2];
        mVal1 = vals[0]; mVal2 = vals[1]; mVal3 = vals[2];
        mSub1 = subs[0]; mSub2 = subs[1]; mSub3 = subs[2];
        daemonCard.addView(metrics, mlp);

        hintText = tv(portrait
                        ? "模式规则 auto：TV 应用默认原生，其余应用（含桌面）默认鼠标 · 长按 ‹ 切换"
                        : "模式规则 auto：TV 应用默认原生，其余应用默认鼠标 · 长按 ‹ 手动切换",
                portrait ? 15 : 12, 0xFF5B72A5, false);
        hintText.setBackground(Widgets.solid(this, 0xFFF5F8FF, 10f));
        hintText.setPadding(d(12), d(portrait ? 10 : 8), d(12), d(portrait ? 10 : 8));
        LinearLayout.LayoutParams htlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        htlp.topMargin = d(portrait ? 14 : 11);
        daemonCard.addView(hintText, htlp);

        alertText = tv("", portrait ? 14.5f : 12.5f, 0xFF92400E, true);
        alertText.setBackground(Widgets.stroked(this, Widgets.AMBER_BG, 0xFFFDE68A, 1.5f, 12f));
        alertText.setPadding(d(12), d(portrait ? 12 : 10), d(12), d(portrait ? 12 : 10));
        alertText.setLineSpacing(0f, 1.28f);
        LinearLayout.LayoutParams atlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        atlp.topMargin = d(portrait ? 12 : 10);
        daemonCard.addView(alertText, atlp);

        LinearLayout foot = new LinearLayout(this);
        foot.setOrientation(LinearLayout.HORIZONTAL);
        foot.setGravity(Gravity.CENTER_VERTICAL);
        noteText = tv("", portrait ? 14.5f : 12.5f, Widgets.SUB, false);
        noteText.setLineSpacing(0f, 1.25f);
        foot.addView(noteText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        actionBtn = new Widgets.ActionButton(this, "重启守护", portrait ? 15 : 13.5f, portrait ? 20 : 18, portrait ? 10 : 9);
        actionBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { onActionClicked(); }
        });
        LinearLayout.LayoutParams ablp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ablp.leftMargin = d(14);
        foot.addView(actionBtn, ablp);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        flp.topMargin = d(portrait ? 16 : 13);
        daemonCard.addView(foot, flp);

        // 模式角标卡
        LinearLayout badgeCard = new LinearLayout(this);
        badgeCard.setOrientation(LinearLayout.VERTICAL);
        badgeCard.setBackground(Widgets.stroked(this, Widgets.CARD, Widgets.LINE, 1.5f, 20f));
        badgeCard.setPadding(d(portrait ? 24 : 22), d(portrait ? 24 : 20), d(portrait ? 24 : 22), d(portrait ? 24 : 20));
        LinearLayout bHead = new LinearLayout(this);
        bHead.setOrientation(LinearLayout.HORIZONTAL);
        bHead.setGravity(Gravity.CENTER_VERTICAL);
        bHead.addView(tv("模式角标", portrait ? 22 : 18, Widgets.INK, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView tag = tv("目标屏右上角常显", portrait ? 13 : 11.5f, Widgets.BLUE, true);
        tag.setBackground(Widgets.solid(this, Widgets.BLUE_SOFT, 999f));
        tag.setPadding(d(portrait ? 12 : 10), d(portrait ? 5 : 4), d(portrait ? 12 : 10), d(portrait ? 5 : 4));
        bHead.addView(tag);
        badgeCard.addView(bHead);

        LinearLayout preview = new LinearLayout(this);
        preview.setOrientation(LinearLayout.HORIZONTAL);
        preview.setGravity(Gravity.CENTER);
        if (portrait) {
            preview.setBackground(Widgets.gradient(this, 0xFFE7F0FF, 0xFFF7FAFF, 16f, 0, 0));
        } else {
            preview.setBackground(Widgets.gradient(this, 0xFFE7F0FF, 0xFFF7FAFF, 14f, 0xFF334155, 2f));
        }
        int previewH = d(portrait ? 164 : 150);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, previewH);
        plp.topMargin = d(portrait ? 16 : 14);
        int iconSize = d(portrait ? 72 : 66);
        LinearLayout colN = new LinearLayout(this);
        colN.setOrientation(LinearLayout.VERTICAL);
        colN.setGravity(Gravity.CENTER_HORIZONTAL);
        iconNative = new Widgets.BadgeIconView(this, false);
        colN.addView(iconNative, new LinearLayout.LayoutParams(iconSize, iconSize));
        TextView lN = tv("原生遥控", portrait ? 17 : 14, Widgets.INK, true);
        LinearLayout.LayoutParams lblp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lblp.topMargin = d(portrait ? 10 : 8);
        colN.addView(lN, lblp);
        preview.addView(colN, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        View divider = new View(this);
        divider.setBackgroundColor(0xFFD4E2F8);
        preview.addView(divider, new LinearLayout.LayoutParams(d(1), d(portrait ? 96 : 86)));

        LinearLayout colP = new LinearLayout(this);
        colP.setOrientation(LinearLayout.VERTICAL);
        colP.setGravity(Gravity.CENTER_HORIZONTAL);
        iconPointer = new Widgets.BadgeIconView(this, true);
        colP.addView(iconPointer, new LinearLayout.LayoutParams(iconSize, iconSize));
        TextView lP = tv("模拟鼠标", portrait ? 17 : 14, Widgets.INK, true);
        LinearLayout.LayoutParams lplp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lplp.topMargin = d(portrait ? 10 : 8);
        colP.addView(lP, lplp);
        preview.addView(colP, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        badgeCard.addView(preview, plp);

        LinearLayout sliderTop = new LinearLayout(this);
        sliderTop.setOrientation(LinearLayout.HORIZONTAL);
        sliderTop.setGravity(Gravity.CENTER_VERTICAL);
        sliderTop.addView(tv("图标透明度", portrait ? 19 : 15, Widgets.INK, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        opacityValue = tv("90%", portrait ? 26 : 20, Widgets.BLUE, true);
        sliderTop.addView(opacityValue);
        LinearLayout.LayoutParams stlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stlp.topMargin = d(portrait ? 20 : 15);
        badgeCard.addView(sliderTop, stlp);

        slider = new Widgets.SliderView(this);
        slider.setListener(new Widgets.SliderView.Listener() {
            @Override public void onOpacityChanged(float value, boolean done) {
                MainActivity.this.onOpacityChanged(value, done);
            }
        });
        LinearLayout.LayoutParams slp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp2.topMargin = d(portrait ? 4 : 2);
        badgeCard.addView(slider, slp2);

        LinearLayout scaleRow = new LinearLayout(this);
        scaleRow.setOrientation(LinearLayout.HORIZONTAL);
        scaleRow.addView(tv("20%（较透明）", portrait ? 14 : 11.5f, Widgets.MUTED, false),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        scaleRow.addView(tv("100%（完全不透明）", portrait ? 14 : 11.5f, Widgets.MUTED, false));
        badgeCard.addView(scaleRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        tipText = tv(portrait
                        ? "两个图标就是右上角实际显示的小图标本身，样式固定按模式自动切换；透明度不影响鼠标光标。"
                        : "上图就是两种模式下右上角显示的小图标本身（样式固定，二选一自动切换）。透明度只调这个小图标，不影响鼠标光标。",
                portrait ? 15 : 12, Widgets.SUB, false);
        tipText.setLineSpacing(0f, 1.3f);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = d(portrait ? 12 : 10);
        badgeCard.addView(tipText, tlp);

        // 电源与挂机卡片（横屏两卡并排、竖屏两卡单列）
        LinearLayout hangCard = buildHangupCard();
        LinearLayout bypassCard = buildBypassCard();
        LinearLayout gestureCardLocal = buildGestureCard();

        // D-pad 焦点顺序：大开关 → 重启/重新拉起 → 透明度滑杆 → 触发息屏挂机 → 旁路充电开关 → 隔空手势开关
        heroSwitch.setId(View.generateViewId());
        actionBtn.setId(View.generateViewId());
        slider.setId(View.generateViewId());
        hangBtn.setId(View.generateViewId());
        bypassSwitch.setId(View.generateViewId());
        gestureSwitch.setId(View.generateViewId());
        heroSwitch.setNextFocusDownId(actionBtn.getId());
        actionBtn.setNextFocusUpId(heroSwitch.getId());
        actionBtn.setNextFocusDownId(slider.getId());
        slider.setNextFocusUpId(actionBtn.getId());
        slider.setNextFocusDownId(hangBtn.getId());
        hangBtn.setNextFocusUpId(slider.getId());
        hangBtn.setNextFocusDownId(bypassSwitch.getId());
        bypassSwitch.setNextFocusUpId(hangBtn.getId());
        bypassSwitch.setNextFocusDownId(gestureSwitch.getId());
        gestureSwitch.setNextFocusUpId(bypassSwitch.getId());

        // 排布：横屏两栏（左 1.34 : 右 1），竖屏单列
        final LinearLayout leftCol;
        final LinearLayout rightCol;
        if (portrait) {
            root.addView(heroCard, marginTopLp(d(portrait ? 20 : 16), 0, 0));
            root.addView(daemonCard, marginTopLp(d(18), 0, 0));
            root.addView(badgeCard, marginTopLp(d(18), 0, 0));
            root.addView(hangCard, marginTopLp(d(18), 0, 0));
            root.addView(bypassCard, marginTopLp(d(18), 0, 0));
            root.addView(gestureCardLocal, marginTopLp(d(18), 0, 0));
            leftCol = null; rightCol = null;
        } else {
            LinearLayout columns = new LinearLayout(this);
            columns.setOrientation(LinearLayout.HORIZONTAL);
            columns.setBaselineAligned(false);
            leftCol = new LinearLayout(this);
            leftCol.setOrientation(LinearLayout.VERTICAL);
            leftCol.addView(heroCard, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            dlp.topMargin = d(16);
            leftCol.addView(daemonCard, dlp);
            rightCol = new LinearLayout(this);
            rightCol.setOrientation(LinearLayout.VERTICAL);
            rightCol.addView(badgeCard, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            LinearLayout.LayoutParams lclp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.34f);
            columns.addView(leftCol, lclp);
            LinearLayout.LayoutParams rclp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            rclp.leftMargin = d(18);
            columns.addView(rightCol, rclp);
            LinearLayout.LayoutParams colm = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            colm.topMargin = d(18);
            root.addView(columns, colm);
            // 右列角标卡撑满与左列（大开关卡+守护卡）等高
            final LinearLayout fLeft = leftCol;
            final LinearLayout fBadge = badgeCard;
            fLeft.post(new Runnable() {
                @Override public void run() {
                    if (portrait) return;
                    int lh = fLeft.getHeight();
                    if (lh <= 0) return;
                    ViewGroup.LayoutParams lp = fBadge.getLayoutParams();
                    if (lp != null && lp.height != lh) {
                        lp.height = lh;
                        fBadge.setLayoutParams(lp);
                    }
                }
            });

            // 横屏：息屏挂机 / 旁路充电两卡并排、等高
            LinearLayout featRow = new LinearLayout(this);
            featRow.setOrientation(LinearLayout.HORIZONTAL);
            featRow.setBaselineAligned(false);
            LinearLayout.LayoutParams hclp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 0.92f);
            featRow.addView(hangCard, hclp);
            LinearLayout.LayoutParams bclp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1.08f);
            bclp.leftMargin = d(18);
            featRow.addView(bypassCard, bclp);
            LinearLayout.LayoutParams frlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            frlp.topMargin = d(18);
            root.addView(featRow, frlp);
            LinearLayout.LayoutParams gclp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            gclp.topMargin = d(18);
            root.addView(gestureCardLocal, gclp);
        }

        // 更多配置（只读预留卡）
        LinearLayout more = new LinearLayout(this);
        more.setOrientation(LinearLayout.VERTICAL);
        more.setBackground(Widgets.dashed(this, 0xFFFAFCFF, 0xFFC9D8F0, 1.5f, 20f));
        more.setPadding(d(portrait ? 22 : 22), d(portrait ? 20 : 16), d(portrait ? 22 : 22), d(portrait ? 20 : 18));
        LinearLayout mTop = new LinearLayout(this);
        mTop.setOrientation(LinearLayout.HORIZONTAL);
        mTop.setGravity(Gravity.CENTER_VERTICAL);
        mTop.addView(tv("更多配置", portrait ? 21 : 17, 0xFF3B4E6E, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView later = tv("后续开放", portrait ? 13 : 12, 0xFF64748B, true);
        later.setBackground(Widgets.solid(this, 0xFFE9EFF8, 999f));
        later.setPadding(d(11), d(4), d(11), d(4));
        mTop.addView(later);
        if (!portrait) {
            TextView link = tv("第一版固定操作 ›", 13, 0xFF8A99B0, true);
            LinearLayout.LayoutParams linkLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            linkLp.leftMargin = d(12);
            mTop.addView(link, linkLp);
        }
        more.addView(mTop);
        TextView mSub = tv("预留高级设置区域；第一版采用固定按键操作，以下功能暂不开放。",
                portrait ? 15 : 13, Widgets.SUB, false);
        LinearLayout.LayoutParams mslp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mslp.topMargin = d(portrait ? 6 : 4);
        more.addView(mSub, mslp);
        Widgets.FlowLayout flow = new Widgets.FlowLayout(this, portrait ? 10 : 9, portrait);
        String[] chips = {"快捷键自定义", "鼠标灵敏度与滚轮", "应用默认模式管理", "手柄等其他外设", "运行日志与诊断"};
        int chipPadV = portrait ? 12 : 8;
        for (String s : chips) {
            Widgets.ChipView chip = new Widgets.ChipView(this, s, portrait ? 15 : 13, portrait ? 13 : 12, chipPadV);
            LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            chip.setLayoutParams(chipLp);
            flow.addView(chip);
        }
        LinearLayout.LayoutParams flp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        flp2.topMargin = d(portrait ? 14 : 12);
        more.addView(flow, flp2);
        LinearLayout.LayoutParams moreLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        moreLp.topMargin = d(portrait ? 18 : 16);
        root.addView(more, moreLp);

        scroll.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        container.removeAllViews();
        container.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private LinearLayout buildAppBar() {
        LinearLayout appbar = new LinearLayout(this);
        boolean narrow = getResources().getConfiguration().screenWidthDp < 620;
        appbar.setOrientation(narrow ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        appbar.setGravity(narrow ? Gravity.START : Gravity.CENTER_VERTICAL);
        LinearLayout brand = new LinearLayout(this);
        brand.setOrientation(LinearLayout.HORIZONTAL);
        brand.setGravity(Gravity.CENTER_VERTICAL);
        int logo = d(portrait ? 50 : 44);
        Widgets.LogoView logoView = new Widgets.LogoView(this);
        brand.addView(logoView, new LinearLayout.LayoutParams(logo, logo));
        LinearLayout brandTexts = new LinearLayout(this);
        brandTexts.setOrientation(LinearLayout.VERTICAL);
        TextView name = tv("Pilot", portrait ? 27 : 24, Widgets.INK, true);
        name.setLineSpacing(0f, 1.0f);
        TextView sub = tv("外设跨屏控制", portrait ? 14 : 12.5f, Widgets.SUB, false);
        brandTexts.addView(name);
        brandTexts.addView(sub);
        LinearLayout.LayoutParams btlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btlp.leftMargin = d(13);
        brand.addView(brandTexts, btlp);

        LinearLayout pills = new LinearLayout(this);
        pills.setOrientation(LinearLayout.HORIZONTAL);
        pills.setGravity(Gravity.CENTER_VERTICAL);
        // 目标屏右上角有守护常显模式角标，顶部胶囊整体左收一点避免被角标压住文字
        pills.setPadding(0, 0, d(32), 0);
        extPill = new Widgets.PillView(this, true, portrait ? 14 : 13, portrait ? 14 : 13, portrait ? 8 : 7);
        rootPill = new Widgets.PillView(this, true, portrait ? 14 : 13, portrait ? 14 : 13, portrait ? 8 : 7);
        pills.addView(extPill);
        LinearLayout.LayoutParams rplp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rplp.leftMargin = d(10);
        pills.addView(rootPill, rplp);

        if (narrow) {
            appbar.addView(brand);
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            plp.topMargin = d(10);
            appbar.addView(pills, plp);
        } else {
            appbar.addView(brand, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            appbar.addView(pills);
        }
        return appbar;
    }

    private LinearLayout.LayoutParams marginTopLp(int top, int left, int right) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = top;
        lp.leftMargin = left;
        lp.rightMargin = right;
        return lp;
    }

    private void buildUi() {
        portrait = getResources().getConfiguration().orientation == Configuration.ORIENTATION_PORTRAIT;
        // 清除旧引用，避免 applyState 操作已移除视图
        extPill = rootPill = daemonBadge = null;
        heroCard = null; heroKicker = heroState = heroDesc = null; heroSwitch = null;
        mLabel1 = mLabel2 = mLabel3 = mVal1 = mVal2 = mVal3 = mSub1 = mSub2 = mSub3 = null;
        hintText = alertText = noteText = null; actionBtn = null;
        iconNative = iconPointer = null; opacityValue = tipText = null; slider = null;
        hangBtn = null; hangTip = null; bypassSwitch = null; bypassBadge = null; chargeBadge = null;
        powerBox = null; powerVal = null; powerSub = null; bypassTip = null;
        gestureCard = null; gestureSwitch = null; gestureBadge = null; gestureStatusRow = null; gestureTip = null;
        heroMode = -1;
        powerBoxOnMode = -1;
        gestureCardMode = -1;
        rebuildUi();
    }

    // ---------- 状态渲染 ----------
    private void onOpacityChanged(float value, boolean done) {
        synchronized (configLock) {
            config.badgeOpacity = value;
        }
        if (opacityValue != null) opacityValue.setText(Math.round(value * 100f) + "%");
        if (iconNative != null) iconNative.setAlpha(value);
        if (iconPointer != null) iconPointer.setAlpha(value);
        if (slider != null && Math.abs(slider.getValue() - value) > 0.001f) slider.setValue(value);
        if (done) queueSaveConfig();
    }

    private void applyState() {
        if (heroCard == null) return;
        final boolean routeEnabled;
        final float opacity;
        synchronized (configLock) {
            routeEnabled = config.routeEnabled;
            opacity = config.badgeOpacity;
        }
        final boolean alive = liveAlive;
        final boolean errState = routeEnabled && !alive;
        final boolean okState = routeEnabled && alive;
        final boolean offState = !routeEnabled;

        // 顶部胶囊
        if (extByApp || extByDaemon) {
            extPill.setPill("外屏已连接", Widgets.BLUE, Widgets.BLUE_SOFT, Widgets.BLUE_LINE, 0xFF1D4ED8);
        } else {
            extPill.setPill("未接外屏", 0xFF94A3B8, 0xFFF1F5F9, 0xFFE2E8F0, 0xFF64748B);
        }
        if (rootGranted) {
            rootPill.setPill("Root 已授权", 0xFF10B981, 0xFFECFDF5, 0xFFBBF7D0, 0xFF047857);
        } else {
            rootPill.setPill("Root 未授权", 0xFFF97316, 0xFFFFF7ED, 0xFFFED7AA, 0xFFC2410C);
        }

        // 大开关卡
        String stateText, desc;
        int stateColor;
        final int mode = okState ? 0 : (offState ? 1 : 2);
        if (mode != heroMode) {
            heroMode = mode;
            if (okState) {
                heroCard.setBackground(Widgets.gradient(this, 0xFFE7F0FF, 0xFFF5F9FF, 22f, 0xFFA9C6FF, 1.5f));
                heroCard.setElevation(d(2));
            } else if (offState) {
                heroCard.setBackground(Widgets.stroked(this, Widgets.CARD, Widgets.LINE, 1.5f, 22f));
                heroCard.setElevation(0f);
            } else {
                heroCard.setBackground(Widgets.gradient(this, 0xFFFFFBEB, 0xFFFFFDF7, 22f, 0xFFFCD98A, 1.5f));
                heroCard.setElevation(d(2));
            }
        }
        if (okState) {
            stateText = "已开启";
            stateColor = Widgets.BLUE_DEEP;
            desc = "外设输入正按当前目标屏与模式分发，图标常显在当前目标屏右上角。";
        } else if (offState) {
            stateText = "已关闭";
            stateColor = 0xFF334155;
            desc = "守护进程已退出，所有外设输入走系统原生通道，与未安装时一致。";
        } else {
            stateText = "已开启（守护异常）";
            stateColor = Widgets.AMBER;
            desc = "总开关意图为开启，但守护当前未运行。外设输入暂时处于原生状态。";
        }
        heroState.setText(stateText);
        heroState.setTextColor(stateColor);
        heroDesc.setText(desc);
        heroSwitch.setChecked(routeEnabled);
        heroSwitch.setEnabled(!opRunning.get());
        heroSwitch.setAlpha(opRunning.get() ? 0.65f : 1f);

        // 守护进程卡
        if (okState) {
            daemonBadge.setPill("守护存活", Widgets.GREEN, Widgets.GREEN_BG, 0xFFBBF7D0, Widgets.GREEN);
        } else if (offState) {
            daemonBadge.setPill("未运行", 0xFF64748B, 0xFFF1F5F9, 0xFFE2E8F0, 0xFF64748B);
        } else {
            daemonBadge.setPill("守护未存活", Widgets.AMBER, Widgets.AMBER_BG, 0xFFFDE68A, Widgets.AMBER);
        }

        if (okState) {
            setMetric(mVal1, mSub1, "运行中", "PID " + livePid, Widgets.BLUE, Widgets.BLUE);
            if (liveTarget == 0) {
                setMetric(mVal2, mSub2, "平板屏", "内置", Widgets.BLUE, Widgets.BLUE);
            } else {
                setMetric(mVal2, mSub2, "外接屏", "外接", Widgets.BLUE, Widgets.BLUE);
            }
            if ("pointer".equals(liveMode)) {
                setMetric(mVal3, mSub3, "模拟鼠标", "鼠标", Widgets.BLUE, Widgets.BLUE);
            } else {
                setMetric(mVal3, mSub3, "原生遥控", "自动", Widgets.INK, Widgets.MUTED);
            }
        } else {
            setMetric(mVal1, mSub1, offState ? "已退出" : "未运行", "", Widgets.MUTED, Widgets.MUTED);
            setMetric(mVal2, mSub2, "—", "", Widgets.MUTED, Widgets.MUTED);
            setMetric(mVal3, mSub3, "—", "", Widgets.MUTED, Widgets.MUTED);
        }

        String note;
        if (okState) note = "总开关保持开启期间，退出或划掉本 App，守护仍持续运行。";
        else if (offState) note = "守护进程退出后无后台守护与角标占用；拨回总开关即可重新拉起。";
        else note = "获取 Root 权限后点击下方按钮即可重新拉起，无需重装应用。";
        noteText.setText(note);

        String alert = null;
        if (errState) {
            if (opRunning.get() && rootGranted) {
                alert = "原因：正在拉起守护进程，请稍候…";
            } else if (!rootGranted) {
                alert = "原因：未检测到 Root 权限（或 KernelSU 未授权给 Pilot）。请在 KernelSU 中授予超级用户权限后，彻底关闭并重开本应用。";
            } else if (lastOpError != null && !lastOpError.isEmpty()) {
                alert = "原因：" + trimMsg(lastOpError);
            } else {
                alert = "原因：守护进程未在运行。点击下方「重新拉起」可再次尝试。";
            }
        } else if (offState && lastOpError != null && !lastOpError.isEmpty()) {
            alert = "提示：" + trimMsg(lastOpError);
        }
        if (alert == null) {
            alertText.setVisibility(View.GONE);
        } else {
            alertText.setText(alert);
            alertText.setVisibility(View.VISIBLE);
        }

        if (okState) {
            actionBtn.setLabel("重启守护");
            actionBtn.setEnabled(!opRunning.get());
        } else if (offState) {
            actionBtn.setLabel("重启守护");
            actionBtn.setEnabled(false);
        } else {
            actionBtn.setLabel("重新拉起");
            actionBtn.setEnabled(!opRunning.get());
        }

        // 角标预览与透明度
        opacityValue.setText(Math.round(opacity * 100f) + "%");
        iconNative.setAlpha(opacity);
        iconPointer.setAlpha(opacity);
        slider.setValue(opacity);

        applyPowerState();
        applyGestureState();
    }

    private void setMetric(TextView val, TextView sub, String v, String s, int valColor, int subColor) {
        val.setText(v);
        val.setTextColor(valColor);
        if (s == null || s.isEmpty()) {
            sub.setVisibility(View.GONE);
        } else {
            sub.setVisibility(View.VISIBLE);
            sub.setText(s);
            sub.setTextColor(subColor);
        }
    }

    private static String trimMsg(String s) {
        if (s == null) return "";
        String r = s.replace('\n', ' ').replace('\r', ' ').trim();
        if (r.length() > 260) r = r.substring(0, 260) + "…";
        return r;
    }
}