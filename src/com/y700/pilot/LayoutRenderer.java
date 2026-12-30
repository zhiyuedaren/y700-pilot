package com.y700.pilot;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.RectF;

/**
 * 外接屏窗口布局盘 / 提示条的软件画布渲染（仅几何图形 + 预渲染文字贴图，绝不 drawText / Typeface）。
 * 全部设计坐标以一个 1120×720 的蓝白面板为基准，按外接屏宽度等比缩放。
 */
final class LayoutRenderer {
    static final int ZONE_CENTER = 4;
    static final int ZONE_COUNT = 9;

    static final float DESIGN_W = 1120f;
    static final float DESIGN_H = 720f;
    static final float SHADOW_PAD = 26f;
    static final float TOAST_H = 74f;
    static final float TOAST_PAD = 20f;

    private static final int COLOR_INK = 0xFF16233B;
    private static final int COLOR_BLUE = 0xFF2B6BFF;
    private static final int COLOR_BLUE_DEEP = 0xFF1A47B8;
    private static final int COLOR_BLUE_SOFT = 0xFFEEF4FF;
    private static final int COLOR_BLUE_LINE = 0xFFC9DAFF;
    private static final int COLOR_SOFT_BG = 0xFFF7FAFF;
    private static final int COLOR_LINE = 0xFFE4EAF4;
    private static final int COLOR_SEL_BG = 0xFFE3EEFF;
    private static final int COLOR_THUMB_LINE = 0xFFB7C9E6;
    private static final int COLOR_THUMB_FILL = 0xFFDCE8FF;
    private static final int COLOR_THUMB_STROKE = 0xFF6B9CFF;
    private static final int COLOR_AMBER = 0xFFD97706;

    private LayoutRenderer() {}

    /** 面板设计宽度相对 2560×1440 外接屏约 50%，并限制上下界避免小屏过大/大屏过小。 */
    static float scaleForDisplayWidth(int dispW) {
        int pw = Math.round(dispW * 0.50f);
        if (pw < 880) pw = 880;
        if (pw > 1440) pw = 1440;
        return pw / DESIGN_W;
    }

    static int[] paletteLayerSize(int dispW) {
        float s = scaleForDisplayWidth(dispW);
        int bw = Math.round((DESIGN_W + SHADOW_PAD * 2f) * s);
        int bh = Math.round((DESIGN_H + SHADOW_PAD * 2f) * s);
        return new int[]{bw, bh, Math.round(s * 1000f)};
    }

    static String toastTextAsset(int zone) {
        if (zone < 0 || zone >= ZONE_COUNT) return "toast_fail";
        return "toast_" + zone;
    }

    static int[] toastLayerSize(int dispW, int zone) {
        float s = scaleForDisplayWidth(dispW);
        float designW = toastDesignWidth(zone);
        int bw = Math.round((designW + TOAST_PAD * 2f) * s);
        int bh = Math.round((TOAST_H + TOAST_PAD * 2f) * s);
        return new int[]{bw, bh};
    }

    private static float toastDesignWidth(int zone) {
        Bitmap b = LayoutAssets.get(toastTextAsset(zone));
        if (b == null || b.getHeight() <= 0) return 360f;
        float textW = 18f * b.getWidth() / b.getHeight();
        float w = 74f + textW + 28f;
        return Math.max(300f, Math.min(780f, w));
    }

    // ==================== 布局盘 ====================

