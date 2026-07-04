"""Generate a clean demo SharedPreferences XML for Precision Buttons screenshots.

Usage: python gen_demo_prefs.py <screenW> <screenH> <out.xml>

W,H are the ACTUAL pixel dimensions of the target display in its current
orientation (portrait phones -> short x long; a landscape-natural tablet like
the Nexus 10 -> 2560 x 1600). All the screenshot emulators sit at ROTATION_0,
where OverlayService.naturalToScreen is the identity map, so stored coords are
screen coords: place each element at (fraction * W, fraction * H) directly.
Button size is derived from the short edge so it stays a sane physical size on
both portrait phones and wide landscape tablets.
"""
import sys, uuid, html, json

# On-brand ARGB colors as signed 32-bit ints (Android color int).
def argb(a, r, g, b):
    v = (a << 24) | (r << 16) | (g << 8) | b
    return v - (1 << 32) if v >= (1 << 31) else v

CYAN = argb(0xFF, 0x00, 0xE5, 0xFF)
MAGENTA = argb(0xFF, 0xFF, 0x22, 0x66)
AMBER = argb(0xFF, 0xFF, 0xB3, 0x00)
GREEN = argb(0xFF, 0x4C, 0xAF, 0x50)
WHITE = -1
DARK = argb(0xFF, 0x00, 0x1F, 0x26)  # on-cyan dark text


def key(label, xf, yf, W, H, bg, fg, tx=None, ty=None, style=0):
    """Place a button/target by screen fraction with identity mapping.

    (xf, yf) is the button CENTRE as a fraction of the screen; the stored x/y is
    the top-left corner, clamped with a margin so the button always fits fully on
    screen regardless of aspect ratio (narrow phones vs wide landscape tablets).
    (tx, ty) is the tap target point (the crosshair centres on it).
    """
    s = int(min(W, H) * 0.11)
    margin = int(s * 0.35)
    nx = min(max(int(W * xf - s / 2), margin), W - s - margin)
    ny = min(max(int(H * yf - s / 2), margin), H - s - margin)
    tnx = int(W * (tx if tx is not None else 0.5))
    tny = int(H * (ty if ty is not None else 0.5))
    return {
        "id": str(uuid.uuid4()), "label": label,
        "x": nx, "y": ny, "width": s, "height": s,
        "targetX": tnx, "targetY": tny,
        "enabled": True, "backgroundColor": bg, "textColor": fg,
        "cornerRadius": max(16, s // 6), "textSize": max(16, int(s * 0.18)),
        "opacity": 100, "targetStyle": style, "targetSize": 100,
        "targetColor": 0, "targetOpacity": 100,
    }


def build(W, H):
    gaming_id = "11111111-1111-4111-8111-111111111111"
    profiles = [
        {"id": gaming_id, "name": "Gaming", "locked": False, "keys": [
            key("A", 0.88, 0.58, W, H, MAGENTA, WHITE, tx=0.34, ty=0.52, style=0),
            key("B", 0.80, 0.42, W, H, CYAN, DARK, tx=0.30, ty=0.34, style=0),
        ]},
        {"id": "22222222-2222-4222-8222-222222222222", "name": "Media", "locked": False, "keys": [
            key("Skip", 0.72, 0.55, W, H, AMBER, DARK, tx=0.42, ty=0.50, style=2),
        ]},
        {"id": "33333333-3333-4333-8333-333333333333", "name": "Reader", "locked": False, "keys": [
            key("Next", 0.74, 0.58, W, H, CYAN, DARK, tx=0.50, ty=0.80, style=1),
        ]},
    ]
    return gaming_id, profiles


def main():
    W, H, out = int(sys.argv[1]), int(sys.argv[2]), sys.argv[3]
    active, profiles = build(W, H)
    profiles_json = json.dumps(profiles, separators=(",", ":"))
    # Hub in the top-right corner of the current orientation.
    hub_x, hub_y = int(W * 0.92), int(H * 0.08)
    xml = (
        "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n"
        f'    <string name="profiles">{html.escape(profiles_json, quote=True)}</string>\n'
        f'    <string name="active_profile">{active}</string>\n'
        f'    <int name="hub_x" value="{hub_x}" />\n'
        f'    <int name="hub_y" value="{hub_y}" />\n'
        '    <boolean name="haptics_enabled" value="true" />\n'
        "</map>\n"
    )
    with open(out, "w", encoding="utf-8") as f:
        f.write(xml)
    print("wrote", out, "(", len(profiles), "profiles, active=Gaming )")


if __name__ == "__main__":
    main()
