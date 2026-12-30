package com.y700.pilot;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;

import java.util.ArrayList;
import java.util.Locale;

/**
 * 电源/旁路充电状态采集与操作（App 侧，仅后台线程调用）。
 * 沿用 y700-desk PowerMonitor 已验证口径：
 *  - 充电状态/插电兜底：粘性广播 ACTION_BATTERY_CHANGED（无需 root）；
 *  - 权威旁路状态：root `dumpsys zuibattery` 的 `Battery bypass status:`（App 直读 sysfs 会被 SELinux 拒绝）；
 *  - 当前耗电功率：插电取适配器输入功率 = usb voltage_now(µV) × |current_now(µA)| / 1e12；
 *                    未插电取电池放电功率 = battery voltage_now(µV) × |current_now(µA)| / 1e12；
 *  - 旁路开关：root app_process 运行 PowerOps 调 ZuiBatteryManager.setBypassChargingStatus(boolean)；
 *  - 息屏挂机：root app_process 运行 PowerOps 调厂商 IWindowManager 接口一次性触发。
 */
final class PowerMonitor {
    static final class State {
        boolean rootOk;        // root 读取命令成功执行
        boolean bypassKnown;   // dumpsys zuibattery 给出了权威旁路状态
        boolean bypass;        // 旁路充电是否开启
        boolean chargingKnown; // 充电状态是否已知（粘性广播或 dumpsys）
        boolean charging;      // 电池是否处于充电中（status == CHARGING）
        boolean plugged;       // 是否已接电源
        float inputW = -1f;    // 适配器输入功率（W），<0 未知
        float batteryW = -1f;  // 电池充放功率（W），<0 未知
        long atMs;
    }

    private PowerMonitor() {}

    /** 同步采集一次（阻塞调用 root shell，只能在后台线程调用）。 */
    static State read(Context ctx) {
        State s = new State();
        s.atMs = System.currentTimeMillis();
        try {
            Intent st = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (st != null) {
                int status = st.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                int plug = st.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
                if (status != -1) {
                    s.chargingKnown = true;
                    s.charging = status == BatteryManager.BATTERY_STATUS_CHARGING;
                }
                s.plugged = plug != 0;
            }
        } catch (Throwable ignored) { }

        String cmd = "export PATH=/system/bin:/system_ext/bin:$PATH; "
                + "echo @@D; dumpsys zuibattery 2>/dev/null | grep -E 'AC powered|USB powered|status:|Battery bypass status'; "
                + "echo @@U; cat /sys/class/power_supply/usb/online /sys/class/power_supply/usb/voltage_now /sys/class/power_supply/usb/current_now 2>/dev/null; "
                + "echo @@B; cat /sys/class/power_supply/battery/current_now /sys/class/power_supply/battery/voltage_now 2>/dev/null";
        RootExec.Result r = RootExec.run(cmd, 4500);
        String out = r.out == null ? "" : r.out;
        if (!r.ok || !out.contains("@@U") || !out.contains("@@B") || out.startsWith("SU_UNAVAILABLE")) {
            return s;
        }
        s.rootOk = true;
        String dSec = section(out, "@@D", "@@U");
        String uSec = section(out, "@@U", "@@B");
        String bSec = section(out, "@@B", null);

        boolean dumpPlugKnown = false, acP = false, usbP = false;
        for (String raw : dSec.split("\n")) {
            String l = raw.trim();
            if (l.startsWith("AC powered:")) {
                acP = l.toLowerCase(Locale.US).endsWith("true");
                dumpPlugKnown = true;
            } else if (l.startsWith("USB powered:")) {
                usbP = l.toLowerCase(Locale.US).endsWith("true");
                dumpPlugKnown = true;
            } else if (l.startsWith("status:")) {
                try {
                    s.charging = Integer.parseInt(l.substring(7).trim()) == 2;
                    s.chargingKnown = true;
                } catch (Throwable ignored) { }
            } else if (l.startsWith("Battery bypass status:")) {
                String v = l.substring("Battery bypass status:".length()).trim().toLowerCase(Locale.US);
                if (v.startsWith("true") || v.startsWith("false")) {
                    s.bypass = v.startsWith("true");
                    s.bypassKnown = true;
                }
            }
        }
        // dumpsys 的框架电源上报优先于 sysfs usb/online（拔电后 sysfs 可能有滞后残留）
        if (dumpPlugKnown) s.plugged = acP || usbP;

        String[] uv = nonEmptyLines(uSec);
        if (uv.length >= 3) {
            try {
                long on = Long.parseLong(uv[0]);
                double v = Double.parseDouble(uv[1]), i = Double.parseDouble(uv[2]);
                if (on == 1L && v > 1000000d) {
                    if (!dumpPlugKnown) s.plugged = true;
                    if (s.plugged) s.inputW = (float) (v * Math.abs(i) / 1e12d);
                }
            } catch (Throwable ignored) { }
        }
        String[] bv = nonEmptyLines(bSec);
        if (bv.length >= 2) {
            try {
                double i = Double.parseDouble(bv[0]), v = Double.parseDouble(bv[1]);
                if (v > 1000000d) s.batteryW = (float) (Math.abs(i) * v / 1e12d);
            } catch (Throwable ignored) { }
        }
        return s;
    }

    /** 调 root 辅助进程执行 PowerOps（阻塞，后台线程调用）。 */
    private static String runHelper(Context ctx, String args) {
        String cmd = "export PATH=/system/bin:$PATH; CLASSPATH='" + DaemonController.apkPath(ctx)
                + "' /system/bin/app_process /system/bin com.y700.pilot.PowerOps " + args;
        RootExec.Result r = RootExec.run(cmd, 9000);
        return r.out == null ? "" : r.out;
    }

    /** 切换旁路充电（仅发写请求，最终状态由 read() 反显校验）。 */
    static boolean setBypass(Context ctx, boolean on) {
        String out = runHelper(ctx, "bypass " + (on ? "1" : "0"));
        return out.contains("BYPASS_SET=true");
    }

    /** 一次性触发联想系统息屏挂机（内屏面板熄灭，系统保持唤醒）。 */
    static boolean triggerHangup(Context ctx) {
        String out = runHelper(ctx, "hangup");
        return out.contains("HANGUP_OK=true");
    }

    private static String[] nonEmptyLines(String s) {
        if (s == null) return new String[0];
        ArrayList<String> list = new ArrayList<>();
        for (String raw : s.split("\n")) {
            String t = raw.trim();
            if (!t.isEmpty()) list.add(t);
        }
        return list.toArray(new String[0]);
    }

    private static String section(String out, String startMarker, String endMarker) {
        int i = out.indexOf(startMarker);
        if (i < 0) return "";
        int start = i + startMarker.length();
        int end = out.length();
        if (endMarker != null) {
            int j = out.indexOf(endMarker, start);
            if (j >= 0) end = j;
        }
        return out.substring(start, end);
    }
}
