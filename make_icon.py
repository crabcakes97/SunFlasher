#!/usr/bin/env python3
"""SunFlasher launcher icon renderer.

Design: deep-space background (#0B0614, the app page bg) with a
retro solar disc — radial gradient amber core to magenta edge,
two dark horizon bands cut near the bottom, soft outer glow.
Drawn only, no emoji.

Renders legacy mipmap PNGs (square + round) at all densities and
the xxxhdpi adaptive foreground PNG (transparent, sun in the safe
zone). Supersampled 4x then downscaled for clean edges.
"""
import math
import os

from PIL import Image, ImageDraw, ImageFilter

ROOT = os.path.expanduser("~/workspace/sunflasher-app")
BG = (11, 6, 20, 255)            # #0B0614
CORE = (255, 226, 154)           # #FFE29A
MID = (255, 158, 44)             # #FF9E2C
EDGE = (255, 78, 122)            # #FF4E7A

SS = 4  # supersample factor


def lerp(a, b, t):
    return tuple(round(a[i] + (b[i] - a[i]) * t) for i in range(3))


def sun_color(t):
    """t: 0 at center-top, 1 at rim."""
    if t < 0.55:
        return lerp(CORE, MID, t / 0.55)
    return lerp(MID, EDGE, (t - 0.55) / 0.45)


def draw_sun(size, transparent_bg=False, scale=1.0):
    s = size * SS
    img = Image.new("RGBA", (s, s), (0, 0, 0, 0) if transparent_bg else BG)
    cx, cy = s / 2, s / 2
    r = s * 0.34 * scale

    # glow
    glow = Image.new("RGBA", (s, s), (0, 0, 0, 0))
    gd = ImageDraw.Draw(glow)
    gr = r * 1.45
    gd.ellipse([cx - gr, cy - gr, cx + gr, cy + gr], fill=EDGE + (110,))
    glow = glow.filter(ImageFilter.GaussianBlur(s * 0.05))
    img.alpha_composite(glow)

    # disc: concentric rings from rim to center (gradient)
    d = ImageDraw.Draw(img)
    steps = 60
    for i in range(steps, 0, -1):
        t = i / steps
        rr = r * t
        # offset light toward top-left
        ox = -r * 0.18 * (1 - t)
        oy = -r * 0.18 * (1 - t)
        col = sun_color(t) + (255,)
        d.ellipse([cx + ox - rr, cy + oy - rr, cx + ox + rr, cy + oy + rr], fill=col)

    # horizon bands (retro sun cut)
    band_col = (0, 0, 0, 0) if transparent_bg else BG
    for fy, fh in ((0.38, 0.09), (0.60, 0.14)):
        y0 = cy + r * fy
        y1 = y0 + r * fh
        if transparent_bg:
            # punch transparent bands via mask
            mask = Image.new("L", (s, s), 255)
            md = ImageDraw.Draw(mask)
            md.rectangle([cx - r, y0, cx + r, y1], fill=0)
            img.putalpha(Image.composite(img.getchannel("A"), Image.new("L", (s, s), 0), mask))
        else:
            d.rectangle([cx - r, y0, cx + r, y1], fill=band_col)
    return img.resize((size, size), Image.LANCZOS)


def round_crop(img):
    size = img.size[0]
    mask = Image.new("L", (size, size), 0)
    d = ImageDraw.Draw(mask)
    d.ellipse([0, 0, size, size], fill=255)
    out = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    out.paste(img, (0, 0), mask)
    return out


DENSITIES = {
    "mdpi": 48,
    "hdpi": 72,
    "xhdpi": 96,
    "xxhdpi": 144,
    "xxxhdpi": 192,
}


def main():
    for name, size in DENSITIES.items():
        folder = os.path.join(ROOT, "res", f"mipmap-{name}")
        os.makedirs(folder, exist_ok=True)
        square = draw_sun(size)
        square.save(os.path.join(folder, "ic_launcher.png"))
        round_crop(square).save(os.path.join(folder, "ic_launcher_round.png"))
        print(f"{name}: {size}px")
    # adaptive foreground (xxxhdpi, 432px, sun in safe zone)
    folder = os.path.join(ROOT, "res", "mipmap-xxxhdpi")
    fg = draw_sun(432, transparent_bg=True, scale=0.78)
    fg.save(os.path.join(folder, "ic_launcher_foreground.png"))
    print("foreground: 432px")


if __name__ == "__main__":
    main()
