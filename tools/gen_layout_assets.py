#!/usr/bin/env python3
"""Generate pre-rendered text sprites for the external-display layout HUD.

The daemon runs inside a bare `app_process` where drawText/Typeface is forbidden
(no font initialization; crashes Skia).  All labels are therefore rendered at
development time and drawn at runtime with Canvas.drawBitmap only.
Run from the repo root:  python tools/gen_layout_assets.py
Requires Pillow and the Microsoft YaHei fonts shipped with Windows.
"""
from pathlib import Path
from PIL import Image, ImageDraw, ImageFont

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "app" / "assets" / "layout"
OUT.mkdir(parents=True, exist_ok=True)

BOLD = r"C:\Windows\Fonts\msyhbd.ttc"
REG = r"C:\Windows\Fonts\msyh.ttc"

INK = "#16233B"
SUB = "#5A6B87"
MUTED = "#8593A9"
BLUE = "#2B6BFF"
BLUE_DEEP = "#1A47B8"
BLUE_SOFT = "#EEF4FF"
BLUE_LINE = "#C9DAFF"
GREEN = "#0D9488"
GREEN_BG = "#E4F8F1"
GREEN_LINE = "#A7E6D4"
AMBER = "#B45309"


def font(path, px):
    return ImageFont.truetype(path, px, index=0)


def save_text(name, text, px, color, bold=True, pad=6):
    f = font(BOLD if bold else REG, px)
    dummy = Image.new("RGBA", (8, 8), (0, 0, 0, 0))
    d = ImageDraw.Draw(dummy)
    box = d.textbbox((0, 0), text, font=f)
    w = box[2] - box[0] + pad * 2
    h = box[3] - box[1] + pad * 2
    img = Image.new("RGBA", (max(1, w), max(1, h)), (0, 0, 0, 0))
    dr = ImageDraw.Draw(img)
    dr.text((pad - box[0], pad - box[1]), text, font=f, fill=color)
    img.save(OUT / name)


def save_pill(name, text, px, fg, bg, border, pad_x=18, pad_y=8, stroke=3):
    f = font(BOLD, px)
    dummy = Image.new("RGBA", (8, 8), (0, 0, 0, 0))
    d = ImageDraw.Draw(dummy)
    box = d.textbbox((0, 0), text, font=f)
    tw = box[2] - box[0]
    th = box[3] - box[1]
    w = tw + pad_x * 2
    h = th + pad_y * 2
    img = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    dr = ImageDraw.Draw(img)
    dr.rounded_rectangle((1, 1, w - 2, h - 2), radius=h // 2, fill=bg, outline=border, width=stroke)
    dr.text((pad_x - box[0], pad_y - box[1]), text, font=f, fill=fg)
    img.save(OUT / name)


def main():
    save_text("title.png", "窗口布局", 58, INK)
    save_text("subtitle.png", "外接屏 · 3×3 窗口布局", 25, SUB, bold=False)
    save_pill("chip_ext.png", "外接屏", 24, "#1D4ED8", BLUE_SOFT, BLUE_LINE)

    labels = ["左上 1/4", "上半屏", "右上 1/4",
              "左半屏", "全屏 / 还原", "右半屏",
              "左下 1/4", "下半屏", "右下 1/4"]
    for i, text in enumerate(labels):
        save_text(f"grid_{i}.png", text, 37, INK)
    save_text("grid_4_sub.png", "整屏 ⇄ 上次窗口", 22, MUTED, bold=False)

    save_pill("pill_selected.png", "选中", 22, "#FFFFFF", BLUE, BLUE, pad_x=12, pad_y=5, stroke=2)
    save_pill("pill_current.png", "当前", 22, GREEN, GREEN_BG, GREEN_LINE, pad_x=12, pad_y=5, stroke=2)

    save_text("hint_keys.png",
              "方向键 选择   ·   OK 应用   ·   返回 取消   ·   房子 全屏 / 还原",
              27, SUB, bold=False)
    save_text("hint_timeout.png", "5 秒无操作自动收起", 24, MUTED, bold=False)

    toasts = [f"已应用 · {s}" for s in labels]
    for i, text in enumerate(toasts):
        save_text(f"toast_{i}.png", text, 35, BLUE_DEEP)
    save_text("toast_fail.png", "未应用 · 当前窗口不可调整", 35, AMBER)

    print(f"generated {len(list(OUT.glob('*.png')))} assets -> {OUT}")


if __name__ == "__main__":
    main()
