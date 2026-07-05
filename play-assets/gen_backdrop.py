"""Generate a clean dark on-brand backdrop image (no text/logos) to display
full-screen behind the overlay for real screenshots.

Usage: python gen_backdrop.py <W> <H> <out.png>
"""
import sys
from PIL import Image, ImageDraw, ImageFilter

W, H, out = int(sys.argv[1]), int(sys.argv[2]), sys.argv[3]
S = min(W, H)
img = Image.new("RGB", (W, H), (9, 11, 17))
g = Image.new("RGBA", (W, H), (0, 0, 0, 0))
d = ImageDraw.Draw(g)
r = int(S * 0.6)
d.ellipse([-r * 0.4, -r * 0.4, r * 0.7, r * 0.7], fill=(0, 229, 255, 40))
d.ellipse([W - r * 0.7, H - r * 0.7, W + r * 0.4, H + r * 0.4], fill=(255, 34, 102, 40))
g = g.filter(ImageFilter.GaussianBlur(int(S * 0.14)))
img = Image.alpha_composite(img.convert("RGBA"), g)
d = ImageDraw.Draw(img)
horizon = H * 0.5
vp = W * 0.5
col = (44, 92, 104, 70)
for i in range(-8, 9):
    d.line([(vp + i * W * 0.02, horizon), (vp + i * W * 0.11, H)], fill=col, width=2)
y = horizon
step = 1.0
while y < H:
    d.line([(0, y), (W, y)], fill=col, width=2)
    step *= 1.32
    y += (H - horizon) * 0.09 * step
img.convert("RGB").save(out)
print("wrote", out)
