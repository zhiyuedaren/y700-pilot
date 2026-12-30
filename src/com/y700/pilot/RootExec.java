package com.y700.pilot;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.concurrent.TimeUnit;

/**
 * 轻量 root shell 调用（KernelSU / ZygiskSU）。
 * 只在后台线程调用，带超时防卡死；首次授权后若 App 挂载命名空间没有 su，会返回友好错误。
 * 启动时探测一次可用的 su 调用形式（优先 `/system/bin/su 0 -c`），之后稳定复用，避免重复副作用。
 */
final class RootExec {
    static class Result {
        boolean ok;
        String out = "";

        boolean contains(String s) {
            return out != null && out.contains(s);
        }
    }

    private static final String[][] SU_CANDIDATES = {
            {"/system/bin/su", "0", "-c"},
            {"/system/bin/su", "-c"},
            {"su", "0", "-c"},
            {"su", "-c"},
    };

    private static volatile String[] sPrefix = null;
    private static volatile String sUnavailableReason = null;

    static Result run(String cmd, long timeoutMs) {
        String[] prefix = resolvePrefix();
        if (prefix == null) {
            Result r = new Result();
            r.ok = false;
            r.out = sUnavailableReason != null ? sUnavailableReason
                    : "SU_UNAVAILABLE（未找到 su：请先在 KernelSU 管理器给 com.y700.pilot 开超级用户授权，再彻底关闭并重开一次 App）";
            return r;
        }
        return runWithPrefix(prefix, cmd, timeoutMs);
    }

    private static synchronized String[] resolvePrefix() {
        if (sPrefix != null) return sPrefix;
        if (sUnavailableReason != null) return null;
        String last = "";
        for (String[] cand : SU_CANDIDATES) {
            Result r = runWithPrefix(cand, "id -u", 3000);
            if (r.ok && r.out != null && r.out.trim().contains("0")) {
                sPrefix = cand;
                return sPrefix;
            }
            last = r.out == null ? "" : r.out;
        }
        sUnavailableReason = last.contains("SU_UNAVAILABLE") ? last
                : "SU_UNAVAILABLE（su 不可用或未授权：" + last + "；请到 KernelSU 管理器给 com.y700.pilot 开超级用户授权，再彻底关闭并重开一次 App）";
        return null;
    }

    private static Result runWithPrefix(String[] prefix, String cmd, long timeoutMs) {
        Result r = new Result();
        Process p = null;
        StringBuilder sb = new StringBuilder();
        final boolean[] done = {false};
        Thread reader;
        try {
            ProcessBuilder pb = new ProcessBuilder(buildCmd(prefix, cmd));
            pb.redirectErrorStream(true);
            p = pb.start();
            final Process fp = p;
            reader = new Thread(new Runnable() {
                @Override public void run() {
                    BufferedReader br = null;
                    try {
                        br = new BufferedReader(new InputStreamReader(fp.getInputStream(), "UTF-8"));
                        String line;
                        while (!done[0] && (line = br.readLine()) != null) {
                            synchronized (sb) {
                                if (sb.length() < 32768) sb.append(line).append('\n');
                            }
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        try { if (br != null) br.close(); } catch (Throwable ignored) { }
                    }
                }
            }, "root-read");
            reader.setDaemon(true);
            reader.start();

            boolean exited = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (!exited) {
                p.destroyForcibly();
                r.out = "TIMEOUT";
                return r;
            }
            try { reader.join(300); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            done[0] = true;
            r.ok = (p.exitValue() == 0);
            synchronized (sb) { r.out = sb.toString().trim(); }
            return r;
        } catch (Throwable t) {
            done[0] = true;
            String msg = t.toString();
            if (msg.contains("ENOENT") || msg.contains("No such file")) {
                msg = "SU_UNAVAILABLE（未找到 su：请先在 KernelSU 管理器给 com.y700.pilot 开超级用户授权，再彻底关闭并重开一次 App）";
            }
            r.out = msg;
            return r;
        } finally {
            done[0] = true;
            if (p != null) {
                try { p.getInputStream().close(); } catch (Throwable ignored) { }
                try { p.getErrorStream().close(); } catch (Throwable ignored) { }
                try { p.getOutputStream().close(); } catch (Throwable ignored) { }
            }
        }
    }

    private static String[] buildCmd(String[] prefix, String cmd) {
        String[] out = new String[prefix.length + 1];
        System.arraycopy(prefix, 0, out, 0, prefix.length);
        out[prefix.length] = cmd;
        return out;
    }

    /** 用户主动重试（重新拉起 / 重新检测 Root）时清空探测缓存，重新尝试 su 形式。 */
    static synchronized void resetProbe() {
        sPrefix = null;
        sUnavailableReason = null;
    }

    /** 简单检查当前进程能否以 root 执行（后台线程调用）。 */
    static boolean isRootAvailable() {
        Result r = run("id -u", 2500);
        return r.ok && r.out != null && r.out.trim().contains("0");
    }
}