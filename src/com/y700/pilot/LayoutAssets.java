package com.y700.pilot;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 预渲染文本贴图（PNG）加载器。
 *
 * 裸 app_process 无字体初始化，OverlayController / PointerEngine 都严禁 drawText/Typeface；
 * 布局盘的标题、格子名、按键提示与 toast 文案由 tools/gen_layout_assets.py 在开发期渲染成 PNG，
 * 打进 APK 的 assets/layout/，运行时只用 Canvas.drawBitmap 绘制。
 */
final class LayoutAssets {
    private static final String PREFIX = "assets/layout/";
    private static volatile String apkPath = "";
    private static final Map<String, Bitmap> cache = new HashMap<>();
    private static volatile boolean loadAttempted = false;

    private LayoutAssets() {}

    static void setApkPath(String path) {
        if (path != null && !path.isEmpty()) apkPath = path;
    }

    /** 返回可绘制贴图；name 可带或不带 .png 后缀。缺失时返回 null，调用方跳过文字但仍用几何图形绘制界面。 */
    static Bitmap get(String name) {
        if (name == null) return null;
        String key = name.endsWith(".png") ? name : name + ".png";
        Bitmap b = cache.get(key);
        if (b != null) return b;
        ensureLoaded();
        synchronized (LayoutAssets.class) {
            return cache.get(key);
        }
    }

    private static String resolveApkPath() {
        String p = apkPath;
        if (p != null && !p.isEmpty() && new File(p).isFile()) return p;
        try {
            String cp = System.getenv("CLASSPATH");
            if (cp != null) {
                for (String part : cp.split(File.pathSeparator)) {
                    String s = part.trim();
                    if (s.endsWith(".apk") && new File(s).isFile()) return s;
                }
            }
        } catch (Throwable ignored) { }
        try {
            java.security.CodeSource cs = LayoutAssets.class.getProtectionDomain().getCodeSource();
            if (cs != null && cs.getLocation() != null) {
                String s = new File(cs.getLocation().toURI()).getAbsolutePath();
                if (s.endsWith(".apk") && new File(s).isFile()) return s;
            }
        } catch (Throwable ignored) { }
        return "";
    }

    private static void ensureLoaded() {
        if (loadAttempted) return;
        synchronized (LayoutAssets.class) {
            if (loadAttempted) return;
            loadAttempted = true;
            String path = resolveApkPath();
            if (path.isEmpty()) {
                PilotDaemon.log("layout assets: apk path unavailable, text labels fallback to icons");
                return;
            }
            int ok = 0;
            try (ZipFile zip = new ZipFile(path)) {
                java.util.Enumeration<? extends ZipEntry> en = zip.entries();
                while (en.hasMoreElements()) {
                    ZipEntry e = en.nextElement();
                    // Windows 版 aapt2 打包 assets 时 zip 条目名可能带反斜杠（assets\layout\xxx.png），统一归一化
                    String n = e.getName().replace('\\', '/');
                    if (!n.startsWith(PREFIX) || !n.endsWith(".png")) continue;
                    try (InputStream in = zip.getInputStream(e)) {
                        ByteArrayOutputStream bos = new ByteArrayOutputStream();
                        byte[] buf = new byte[4096];
                        int r;
                        while ((r = in.read(buf)) > 0) bos.write(buf, 0, r);
                        byte[] data = bos.toByteArray();
                        Bitmap b = BitmapFactory.decodeByteArray(data, 0, data.length);
                        if (b != null) {
                            String key = n.substring(PREFIX.length());
                            cache.put(key, b);
                            ok++;
                        }
                    } catch (Throwable t) {
                        PilotDaemon.log("layout asset decode fail " + n + ": " + t);
                    }
                }
            } catch (Throwable t) {
                PilotDaemon.log("layout assets load fail: " + t);
            }
            PilotDaemon.log("layout assets loaded=" + ok + " from " + path);
        }
    }
}
