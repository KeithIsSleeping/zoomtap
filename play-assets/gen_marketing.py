"""Compose polished Play Store marketing screenshots for Precision Buttons.

Each output = branded background + big headline caption + a device frame holding
either a real app screenshot or a clean rendered scene, plus (on the hero) an
annotation arrow showing "press this button -> it taps exactly here".

Usage:
    python gen_marketing.py phone
    python gen_marketing.py tab7
    python gen_marketing.py tab10
    python gen_marketing.py all
"""
import math
import os
import sys
from PIL import Image, ImageDraw, ImageFont, ImageFilter

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "marketing")

CYAN = (0, 229, 255)
MAGENTA = (255, 34, 102)
AMBER = (255, 179, 0)
WHITE = (245, 246, 250)
MUTED = (150, 156, 176)
BG_BOT = (10, 10, 15)
SCREEN_BG = (13, 14, 20)
BEZEL = (34, 34, 45)
BEZEL_EDGE = (58, 60, 78)

# on-cyan dark label text (matches the app)
DARK = (0, 31, 38)


def font(size, bold=True):
    for c in ([r"C:\Windows\Fonts\segoeuib.ttf"] if bold else [r"C:\Windows\Fonts\segoeui.ttf"]) + \
            [r"C:\Windows\Fonts\arialbd.ttf" if bold else r"C:\Windows\Fonts\arial.ttf"]:
        try:
            return ImageFont.truetype(c, size)
        except OSError:
            continue
    return ImageFont.load_default()


def brand_bg(W, H):
    """Dark canvas with two soft brand glows (cyan upper-left, magenta lower-right)."""
    img = Image.new("RGB", (W, H), BG_BOT)
    glow = Image.new("RGBA", (W, H), (0, 0, 0, 0))
    gd = ImageDraw.Draw(glow)
    r = int(min(W, H) * 0.55)
    gd.ellipse([-r * 0.4, -r * 0.5, r * 0.9, r * 0.7], fill=CYAN + (46,))
    gd.ellipse([W - r * 0.9, H - r * 0.8, W + r * 0.5, H + r * 0.4], fill=MAGENTA + (46,))
    glow = glow.filter(ImageFilter.GaussianBlur(radius=int(min(W, H) * 0.12)))
    img = Image.alpha_composite(img.convert("RGBA"), glow)
    return img


def rounded_mask(size, radius):
    m = Image.new("L", size, 0)
    ImageDraw.Draw(m).rounded_rectangle([0, 0, size[0] - 1, size[1] - 1], radius=radius, fill=255)
    return m


def soft_shadow(img, box, radius, blur, alpha=150, grow=10):
    sh = Image.new("RGBA", img.size, (0, 0, 0, 0))
    sd = ImageDraw.Draw(sh)
    sd.rounded_rectangle([box[0] - grow, box[1] - grow + int(blur * 0.4),
                          box[2] + grow, box[3] + grow + int(blur * 0.4)],
                         radius=radius + grow, fill=(0, 0, 0, alpha))
    sh = sh.filter(ImageFilter.GaussianBlur(blur))
    img.alpha_composite(sh)


def draw_button(d, cx, cy, size, bg, fg, label, radius_ratio=0.28, shadow_img=None):
    """Rounded-square floating button matching the app style, centred on (cx, cy)."""
    h = size / 2
    box = [cx - h, cy - h, cx + h, cy + h]
    r = int(size * radius_ratio)
    if shadow_img is not None:
        soft_shadow(shadow_img, box, r, blur=int(size * 0.22), alpha=120, grow=int(size * 0.05))
    d.rounded_rectangle(box, radius=r, fill=bg + (255,))
    # auto-fit the label within the button width
    fs = int(size * 0.42)
    f = font(fs, bold=True)
    tb = d.textbbox((0, 0), label, font=f)
    maxw = size * 0.76
    if tb[2] - tb[0] > maxw:
        fs = max(10, int(fs * maxw / (tb[2] - tb[0])))
        f = font(fs, bold=True)
        tb = d.textbbox((0, 0), label, font=f)
    d.text((cx - (tb[2] - tb[0]) / 2 - tb[0], cy - (tb[3] - tb[1]) / 2 - tb[1]), label, font=f, fill=fg + (255,))


