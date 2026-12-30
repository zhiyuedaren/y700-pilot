package com.y700.pilot;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 全局配置快照（files/config.properties）。
 * 仅 App 写入；守护 ConfigWatcher 只读并整体替换不可变快照。
 */
final class PilotConfig {
    static final String DEFAULT_TARGET_POLICY = "manual";
    static final String DEFAULT_POINTER_MODE = "auto";
    static final String DEFAULT_BACK_LONG_ACTION = "TOGGLE_POINTER";
    static final String DEFAULT_MENU_LONG_ACTION = "SWITCH_TARGET";
    static final String DEFAULT_MENU_SHORT_ACTION = "MENU";
    static final String DEFAULT_HOUSE_SHORT_ACTION = "HOME_TARGET";
    static final String DEFAULT_BADGE_VISIBILITY = "always";

    boolean routeEnabled = true;
    String targetPolicy = DEFAULT_TARGET_POLICY;
    String pointerDefaultMode = DEFAULT_POINTER_MODE;
    String pointerExtraNativePkgs = "";
    String backLongAction = DEFAULT_BACK_LONG_ACTION;
    String menuLongAction = DEFAULT_MENU_LONG_ACTION;
    String menuShortNativeAction = DEFAULT_MENU_SHORT_ACTION;
    String houseShortAction = DEFAULT_HOUSE_SHORT_ACTION;
    float pointerSpeedScale = 1.0f;
    int cursorIdleHideMs = 5000;
    boolean badgeEnabled = true;
    float badgeOpacity = 0.9f;
    float badgeScale = 1.0f;
    String badgeVisibility = DEFAULT_BADGE_VISIBILITY;

    static PilotConfig defaults() {
        return new PilotConfig();
    }

    /** 宽松解析：未知键忽略；非法值保留默认；永不抛异常。 */
    static PilotConfig parse(String text) {
        PilotConfig c = new PilotConfig();
        if (text == null) return c;
        Map<String, String> kv = new LinkedHashMap<>();
        for (String raw : text.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            kv.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
        }
        c.routeEnabled = parseBool(kv.get("route_enabled"), c.routeEnabled);
        c.targetPolicy = parseChoice(kv.get("target_policy"), c.targetPolicy, "manual", "follow_touch");
        c.pointerDefaultMode = parseChoice(kv.get("pointer_default_mode"), c.pointerDefaultMode, "auto", "all_native", "all_pointer");
        if (kv.containsKey("pointer_extra_native_pkgs")) c.pointerExtraNativePkgs = kv.get("pointer_extra_native_pkgs");
        c.backLongAction = parseChoice(kv.get("back_long_action"), c.backLongAction, "TOGGLE_POINTER", "NONE");
        c.menuLongAction = parseChoice(kv.get("menu_long_action"), c.menuLongAction, "SWITCH_TARGET", "NONE");
        c.menuShortNativeAction = parseChoice(kv.get("menu_short_native_action"), c.menuShortNativeAction, "MENU", "NONE");
        c.houseShortAction = parseChoice(kv.get("house_short_action"), c.houseShortAction, "HOME_TARGET", "NONE");
        c.pointerSpeedScale = clampF(parseFloat(kv.get("pointer_speed_scale"), c.pointerSpeedScale), 0.5f, 2.0f);
        c.cursorIdleHideMs = (int) clampF(parseFloat(kv.get("cursor_idle_hide_ms"), c.cursorIdleHideMs), 1000f, 60000f);
        c.badgeEnabled = parseBool(kv.get("badge_enabled"), c.badgeEnabled);
        c.badgeOpacity = clampF(parseFloat(kv.get("badge_opacity"), c.badgeOpacity), 0.2f, 1.0f);
        c.badgeScale = clampF(parseFloat(kv.get("badge_scale"), c.badgeScale), 0.7f, 1.5f);
        c.badgeVisibility = parseChoice(kv.get("badge_visibility"), c.badgeVisibility, "always", "active_only");
        return c;
    }

    static PilotConfig readFrom(File f) {
        String text = AtomicFiles.readText(f, 64 * 1024);
        return parse(text);
    }

    String toText() {
        StringBuilder sb = new StringBuilder();
        sb.append("# y700-pilot 全局配置（App 写 / 守护只读，全部键值均可缺省）\n");
        sb.append("route_enabled=").append(routeEnabled).append('\n');
        sb.append("target_policy=").append(targetPolicy).append('\n');
        sb.append("pointer_default_mode=").append(pointerDefaultMode).append('\n');
        sb.append("pointer_extra_native_pkgs=").append(pointerExtraNativePkgs == null ? "" : pointerExtraNativePkgs).append('\n');
        sb.append("back_long_action=").append(backLongAction).append('\n');
        sb.append("menu_long_action=").append(menuLongAction).append('\n');
        sb.append("menu_short_native_action=").append(menuShortNativeAction).append('\n');
        sb.append("house_short_action=").append(houseShortAction).append('\n');
        sb.append("pointer_speed_scale=").append(pointerSpeedScale).append('\n');
        sb.append("cursor_idle_hide_ms=").append(cursorIdleHideMs).append('\n');
        sb.append("badge_enabled=").append(badgeEnabled).append('\n');
        sb.append("badge_opacity=").append(badgeOpacity).append('\n');
        sb.append("badge_scale=").append(badgeScale).append('\n');
        sb.append("badge_visibility=").append(badgeVisibility).append('\n');
        return sb.toString();
    }

    boolean save(File f) {
        return AtomicFiles.writeTextAtomic(f, toText());
    }

    private static boolean parseBool(String v, boolean def) {
        if (v == null) return def;
        if ("true".equalsIgnoreCase(v) || "1".equals(v) || "yes".equalsIgnoreCase(v)) return true;
        if ("false".equalsIgnoreCase(v) || "0".equals(v) || "no".equalsIgnoreCase(v)) return false;
        return def;
    }

    private static float parseFloat(String v, float def) {
        if (v == null || v.isEmpty()) return def;
        try { return Float.parseFloat(v); } catch (Throwable t) { return def; }
    }

    private static String parseChoice(String v, String def, String... allowed) {
        if (v == null) return def;
        for (String a : allowed) if (a.equals(v)) return v;
        return def;
    }

    private static float clampF(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}