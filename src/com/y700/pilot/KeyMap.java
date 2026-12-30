package com.y700.pilot;

import java.util.HashMap;
import java.util.Map;

/**
 * 物理键（Linux evdev 内核码）→ 逻辑按键 的映射层。
 * 当前为小米蓝牙语音遥控器首版默认映射；路由核心不硬绑物理键码，
 * 后续其它遥控器 / 手柄适配只需提供新的输入适配器与映射表。
 */
final class KeyMap {
    // Linux input-event-codes（小米蓝牙语音遥控器实测）
    static final int KEY_ENTER = 28;       // OK
    static final int KEY_F5 = 63;          // 语音键
    static final int KEY_HOME = 102;       // 房子
    static final int KEY_UP = 103;
    static final int KEY_LEFT = 105;
    static final int KEY_RIGHT = 106;
    static final int KEY_DOWN = 108;
    static final int KEY_MUTE = 113;
    static final int KEY_VOLUMEDOWN = 114;
    static final int KEY_VOLUMEUP = 115;
    static final int KEY_POWER = 116;
    static final int KEY_COMPOSE = 127;    // ≡ 菜单
    static final int KEY_BACK = 158;       // ‹ 返回
    static final int KEY_HOMEPAGE = 172;   // 房子（备用码）

    private final Map<Integer, LogicalKey> table = new HashMap<>();

    private KeyMap() {}

    static KeyMap defaults() {
        KeyMap m = new KeyMap();
        m.table.put(KEY_UP, LogicalKey.DPAD_UP);
        m.table.put(KEY_DOWN, LogicalKey.DPAD_DOWN);
        m.table.put(KEY_LEFT, LogicalKey.DPAD_LEFT);
        m.table.put(KEY_RIGHT, LogicalKey.DPAD_RIGHT);
        m.table.put(KEY_ENTER, LogicalKey.OK);
        m.table.put(KEY_BACK, LogicalKey.BACK);
        m.table.put(KEY_COMPOSE, LogicalKey.MENU);
        m.table.put(KEY_HOME, LogicalKey.HOME);
        m.table.put(KEY_HOMEPAGE, LogicalKey.HOME);
        m.table.put(KEY_F5, LogicalKey.VOICE);
        m.table.put(KEY_VOLUMEUP, LogicalKey.VOLUME_UP);
        m.table.put(KEY_VOLUMEDOWN, LogicalKey.VOLUME_DOWN);
        m.table.put(KEY_MUTE, LogicalKey.MUTE);
        m.table.put(KEY_POWER, LogicalKey.POWER);
        return m;
    }

    LogicalKey resolve(int rawLinuxKeyCode) {
        return table.get(rawLinuxKeyCode);
    }
}