def draw_crosshair(img, cx, cy, R, color):
    """App-style crosshair target: ring + 4 ticks + centre dot, with a soft glow."""
    glow = Image.new("RGBA", img.size, (0, 0, 0, 0))
    gd = ImageDraw.Draw(glow)
    w = max(3, int(R * 0.14))
    gd.ellipse([cx - R, cy - R, cx + R, cy + R], outline=color + (255,), width=w)
    for ang in (0, 90, 180, 270):
        a = math.radians(ang)
        x1 = cx + R * 0.72 * math.cos(a); y1 = cy + R * 0.72 * math.sin(a)
        x2 = cx + R * 1.7 * math.cos(a); y2 = cy + R * 1.7 * math.sin(a)
        gd.line([x1, y1, x2, y2], fill=color + (255,), width=w)
    blur = glow.filter(ImageFilter.GaussianBlur(int(R * 0.25)))
    img.alpha_composite(blur)
    img.alpha_composite(glow)
    d = ImageDraw.Draw(img)
    dr = R * 0.22
    d.ellipse([cx - dr, cy - dr, cx + dr, cy + dr], fill=color + (255,))


def curved_arrow(img, start, end, color, bow=0.35, width=None):
    """Quadratic-bezier arrow from start to end, bowing to one side."""
    W = width or max(6, int(img.size[0] * 0.010))
    sx, sy = start; ex, ey = end
    mx, my = (sx + ex) / 2, (sy + ey) / 2
    dx, dy = ex - sx, ey - sy
    # control point offset perpendicular to the chord
    cxp, cyp = mx - dy * bow, my + dx * bow
    pts = []
    for i in range(41):
        t = i / 40
        x = (1 - t) ** 2 * sx + 2 * (1 - t) * t * cxp + t * t * ex
        y = (1 - t) ** 2 * sy + 2 * (1 - t) * t * cyp + t * t * ey
        pts.append((x, y))
    d = ImageDraw.Draw(img)
    d.line(pts, fill=color + (255,), width=W, joint="curve")
    # arrowhead
    ax, ay = pts[-1]
    bx, by = pts[-5]
    ang = math.atan2(ay - by, ax - bx)
    hl = W * 3.2
    a1 = ang + math.radians(150)
    a2 = ang - math.radians(150)
    d.polygon([(ax, ay),
               (ax + hl * math.cos(a1), ay + hl * math.sin(a1)),
               (ax + hl * math.cos(a2), ay + hl * math.sin(a2))], fill=color + (255,))


def label_pill(img, cx, cy, text, fg=WHITE, bg=(20, 22, 32), size=34, accent=CYAN):
    d = ImageDraw.Draw(img)
    f = font(size, bold=True)
    tb = d.textbbox((0, 0), text, font=f)
    tw, th = tb[2] - tb[0], tb[3] - tb[1]
    padx, pady = int(size * 0.7), int(size * 0.5)
    box = [cx - tw / 2 - padx, cy - th / 2 - pady, cx + tw / 2 + padx, cy + th / 2 + pady]
    d.rounded_rectangle(box, radius=int((box[3] - box[1]) / 2), fill=bg + (240,), outline=accent + (255,), width=3)
    d.text((cx - tw / 2 - tb[0], cy - th / 2 - tb[1]), text, font=f, fill=fg + (255,))


def headline(img, W, y, kicker, line1, line2, accent=CYAN, margin=None):
    d = ImageDraw.Draw(img)
    base = min(W, img.size[1])
    m = margin or int(W * 0.075)
    kf = font(int(base * 0.032), bold=True)
    d.text((m, y), kicker.upper(), font=kf, fill=accent + (255,))
    hf = font(int(base * 0.066), bold=True)
    ly = y + int(base * 0.055)
    d.text((m, ly), line1, font=hf, fill=WHITE + (255,))
    if line2:
        d.text((m, ly + int(base * 0.072)), line2, font=hf, fill=WHITE + (255,))


