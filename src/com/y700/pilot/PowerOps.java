package com.y700.pilot;

import java.lang.reflect.Method;

/**
 * root app_process 单次执行的小工具（由 App 通过 `su 0 -c "CLASSPATH=<apk> app_process ... PowerOps <cmd>"` 拉起，执行完即退）：
 *   hangup          → 调联想厂商 IWindowManager.enableShortPressOnPowerBehaviorToToggleScreenOnOff(true, true)
 *                     一键触发系统「息屏挂机」：仅关闭内置屏面板，系统保持唤醒、任务继续运行（只触发，不维护/反显状态）
 *   bypass on|off   → 调联想 ZuiBatteryManager.setBypassChargingStatus(boolean) 切换旁路充电
 *
 * 说明：两个厂商接口都是隐藏 API，普通 App 进程无权限，放进同一 APK 的 classes.dex 里由 root app_process 反射调用。
 */
public class PowerOps {
    public static void main(String[] args) {
        try {
            if (args == null || args.length == 0) {
                System.out.println("BAD_ARGS");
                return;
            }
            String cmd = args[0];
            if ("hangup".equals(cmd)) {
                boolean ok = triggerHangup();
                System.out.println("HANGUP_OK=" + ok);
            } else if ("bypass".equals(cmd)) {
                boolean on = args.length > 1 && ("1".equals(args[1]) || "on".equalsIgnoreCase(args[1])
                        || "true".equalsIgnoreCase(args[1]));
                boolean ok = setBypass(on);
                System.out.println("BYPASS_SET=" + ok);
            } else {
                System.out.println("UNKNOWN_CMD " + cmd);
            }
        } catch (Throwable t) {
            System.out.println("ERR " + t);
        }
    }

    /** 厂商 WMS 入口：enable=true 接管短按电源策略 108（面板切换而非睡眠），screenBeginningOff=true 立即灭内屏面板。 */
    private static boolean triggerHangup() {
        return setHangup(true, true);
    }

    private static boolean setHangup(boolean enable, boolean screenBeginningOff) {
        try {
            Class<?> smCls = Class.forName("android.os.ServiceManager");
            Object binder = smCls.getDeclaredMethod("getService", String.class).invoke(null, "window");
            if (binder == null) {
                System.out.println("HANGUP_ERR window service null");
                return false;
            }
            Class<?> ibinderCls = Class.forName("android.os.IBinder");
            Class<?> stub = Class.forName("android.view.IWindowManager$Stub");
            Object proxy = stub.getDeclaredMethod("asInterface", ibinderCls).invoke(null, binder);
            if (proxy == null) {
                System.out.println("HANGUP_ERR proxy null");
                return false;
            }
            Method m = proxy.getClass().getMethod(
                    "enableShortPressOnPowerBehaviorToToggleScreenOnOff", boolean.class, boolean.class);
            Object ret = m.invoke(proxy, enable, screenBeginningOff);
            System.out.println("HANGUP_CALLED enable=" + enable + " off=" + screenBeginningOff + " ret=" + ret);
            return true;
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            System.out.println("HANGUP_ERR " + cause);
            return false;
        }
    }

    /** 联想电池服务旁路开关（与系统游戏助手同接口）。 */
    private static boolean setBypass(boolean on) {
        try {
            Class<?> c = Class.forName("android.hardware.battery.ZuiBatteryManager");
            Object svc = c.getMethod("getService").invoke(null);
            if (svc == null) {
                System.out.println("BYPASS_ERR service null");
                return false;
            }
            Object r = c.getMethod("setBypassChargingStatus", boolean.class).invoke(svc, on);
            return Boolean.TRUE.equals(r);
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            System.out.println("BYPASS_ERR " + cause);
            return false;
        }
    }
}