    static void drawPalette(Canvas c, int bw, int bh, int selected, int current) {
        if (c == null) return;
        c.drawColor(0, PorterDuff.Mode.CLEAR);
        float s = bw / (DESIGN_W + SHADOW_PAD * 2f);
        c.save();
        c.translate(SHADOW_PAD * s, SHADOW_PAD * s);
        c.scale(s, s);

        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        stroke.setStyle(Paint.Style.STROKE);

        // 面板阴影（多层半透明圆角矩形近似柔和投影）
        p.setStyle(Paint.Style.FILL);
        p.setColor(0x1A0A1838);
        c.drawRoundRect(new RectF(-12f, -4f, DESIGN_W + 12f, DESIGN_H + 20f), 44f, 44f, p);
        p.setColor(0x140A1838);
        c.drawRoundRect(new RectF(-6f, 0f, DESIGN_W + 6f, DESIGN_H + 12f), 36f, 36f, p);

        // 面板底与边框
        p.setColor(Color.WHITE);
        c.drawRoundRect(new RectF(0f, 0f, DESIGN_W, DESIGN_H), 28f, 28f, p);
        stroke.setColor(COLOR_BLUE_LINE);
        stroke.setStrokeWidth(2.5f);
        c.drawRoundRect(new RectF(1.25f, 1.25f, DESIGN_W - 1.25f, DESIGN_H - 1.25f), 28f, 28f, stroke);

        drawHeader(c, p, stroke);
        drawGrid(c, p, stroke, selected, current);
        drawFooter(c, p, stroke, bw, bh);

        c.restore();
    }

    private static void drawHeader(Canvas c, Paint p, Paint stroke) {
        // 图标：蓝色圆角方块内 2×2 白色小格
        p.setStyle(Paint.Style.FILL);
        p.setColor(COLOR_BLUE);
        c.drawRoundRect(new RectF(26f, 22f, 80f, 76f), 16f, 16f, p);
        p.setColor(Color.WHITE);
        float q = 11f;
        c.drawRoundRect(new RectF(39f, 35f, 39f + q, 35f + q), 3f, 3f, p);
        c.drawRoundRect(new RectF(54f, 35f, 54f + q, 35f + q), 3f, 3f, p);
        c.drawRoundRect(new RectF(39f, 50f, 39f + q, 50f + q), 3f, 3f, p);
        c.drawRoundRect(new RectF(54f, 50f, 54f + q, 50f + q), 3f, 3f, p);

        drawAssetLeft(c, "title.png", 94f, 24f, 31f);
        drawAssetLeft(c, "subtitle.png", 95f, 62f, 14f);

        drawAssetRight(c, "chip_ext.png", DESIGN_W - 26f, 31f, 25f);
    }

    private static float cellLeft(int col) {
        float gap = 14f;
        float cellW = (DESIGN_W - 52f - gap * 2f) / 3f;
        return 26f + col * (cellW + gap);
    }

    private static float cellWidth() {
        return (DESIGN_W - 52f - 28f) / 3f;
    }

    private static float cellTop(int row) {
        float gap = 14f;
        float cellH = (538f - gap * 2f) / 3f; // gridTop=102, gridBottom=640
        return 102f + row * (cellH + gap);
    }

    private static float cellHeight() {
        return (538f - 28f) / 3f;
    }

    private static void drawGrid(Canvas c, Paint p, Paint stroke, int selected, int current) {
        float cw = cellWidth();
        float ch = cellHeight();
        for (int i = 0; i < ZONE_COUNT; i++) {
            int row = i / 3, col = i % 3;
            float l = cellLeft(col), t = cellTop(row), r = l + cw, b = t + ch;
            boolean sel = (i == selected);
            boolean cur = (i == current);

            p.setStyle(Paint.Style.FILL);
            p.setColor(sel ? COLOR_SEL_BG : COLOR_SOFT_BG);
            c.drawRoundRect(new RectF(l, t, r, b), 18f, 18f, p);

            stroke.setStyle(Paint.Style.STROKE);
            stroke.setColor(sel ? COLOR_BLUE : COLOR_LINE);
            stroke.setStrokeWidth(sel ? 3.5f : 1.5f);
            float inset = sel ? 1.75f : 0.75f;
            c.drawRoundRect(new RectF(l + inset, t + inset, r - inset, b - inset), 18f, 18f, stroke);

            drawThumb(c, p, stroke, i, l, t, cw, ch, sel);

            // 当前 / 选中角标
            if (cur) {
                drawAssetLeft(c, "pill_current.png", l + 10f, t + 8f, 19f);
            }
            if (sel) {
                Bitmap pill = LayoutAssets.get("pill_selected.png");
                float ph = 19f;
                float pw = pill != null && pill.getHeight() > 0
                        ? ph * pill.getWidth() / pill.getHeight() : 44f;
                drawAssetRight(c, "pill_selected.png", r - 10f, t + 8f, ph);
            }

            // 文字标签
            drawAssetCenter(c, "grid_" + i + ".png", l + cw / 2f, t + 98f, 20f);
            if (i == ZONE_CENTER) {
                drawAssetCenter(c, "grid_4_sub.png", l + cw / 2f, t + 124f, 11.5f);
            }
        }
    }