def status_bar(d, sx, sy, sw, color=(210, 214, 226)):
    f = font(int(sw * 0.045), bold=True)
    d.text((sx + sw * 0.06, sy + sw * 0.03), "9:41", font=f, fill=color + (255,))
    # simple battery + wifi hints on the right
    bx = sx + sw * 0.86
    d.rounded_rectangle([bx, sy + sw * 0.035, bx + sw * 0.06, sy + sw * 0.075], radius=4, fill=color + (255,))


# ---- rendered scenes (drawn at native screen pixel size) --------------------

def _game_backdrop(SW, SH):
    """A dark mobile-game arena: vignette + perspective floor grid + a target."""
    S = min(SW, SH)
    img = Image.new("RGBA", (SW, SH), (11, 14, 22, 255))
    # top spotlight
    spot = Image.new("RGBA", (SW, SH), (0, 0, 0, 0))
    ImageDraw.Draw(spot).ellipse([SW * 0.18, -SH * 0.10, SW * 0.82, SH * 0.55],
                                 fill=(38, 60, 78, 130))
    img.alpha_composite(spot.filter(ImageFilter.GaussianBlur(int(S * 0.10))))
    d = ImageDraw.Draw(img)
    # perspective floor grid (lower half)
    horizon = SH * 0.46
    vpx = SW * 0.5
    grid = (44, 92, 104, 90)
    for i in range(-6, 7):
        x = vpx + i * SW * 0.09
        d.line([(vpx + i * SW * 0.018, horizon), (x, SH)], fill=grid, width=2)
    step = 1.0
    y = horizon
    while y < SH:
        d.line([(0, y), (SW, y)], fill=grid, width=2)
        step *= 1.35
        y += (SH - horizon) * 0.10 * step
    # enemy target glow + reticle (upper area)
    ex, ey = SW * 0.5, SH * 0.27
    glow = Image.new("RGBA", (SW, SH), (0, 0, 0, 0))
    ImageDraw.Draw(glow).ellipse([ex - S * 0.13, ey - S * 0.13, ex + S * 0.13, ey + S * 0.13],
                                 fill=(255, 80, 60, 120))
    img.alpha_composite(glow.filter(ImageFilter.GaussianBlur(int(S * 0.05))))
    d.ellipse([ex - S * 0.05, ey - S * 0.05, ex + S * 0.05, ey + S * 0.05],
              outline=(255, 90, 70, 255), width=max(3, int(S * 0.008)))
    return img


