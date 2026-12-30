package com.y700.pilot;

import android.view.KeyEvent;

import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 路由状态机：只处理逻辑按键的长短按计时与动作分派，不关心具体遥控器键码。
 * 外设适配器（第一版为小米遥控器 evdev 读取线程）调用 {@link #onRawKey(int, int, long)}。
 *
 * 第一版固定映射：
 *  - 方向 / OK：原生态定向注入目标屏；鼠标态交给 PointerBridge（M2）。
 *  - ≡ 短按：原生态定向注入 MENU；鼠标态切滚动锁。长按（约 520ms）：切目标屏。
 *  - ‹ 短按：回退；鼠标态先解锁/取消拖动。长按（约 600ms）：切原生/鼠标模式并记忆。
 *  - 房子短按：回目标屏主页；长按（约 520ms）：切目标屏前台 App 全屏↔非全屏。
 *  - 语音键：本地消费留空（不弹系统助手）。
 *  - 音量 / 静音 / 电源：原样全局透传（不设 displayId）。
 */
final class KeyRouter {
    static final long MENU_LONG_MS = 520L;
    static final long BACK_LONG_MS = 600L;
    static final long HOME_LONG_MS = 520L;
    static final long HOME_SHORT_DEBOUNCE_MS = 350L;

    /** 鼠标引擎桥（M2 接入；M1 为 null，全部走原生定向注入）。 */
    interface PointerBridge {
        boolean isPointerTarget();
        void onPointerKey(LogicalKey key, int value, long now);
        void onMenuShortInPointer();
        void onBackShortInPointer();
    }

    /** 外接屏布局盘桥：打开期间本地消费方向/OK/返回/房子/菜单/语音键。 */
    interface LayoutBridge {
        boolean isOpen();
        void onKey(LogicalKey key, int value, long now);
    }

    interface Host {
        void injectTargeted(LogicalKey key, int action, int repeat, long downTime);
        void injectGlobal(LogicalKey key, int action, int repeat, long downTime);
        void onSwitchTarget();
        void onTogglePointer();
        void onHomeShort();
        void onHomeLong();
        void onVoice();
        void log(String msg);
    }

    private static final class Pending {
        final boolean global;
        final long downTime;
        int repeat;

        Pending(boolean global, long downTime, int repeat) {
            this.global = global;
            this.downTime = downTime;
            this.repeat = repeat;
        }
    }

    private final Host host;
    private volatile KeyMap keyMap;
    private volatile PointerBridge pointerBridge;
    private volatile LayoutBridge layoutBridge;
    private final Set<LogicalKey> paletteSwallowUp = EnumSet.noneOf(LogicalKey.class);

    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "pilot-key-timer");
        t.setDaemon(true);
        return t;
    });

    private boolean menuPressed, menuLongFired;
    private long menuDownMs;
    private ScheduledFuture<?> menuFuture;

    private boolean backPressed, backLongFired;
    private long backDownMs;
    private ScheduledFuture<?> backFuture;

    private boolean homePressed, homeLongFired;
    private long homeDownMs, lastHomeFiredMs;
    private ScheduledFuture<?> homeFuture;

    private final Map<LogicalKey, Pending> pending = new HashMap<>();

    KeyRouter(KeyMap keyMap, Host host) {
        this.keyMap = keyMap != null ? keyMap : KeyMap.defaults();
        this.host = host;
    }

    void setPointerBridge(PointerBridge bridge) {
        this.pointerBridge = bridge;
    }

    void setLayoutBridge(LayoutBridge bridge) {
        this.layoutBridge = bridge;
    }

    void setKeyMap(KeyMap map) {
        if (map != null) this.keyMap = map;
    }

    /** 外设适配器入口：物理键码 -> 逻辑键 -> 状态机。 */
    void onRawKey(int rawLinuxKeyCode, int value, long now) {
        LogicalKey key = keyMap.resolve(rawLinuxKeyCode);
        if (key == null) return;
        onLogicalKey(key, value, now);
    }

    synchronized void onLogicalKey(LogicalKey key, int value, long now) {
        if (key == null) return;

        LayoutBridge lb = layoutBridge;
        if (lb != null && lb.isOpen()) {
            if (key.isGlobalPassthrough()) {
                // 音量/静音/电源始终全局原样透传
                injectTracked(key, value, now, true);
                return;
            }
            if (value == 1 || value == 2) paletteSwallowUp.add(key);
            if (value == 0) {
                paletteSwallowUp.remove(key);
                // 布局盘可能由本次长按房子呼出：松手 UP 时盘已打开，必须清掉路由器里的本键按下态，
                // 否则 homePressed 永远为 true，之后房子键短按/长按都会失效。
                clearLocalPress(key);
            }
            lb.onKey(key, value, now);
            return;
        }
        // 布局盘在按键 DOWN 时关闭（OK/返回/房子）后，对应连发/UP 必须吞掉，避免向 App 注入孤立事件
        if (paletteSwallowUp.contains(key)) {
            if (value == 0) paletteSwallowUp.remove(key);
            if (value == 0 || value == 2) return;
        }

        switch (key) {
            case MENU:
                handleMenu(value, now);
                break;
            case BACK:
                handleBack(value, now);
                break;
            case HOME:
                handleHome(value, now);
                break;
            case DPAD_UP:
            case DPAD_DOWN:
            case DPAD_LEFT:
            case DPAD_RIGHT:
            case OK: {
                PointerBridge pb = pointerBridge;
                if (pb != null && pb.isPointerTarget()) {
                    pb.onPointerKey(key, value, now);
                } else {
                    injectTracked(key, value, now, false);
                }
                break;
            }
            case VOICE:
                if (value == 1) host.onVoice();
                break;
            case VOLUME_UP:
            case VOLUME_DOWN:
            case MUTE:
            case POWER:
                injectTracked(key, value, now, true);
                break;
            default:
                break;
        }
    }

    private void handleMenu(int value, long now) {
        if (value == 1) {
            if (menuPressed) return;
            menuPressed = true;
            menuLongFired = false;
            menuDownMs = now;
            if (menuFuture != null) menuFuture.cancel(false);
            menuFuture = timer.schedule(() -> onMenuLongTimeout(), MENU_LONG_MS, TimeUnit.MILLISECONDS);
        } else if (value == 0) {
            if (!menuPressed) return;
            menuPressed = false;
            boolean wasLong = menuLongFired;
            menuLongFired = false;
            if (menuFuture != null) { menuFuture.cancel(false); menuFuture = null; }
            if (!wasLong) {
                PointerBridge pb = pointerBridge;
                if (pb != null && pb.isPointerTarget()) {
                    pb.onMenuShortInPointer();
                } else {
                    host.injectTargeted(LogicalKey.MENU, KeyEvent.ACTION_DOWN, 0, menuDownMs);
                    host.injectTargeted(LogicalKey.MENU, KeyEvent.ACTION_UP, 0, now);
                }
            }
        }
    }

    private void onMenuLongTimeout() {
        synchronized (this) {
            if (!menuPressed || menuLongFired) return;
            menuLongFired = true;
        }
        host.onSwitchTarget();
    }

    private void handleBack(int value, long now) {
        if (value == 1) {
            if (backPressed) return;
            backPressed = true;
            backLongFired = false;
            backDownMs = now;
            if (backFuture != null) backFuture.cancel(false);
            backFuture = timer.schedule(() -> onBackLongTimeout(), BACK_LONG_MS, TimeUnit.MILLISECONDS);
        } else if (value == 0) {
            if (!backPressed) return;
            backPressed = false;
            boolean wasLong = backLongFired;
            backLongFired = false;
            if (backFuture != null) { backFuture.cancel(false); backFuture = null; }
            if (!wasLong) {
                PointerBridge pb = pointerBridge;
                if (pb != null && pb.isPointerTarget()) {
                    pb.onBackShortInPointer();
                } else {
                    host.injectTargeted(LogicalKey.BACK, KeyEvent.ACTION_DOWN, 0, backDownMs);
                    host.injectTargeted(LogicalKey.BACK, KeyEvent.ACTION_UP, 0, now);
                }
            }
        }
    }

    private void onBackLongTimeout() {
        synchronized (this) {
            if (!backPressed || backLongFired) return;
            backLongFired = true;
        }
        host.onTogglePointer();
    }

    private void handleHome(int value, long now) {
        if (value == 1) {
            if (homePressed) return;
            homePressed = true;
            homeLongFired = false;
            homeDownMs = now;
            if (homeFuture != null) homeFuture.cancel(false);
            homeFuture = timer.schedule(() -> onHomeLongTimeout(), HOME_LONG_MS, TimeUnit.MILLISECONDS);
        } else if (value == 0) {
            if (!homePressed) return;
            homePressed = false;
            boolean wasLong = homeLongFired;
            homeLongFired = false;
            if (homeFuture != null) { homeFuture.cancel(false); homeFuture = null; }
            if (!wasLong) {
                if (now - lastHomeFiredMs > HOME_SHORT_DEBOUNCE_MS) {
                    lastHomeFiredMs = now;
                    host.onHomeShort();
                }
            }
            // 长按触发后松手：吞掉，不重复触发
        }
    }

    private void onHomeLongTimeout() {
        synchronized (this) {
            if (!homePressed || homeLongFired) return;
            homeLongFired = true;
        }
        host.onHomeLong();
    }

    private void clearLocalPress(LogicalKey key) {
        if (key == LogicalKey.MENU) {
            menuPressed = false;
            menuLongFired = false;
            if (menuFuture != null) { menuFuture.cancel(false); menuFuture = null; }
        } else if (key == LogicalKey.BACK) {
            backPressed = false;
            backLongFired = false;
            if (backFuture != null) { backFuture.cancel(false); backFuture = null; }
        } else if (key == LogicalKey.HOME) {
            homePressed = false;
            homeLongFired = false;
            if (homeFuture != null) { homeFuture.cancel(false); homeFuture = null; }
        }
    }

    private void injectTracked(LogicalKey key, int value, long now, boolean forceGlobal) {
        boolean global = forceGlobal || key.isGlobalPassthrough();
        if (value == 1) {
            Pending p = new Pending(global, now, 0);
            pending.put(key, p);
            send(key, KeyEvent.ACTION_DOWN, 0, now, global);
        } else if (value == 0) {
            Pending p = pending.remove(key);
            long down = p != null ? p.downTime : now - 80L;
            send(key, KeyEvent.ACTION_UP, 0, down, p != null ? p.global : global);
        } else if (value == 2) {
            Pending p = pending.get(key);
            long down = p != null ? p.downTime : now - 400L;
            int repeat = 1;
            if (p != null) {
                p.repeat++;
                repeat = p.repeat;
            }
            // 内核连发转 ACTION_DOWN 并递增 repeatCount（焦点连走与长按连发都依赖 ACTION_DOWN）
            send(key, KeyEvent.ACTION_DOWN, repeat, p != null ? down : now - 400L, p != null ? p.global : global);
        }
    }

    private void send(LogicalKey key, int action, int repeat, long downTime, boolean global) {
        if (global) host.injectGlobal(key, action, repeat, downTime);
        else host.injectTargeted(key, action, repeat, downTime);
    }

    /** 优雅退出前：取消所有长短按定时器，并给已注入尚未抬起的键补 UP。 */
    synchronized void shutdown() {
        if (menuFuture != null) { menuFuture.cancel(false); menuFuture = null; }
        if (backFuture != null) { backFuture.cancel(false); backFuture = null; }
        if (homeFuture != null) { homeFuture.cancel(false); homeFuture = null; }
        menuPressed = menuLongFired = backPressed = backLongFired = homePressed = homeLongFired = false;
        paletteSwallowUp.clear();
        long now = System.currentTimeMillis();
        for (Map.Entry<LogicalKey, Pending> e : pending.entrySet()) {
            Pending p = e.getValue();
            try {
                if (p.global) host.injectGlobal(e.getKey(), KeyEvent.ACTION_UP, 0, p.downTime);
                else host.injectTargeted(e.getKey(), KeyEvent.ACTION_UP, 0, p.downTime);
            } catch (Throwable ignored) { }
        }
        pending.clear();
        timer.shutdownNow();
    }

    /** 守护侧监视器掉线时复位按下状态，防止幽灵长按触发。 */
    synchronized void resetPressedState() {
        if (menuFuture != null) { menuFuture.cancel(false); menuFuture = null; }
        if (backFuture != null) { backFuture.cancel(false); backFuture = null; }
        if (homeFuture != null) { homeFuture.cancel(false); homeFuture = null; }
        menuPressed = menuLongFired = backPressed = backLongFired = homePressed = homeLongFired = false;
        paletteSwallowUp.clear();
    }
}