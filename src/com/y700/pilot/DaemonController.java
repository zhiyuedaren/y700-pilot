package com.y700.pilot;

import android.content.Context;

import java.io.File;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * App 侧守护进程拉起/停止/探测封装（复刻 y700-desk HomeKeyMonitor 的
 * `CLASSPATH=<apk> setsid nohup app_process` 模式）。
 *
 * 全部方法都会阻塞等待 root shell，只能在后台线程调用；不在主线程同步等 su。
 * 生命周期纪律：守护只跟 route_enabled 总开关走，App 进程关闭不杀守护。
 */
final class DaemonController {
    static class Result {
        boolean ok;
        String message = "";
        int pid = -1;
    }

    static class Probe {
        boolean running;
        int pid = -1;
        boolean lockPresent;
        String stamp = "";
        String raw = "";
    }

    private static final Object LOCK = new Object();

    private DaemonController() {}

    static String apkPath(Context ctx) {
        return ctx.getApplicationInfo().sourceDir;
    }

    static String apkStamp(Context ctx) {
        String p = apkPath(ctx);
        return String.valueOf(new File(p).lastModified());
    }

    /** 读守护状态文件并判断健康（心跳 <3s 且 stamp 匹配）。 */
    static DaemonStatus readStatus(Context ctx) {
        return DaemonStatus.readFrom(PilotPaths.STATUS_FILE);
    }

    static Probe probe(Context ctx, long timeoutMs) {
        Probe pr = new Probe();
        String script = "PID=$(cat " + PilotPaths.PID_FILE.getAbsolutePath() + " 2>/dev/null); "
                + "if [ -n \"$PID\" ] && [ -d /proc/$PID ] && grep -q PilotDaemon /proc/$PID/cmdline 2>/dev/null; then echo RUNNING:$PID; else echo DEAD; fi; "
                + "echo STAMP:$(cat " + PilotPaths.STAMP_FILE.getAbsolutePath() + " 2>/dev/null); "
                + "echo LOCK:$(test -d " + PilotPaths.LOCK_DIR.getAbsolutePath() + " && echo 1 || echo 0)";
        RootExec.Result r = RootExec.run(script, timeoutMs);
        pr.raw = r.out == null ? "" : r.out;
        Matcher m = Pattern.compile("RUNNING:(\\d+)").matcher(pr.raw);
        if (m.find()) {
            pr.running = true;
            try { pr.pid = Integer.parseInt(m.group(1)); } catch (Throwable ignored) { }
        }
        Matcher sm = Pattern.compile("STAMP:(.*)").matcher(pr.raw);
        if (sm.find()) pr.stamp = sm.group(1).trim();
        pr.lockPresent = pr.raw.contains("LOCK:1");
        return pr;
    }

    /**
     * 确保守护在线（仅当调用方已判定 route_enabled=true 时调用）。
     * 若在线且 stamp 一致则只同步状态不重启；版本不一致先停旧再拉新；最多尝试 maxAttempts 次。
     */
    static Result ensureRunning(Context ctx, int maxAttempts) {
        synchronized (LOCK) {
            Result out = new Result();
            String apk = apkPath(ctx);
            String stamp = apkStamp(ctx);
            Probe p = probe(ctx, 3000);
            if (p.running && stamp.equals(p.stamp) && p.lockPresent) {
                out.ok = true;
                out.pid = p.pid;
                out.message = "守护已在运行";
                return out;
            }
            if (p.running) {
                // 版本/状态不一致：先优雅停旧守护，再拉新
                stopInternal(ctx, p);
            } else {
                cleanupStaleFiles();
            }
            String startCmd = "export PATH=/system/bin:$PATH; "
                    + "CLASSPATH='" + apk + "' setsid nohup /system/bin/app_process /system/bin "
                    + PilotPaths.DAEMON_CLASS + " '" + stamp + "' '" + apk + "' </dev/null >" + PilotPaths.LOG_FILE + " 2>&1 &";
            int attempts = Math.max(1, Math.min(2, maxAttempts));
            for (int i = 1; i <= attempts; i++) {
                RootExec.Result sr = RootExec.run(startCmd, 5000);
                if (!sr.ok) {
                    out.message = "拉起命令失败：" + sr.out;
                }
                sleepQuiet(1600L);
                Probe now = probe(ctx, 3000);
                if (now.running && now.lockPresent) {
                    out.ok = true;
                    out.pid = now.pid;
                    out.message = "守护已拉起";
                    return out;
                }
                out.message = "第 " + i + " 次拉起后未检测到守护进程" + (sr.ok ? "" : "：" + sr.out);
                sleepQuiet(400L);
            }
            String tail = tailLog();
            if (!tail.isEmpty()) out.message += "；日志：" + tail;
            return out;
        }
    }

    /** 停止守护：先移除锁目录发优雅退出信号 → ~2s 未退则 root 核对 cmdline 后强杀 → 清理残留。 */
    static Result stopDaemon(Context ctx) {
        synchronized (LOCK) {
            Probe p = probe(ctx, 3000);
            return stopInternal(ctx, p);
        }
    }

    private static Result stopInternal(Context ctx, Probe p) {
        Result out = new Result();
        if (!p.running) {
            cleanupStaleFiles();
            out.ok = true;
            out.message = "守护未在运行，已清理残留";
            return out;
        }
        // 1) 优雅退出信号：锁目录消失，守护主循环 1.5s 内自检到并完成收尾后退出
        RootExec.run("rm -rf " + PilotPaths.LOCK_DIR.getAbsolutePath(), 3000);
        long deadline = System.currentTimeMillis() + 2600L;
        boolean gone = false;
        while (System.currentTimeMillis() < deadline) {
            sleepQuiet(250L);
            Probe now = probe(ctx, 2500);
            if (!now.running) { gone = true; break; }
        }
        // 2) 仍未退出：核对 /proc/<pid>/cmdline 含 PilotDaemon 后强杀，绝不误杀其他进程
        if (!gone) {
            RootExec.run("PID=$(cat " + PilotPaths.PID_FILE.getAbsolutePath() + " 2>/dev/null); "
                    + "if [ -n \"$PID\" ] && [ -d /proc/$PID ] && grep -q PilotDaemon /proc/$PID/cmdline 2>/dev/null; then kill -9 $PID 2>/dev/null; fi", 3000);
            sleepQuiet(500L);
            Probe after = probe(ctx, 2500);
            gone = !after.running;
            if (!gone) {
                out.ok = false;
                out.message = "守护仍在运行（pid=" + after.pid + "），强杀未生效";
                return out;
            }
            out.message = "守护已强制停止";
        } else {
            out.message = "守护已优雅停止";
        }
        // 3) 清残留锁 / pid / stamp，终态 0 进程、0 grab、0 图层
        cleanupStaleFiles();
        out.ok = true;
        return out;
    }

    private static void cleanupStaleFiles() {
        RootExec.run("rm -rf " + PilotPaths.LOCK_DIR.getAbsolutePath() + " "
                + PilotPaths.PID_FILE.getAbsolutePath() + " " + PilotPaths.STAMP_FILE.getAbsolutePath(), 2500);
    }

    private static String tailLog() {
        RootExec.Result r = RootExec.run("tail -n 4 " + PilotPaths.LOG_FILE + " 2>/dev/null", 1500);
        String s = r.out == null ? "" : r.out.replace('\n', ' ').trim();
        if (s.length() > 300) s = s.substring(s.length() - 300);
        return s;
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}