def _healthbar(d, x, y, w, h):
    d.rounded_rectangle([x, y, x + w, y + h], radius=h // 2, fill=(255, 255, 255, 30))
    d.rounded_rectangle([x + 3, y + 3, x + int(w * 0.62) - 3, y + h - 3], radius=(h - 6) // 2,
                        fill=(76, 220, 120, 255))


def _joystick(img, cx, cy, R):
    layer = Image.new("RGBA", img.size, (0, 0, 0, 0))
    ld = ImageDraw.Draw(layer)
    ld.ellipse([cx - R, cy - R, cx + R, cy + R], fill=(255, 255, 255, 26),
               outline=(255, 255, 255, 70), width=max(2, int(R * 0.05)))
    kr = R * 0.44
    ld.ellipse([cx - kr, cy - kr, cx + kr, cy + kr], fill=(255, 255, 255, 90))
    img.alpha_composite(layer)


def _native_btn(img, cx, cy, r, label, highlight=False):
    layer = Image.new("RGBA", img.size, (0, 0, 0, 0))
    ld = ImageDraw.Draw(layer)
    ld.ellipse([cx - r, cy - r, cx + r, cy + r], fill=(255, 255, 255, 30),
               outline=(255, 255, 255, 90), width=max(2, int(r * 0.10)))
    f = font(int(r * 0.7), bold=True)
    tb = ld.textbbox((0, 0), label, font=f)
    ld.text((cx - (tb[2] - tb[0]) / 2 - tb[0], cy - (tb[3] - tb[1]) / 2 - tb[1]), label, font=f,
            fill=(235, 238, 246, 230))
    img.alpha_composite(layer)
    if highlight:
        hl = Image.new("RGBA", img.size, (0, 0, 0, 0))
        ImageDraw.Draw(hl).ellipse([cx - r * 1.35, cy - r * 1.35, cx + r * 1.35, cy + r * 1.35],
                                   outline=WHITE + (255,), width=max(3, int(r * 0.14)))
        img.alpha_composite(hl)


def scene_game(SW, SH):
    """Mobile-game scene: cramped native controls + a big labelled thumb button."""
    S = min(SW, SH)
    img = _game_backdrop(SW, SH)
    d = ImageDraw.Draw(img)
    # HUD: health + score (top-left, below status bar)
    _healthbar(d, SW * 0.05, SH * 0.075, S * 0.34, S * 0.028)
    sf = font(int(S * 0.032), bold=True)
    d.text((SW * 0.05, SH * 0.075 + S * 0.05), "SCORE  12,480", font=sf, fill=(210, 214, 226, 255))

    # virtual joystick (bottom-left)
    _joystick(img, SW * 0.16, SH * 0.80, R=S * 0.12)

    # cramped native action buttons (bottom-right); the small "fire" is highlighted
    nr = S * 0.075
    fire = (SW * 0.86, SH * 0.72)
    _native_btn(img, SW * 0.80, SH * 0.86, nr, "B")
    _native_btn(img, SW * 0.93, SH * 0.83, nr, "J")
    _native_btn(img, fire[0], fire[1], nr, "\u2022", highlight=True)
    label_pill(img, fire[0], fire[1] - S * 0.16, "Tiny, hard to hit", accent=WHITE, size=int(S * 0.030))

    # BIG floating Precision button under the thumb
    bx, by = SW * 0.50, SH * 0.78
    bsize = S * 0.32
    h = bsize / 2
    shadow = Image.new("RGBA", (SW, SH), (0, 0, 0, 0))
    soft_shadow(shadow, [bx - h, by - h, bx + h, by + h], int(bsize * 0.28),
                blur=int(bsize * 0.22), alpha=150, grow=int(bsize * 0.05))
    img.alpha_composite(shadow)
    draw_button(ImageDraw.Draw(img), bx, by, bsize, MAGENTA, WHITE, "FIRE")

    # arrow from the big button to the tiny native fire button
    curved_arrow(img, (bx + bsize * 0.40, by - bsize * 0.42), (fire[0] - nr * 1.25, fire[1] + nr * 0.15),
                 color=CYAN, bow=-0.20, width=int(S * 0.013))
    return img


def scene_game_multi(SW, SH):
    """Game scene showing several big, distinct action buttons (a full layout)."""
    S = min(SW, SH)
    img = _game_backdrop(SW, SH)
    d = ImageDraw.Draw(img)
    _healthbar(d, SW * 0.05, SH * 0.075, S * 0.34, S * 0.028)
    sf = font(int(S * 0.032), bold=True)
    d.text((SW * 0.05, SH * 0.075 + S * 0.05), "SCORE  12,480", font=sf, fill=(210, 214, 226, 255))
    _joystick(img, SW * 0.15, SH * 0.80, R=S * 0.11)

    # a gamepad-style cluster of big, custom action buttons on the thumb side
    btns = [
        (0.84, 0.70, S * 0.19, MAGENTA, WHITE, "FIRE", 0.28),
        (0.62, 0.78, S * 0.17, CYAN, DARK, "JUMP", 0.28),
        (0.86, 0.90, S * 0.15, AMBER, DARK, "AIM", 0.30),
    ]
    for xf, yf, size, bg, fg, label, rr in btns:
        cx, cy = SW * xf, SH * yf
        h = size / 2
        shadow = Image.new("RGBA", (SW, SH), (0, 0, 0, 0))
        soft_shadow(shadow, [cx - h, cy - h, cx + h, cy + h], int(size * rr),
                    blur=int(size * 0.20), alpha=150, grow=int(size * 0.05))
        img.alpha_composite(shadow)
        draw_button(ImageDraw.Draw(img), cx, cy, size, bg, fg, label, radius_ratio=rr)
    return img


def scene_hero(SW, SH):
    """Clean 'your screen' with a big button, an arrow, and a target hotspot."""
    S = min(SW, SH)
    img = Image.new("RGBA", (SW, SH), SCREEN_BG + (255,))
    d = ImageDraw.Draw(img)
    # faint vignette / content hint
    hint = Image.new("RGBA", (SW, SH), (0, 0, 0, 0))
    hd = ImageDraw.Draw(hint)
    hd.ellipse([SW * 0.05, SH * 0.05, SW * 0.70, SH * 0.45], fill=(40, 46, 66, 90))
    hint = hint.filter(ImageFilter.GaussianBlur(int(S * 0.08)))
    img.alpha_composite(hint)
    status_bar(d, 0, 0, SW)

    # target hotspot + crosshair (upper area)
    tx, ty = SW * 0.34, SH * 0.34
    hotspot = Image.new("RGBA", (SW, SH), (0, 0, 0, 0))
    ImageDraw.Draw(hotspot).ellipse([tx - S * 0.15, ty - S * 0.15, tx + S * 0.15, ty + S * 0.15],
                                    fill=MAGENTA + (60,))
    img.alpha_composite(hotspot.filter(ImageFilter.GaussianBlur(int(S * 0.05))))
    draw_crosshair(img, tx, ty, R=S * 0.095, color=MAGENTA)
    label_pill(img, tx, ty - S * 0.20, "Taps exactly here", accent=MAGENTA)

    # big floating button (lower-right thumb zone)
    bx, by = SW * 0.74, SH * 0.64
    bsize = S * 0.28
    h = bsize / 2
    shadow = Image.new("RGBA", (SW, SH), (0, 0, 0, 0))
    soft_shadow(shadow, [bx - h, by - h, bx + h, by + h], int(bsize * 0.28),
                blur=int(bsize * 0.22), alpha=140, grow=int(bsize * 0.05))
    img.alpha_composite(shadow)
    draw_button(ImageDraw.Draw(img), bx, by, bsize, MAGENTA, WHITE, "A")

    # arrow from button to target
    curved_arrow(img, (bx - bsize * 0.05, by - bsize * 0.55), (tx + S * 0.11, ty + S * 0.055),
                 color=WHITE, bow=0.26, width=int(S * 0.014))
    return img


def scene_customize(SW, SH):
    """Clean screen with several distinctly-styled floating buttons."""
    img = Image.new("RGBA", (SW, SH), SCREEN_BG + (255,))
    d = ImageDraw.Draw(img)
    status_bar(d, 0, 0, SW)
    S = min(SW, SH)
    specs = [
        (0.30, 0.30, S * 0.20, CYAN, DARK, "B", 0.28),
        (0.66, 0.46, S * 0.30, MAGENTA, WHITE, "A", 0.50),
        (0.36, 0.66, S * 0.16, AMBER, DARK, "GO", 0.34),
    ]
    for xf, yf, size, bg, fg, label, rr in specs:
        cx, cy = SW * xf, SH * yf
        h = size / 2
        shadow = Image.new("RGBA", (SW, SH), (0, 0, 0, 0))
        soft_shadow(shadow, [cx - h, cy - h, cx + h, cy + h], int(size * rr),
                    blur=int(size * 0.22), alpha=130, grow=int(size * 0.05))
        img.alpha_composite(shadow)
        draw_button(ImageDraw.Draw(img), cx, cy, size, bg, fg, label, radius_ratio=rr)
    return img



def fit_screenshot(path, SW, SH):
    """Load a real screenshot, scale to screen width, top-align, pad to (SW, SH)."""
    src = Image.open(path).convert("RGBA")
    scale = SW / src.width
    resized = src.resize((SW, int(src.height * scale)), Image.LANCZOS)
    canvas = Image.new("RGBA", (SW, SH), SCREEN_BG + (255,))
    canvas.paste(resized, (0, 0))
    return canvas


# ---- frame composition ------------------------------------------------------

def compose(W, H, kicker, l1, l2, accent, screen_img, out_path, frame_top=0.235,
            frame_wf=0.80, arrow_note=None, full=False):
    canvas = brand_bg(W, H)
    landscape = W >= H
    if landscape or full:
        # Fit the whole device frame on-canvas below the headline (no cropping).
        b = int(min(W, H) * 0.014)
        avail_top, avail_bot = int(H * 0.285), int(H * 0.965)
        fh = avail_bot - avail_top
        aspect = screen_img.width / screen_img.height
        sh_in = fh - 2 * b
        fw = int(sh_in * aspect) + 2 * b
        maxfw = int(W * 0.9)
        if fw > maxfw:
            fw = maxfw
            sh_in = int((fw - 2 * b) / aspect)
            fh = sh_in + 2 * b
        fx0 = (W - fw) // 2
        fy0 = avail_top + (avail_bot - avail_top - fh) // 2
        fx1, fy1 = fx0 + fw, fy0 + fh
    else:
        fx0 = int(W * (1 - frame_wf) / 2)
        fx1 = int(W * (1 + frame_wf) / 2)
        fy0 = int(H * frame_top)
        fy1 = int(H * 1.14)
        b = int(W * 0.016)
    rad = int((fx1 - fx0) * (0.06 if landscape else 0.10))
    # frame shadow + bezel
    soft_shadow(canvas, [fx0, fy0, fx1, fy1], rad, blur=int(min(W, H) * 0.05), alpha=170, grow=int(W * 0.008))
    d = ImageDraw.Draw(canvas)
    d.rounded_rectangle([fx0, fy0, fx1, fy1], radius=rad, fill=BEZEL + (255,), outline=BEZEL_EDGE + (255,), width=4)
    inner = (fx0 + b, fy0 + b, fx1 - b, fy1 - b)
    isw, ish = inner[2] - inner[0], inner[3] - inner[1]
    # scale screen content to inner width
    scale = isw / screen_img.width
    sc = screen_img.resize((isw, int(screen_img.height * scale)), Image.LANCZOS)
    sc = sc.crop((0, 0, isw, min(ish, sc.height)))
    m = rounded_mask((sc.width, sc.height), radius=int(rad * 0.72))
    canvas.paste(sc, (inner[0], inner[1]), m)

    headline(canvas, W, int(H * 0.055), kicker, l1, l2, accent=accent)
    canvas.convert("RGB").save(out_path, "PNG")
    print("wrote", out_path)


# ---- specs ------------------------------------------------------------------

def build(form):
    os.makedirs(OUT, exist_ok=True)
    if form == "phone":
        W, H = 1080, 1920
        SW, SH = 1080, 2400
    elif form == "tab7":
        W, H = 1200, 1920
        SW, SH = 1200, 1920
    elif form == "tab10":
        W, H = 1920, 1200
        SW, SH = 2560, 1600
    else:
        raise SystemExit("unknown form " + form)

    suffix = form
    # 1) HERO — one big button maps a tiny control
    compose(W, H, "Made for gaming",
            "Trigger tiny game controls", "with one big thumb button.",
            MAGENTA, scene_game(SW, SH), os.path.join(OUT, f"{suffix}_1_hero.png"), full=True)
    # 2) MULTI — a full custom layout of big action buttons
    compose(W, H, "Your layout",
            "Add a big button", "for every move you make.",
            CYAN, scene_game_multi(SW, SH), os.path.join(OUT, f"{suffix}_2_layout.png"), full=True)
    # 3) PROFILES (real app home)
    home = os.path.join(HERE, "shot_home.png" if form == "phone" else f"{form}_home.png")
    compose(W, H, "Profiles",
            "A profile per game —", "switch in a single tap.",
            CYAN, fit_screenshot(home, SW, SH), os.path.join(OUT, f"{suffix}_3_profiles.png"))
    # 4) CUSTOMIZE (rendered)
    compose(W, H, "Your fit",
            "Size, color and shape —", "thumb-perfect buttons.",
            AMBER, scene_customize(SW, SH), os.path.join(OUT, f"{suffix}_4_customize.png"))
    # 5) HUB (real hub, phone only)
    hub = os.path.join(HERE, "shot_hub.png")
    if os.path.exists(hub) and form == "phone":
        compose(W, H, "In-game hub",
                "Adjust your buttons", "without leaving the game.",
                MAGENTA, fit_screenshot(hub, SW, SH), os.path.join(OUT, f"{suffix}_5_hub.png"))


if __name__ == "__main__":
    forms = ["phone", "tab7", "tab10"] if (len(sys.argv) > 1 and sys.argv[1] == "all") \
        else [sys.argv[1] if len(sys.argv) > 1 else "phone"]
    for f in forms:
        build(f)
