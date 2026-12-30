package com.y700.pilot;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/** 跨进程配置/状态文件的原子读写工具：同目录 .tmp -> fsync -> rename 覆盖。 */
final class AtomicFiles {
    private AtomicFiles() {}

    static String readText(File f, int maxBytes) {
        if (f == null || !f.exists()) return null;
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n, total = 0;
            while ((n = in.read(buf)) > 0) {
                if (total + n > maxBytes) n = maxBytes - total;
                if (n <= 0) break;
                bo.write(buf, 0, n);
                total += n;
                if (total >= maxBytes) break;
            }
            return new String(bo.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
        }
    }

    static boolean writeTextAtomic(File target, String content) {
        if (target == null) return false;
        File dir = target.getParentFile();
        if (dir != null && !dir.exists()) {
            try { dir.mkdirs(); } catch (Throwable ignored) { }
        }
        // 临时文件名带 pid，避免 App 与守护并发写同一目标时互相踩 .tmp
        File tmp = new File(dir, target.getName() + "." + android.os.Process.myPid() + ".tmp");
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(tmp, false);
            fos.write(content.getBytes(StandardCharsets.UTF_8));
            fos.flush();
            try { fos.getFD().sync(); } catch (Throwable ignored) { }
            fos.close();
            fos = null;
            if (!tmp.renameTo(target)) {
                // 极少数文件系统不支持覆盖式 rename：退化为直接重写目标（仍先删临时文件）
                tmp.delete();
                FileOutputStream fo2 = new FileOutputStream(target, false);
                fo2.write(content.getBytes(StandardCharsets.UTF_8));
                fo2.flush();
                try { fo2.getFD().sync(); } catch (Throwable ignored) { }
                fo2.close();
            }
            try { android.system.Os.chmod(target.getAbsolutePath(), 0644); } catch (Throwable ignored) { }
            try {
                if (dir != null) {
                    long uid = android.system.Os.stat(dir.getAbsolutePath()).st_uid;
                    android.system.Os.chown(target.getAbsolutePath(), (int) uid, (int) uid);
                }
            } catch (Throwable ignored) { }
            return true;
        } catch (Throwable t) {
            try { if (fos != null) fos.close(); } catch (Throwable ignored) { }
            try { tmp.delete(); } catch (Throwable ignored) { }
            return false;
        }
    }
}