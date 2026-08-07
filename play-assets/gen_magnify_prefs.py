#!/usr/bin/env python3
"""
Generate a ZoomTap SharedPreferences XML that seeds a "Demo" profile of magnifier zones for
screenshots. Zones are SQUARE (so rotation width/height swaps don't matter) and are described in
screen fractions; this script maps them into the app's stored "natural" (portrait) pixel frame.

Usage:
    python gen_magnify_prefs.py <device> <screenW> <screenH> <rotation> <out.xml>

  device    : preset name (phone | tablet7 | tablet10 | wide)
  screenW/H : the CURRENT screen pixel size in this orientation (from `adb shell wm size`)
  rotation  : 0 | 90 | 180 | 270  (from `adb shell dumpsys ... user_rotation`; 0 for portrait)
  out.xml   : output path

Screenshot (accessibility) capture mode is forced on (magnify_live_video=false) so no MediaProjection
consent dialog is needed on the emulator.
"""
import sys, json, uuid
from xml.sax.saxutils import escape

WHITE = -1  # 0xFFFFFFFF as a signed 32-bit int

# label positions (KeyConfig.LabelPosition): 0 bottom, 1 top, 2 center, 3 hidden
LP_BOTTOM, LP_TOP, LP_CENTER, LP_HIDDEN = 0, 1, 2, 3


def signed(hexcolor: str) -> int:
    v = int(hexcolor, 16)
    return v - (1 << 32) if v >= (1 << 31) else v


def screen_to_natural(xs, ys, Ws, Hs, rot):
    """Mirror OverlayService.screenToNatural: natural frame is (short, long) portrait."""
    short = min(Ws, Hs)
    long = max(Ws, Hs)
    if rot == 90:
        return (short - ys, xs)
    if rot == 270:
        return (ys, long - xs)
    return (xs, ys)  # 0 / 180 portrait


def make_zone(src_fx, src_fy, body_fx, body_fy, size, zoom, label, bg, Ws, Hs, rot, labelpos=LP_BOTTOM):
    # Source region centre and zone body centre, in screen px, mapped to natural coords.
    tx, ty = screen_to_natural(src_fx * Ws, src_fy * Hs, Ws, Hs, rot)
    bcx, bcy = screen_to_natural(body_fx * Ws, body_fy * Hs, Ws, Hs, rot)
    x = int(bcx - size / 2)
    y = int(bcy - size / 2)
    return {
        "id": str(uuid.uuid4()),
        "label": label,
        "x": x, "y": y,
        "width": int(size), "height": int(size),
        "targetX": int(tx), "targetY": int(ty),
        "enabled": True,
        "backgroundColor": signed(bg),
        "textColor": WHITE,
        "cornerRadius": 0,
        "textSize": 16,
        "opacity": 100,
        "targetStyle": 0, "targetSize": 100, "targetColor": 0, "targetOpacity": 100,
        "zoom": zoom,
        "labelPosition": labelpos,
    }


# Per-device zone layouts, expressed as screen fractions in that device's screenshot orientation.
# Each zone: (src_fx, src_fy, body_fx, body_fy, size_px, zoom, label, bg_hex, labelPosition)
PRESETS = {
    "phone": [
        (0.145, 0.375, 0.60, 0.235, 360, 3.4, "Boss target", "FFFF2D78", LP_BOTTOM),
        (0.79,  0.635, 0.40, 0.740, 400, 2.4, "Fine print",  "FF22D3EE", LP_BOTTOM),
    ],
    "tablet7": [
        (0.50, 0.357, 0.26, 0.245, 460, 3.4, "Boss target", "FFFF2D78", LP_BOTTOM),
        (0.86, 0.665, 0.35, 0.830, 500, 2.6, "Fine print",  "FF22D3EE", LP_BOTTOM),
    ],
    "tablet10": [
        (0.50, 0.356, 0.27, 0.360, 500, 3.4, "Boss target", "FFFF2D78", LP_BOTTOM),
        (0.93, 0.654, 0.66, 0.760, 470, 2.6, "Fine print",  "FF22D3EE", LP_BOTTOM),
    ],
    "wide": [
        (0.145, 0.375, 0.60, 0.235, 380, 3.4, "Boss target", "FFFF2D78", LP_BOTTOM),
        (0.78,  0.598, 0.40, 0.615, 420, 2.6, "Fine print",  "FF22D3EE", LP_BOTTOM),
    ],
}


def main():
    device, Ws, Hs, rot, out = sys.argv[1], int(sys.argv[2]), int(sys.argv[3]), int(sys.argv[4]), sys.argv[5]
    zones = [make_zone(*z[:8], Ws=Ws, Hs=Hs, rot=rot, labelpos=z[8]) for z in PRESETS[device]]
    pid = str(uuid.uuid4())
    profile = {"id": pid, "name": "Demo", "locked": False, "keys": zones}
    profiles_json = json.dumps([profile], separators=(",", ":"))

    body = (
        "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n"
        "<map>\n"
        f'    <string name="profiles">{escape(profiles_json)}</string>\n'
        f'    <string name="active_profile">{pid}</string>\n'
        '    <boolean name="magnify_live_video" value="false" />\n'
        '    <boolean name="square_corners_migrated" value="true" />\n'
        '    <boolean name="haptics_enabled" value="true" />\n'
        '    <boolean name="hide_on_home_enabled" value="true" />\n'
        "</map>\n"
    )
    with open(out, "w", encoding="utf-8") as f:
        f.write(body)
    print(f"wrote {out}: {len(zones)} zones for {device} ({Ws}x{Hs} rot{rot})")


if __name__ == "__main__":
    main()
