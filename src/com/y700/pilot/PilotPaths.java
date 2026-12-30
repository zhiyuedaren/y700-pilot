package com.y700.pilot;

import java.io.File;

/**
 * Pilot 进程间共享的路径与文件协议常量（App 与 root 守护共用同一份字节码）。
 *
 * 数据流严格单向：
 *   App  -> files/config.properties       （App 写、守护只读）
 *   App  -> files/modes/<pkg>             （App 与守护各自原子写单文件，不共享大文件）
 *   守护 -> files/daemon_status.properties（守护写、App 只读）
 */
final class PilotPaths {
    private PilotPaths() {}

    static final String PKG = "com.y700.pilot";
    static final String DAEMON_CLASS = "com.y700.pilot.PilotDaemon";

    /** App 私有 files 目录（单用户 /data/user/0 路径，root 守护可直接读写）。 */
    static final String APP_FILES_DIR = "/data/user/0/com.y700.pilot/files";

    static final File CONFIG_FILE = new File(APP_FILES_DIR, "config.properties");
    static final File MODES_DIR = new File(APP_FILES_DIR, "modes");
    static final File STATUS_FILE = new File(APP_FILES_DIR, "daemon_status.properties");

    /** /data/local/tmp 下的单实例锁、pid、stamp 与守护日志。 */
    static final String TMP_DIR = "/data/local/tmp";
    static final File LOCK_DIR = new File(TMP_DIR, ".y700_pilot.lock");
    static final File PID_FILE = new File(TMP_DIR, ".y700_pilot.pid");
    static final File STAMP_FILE = new File(TMP_DIR, ".y700_pilot.stamp");
    static final String LOG_FILE = TMP_DIR + "/y700_pilot.log";

    static void ensureAppDirs() {
        try {
            File files = new File(APP_FILES_DIR);
            if (!files.exists()) files.mkdirs();
            if (!MODES_DIR.exists()) MODES_DIR.mkdirs();
            // 守护以 root 首次创建时，把属主归还给 App，保证 App 后续可正常读取/删除
            try {
                long uid = android.system.Os.stat("/data/user/0/" + PKG).st_uid;
                android.system.Os.chown(files.getAbsolutePath(), (int) uid, (int) uid);
                android.system.Os.chown(MODES_DIR.getAbsolutePath(), (int) uid, (int) uid);
            } catch (Throwable ignored) { }
        } catch (Throwable ignored) { }
    }
}