    private static void drawThumb(Canvas c, Paint p, Paint stroke, int zone,
                                  float cellL, float cellT, float cellW, float cellH, boolean sel) {
        float tw = 118f, th = 66f;
        float tx = cellL + (cellW - tw) / 2f;
        float ty = cellT + 23f;

        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.WHITE);
        c.drawRoundRect(new RectF(tx, ty, tx + tw, ty + th), 8f, 8f, p);
        stroke.setColor(sel ? COLOR_BLUE : COLOR_THUMB_LINE);
        stroke.setStrokeWidth(sel ? 2.6f : 2.2f);
        c.drawRoundRect(new RectF(tx, ty, tx + tw, ty + th), 8f, 8f, stroke);

        float ix = tx + 5f, iy = ty + 5f;
        float iw = tw - 10f, ih = th - 10f;
        float hw = iw / 2f, hh = ih / 2f;
        float gap = 1.5f;
        RectF inner;
        switch (zone) {
            case 0: inner = new RectF(ix, iy, ix + hw - gap, iy + hh - gap); break;
            case 1: inner = new RectF(ix, iy, ix + iw, iy + hh - gap); break;
            case 2: inner = new RectF(ix + hw + gap, iy, ix + iw, iy + hh - gap); break;
            case 3: inner = new RectF(ix, iy, ix + hw - gap, iy + ih); break;
            case ZONE_CENTER: inner = new RectF(ix, iy, ix + iw, iy + ih); break;
            case 5: inner = new RectF(ix + hw + gap, iy, ix + iw, iy + ih); break;
            case 6: inner = new RectF(ix, iy + hh + gap, ix + hw - gap, iy + ih); break;
            case 7: inner = new RectF(ix, iy + hh + gap, ix + iw, iy + ih); break;
            default: inner = new RectF(ix + hw + gap, iy + hh + gap, ix + iw, iy + ih); break;
        }

