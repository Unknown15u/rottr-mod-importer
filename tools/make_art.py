#!/usr/bin/env python3
"""Generate ROTTR-themed artwork: launcher icon + main background.

Original vector-style illustration (ice peaks, aurora, climber silhouette
with bow and ice axe, ruins) drawn with PIL at high resolution.
Outputs into app/src/main/res.
"""
import math
import os
import random

from PIL import Image, ImageDraw, ImageFilter

random.seed(16)
RES = os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "res")


def lerp(a, b, t):
    return tuple(int(a[i] + (b[i] - a[i]) * t) for i in range(3))


def vgrad(w, h, top, bottom):
    img = Image.new("RGB", (w, h))
    d = ImageDraw.Draw(img)
    for y in range(h):
        d.line([(0, y), (w, y)], fill=lerp(top, bottom, y / max(h - 1, 1)))
    return img


def ridge(d, w, base_y, amp, color, seed, snow=None, snow_frac=0.35):
    rnd = random.Random(seed)
    pts = [(0, base_y)]
    x = 0
    peaks = []
    while x < w:
        x += rnd.randint(w // 14, w // 7)
        y = base_y - rnd.randint(int(amp * 0.35), amp)
        pts.append((min(x, w), y))
        peaks.append((min(x, w), y))
        x += rnd.randint(w // 16, w // 9)
        pts.append((min(x, w), base_y - rnd.randint(0, int(amp * 0.25))))
    pts += [(w, base_y), (w, base_y + amp * 2), (0, base_y + amp * 2)]
    d.polygon(pts, fill=color)
    if snow:
        for (px, py) in peaks:
            s = amp * snow_frac
            d.polygon([(px, py), (px - s * 0.55, py + s), (px - s * 0.15, py + s * 0.72),
                       (px + s * 0.18, py + s * 0.95), (px + s * 0.55, py + s)], fill=snow)
    return pts


def aurora(img, cx, cy, w, h, color, alpha=70):
    layer = Image.new("RGBA", img.size, (0, 0, 0, 0))
    d = ImageDraw.Draw(layer)
    for i in range(46):
        t = i / 46
        x = cx - w / 2 + w * t
        y = cy + math.sin(t * math.pi * 1.6) * h * 0.35
        d.line([(x, y), (x + w * 0.02, y + h)], fill=color + (alpha,), width=max(2, int(w // 90)))
    layer = layer.filter(ImageFilter.GaussianBlur(max(1, int(w // 60))))
    img.paste(Image.alpha_composite(img.convert("RGBA"), layer).convert("RGB"), (0, 0))


def snowfall(d, w, h, n, max_r=3):
    rnd = random.Random(7)
    for _ in range(n):
        x, y = rnd.uniform(0, w), rnd.uniform(0, h)
        r = rnd.uniform(0.6, max_r)
        a = rnd.randint(90, 230)
        d.ellipse([x - r, y - r, x + r, y + r], fill=(235, 246, 250, a))


def climber(d, cx, feet_y, s, color=(6, 14, 20, 255), accent=(196, 48, 49, 255)):
    """Silhouette: ponytail, bow on back, one ice axe raised. s = height px."""
    u = s / 100.0
    hip = (cx, feet_y - 46 * u)
    shoulder = (cx + 2 * u, feet_y - 76 * u)
    head = (cx + 4 * u, feet_y - 88 * u)
    lw = max(3, int(7.5 * u))
    # legs (one bent forward on the rock)
    d.line([hip, (cx - 13 * u, feet_y - 24 * u), (cx - 17 * u, feet_y)], fill=color, width=lw, joint="curve")
    d.line([hip, (cx + 15 * u, feet_y - 27 * u), (cx + 13 * u, feet_y - 2 * u)], fill=color, width=lw, joint="curve")
    # torso
    d.line([hip, shoulder], fill=color, width=int(lw * 1.5), joint="curve")
    # bow on the back (arc + string)
    bow_c = (cx - 9 * u, feet_y - 62 * u)
    d.arc([bow_c[0] - 15 * u, bow_c[1] - 30 * u, bow_c[0] + 15 * u, bow_c[1] + 30 * u],
          start=95, end=265, fill=color, width=max(2, int(3 * u)))
    d.line([(bow_c[0] - 1 * u, bow_c[1] - 30 * u), (bow_c[0] - 1 * u, bow_c[1] + 30 * u)],
           fill=color, width=max(1, int(1.4 * u)))
    # quiver strap accent
    d.line([(cx - 4 * u, feet_y - 74 * u), (cx + 6 * u, feet_y - 50 * u)], fill=accent, width=max(2, int(3.4 * u)))
    # arm down holding rope
    d.line([shoulder, (cx - 15 * u, feet_y - 58 * u), (cx - 19 * u, feet_y - 40 * u)],
           fill=color, width=int(lw * 0.8), joint="curve")
    # arm raised with ice axe
    hand = (cx + 24 * u, feet_y - 96 * u)
    d.line([shoulder, (cx + 17 * u, feet_y - 86 * u), hand], fill=color, width=int(lw * 0.8), joint="curve")
    d.line([hand, (hand[0] + 3 * u, hand[1] - 17 * u)], fill=color, width=max(2, int(3.6 * u)))
    d.arc([hand[0] - 12 * u, hand[1] - 27 * u, hand[0] + 16 * u, hand[1] - 6 * u],
          start=180, end=345, fill=color, width=max(2, int(4 * u)))
    # head + ponytail
    r = 8.5 * u
    d.ellipse([head[0] - r, head[1] - r, head[0] + r, head[1] + r], fill=color)
    d.polygon([(head[0] - 6 * u, head[1] - 6 * u), (head[0] - 17 * u, head[1] + 4 * u),
               (head[0] - 21 * u, head[1] + 24 * u), (head[0] - 12 * u, head[1] + 25 * u),
               (head[0] - 6 * u, head[1] + 8 * u)], fill=color)
    # rope trailing down the rock (red accent)
    rope = [(cx - 19 * u, feet_y - 40 * u), (cx - 30 * u, feet_y - 18 * u),
            (cx - 26 * u, feet_y + 8 * u), (cx - 38 * u, feet_y + 30 * u)]
    d.line(rope, fill=accent, width=max(2, int(2.6 * u)), joint="curve")


def scene(w, h, icon=False):
    img = vgrad(w, h, (10, 30, 46), (4, 12, 18))
    aurora(img, w * 0.5, h * 0.06, w * 1.15, h * 0.30, (64, 200, 190), 46)
    aurora(img, w * 0.62, h * 0.03, w * 0.9, h * 0.22, (127, 200, 219), 34)
    d = ImageDraw.Draw(img, "RGBA")
    # moon with glow
    mx, my, mr = w * (0.70 if icon else 0.76), h * (0.30 if icon else 0.16), w * (0.21 if icon else 0.13)
    for i in range(6, 0, -1):
        d.ellipse([mx - mr * (1 + i * 0.16), my - mr * (1 + i * 0.16),
                   mx + mr * (1 + i * 0.16), my + mr * (1 + i * 0.16)],
                  fill=(190, 225, 240, 14))
    d.ellipse([mx - mr, my - mr, mx + mr, my + mr], fill=(228, 242, 248, 255))
    d.ellipse([mx - mr * 0.55, my - mr * 0.4, mx - mr * 0.1, my + mr * 0.05], fill=(205, 226, 238, 255))
    d.ellipse([mx + mr * 0.15, my + mr * 0.25, mx + mr * 0.5, my + mr * 0.6], fill=(210, 230, 240, 255))
    # mountain layers
    ridge(d, w, h * (0.72 if icon else 0.46), int(h * 0.30), (24, 52, 70, 255), 3,
          snow=(150, 190, 208, 255))
    ridge(d, w, h * (0.84 if icon else 0.60), int(h * 0.30), (14, 34, 48, 255), 11,
          snow=(110, 155, 180, 255))
    # foreground rocky ridge the climber stands on
    fy = h * (0.80 if icon else 0.80)
    d.polygon([(0, h), (0, fy + h * 0.10), (w * 0.30, fy + h * 0.035), (w * 0.46, fy),
               (w * 0.62, fy + h * 0.05), (w * 0.85, fy + h * 0.09), (w, fy + h * 0.07), (w, h)],
              fill=(7, 17, 24, 255))
    # ice sheen on the ridge edge
    d.line([(0, fy + h * 0.10), (w * 0.30, fy + h * 0.035), (w * 0.46, fy),
            (w * 0.62, fy + h * 0.05), (w * 0.85, fy + h * 0.09), (w, fy + h * 0.07)],
           fill=(127, 200, 219, 200), width=max(2, w // 300))
    if not icon:
        # ruined columns silhouettes at the bottom corners
        col = (5, 12, 17, 235)
        for (x0, ch) in [(w * 0.015, h * 0.16), (w * 0.085, h * 0.11),
                         (w * 0.90, h * 0.13), (w * 0.965, h * 0.18)]:
            cw = w * 0.045
            d.rectangle([x0, h - ch, x0 + cw, h], fill=col)
            d.rectangle([x0 - cw * 0.25, h - ch - h * 0.012, x0 + cw * 1.25, h - ch], fill=col)
            for i in range(1, 4):
                d.line([(x0 + cw * i / 4, h - ch), (x0 + cw * i / 4, h)],
                       fill=(20, 40, 54, 160), width=max(1, w // 500))
    climber(d, w * 0.46, fy + h * 0.004, h * (0.34 if icon else 0.17))
    snowfall(d, w, h, 260 if icon else 420, max_r=w / 320)
    return img


def main():
    os.makedirs(os.path.join(RES, "drawable-nodpi"), exist_ok=True)
    # Icon master + adaptive foreground (full-bleed art) + legacy mipmaps
    icon = scene(1024, 1024, icon=True)
    icon.save(os.path.join(RES, "drawable-nodpi", "ic_launcher_foreground.png"))
    for folder, size in [("mipmap-mdpi", 48), ("mipmap-hdpi", 72), ("mipmap-xhdpi", 96),
                         ("mipmap-xxhdpi", 144), ("mipmap-xxxhdpi", 192)]:
        os.makedirs(os.path.join(RES, folder), exist_ok=True)
        icon.resize((size, size), Image.LANCZOS).save(os.path.join(RES, folder, "ic_launcher.png"))
    # Main background (portrait)
    bg = scene(1080, 2400)
    # darken overall so cards/text stay readable
    dark = Image.new("RGB", bg.size, (3, 9, 13))
    bg = Image.blend(bg, dark, 0.42)
    bg.save(os.path.join(RES, "drawable-nodpi", "bg_main.jpg"), quality=88)
    print("art done")


if __name__ == "__main__":
    main()
