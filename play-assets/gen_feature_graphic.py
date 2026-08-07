#!/usr/bin/env python3
"""
Generate the ZoomTap Google Play feature graphic (1024x500), matching the new inset-zoom brand:
a slate gradient, the "small source region -> magnifier lens with a tap point" mark, and the
ZoomTap wordmark + tagline. Rendered at 2x and downsampled for crisp edges.
"""
from PIL import Image, ImageDraw, ImageFont, ImageFilter
import math

W, H = 1024, 500
S = 2  # supersample factor
w, h = W * S, H * S

# --- palette (matches the launcher icon) ---
BG_TL = (30, 41, 59)     # #1E293B
BG_BR = (11, 18, 32)     # #0B1220
CYAN = (34, 211, 238)    # #22D3EE
CYAN_LT = (103, 232, 249)  # #67E8F9
CYAN_CONN = (56, 189, 248)  # #38BDF8
LENS_FILL = (6, 34, 43)  # #06222B
MAGENTA = (255, 45, 120)  # #FF2D78
PINK_LT = (255, 194, 214)  # #FFC2D6
WHITE = (243, 243, 247)
MUTED = (150, 173, 199)  # tagline

img = Image.new("RGB", (w, h), BG_BR)
px = img.load()
# Diagonal gradient BG_TL -> BG_BR.
for y in range(h):
    for x in range(w):
        t = (x / w + y / h) / 2
        px[x, y] = (
            int(BG_TL[0] + (BG_BR[0] - BG_TL[0]) * t),
            int(BG_TL[1] + (BG_BR[1] - BG_TL[1]) * t),
            int(BG_TL[2] + (BG_BR[2] - BG_TL[2]) * t),
        )

draw = ImageDraw.Draw(img, "RGBA")


def sc(v):
    return int(v * S)


# --- soft cyan glow behind the lens ---
LC = (800, 290)  # lens centre (1x coords)
glow = Image.new("RGBA", (w, h), (0, 0, 0, 0))
gd = ImageDraw.Draw(glow)
gr = 190
gd.ellipse([sc(LC[0] - gr), sc(LC[1] - gr), sc(LC[0] + gr), sc(LC[1] + gr)],
           fill=(34, 211, 238, 60))
glow = glow.filter(ImageFilter.GaussianBlur(sc(55)))
img = Image.alpha_composite(img.convert("RGBA"), glow).convert("RGB")
draw = ImageDraw.Draw(img, "RGBA")


def dashed_line(p0, p1, color, width, dash=22, gap=16):
    x0, y0 = p0
    x1, y1 = p1
    total = math.hypot(x1 - x0, y1 - y0)
    dx, dy = (x1 - x0) / total, (y1 - y0) / total
    d = 0.0
    while d < total:
        a = d
        b = min(d + dash, total)
        draw.line([sc(x0 + dx * a), sc(y0 + dy * a), sc(x0 + dx * b), sc(y0 + dy * b)],
                  fill=color, width=sc(width))
        d += dash + gap


# --- connector links (drawn under the boxes) ---
dashed_line((709, 114), (757, 215), CYAN_CONN, 5)
dashed_line((624, 199), (725, 247), CYAN_CONN, 5)

# --- magnifier lens: dark fill + cyan ring ---
R = 96
draw.ellipse([sc(LC[0] - R), sc(LC[1] - R), sc(LC[0] + R), sc(LC[1] + R)], fill=LENS_FILL)
draw.ellipse([sc(LC[0] - R), sc(LC[1] - R), sc(LC[0] + R), sc(LC[1] + R)],
             outline=CYAN, width=sc(17))

# --- tap point ---
dr = 32
draw.ellipse([sc(LC[0] - dr), sc(LC[1] - dr), sc(LC[0] + dr), sc(LC[1] + dr)], fill=MAGENTA)
draw.ellipse([sc(787 - 11), sc(277 - 11), sc(787 + 11), sc(277 + 11)], fill=PINK_LT)

# --- source region (rounded square outline) ---
draw.rounded_rectangle([sc(608), sc(98), sc(715), sc(205)], radius=sc(21),
                       outline=CYAN_LT, width=sc(8))

# --- wordmark + tagline ---
font_bold = ImageFont.truetype("C:/Windows/Fonts/segoeuib.ttf", sc(132))
font_tag = ImageFont.truetype("C:/Windows/Fonts/segoeui.ttf", sc(33))

tx = sc(70)
ty = sc(180)
zoom_w = draw.textlength("Zoom", font=font_bold)
draw.text((tx, ty), "Zoom", font=font_bold, fill=WHITE)
draw.text((tx + zoom_w, ty), "Tap", font=font_bold, fill=CYAN)

draw.text((sc(74), sc(340)), "Live magnifier zones that tap for you.",
          font=font_tag, fill=MUTED)

img = img.resize((W, H), Image.LANCZOS)
out = "feature_graphic_1024x500.png"
img.save(out)
print("wrote", out, img.size)
