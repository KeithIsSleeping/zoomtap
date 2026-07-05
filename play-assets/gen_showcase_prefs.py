"""Generate SharedPreferences with big, labelled gaming buttons for real screenshots.

Usage: python gen_showcase_prefs.py <W> <H> <out.xml> <solo|squad>
Coords are screen-space (identity mapping; emulators sit at ROTATION_0).
"""
import sys, uuid, html, json


def argb(a, r, g, b):
    v = (a << 24) | (r << 16) | (g << 8) | b
    return v - (1 << 32) if v >= (1 << 31) else v


MAGENTA = argb(0xFF, 0xFF, 0x22, 0x66)
CYAN = argb(0xFF, 0x00, 0xE5, 0xFF)
AMBER = argb(0xFF, 0xFF, 0xB3, 0x00)
WHITE = -1
DARK = argb(0xFF, 0x00, 0x1F, 0x26)


def key(label, bxf, byf, txf, tyf, W, H, bg, fg):
    s = int(min(W, H) * 0.235)
    return {
        "id": str(uuid.uuid4()), "label": label,
        "x": int(W * bxf - s / 2), "y": int(H * byf - s / 2), "width": s, "height": s,
        "targetX": int(W * txf), "targetY": int(H * tyf),
        "enabled": True, "backgroundColor": bg, "textColor": fg,
        "cornerRadius": int(s * 0.30), "textSize": max(20, int(s * 0.14)),
        "opacity": 100, "targetStyle": 0, "targetSize": 120,
        "targetColor": 0, "targetOpacity": 100,
    }


def build(W, H, mode):
    gid = "11111111-1111-4111-8111-111111111111"
    if mode == "solo":
        keys = [key("FIRE", 0.74, 0.64, 0.50, 0.30, W, H, MAGENTA, WHITE)]
    else:
        keys = [
            key("FIRE", 0.82, 0.56, 0.55, 0.26, W, H, MAGENTA, WHITE),
            key("JUMP", 0.60, 0.68, 0.28, 0.33, W, H, CYAN, DARK),
            key("AIM", 0.84, 0.80, 0.76, 0.22, W, H, AMBER, DARK),
        ]
    profiles = [
        {"id": gid, "name": "Gaming", "locked": False, "keys": keys},
        {"id": "22222222-2222-4222-8222-222222222222", "name": "Media", "locked": False,
         "keys": [key("Skip", 0.74, 0.64, 0.5, 0.4, W, H, AMBER, DARK)]},
        {"id": "33333333-3333-4333-8333-333333333333", "name": "Reader", "locked": False,
         "keys": [key("Next", 0.74, 0.64, 0.5, 0.8, W, H, CYAN, DARK)]},
    ]
    return gid, profiles


def main():
    W, H, out, mode = int(sys.argv[1]), int(sys.argv[2]), sys.argv[3], sys.argv[4]
    active, profiles = build(W, H, mode)
    pj = json.dumps(profiles, separators=(",", ":"))
    hub_x, hub_y = int(W * 0.92), int(H * 0.06)
    xml = (
        "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n"
        f'    <string name="profiles">{html.escape(pj, quote=True)}</string>\n'
        f'    <string name="active_profile">{active}</string>\n'
        f'    <int name="hub_x" value="{hub_x}" />\n'
        f'    <int name="hub_y" value="{hub_y}" />\n'
        '    <boolean name="haptics_enabled" value="true" />\n'
        "</map>\n"
    )
    open(out, "w", encoding="utf-8").write(xml)
    print("wrote", out, mode)


if __name__ == "__main__":
    main()
