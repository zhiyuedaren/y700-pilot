package com.y700.pilot;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.Map;

/** 守护 -> App 单向运行状态回执（files/daemon_status.properties）。 */
final class DaemonStatus {
    static final String GRABBED = "GRABBED";
    static final String REMOTE_DISCONNECTED = "REMOTE_DISCONNECTED";
    static final String GRAB_FAILED = "GRAB_FAILED";

    /** 心跳新鲜度上限：超过 3s 视为守护不健康。 */
    static final long HEARTBEAT_STALE_MS = 3000L;

    int pid = -1;
    String stamp = "";
    long heartbeatMs = 0L;
    String grabState = REMOTE_DISCONNECTED;
    String grabNode = "";
    int targetDisplayId = 0;
    String targetPkg = "";
    String pointerMode = "native";
    String lastError = "";
    int extDisplayId = -1;

    static DaemonStatus readFrom(File f) {
        DaemonStatus s = new DaemonStatus();
        String text = AtomicFiles.readText(f, 16 * 1024);
        if (text == null) return s;
        Map<String, String> kv = new LinkedHashMap<>();
        for (String raw : text.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            kv.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
        }
        s.pid = parseInt(kv.get("pid"), -1);
        s.stamp = kv.containsKey("stamp") ? kv.get("stamp") : "";
        s.heartbeatMs = parseLong(kv.get("heartbeat_ms"), 0L);
        s.grabState = kv.containsKey("grab_state") ? kv.get("grab_state") : REMOTE_DISCONNECTED;
        s.grabNode = kv.containsKey("grab_node") ? kv.get("grab_node") : "";
        s.targetDisplayId = parseInt(kv.get("target_display_id"), 0);
        s.targetPkg = kv.containsKey("target_pkg") ? kv.get("target_pkg") : "";
        s.pointerMode = kv.containsKey("pointer_mode") ? kv.get("pointer_mode") : "native";
        s.lastError = kv.containsKey("last_error") ? kv.get("last_error") : "";
        s.extDisplayId = parseInt(kv.get("ext_display_id"), -1);
        return s;
    }

    static DaemonStatus read() {
        return readFrom(PilotPaths.STATUS_FILE);
    }

    boolean isHealthy(long nowMs, String currentApkStamp) {
        if (pid <= 0 || heartbeatMs <= 0L) return false;
        if (nowMs - heartbeatMs > HEARTBEAT_STALE_MS) return false;
        if (nowMs - heartbeatMs < -HEARTBEAT_STALE_MS) return false; // 明显时钟错位也不采信
        return currentApkStamp == null || currentApkStamp.equals(stamp);
    }

    boolean write() {
        StringBuilder sb = new StringBuilder();
        sb.append("# y700-pilot 守护运行状态（守护写 / App 只读）\n");
        sb.append("pid=").append(pid).append('\n');
        sb.append("stamp=").append(stamp == null ? "" : stamp).append('\n');
        sb.append("heartbeat_ms=").append(heartbeatMs).append('\n');
        sb.append("grab_state=").append(grabState == null ? "" : grabState).append('\n');
        sb.append("grab_node=").append(grabNode == null ? "" : grabNode).append('\n');
        sb.append("target_display_id=").append(targetDisplayId).append('\n');
        sb.append("target_pkg=").append(targetPkg == null ? "" : targetPkg).append('\n');
        sb.append("pointer_mode=").append(pointerMode == null ? "" : pointerMode).append('\n');
        sb.append("last_error=").append(sanitize(lastError)).append('\n');
        sb.append("ext_display_id=").append(extDisplayId).append('\n');
        return AtomicFiles.writeTextAtomic(PilotPaths.STATUS_FILE, sb.toString());
    }

    private static String sanitize(String s) {
        if (s == null) return "";
        return s.replace('\n', ' ').replace('\r', ' ').trim();
    }

    private static int parseInt(String v, int def) {
        if (v == null || v.isEmpty()) return def;
        try { return Integer.parseInt(v); } catch (Throwable t) { return def; }
    }

    private static long parseLong(String v, long def) {
        if (v == null || v.isEmpty()) return def;
        try { return Long.parseLong(v); } catch (Throwable t) { return def; }
    }
}