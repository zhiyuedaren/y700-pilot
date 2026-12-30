package com.y700.pilot;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * y700-pilot 第一版极简 App 的自绘控件与工具集（白蓝风格，主色 #2B6BFF）。
 * 所有图形/图标均用 Path / 几何形状绘制，不依赖位图资源。
 */
final class Widgets {
    static final int BLUE = 0xFF2B6BFF;
    static final int BLUE_DEEP = 0xFF1A47B8;
    static final int BLUE_SOFT = 0xFFEEF4FF;
    static final int BLUE_LINE = 0xFFC9DAFF;
    static final int INK = 0xFF16233B;
    static final int SUB = 0xFF5A6B87;
    static final int MUTED = 0xFF8593A9;
    static final int LINE = 0xFFE4EAF4;
    static final int BG = 0xFFF3F6FB;
    static final int CARD = 0xFFFFFFFF;
    static final int GREEN = 0xFF0D9488;
    static final int GREEN_BG = 0xFFECFDF9;
    static final int AMBER = 0xFFB45309;
    static final int AMBER_BG = 0xFFFEF3C7;
    static final int RED = 0xFFDC2626;

    private Widgets() {}

    static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    static int sp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().scaledDensity);
    }

    static Typeface tf(boolean bold) {
        return bold ? Typeface.create("sans-serif", Typeface.BOLD) : Typeface.create("sans-serif", Typeface.NORMAL);
    }

    static GradientDrawable solid(Context c, int fill, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setCornerRadius(dp(c, radiusDp));
        g.setColor(fill);
        return g;
    }

    static GradientDrawable stroked(Context c, int fill, int stroke, float strokeDp, float radiusDp) {
        GradientDrawable g = solid(c, fill, radiusDp);
        g.setStroke(Math.max(1, dp(c, strokeDp)), stroke);
        return g;
    }

    static GradientDrawable dashed(Context c, int fill, int stroke, float strokeDp, float radiusDp) {
        GradientDrawable g = stroked(c, fill, stroke, strokeDp, radiusDp);
        g.setStroke(Math.max(1, dp(c, strokeDp)), stroke, dp(c, 5), dp(c, 4));
        return g;
    }

    static GradientDrawable gradient(Context c, int start, int end, float radiusDp, int strokeColor, float strokeDp) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{start, end});
        g.setShape(GradientDrawable.RECTANGLE);
        g.setCornerRadius(dp(c, radiusDp));
        if (strokeDp > 0f) g.setStroke(Math.max(1, dp(c, strokeDp)), strokeColor);
        return g;
    }

    static TextView text(Context c, String s, float sizeSp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        t.setTextColor(color);
        t.setTypeface(tf(bold));
        t.setIncludeFontPadding(false);
        t.setLineSpacing(0f, 1.25f);
        return t;
    }

    static LinearLayout.LayoutParams lp(int w, int h) {
        return new LinearLayout.LayoutParams(w, h);
    }

    static LinearLayout.LayoutParams lp(int w, int h, float weight) {
        return new LinearLayout.LayoutParams(w, h, weight);
    }

    /** 顶部白蓝 Logo：蓝色渐变圆角方块 + 白色遥控器 + 箭头。 */
    static final class LogoView extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float dp13;

        LogoView(Context c) {
            super(c);
            dp13 = dp(c, 14);
            setLayerType(LAYER_TYPE_SOFTWARE, null);
        }

        @Override protected void onDraw(Canvas canvas) {
            int w = getWidth(), h = getHeight();
            float r = dp13;
            p.setStyle(Paint.Style.FILL);
            p.setShader(new LinearGradient(0, 0, w, h, 0xFF2B6BFF, 0xFF4E86FF, Shader.TileMode.CLAMP));
            p.setShadowLayer(dp(getContext(), 5), 0, dp(getContext(), 3), 0x402B6BFF);
            canvas.drawRoundRect(new RectF(0, 0, w, h), r, r, p);
            p.clearShadowLayer();
            p.setShader(null);

            float s = w / 48f;
            canvas.save();
            canvas.scale(s, s);
            p.setStyle(Paint.Style.STROKE);
            p.setColor(Color.WHITE);
            p.setStrokeWidth(3f);
            p.setStrokeJoin(Paint.Join.ROUND);
            p.setStrokeCap(Paint.Cap.ROUND);
            canvas.save();
            canvas.rotate(-10f, 22f, 24f);
            canvas.drawRoundRect(new RectF(15f, 9f, 33f, 39f), 5.5f, 5.5f, p);
            canvas.restore();
            p.setStyle(Paint.Style.FILL);
            canvas.drawCircle(21f, 19f, 3.2f, p);
            Path arrow = new Path();
            arrow.moveTo(29f, 23f);
            arrow.lineTo(29f, 38f);
            arrow.lineTo(33f, 34.5f);
            arrow.lineTo(36f, 40f);
            arrow.lineTo(38.8f, 38.6f);
            arrow.lineTo(35.8f, 33.2f);
            arrow.lineTo(41f, 33f);
            arrow.close();
            canvas.drawPath(arrow, p);
            canvas.restore();
        }
    }

    /** 模式角标图标预览（与守护右上角角标同一几何形状）：原生遥控 / 模拟鼠标组合图标。 */
    static final class BadgeIconView extends View {
        private final boolean pointer;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        BadgeIconView(Context c, boolean pointer) {
            super(c);
            this.pointer = pointer;
        }

        @Override protected void onDraw(Canvas canvas) {
            float size = Math.min(getWidth(), getHeight());
            float s = size / 48f;
            canvas.save();
            canvas.scale(s, s);
            p.setStyle(Paint.Style.FILL);
            p.setColor(BLUE);
            canvas.drawCircle(24f, 24f, 23f, p);

            if (!pointer) {
                p.setStyle(Paint.Style.STROKE);
                p.setColor(Color.WHITE);
                p.setStrokeWidth(2.6f);
                p.setStrokeJoin(Paint.Join.ROUND);
                p.setStrokeCap(Paint.Cap.ROUND);
                canvas.drawRoundRect(new RectF(16f, 9f, 32f, 39f), 5f, 5f, p);
                p.setStrokeWidth(2.4f);
                canvas.drawCircle(24f, 19f, 3.6f, p);
                p.setStyle(Paint.Style.FILL);
                canvas.drawCircle(24f, 19f, 1.2f, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(2.4f);
                canvas.drawLine(20f, 29f, 28f, 29f, p);
                canvas.drawLine(20f, 33f, 26f, 33f, p);
            } else {
                canvas.save();
                canvas.rotate(-12f, 19f, 22f);
                p.setStyle(Paint.Style.FILL);
                p.setColor(Color.WHITE);
                canvas.drawRoundRect(new RectF(12f, 10f, 25f, 32f), 3.5f, 3.5f, p);
                p.setStyle(Paint.Style.STROKE);
                p.setColor(BLUE);
                p.setStrokeWidth(1.8f);
                canvas.drawCircle(18.5f, 17f, 3f, p);
                p.setStrokeWidth(1.6f);
                p.setStrokeCap(Paint.Cap.ROUND);
                canvas.drawLine(15.5f, 24f, 21.5f, 24f, p);
                canvas.drawLine(15.5f, 27.5f, 21.5f, 27.5f, p);
                canvas.restore();

                Path arrow = new Path();
                arrow.moveTo(26f, 20f);
                arrow.lineTo(26f, 36f);
                arrow.lineTo(30.5f, 32.2f);
                arrow.lineTo(34f, 38.5f);
                arrow.lineTo(37f, 37f);
                arrow.lineTo(33.6f, 30.8f);
                arrow.lineTo(39.5f, 30.8f);
                arrow.close();
                p.setColor(BLUE);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(4.6f);
                p.setStrokeJoin(Paint.Join.ROUND);
                canvas.drawPath(arrow, p);
                p.setColor(Color.WHITE);
                p.setStyle(Paint.Style.FILL);
                canvas.drawPath(arrow, p);
            }
            canvas.restore();
        }
    }

    /** 顶部状态胶囊（外屏 / Root）：圆点 + 文案 + 圆角填充 + 描边。 */
    static final class PillView extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final boolean showDot;
        private final float textSp, padH, padV;
        private String label = "";
        private int dotColor = 0xFF94A3B8;
        private int bgColor = 0xFFF1F5F9;
        private int borderColor = 0xFFE2E8F0;
        private int textColor = 0xFF64748B;

        PillView(Context c, boolean showDot, float textSp, float padH, float padV) {
            super(c);
            this.showDot = showDot;
            this.textSp = textSp;
            this.padH = padH;
            this.padV = padV;
        }

        void setPill(String text, int dot, int bg, int border, int fg) {
            String t = text == null ? "" : text;
            if (t.equals(this.label) && dot == this.dotColor && bg == this.bgColor
                    && border == this.borderColor && fg == this.textColor) return;
            this.label = t;
            this.dotColor = dot;
            this.bgColor = bg;
            this.borderColor = border;
            this.textColor = fg;
            requestLayout();
            invalidate();
        }

        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            p.setTextSize(sp(getContext(), textSp));
            p.setTypeface(tf(true));
            Paint.FontMetrics fm = p.getFontMetrics();
            float th = fm.descent - fm.ascent;
            float tw = p.measureText(label);
            int dot = showDot ? dp(getContext(), 8) + dp(getContext(), 7) : 0;
            int w = (int) Math.ceil(tw + dot + dp(getContext(), padH) * 2f);
            int h = (int) Math.ceil(th + dp(getContext(), padV) * 2f);
            setMeasuredDimension(resolveSize(Math.max(w, dp(getContext(), 40)), widthMeasureSpec),
                    resolveSize(Math.max(h, dp(getContext(), 28)), heightMeasureSpec));
        }

        @Override protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            p.setShader(null);
            p.setStyle(Paint.Style.FILL);
            p.setColor(bgColor);
            canvas.drawRoundRect(new RectF(0, 0, w, h), h / 2f, h / 2f, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(dp(getContext(), 1));
            p.setColor(borderColor);
            canvas.drawRoundRect(new RectF(0.5f, 0.5f, w - 0.5f, h - 0.5f), h / 2f, h / 2f, p);

            p.setStyle(Paint.Style.FILL);
            p.setTypeface(tf(true));
            p.setTextSize(sp(getContext(), textSp));
            Paint.FontMetrics fm = p.getFontMetrics();
            float baseline = h / 2f - (fm.ascent + fm.descent) / 2f;
            float x = dp(getContext(), padH);
            if (showDot) {
                float r = dp(getContext(), 4);
                p.setColor(dotColor);
                canvas.drawCircle(x + r, h / 2f, r, p);
                x += r * 2f + dp(getContext(), 7);
            }
            p.setColor(textColor);
            canvas.drawText(label, x, baseline, p);
        }
    }

    /** 开关（总开关 / 旁路充电开关）：蓝底白钮，获焦时画蓝色焦点框；禁用态灰轨道浅钮。 */
    static final class SwitchView extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean checked;
        private boolean enabled = true;
        private final int wDp, hDp;

        SwitchView(Context c, boolean portrait) {
            this(c, portrait ? 124 : 118, portrait ? 70 : 66);
        }

        SwitchView(Context c, int wDp, int hDp) {
            super(c);
            this.wDp = wDp;
            this.hDp = hDp;
            setClickable(true);
            setFocusable(true);
            setDefaultFocusHighlightEnabled(false);
            setLayerType(LAYER_TYPE_SOFTWARE, null);
        }

        void setChecked(boolean b) {
            if (checked != b) {
                checked = b;
                invalidate();
            }
        }

        boolean isChecked() {
            return checked;
        }

        @Override public void setEnabled(boolean e) {
            if (enabled != e) {
                enabled = e;
                setFocusable(e);
                if (!e && isFocused()) clearFocus();
                invalidate();
            }
        }

        @Override public boolean isEnabled() {
            return enabled;
        }

        @Override public boolean performClick() {
            if (!enabled) return false;
            return super.performClick();
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            return enabled && super.onTouchEvent(e);
        }

        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            // 四周预留 5dp 留给焦点环，使焦点环完整包住开关轨道而不贴边裁切
            int ringPad = Math.round(dp(getContext(), 5) * 2f);
            setMeasuredDimension(resolveSize(dp(getContext(), wDp) + ringPad, widthMeasureSpec),
                    resolveSize(dp(getContext(), hDp) + ringPad, heightMeasureSpec));
        }

        @Override protected void onFocusChanged(boolean gainFocus, int direction, android.graphics.Rect previouslyFocusedRect) {
            super.onFocusChanged(gainFocus, direction, previouslyFocusedRect);
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            float ringPad = dp(getContext(), 5);
            float pad = dp(getContext(), 6);
            RectF track = new RectF(ringPad, ringPad, w - ringPad, h - ringPad);
            float r = track.height() / 2f;
            p.setShader(null);
            p.setStyle(Paint.Style.FILL);
            p.setColor(!enabled ? 0xFFE8EDF5 : (checked ? BLUE : 0xFFCBD5E1));
            canvas.drawRoundRect(track, r, r, p);

            float kr = track.height() / 2f - pad;
            float kx = checked ? track.right - pad - kr : track.left + pad + kr;
            float ky = track.centerY();
            p.setColor(enabled ? Color.WHITE : 0xFFF8FAFC);
            if (enabled) {
                p.setShadowLayer(dp(getContext(), 5), 0, dp(getContext(), 2), 0x380F172A);
                canvas.drawCircle(kx, ky, kr, p);
                p.clearShadowLayer();
            } else {
                p.clearShadowLayer();
                canvas.drawCircle(kx, ky, kr, p);
            }

            if (isFocused() && enabled) {
                // 与外轨同心、完整可见的蓝色胶囊焦点环（中间留白，不与蓝色轨道糊在一起）
                p.setStyle(Paint.Style.STROKE);
                float sw = dp(getContext(), 2.6f);
                p.setStrokeWidth(sw);
                p.setColor(BLUE);
                float half = sw / 2f;
                canvas.drawRoundRect(new RectF(half, half, w - half, h - half), (h - sw) / 2f, (h - sw) / 2f, p);
            }
        }
    }

    /** 卡片内小按钮（重启守护 / 重新拉起）：白底蓝边蓝字，获焦蓝框，禁用灰字灰边。 */
    static final class ActionButton extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float textSp, padH, padV;
        private String label = "";
        private boolean enabled = true;

        ActionButton(Context c, String text, float textSp, float padH, float padV) {
            super(c);
            this.label = text;
            this.textSp = textSp;
            this.padH = padH;
            this.padV = padV;
            setClickable(true);
            setFocusable(true);
            setDefaultFocusHighlightEnabled(false);
        }

        void setLabel(String s) {
            if (!label.equals(s)) {
                label = s;
                requestLayout();
                invalidate();
            }
        }

        @Override public void setEnabled(boolean e) {
            if (enabled != e) {
                enabled = e;
                invalidate();
            }
        }

        @Override public boolean isEnabled() {
            return enabled;
        }

        @Override public boolean performClick() {
            if (!enabled) return false;
            return super.performClick();
        }

        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            p.setTextSize(sp(getContext(), textSp));
            p.setTypeface(tf(true));
            float tw = p.measureText(label);
            Paint.FontMetrics fm = p.getFontMetrics();
            float th = fm.descent - fm.ascent;
            int w = (int) Math.ceil(tw + dp(getContext(), padH) * 2f);
            int h = (int) Math.ceil(th + dp(getContext(), padV) * 2f);
            int minTouch = dp(getContext(), 48);
            setMeasuredDimension(resolveSize(Math.max(w, dp(getContext(), 88)), widthMeasureSpec),
                    resolveSize(Math.max(h, minTouch), heightMeasureSpec));
        }

        @Override protected void onFocusChanged(boolean gainFocus, int direction, android.graphics.Rect previouslyFocusedRect) {
            super.onFocusChanged(gainFocus, direction, previouslyFocusedRect);
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            float r = dp(getContext(), 11);
            p.setShader(null);
            p.setStyle(Paint.Style.FILL);
            p.setColor(isFocused() && enabled ? BLUE_SOFT : Color.WHITE);
            canvas.drawRoundRect(new RectF(0, 0, w, h), r, r, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(dp(getContext(), isFocused() && enabled ? 2.4f : 1.5f));
            p.setColor(!enabled ? 0xFFE2E8F0 : (isFocused() ? BLUE : BLUE_LINE));
            canvas.drawRoundRect(new RectF(dp(getContext(), 1), dp(getContext(), 1), w - dp(getContext(), 1), h - dp(getContext(), 1)), r, r, p);

            p.setStyle(Paint.Style.FILL);
            p.setTypeface(tf(true));
            p.setTextSize(sp(getContext(), textSp));
            p.setColor(!enabled ? 0xFF94A3B8 : BLUE);
            Paint.FontMetrics fm = p.getFontMetrics();
            float baseline = h / 2f - (fm.ascent + fm.descent) / 2f;
            float tx = (w - p.measureText(label)) / 2f;
            canvas.drawText(label, tx, baseline, p);
        }
    }

    /** 主操作按钮（触发息屏挂机）：蓝色渐变胶囊 + 白色月牙图标 + 文字，获焦蓝色焦点环，禁用灰底灰字。 */
    static final class PrimaryButton extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float textSp, padH, padV, radiusDp;
        private final int iconDp;
        private String label = "";
        private boolean enabled = true;

        PrimaryButton(Context c, String text, float textSp, float padH, float padV, float radiusDp) {
            super(c);
            this.label = text;
            this.textSp = textSp;
            this.padH = padH;
            this.padV = padV;
            this.radiusDp = radiusDp;
            this.iconDp = textSp >= 16f ? 20 : 17;
            setClickable(true);
            setFocusable(true);
            setDefaultFocusHighlightEnabled(false);
            setLayerType(LAYER_TYPE_SOFTWARE, null);
        }

        void setLabel(String s) {
            if (!label.equals(s)) {
                label = s;
                requestLayout();
                invalidate();
            }
        }

        @Override public void setEnabled(boolean e) {
            if (enabled != e) {
                enabled = e;
                setFocusable(e);
                if (!e && isFocused()) clearFocus();
                invalidate();
            }
        }

        @Override public boolean isEnabled() {
            return enabled;
        }

        @Override public boolean performClick() {
            if (!enabled) return false;
            return super.performClick();
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            return enabled && super.onTouchEvent(e);
        }

        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            p.setTextSize(sp(getContext(), textSp));
            p.setTypeface(tf(true));
            float tw = p.measureText(label);
            Paint.FontMetrics fm = p.getFontMetrics();
            float th = fm.descent - fm.ascent;
            float ringPad = dp(getContext(), 4);
            float icon = dp(getContext(), iconDp);
            float gap = dp(getContext(), 7);
            int w = (int) Math.ceil(tw + icon + gap + dp(getContext(), padH) * 2f + ringPad * 2f);
            int h = (int) Math.ceil(Math.max(dp(getContext(), 44), th + dp(getContext(), padV) * 2f) + ringPad * 2f);
            setMeasuredDimension(resolveSize(w, widthMeasureSpec),
                    resolveSize(Math.max(h, dp(getContext(), 48)), heightMeasureSpec));
        }

        @Override protected void onFocusChanged(boolean gainFocus, int direction, android.graphics.Rect previouslyFocusedRect) {
            super.onFocusChanged(gainFocus, direction, previouslyFocusedRect);
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            float ringPad = dp(getContext(), 4);
            RectF track = new RectF(ringPad, ringPad, w - ringPad, h - ringPad);
            float r = dp(getContext(), radiusDp);
            p.setShader(null);
            p.setStyle(Paint.Style.FILL);
            p.clearShadowLayer();
            if (enabled) {
                p.setShader(new LinearGradient(track.left, track.top, track.right, track.bottom,
                        0xFF2B6BFF, 0xFF4E86FF, Shader.TileMode.CLAMP));
                p.setShadowLayer(dp(getContext(), 6), 0, dp(getContext(), 3), 0x3D2B6BFF);
                canvas.drawRoundRect(track, r, r, p);
                p.clearShadowLayer();
                p.setShader(null);
            } else {
                p.setColor(0xFFE2E8F0);
                canvas.drawRoundRect(track, r, r, p);
            }

            p.setTypeface(tf(true));
            p.setTextSize(sp(getContext(), textSp));
            Paint.FontMetrics fm = p.getFontMetrics();
            float baseline = track.centerY() - (fm.ascent + fm.descent) / 2f;
            float iconSize = dp(getContext(), iconDp);
            float gap = dp(getContext(), 7);
            float textW = p.measureText(label);
            float contentW = iconSize + gap + textW;
            float startX = track.left + (track.width() - contentW) / 2f;
            int fg = enabled ? Color.WHITE : 0xFF94A3B8;

            // 白色月牙图标（Path 两个圆差集）
            p.setStyle(Paint.Style.FILL);
            p.setColor(fg);
            float cx = startX + iconSize * 0.5f, cy = track.centerY(), mr = iconSize * 0.46f;
            Path outer = new Path();
            outer.addCircle(cx, cy, mr, Path.Direction.CW);
            Path inner = new Path();
            inner.addCircle(cx + mr * 0.42f, cy - mr * 0.30f, mr * 0.82f, Path.Direction.CW);
            Path crescent = new Path();
            crescent.op(outer, inner, Path.Op.DIFFERENCE);
            canvas.drawPath(crescent, p);

            p.setColor(fg);
            canvas.drawText(label, startX + iconSize + gap, baseline, p);

            if (isFocused() && enabled) {
                p.setStyle(Paint.Style.STROKE);
                float sw = dp(getContext(), 2.6f);
                p.setStrokeWidth(sw);
                p.setColor(BLUE);
                float half = sw / 2f;
                canvas.drawRoundRect(new RectF(half, half, w - half, h - half), r + ringPad, r + ringPad, p);
            }
        }
    }

    /** 角标透明度滑杆：20%～100%，拖动 / 触控 / D-pad 左右步进 5%。 */
    static final class SliderView extends View {
        interface Listener {
            void onOpacityChanged(float value, boolean done);
        }

        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float value = 0.9f;
        private Listener listener;
        private boolean dragging;

        SliderView(Context c) {
            super(c);
            setFocusable(true);
            setDefaultFocusHighlightEnabled(false);
            setLayerType(LAYER_TYPE_SOFTWARE, null);
        }

        void setListener(Listener l) {
            listener = l;
        }

        void setValue(float v) {
            v = clamp(v);
            if (Math.abs(v - value) > 0.0001f) {
                value = v;
                invalidate();
            }
        }

        float getValue() {
            return value;
        }

        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int w = MeasureSpec.getSize(widthMeasureSpec);
            if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) w = dp(getContext(), 300);
            setMeasuredDimension(w, resolveSize(dp(getContext(), 48), heightMeasureSpec));
        }

        @Override protected void onFocusChanged(boolean gainFocus, int direction, android.graphics.Rect previouslyFocusedRect) {
            super.onFocusChanged(gainFocus, direction, previouslyFocusedRect);
            invalidate();
        }

        @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
            if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                float step = keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ? 0.05f : -0.05f;
                value = clamp(Math.round((value + step) * 20f) / 20f);
                invalidate();
                if (listener != null) listener.onOpacityChanged(value, true);
                return true;
            }
            return super.onKeyDown(keyCode, event);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            if (!isEnabled()) return false;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    dragging = true;
                    updateFromX(e.getX());
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (dragging) updateFromX(e.getX());
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (dragging) {
                        dragging = false;
                        updateFromX(e.getX());
                        if (listener != null) listener.onOpacityChanged(value, true);
                    }
                    return true;
                default:
                    return super.onTouchEvent(e);
            }
        }

        private void updateFromX(float px) {
            float pad = thumbR() + dp(getContext(), 2);
            float trackW = Math.max(1f, getWidth() - pad * 2f);
            float pct = clamp((px - pad) / trackW);
            value = 0.2f + pct * 0.8f;
            value = Math.round(value * 100f) / 100f;
            value = clamp(value);
            invalidate();
            if (listener != null) listener.onOpacityChanged(value, false);
        }

        private float thumbR() {
            return dp(getContext(), 13);
        }

        @Override protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            float cy = h / 2f;
            float tr = thumbR();
            float pad = tr + dp(getContext(), 2);
            float trackW = w - pad * 2f;
            float th = dp(getContext(), 8);
            float pct = (value - 0.2f) / 0.8f;
            p.setShader(null);
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xFFE2E8F0);
            canvas.drawRoundRect(new RectF(pad, cy - th / 2f, w - pad, cy + th / 2f), th / 2f, th / 2f, p);
            p.setColor(BLUE);
            canvas.drawRoundRect(new RectF(pad, cy - th / 2f, pad + trackW * pct, cy + th / 2f), th / 2f, th / 2f, p);

            float tx = pad + trackW * pct;
            p.setColor(Color.WHITE);
            p.setShadowLayer(dp(getContext(), 4), 0, dp(getContext(), 2), 0x4D2B6BFF);
            canvas.drawCircle(tx, cy, tr, p);
            p.clearShadowLayer();
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(dp(getContext(), 4));
            p.setColor(BLUE);
            canvas.drawCircle(tx, cy, tr - dp(getContext(), 2), p);

            if (isFocused()) {
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(dp(getContext(), 2.4f));
                p.setColor(BLUE);
                float inset = dp(getContext(), 2);
                canvas.drawRoundRect(new RectF(inset, inset, w - inset, h - inset), dp(getContext(), 12), dp(getContext(), 12), p);
            }
        }

        private static float clamp(float v) {
            return v < 0.2f ? 0.2f : (v > 1.0f ? 1.0f : v);
        }
    }

    /** 只读灰色锁定 chip：小锁图标 + 文案。 */
    static final class ChipView extends LinearLayout {
        ChipView(Context c, String text, float textSp, float padH, float padV) {
            super(c);
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            setBackground(stroked(c, 0xFFF1F5FA, 0xFFE6EDF7, 1f, 10f));
            setPadding(dp(c, padH), dp(c, padV), dp(c, padH), dp(c, padV));
            LockView lock = new LockView(c);
            int ls = dp(c, 13);
            addView(lock, new LinearLayout.LayoutParams(ls, ls));
            TextView tv = text(c, text, textSp, 0xFF8A99B0, true);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.leftMargin = dp(c, 6);
            addView(tv, lp);
        }
    }

    static final class LockView extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        LockView(Context c) {
            super(c);
        }

        @Override protected void onDraw(Canvas canvas) {
            float s = Math.min(getWidth(), getHeight()) / 24f;
            canvas.save();
            canvas.scale(s, s);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(2.4f);
            p.setColor(0xFF8A99B0);
            p.setStrokeCap(Paint.Cap.ROUND);
            canvas.drawRoundRect(new RectF(5f, 11f, 19f, 21f), 2.5f, 2.5f, p);
            canvas.drawArc(new RectF(8f, 3f, 16f, 14f), 180f, 180f, false, p);
            canvas.drawLine(8f, 8.5f, 8f, 11f, p);
            canvas.drawLine(16f, 8.5f, 16f, 11f, p);
            canvas.restore();
        }
    }

    /** 简易流式布局：横屏 chips 自然换行；竖屏 2 列网格（最后一项占满整行）。 */
    static final class FlowLayout extends ViewGroup {
        private final int gapPx;
        private final boolean twoColumn;

        FlowLayout(Context c, int gapDp, boolean twoColumn) {
            super(c);
            this.gapPx = dp(c, gapDp);
            this.twoColumn = twoColumn;
        }

        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int width = MeasureSpec.getSize(widthMeasureSpec);
            int count = getChildCount();
            int height = 0;
            if (twoColumn && count > 0) {
                int colW = (width - gapPx) / 2;
                int rowH = 0, rowCount = 0;
                for (int i = 0; i < count; i++) {
                    View ch = getChildAt(i);
                    boolean lastFull = (i == count - 1) && (count % 2 == 1);
                    boolean hasPartner = !(i == count - 1 && count % 2 == 1);
                    if (lastFull) {
                        measureChild(ch, MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
                        if (rowCount > 0) { height += rowH + gapPx; rowH = 0; rowCount = 0; }
                        height += ch.getMeasuredHeight();
                    } else {
                        measureChild(ch, MeasureSpec.makeMeasureSpec(hasPartner ? colW : width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
                        rowCount++;
                        rowH = Math.max(rowH, ch.getMeasuredHeight());
                        if (rowCount == 2) { height += rowH; rowCount = 0; rowH = 0; if (i < count - 1) height += gapPx; }
                    }
                }
                if (rowCount > 0) height += rowH;
                setMeasuredDimension(width, height);
                return;
            }
            int x = 0, rowH = 0;
            for (int i = 0; i < count; i++) {
                View ch = getChildAt(i);
                ch.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
                int cw = ch.getMeasuredWidth();
                int chh = ch.getMeasuredHeight();
                if (x > 0 && x + cw > width) {
                    height += rowH + gapPx;
                    x = 0;
                    rowH = 0;
                }
                x += cw + gapPx;
                rowH = Math.max(rowH, chh);
            }
            height += rowH;
            setMeasuredDimension(width, height);
        }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int width = r - l;
            int count = getChildCount();
            if (twoColumn && count > 0) {
                int colW = (width - gapPx) / 2;
                int y = 0, x = 0, rowH = 0, col = 0;
                for (int i = 0; i < count; i++) {
                    View ch = getChildAt(i);
                    int cw = ch.getMeasuredWidth();
                    int chh = ch.getMeasuredHeight();
                    boolean full = cw > colW;
                    if (col == 0) {
                        x = 0; rowH = 0;
                    }
                    if (full) {
                        if (i == 0) { y = 0; } else if (rowH > 0) { y = y + rowH + gapPx; }
                        ch.layout(0, y, cw, y + chh);
                        y += chh;
                        col = 0; rowH = 0;
                    } else {
                        ch.layout(col == 0 ? 0 : colW + gapPx, y, (col == 0 ? 0 : colW + gapPx) + cw, y + chh);
                        rowH = Math.max(rowH, chh);
                        col++;
                        if (col == 2) {
                            y += rowH + gapPx;
                            col = 0; rowH = 0;
                        }
                    }
                }
                return;
            }
            int x = 0, y = 0, rowH = 0;
            for (int i = 0; i < count; i++) {
                View ch = getChildAt(i);
                int cw = ch.getMeasuredWidth();
                int chh = ch.getMeasuredHeight();
                if (x > 0 && x + cw > width) {
                    y += rowH + gapPx;
                    x = 0;
                    rowH = 0;
                }
                ch.layout(x, y, x + cw, y + chh);
                x += cw + gapPx;
                rowH = Math.max(rowH, chh);
            }
        }
    }
}