package com.y700.pilot;

import android.view.KeyEvent;

/**
 * 逻辑按键（外设无关）：物理按键经 keymap 映射后只产生这些逻辑键，
 * KeyRouter 与后续手柄等其它外设适配器共用同一套逻辑动作。
 */
enum LogicalKey {
    DPAD_UP(KeyEvent.KEYCODE_DPAD_UP),
    DPAD_DOWN(KeyEvent.KEYCODE_DPAD_DOWN),
    DPAD_LEFT(KeyEvent.KEYCODE_DPAD_LEFT),
    DPAD_RIGHT(KeyEvent.KEYCODE_DPAD_RIGHT),
    OK(KeyEvent.KEYCODE_ENTER),
    BACK(KeyEvent.KEYCODE_BACK),
    MENU(KeyEvent.KEYCODE_MENU),
    HOME(KeyEvent.KEYCODE_HOME),
    VOICE(0),
    VOLUME_UP(KeyEvent.KEYCODE_VOLUME_UP),
    VOLUME_DOWN(KeyEvent.KEYCODE_VOLUME_DOWN),
    MUTE(KeyEvent.KEYCODE_MUTE),
    POWER(KeyEvent.KEYCODE_POWER);

    final int androidKeyCode;

    LogicalKey(int androidKeyCode) {
        this.androidKeyCode = androidKeyCode;
    }

    /** 音量 / 电源 / 静音：不绑定目标屏，走系统全局默认路由。 */
    boolean isGlobalPassthrough() {
        return this == VOLUME_UP || this == VOLUME_DOWN || this == MUTE || this == POWER;
    }
}