        p.setStyle(Paint.Style.FILL);
        if (zone == ZONE_CENTER) {
            p.setColor(0xFFEAF2FF);
            c.drawRoundRect(inner, 3f, 3f, p);
            stroke.setColor(sel ? COLOR_BLUE : COLOR_THUMB_STROKE);
            stroke.setStrokeWidth(2f);
            c.drawRoundRect(inner, 3f, 3f, stroke);
            float cx = inner.centerX(), cy = inner.centerY();
            stroke.setStrokeWidth(2.6f);
            stroke.setStrokeCap(Paint.Cap.ROUND);
            c.drawLine(cx - 10f, cy, cx + 10f, cy, stroke);
            c.drawLine(cx, cy - 10f, cx, cy + 10f, stroke);
            stroke.setStrokeCap(Paint.Cap.BUTT);
        } else {
            p.setColor(sel ? 0xFFBBD3FF : COLOR_THUMB_FILL);
            c.drawRoundRect(inner, 2.5f, 2.5f, p);
            stroke.setColor(sel ? COLOR_BLUE : COLOR_THUMB_STROKE);
            stroke.setStrokeWidth(2f);
            c.drawRoundRect(inner, 2.5f, 2.5f, stroke);
        }
    }

    private static void drawFooter(Canvas c, Paint p, Paint stroke, int bw, int bh) {
        stroke.setColor(COLOR_LINE);
        stroke.setStrokeWidth(1.5f);
        c.drawLine(26f, 650f, DESIGN_W - 26f, 650f, stroke);
        drawAssetLeft(c, "hint_keys.png", 26f, 667f, 16.5f);
        drawAssetRight(c, "hint_timeout.png", DESIGN_W - 26f, 669f, 13.5f);
    }

    // ==================== Toast ====================

    static void drawToast(Canvas c, int bw, int bh, int zone) {
        if (c == null) return;
        c.drawColor(0, PorterDuff.Mode.CLEAR);
        float s = bh / (TOAST_H + TOAST_PAD * 2f);
        float designW = bw / s - TOAST_PAD * 2f;
        c.save();
        c.translate(TOAST_PAD * s, TOAST_PAD * s);
        c.scale(s, s);

        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        stroke.setStyle(Paint.Style.STROKE);

        boolean ok = zone >= 0 && zone < ZONE_COUNT;
        p.setStyle(Paint.Style.FILL);
        p.setColor(0x1A0A1838);
        c.drawRoundRect(new RectF(-4f, 2f, designW + 4f, TOAST_H + 8f), 41f, 41f, p);
        p.setColor(Color.WHITE);
        c.drawRoundRect(new RectF(0f, 0f, designW, TOAST_H), 37f, 37f, p);
        stroke.setColor(ok ? COLOR_BLUE_LINE : 0xFFFDE3B5);
        stroke.setStrokeWidth(2f);
        c.drawRoundRect(new RectF(1f, 1f, designW - 1f, TOAST_H - 1f), 37f, 37f, stroke);

        // 左侧图标圆 + 对勾 / 叹号（纯几何 Path）
        float cx = 42f, cy = TOAST_H / 2f;
        p.setStyle(Paint.Style.FILL);
        p.setColor(ok ? COLOR_BLUE : COLOR_AMBER);
        c.drawCircle(cx, cy, 17f, p);
        stroke.setColor(Color.WHITE);
        stroke.setStrokeWidth(3.2f);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        if (ok) {
            Path path = new Path();
            path.moveTo(cx - 7f, cy + 0.5f);
            path.lineTo(cx - 2f, cy + 5.5f);
            path.lineTo(cx + 7.5f, cy - 5f);
            c.drawPath(path, stroke);
        } else {
            c.drawLine(cx, cy - 7f, cx, cy + 1.5f, stroke);
            c.drawPoint(cx, cy + 7.5f, stroke);
        }
        stroke.setStrokeCap(Paint.Cap.BUTT);

        drawAssetLeft(c, toastTextAsset(zone), 74f, (TOAST_H - 18f) / 2f, 18f);
        c.restore();
    }

    // ==================== 贴图工具 ====================

    private static void drawAssetLeft(Canvas c, String name, float x, float top, float height) {
        Bitmap b = LayoutAssets.get(name);
        if (b == null || b.getHeight() <= 0) return;
        float w = height * b.getWidth() / b.getHeight();
        RectF dst = new RectF(x, top, x + w, top + height);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        c.drawBitmap(b, null, dst, paint);
    }

    private static void drawAssetRight(Canvas c, String name, float right, float top, float height) {
        Bitmap b = LayoutAssets.get(name);
        if (b == null || b.getHeight() <= 0) return;
        float w = height * b.getWidth() / b.getHeight();
        drawAssetLeft(c, name, right - w, top, height);
    }

    private static void drawAssetCenter(Canvas c, String name, float cx, float top, float height) {
        Bitmap b = LayoutAssets.get(name);
        if (b == null || b.getHeight() <= 0) return;
        float w = height * b.getWidth() / b.getHeight();
        drawAssetLeft(c, name, cx - w / 2f, top, height);
    }
}
