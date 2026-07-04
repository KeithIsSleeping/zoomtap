"""Generate Play Store graphics for Precision Buttons (Joystick Bullseye brand)."""
import math
from PIL import Image, ImageDraw, ImageFont, ImageFilter

CYAN = (0, 229, 255)
MAGENTA = (255, 34, 102)
BG_TOP = (26, 20, 46)      # deep purple
BG_BOT = (13, 13, 18)      # near black
WHITE = (250, 250, 250)


def radial_bg(size_w, size_h, center=None):
    """Dark radial-ish background with a purple glow toward the center/lower area."""
    img = Image.new("RGB", (size_w, size_h), BG_BOT)
    px = img.load()
    cx, cy = center or (size_w / 2, size_h * 0.62)
    maxd = math.hypot(max(cx, size_w - cx), max(cy, size_h - cy))
    for y in range(size_h):
        for x in range(size_w):
            d = math.hypot(x - cx, y - cy) / maxd
            t = max(0.0, 1.0 - d)
            r = int(BG_BOT[0] + (BG_TOP[0] - BG_BOT[0]) * t)
            g = int(BG_BOT[1] + (BG_TOP[1] - BG_BOT[1]) * t)
            b = int(BG_BOT[2] + (BG_TOP[2] - BG_BOT[2]) * t)
            px[x, y] = (r, g, b)
    return img


def draw_bullseye(img, cx, cy, R, glow=True):
    """Draw neon cyan radar rings + crosshair + glossy red joystick button."""
    # Glow layer (blurred cyan) for the rings
    glow_layer = Image.new("RGBA", img.size, (0, 0, 0, 0))
    gd = ImageDraw.Draw(glow_layer)

    rings = [R, R * 0.72]
    for rr in rings:
        gd.ellipse([cx - rr, cy - rr, cx + rr, cy + rr], outline=CYAN + (255,), width=max(2, int(R * 0.045)))
    # crosshair ticks
    tick_out = R * 1.16
    tick_in = R * 0.80
    for ang in (0, 90, 180, 270):
        a = math.radians(ang)
        x1 = cx + tick_in * math.cos(a); y1 = cy + tick_in * math.sin(a)
        x2 = cx + tick_out * math.cos(a); y2 = cy + tick_out * math.sin(a)
        gd.line([x1, y1, x2, y2], fill=CYAN + (255,), width=max(2, int(R * 0.05)))

    if glow:
        blurred = glow_layer.filter(ImageFilter.GaussianBlur(radius=max(3, int(R * 0.10))))
        img.alpha_composite(blurred)
    img.alpha_composite(glow_layer)

    d = ImageDraw.Draw(img)
    # Red joystick button with a glossy highlight
    br = R * 0.34
    d.ellipse([cx - br, cy - br, cx + br, cy + br], fill=MAGENTA + (255,))
    # subtle white rim
    d.ellipse([cx - br, cy - br, cx + br, cy + br], outline=(255, 255, 255, 110), width=max(1, int(R * 0.02)))
    # glossy highlight (upper-left)
    hl = Image.new("RGBA", img.size, (0, 0, 0, 0))
    hd = ImageDraw.Draw(hl)
    hr = br * 0.55
    hx, hy = cx - br * 0.30, cy - br * 0.34
    hd.ellipse([hx - hr, hy - hr, hx + hr, hy + hr], fill=(255, 255, 255, 90))
    hl = hl.filter(ImageFilter.GaussianBlur(radius=max(1, int(br * 0.12))))
    img.alpha_composite(hl)


def make_icon(path, S=512):
    base = radial_bg(S, S, center=(S / 2, S / 2)).convert("RGBA")
    draw_bullseye(base, S / 2, S / 2, R=S * 0.30)
    base.convert("RGB").save(path, "PNG")
    print("wrote", path)


def load_font(size, bold=True):
    candidates = [
        r"C:\Windows\Fonts\segoeuib.ttf" if bold else r"C:\Windows\Fonts\segoeui.ttf",
        r"C:\Windows\Fonts\arialbd.ttf" if bold else r"C:\Windows\Fonts\arial.ttf",
    ]
    for c in candidates:
        try:
            return ImageFont.truetype(c, size)
        except OSError:
            continue
    return ImageFont.load_default()


def make_feature(path, W=1024, H=500):
    base = radial_bg(W, H, center=(W * 0.80, H * 0.5)).convert("RGBA")
    # Bullseye on the right
    draw_bullseye(base, W * 0.80, H * 0.5, R=H * 0.30)
    d = ImageDraw.Draw(base)
    # Text on the left
    title_font = load_font(96, bold=True)
    sub_font = load_font(40, bold=False)
    d.text((70, H * 0.30), "Precision", font=title_font, fill=WHITE)
    d.text((70, H * 0.30 + 100), "Buttons", font=title_font, fill=CYAN)
    d.text((72, H * 0.30 + 210), "Floating tap buttons, exactly where you want", font=sub_font, fill=(176, 176, 192))
    base.convert("RGB").save(path, "PNG")
    print("wrote", path)


if __name__ == "__main__":
    out = r"C:\Users\Keith\source\repos\ScreenKeys\play-assets"
    make_icon(out + r"\play_icon_512.png", 512)
    make_feature(out + r"\feature_graphic_1024x500.png")
