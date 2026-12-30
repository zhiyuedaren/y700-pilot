package com.y700.pilot;

import android.os.SystemClock;

/**
 * 外接屏窗口布局盘状态机（遥控按键本地消费）：
 *  - 长按房子呼出（仅外接屏 freeform 目标 App，由 PilotDaemon 判断）；
 *  - 3×3 网格：方向键按屏幕方位移动高亮；OK 应用；返回取消；盘内再按房子 = 全屏↔还原；
 *  - 5 秒无操作自动收起；音量/电源在 KeyRouter 层原样全局透传，不进入这里。
 */
final class LayoutPalette implements KeyRouter.LayoutBridge {
    static final long TIMEOUT_MS = 5000L;
    private static final long REPEAT_MOVE_MS = 140L;

    private final Object lock = new Object();
    private boolean open = false;
    private int displayId = -1;
    private int selected = LayoutRenderer.ZONE_CENTER;
    private int current = LayoutRenderer.ZONE_CENTER;
    private long lastInputMs = 0L;
    private long lastMoveMs = 0L;

    @Override
    public boolean isOpen() {
        synchronized (lock) {
            return open;
        }
    }

    /** 由 PilotDaemon 在确认目标屏/前台 freeform 窗口后调用。 */
    void open(int displayId, int currentIndex) {
        int idx = clampZone(currentIndex);
        synchronized (lock) {
            open = true;
            this.displayId = displayId;
            this.selected = idx;
            this.current = idx;
            this.lastInputMs = SystemClock.uptimeMillis();
            this.lastMoveMs = 0L;
        }
        PilotDaemon.log("layout palette OPEN display=" + displayId + " current=" + idx);
        PilotDaemon.showLayoutPaletteHud(displayId, idx, idx);
    }

    void closeQuietly(String reason) {
        boolean was;
        synchronized (lock) {
            was = open;
            open = false;
        }
        if (was) PilotDaemon.log("layout palette CLOSE reason=" + reason);
        PilotDaemon.hideLayoutPaletteHud();
    }

    void tickTimeout(long now) {
        int disp;
        synchronized (lock) {
            if (!open) return;
            if (now - lastInputMs < TIMEOUT_MS) return;
            open = false;
            disp = displayId;
        }
        PilotDaemon.log("layout palette TIMEOUT display=" + disp);
        PilotDaemon.hideLayoutPaletteHud();
    }

    @Override
    public void onKey(LogicalKey key, int value, long now) {
        if (key == null || value == 0) return;
        switch (key) {
            case DPAD_UP:
            case DPAD_DOWN:
            case DPAD_LEFT:
            case DPAD_RIGHT: {
                int disp = -1, sel = -1, cur = -1;
                boolean changed = false;
                synchronized (lock) {
                    if (!open) return;
                    lastInputMs = now;
                    if (value == 2 && now - lastMoveMs < REPEAT_MOVE_MS) return;
                    int before = selected;
                    int row = selected / 3;
                    int col = selected % 3;
                    if (key == LogicalKey.DPAD_UP && row > 0) selected -= 3;
                    else if (key == LogicalKey.DPAD_DOWN && row < 2) selected += 3;
                    else if (key == LogicalKey.DPAD_LEFT && col > 0) selected -= 1;
                    else if (key == LogicalKey.DPAD_RIGHT && col < 2) selected += 1;
                    lastMoveMs = now;
                    if (selected != before) {
                        changed = true;
                        disp = displayId;
                        sel = selected;
                        cur = current;
                    }
                }
                if (changed) {
                    PilotDaemon.log("layout palette move sel=" + sel);
                    PilotDaemon.showLayoutPaletteHud(disp, sel, cur);
                }
                break;
            }
            case OK: {
                if (value != 1) return;
                int disp, sel;
                synchronized (lock) {
                    if (!open) return;
                    open = false;
                    disp = displayId;
                    sel = selected;
                }
                PilotDaemon.log("layout palette OK display=" + disp + " sel=" + sel);
                PilotDaemon.hideLayoutPaletteHud();
                PilotDaemon.applyLayoutSelectionAsync(disp, sel);
                break;
            }
            case BACK: {
                if (value != 1) return;
                synchronized (lock) {
                    if (!open) return;
                    open = false;
                }
                PilotDaemon.log("layout palette CANCEL");
                PilotDaemon.hideLayoutPaletteHud();
                break;
            }
            case HOME: {
                // 盘内按房子 = 全屏 ↔ 上次自由窗，并关闭布局盘
                if (value != 1) return;
                boolean was;
                synchronized (lock) {
                    was = open;
                    open = false;
                }
                if (!was) return;
                PilotDaemon.log("layout palette HOME -> fullscreen toggle");
                PilotDaemon.hideLayoutPaletteHud();
                PilotDaemon.toggleFullscreenAsync();
                break;
            }
            case MENU:
                // 盘内禁用切目标屏
                synchronized (lock) {
                    if (open) lastInputMs = now;
                }
                break;
            case VOICE:
                synchronized (lock) {
                    if (open) lastInputMs = now;
                }
                break;
            default:
                synchronized (lock) {
                    if (open) lastInputMs = now;
                }
                break;
        }
    }

    private static int clampZone(int z) {
        if (z < 0 || z >= LayoutRenderer.ZONE_COUNT) return LayoutRenderer.ZONE_CENTER;
        return z;
    }
}
