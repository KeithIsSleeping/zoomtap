#!/usr/bin/env python3
"""
Generate the ZoomTap Google Play store icon (512x512) matching the launcher icon: the inset-zoom
mark (source region -> magnifier lens with a tap point) on the slate rounded background. Full-bleed
(Play applies its own corner masking). Rendered at 2x and downsampled for crisp edges.
"""
from PIL import Image, ImageDraw, ImageFilter
import math

N = 512
S = 2
n = N * S

BG_TL = (30, 41, 59)     # #1E293B
BG_BR = (11, 18, 32)     # #0B1220
CYAN = (34, 211, 238)
CYAN_LT = (103, 232, 249)
CYAN_CONN = (56, 189, 248)
LENS_FILL = (6, 34, 43)
MAGENTA = (255, 45, 120)
PINK_LT = (255, 194, 214)

img = Image.new("RGB", (n, n), BG_BR)
px = img.load()
for y in range(n):
    for x in range(n):
        t = (x / n + y / n) / 2
        px[x, y] = (
            int(BG_TL[0] + (BG_BR[0] - BG_TL[0]) * t),
            int(BG_TL[1] + (BG_BR[1] - BG_TL[1]) * t),
            int(BG_TL[2] + (BG_BR[2] - BG_TL[2]) * t),
        )


def sc(v):
    return int(v * S)


# soft cyan glow behind the lens
LC = (293, 293)
glow = Image.new("RGBA", (n, n), (0, 0, 0, 0))
gd = ImageDraw.Draw(glow)
gr = 150
gd.ellipse([sc(LC[0] - gr), sc(LC[1] - gr), sc(LC[0] + gr), sc(LC[1] + gr)], fill=(34, 211, 238, 55))
glow = glow.filter(ImageFilter.GaussianBlur(sc(40)))
img = Image.alpha_composite(img.convert("RGBA"), glow).convert("RGB")
draw = ImageDraw.Draw(img, "RGBA")


def dashed_line(p0, p1, color, width, dash=16, gap=12):
    x0, y0 = p0
    x1, y1 = p1
    total = math.hypot(x1 - x0, y1 - y0)
    dx, dy = (x1 - x0) / total, (y1 - y0) / total
    d = 0.0
    while d < total:
        a, b = d, min(d + dash, total)
        draw.line([sc(x0 + dx * a), sc(y0 + dy * a), sc(x0 + dx * b), sc(y0 + dy * b)],
                  fill=color, width=sc(width))
        d += dash + gap


# connectors (under the boxes)
dashed_line((223, 158), (260, 236), CYAN_CONN, 6)
dashed_line((158, 223), (236, 260), CYAN_CONN, 6)

# magnifier lens
R = 73
draw.ellipse([sc(LC[0] - R), sc(LC[1] - R), sc(LC[0] + R), sc(LC[1] + R)], fill=LENS_FILL)
draw.ellipse([sc(LC[0] - R), sc(LC[1] - R), sc(LC[0] + R), sc(LC[1] + R)], outline=CYAN, width=sc(20))

# tap point
dr = 25
draw.ellipse([sc(LC[0] - dr), sc(LC[1] - dr), sc(LC[0] + dr), sc(LC[1] + dr)], fill=MAGENTA)
draw.ellipse([sc(282 - 8), sc(282 - 8), sc(282 + 8), sc(282 + 8)], fill=PINK_LT)

# source region (rounded square outline)
draw.rounded_rectangle([sc(146), sc(146), sc(228), sc(228)], radius=sc(16), outline=CYAN_LT, width=sc(10))

img = img.resize((N, N), Image.LANCZOS)
out = "play_icon_512.png"
img.save(out)
print("wrote", out, img.size)
