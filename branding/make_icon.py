"""Extreme Horizons icon / logo / banner from real in-game screenshots (R144).
The mark: a sun ring cut by the horizon line, its lower half stepped like blocky terrain. Flat white, no glow."""
import os
from PIL import Image, ImageDraw, ImageFont, ImageFilter, ImageChops

OUT = os.path.dirname(os.path.abspath(__file__))
R = os.environ.get("EH_SCREENSHOTS", "results/")  # the harness screenshots (results/<run>/<shot>.png)
FONT = os.environ.get("EH_FONT", "C:/Windows/Fonts/bahnschrift.ttf")  # Bahnschrift (Windows)
SS = 4  # supersampling


def font(size, style="Bold Condensed"):
    f = ImageFont.truetype(FONT, size)
    f.set_variation_by_name(style)
    return f


def mark(size, color=(255, 255, 255, 255)):
    """the emblem on a transparent square: a half-set sun (ring above the horizon line only) behind a mountain built
    of blocks (whole-block steps), standing on a long horizon line"""
    S = size * SS
    alpha = Image.new("L", (S, S), 0)
    d = ImageDraw.Draw(alpha)
    cx = S / 2
    base = S * 0.66          # the horizon line
    r = S * 0.37             # sun radius
    w = S * 0.04             # ring stroke
    scx = cx
    # the sun: a ring, upper half only (the rest is below the horizon)
    ring = Image.new("L", (S, S), 0)
    ImageDraw.Draw(ring).ellipse((scx - r, base - r, scx + r, base + r), outline=255, width=int(w))
    ring.paste(0, (0, int(base), S, S))
    # the mountain inside the ring, clear of it: block columns (unit = one block), the peak left of centre
    u = S * 0.043
    cols = [1, 2, 2, 3, 4, 5, 4, 3, 3, 2, 1]
    x0 = cx - len(cols) * u / 2 - u * 0.5
    mountain = Image.new("L", (S, S), 0)
    md = ImageDraw.Draw(mountain)
    for i, h in enumerate(cols):
        md.rectangle((x0 + i * u, base - h * u, x0 + (i + 1) * u, base), fill=255)
    alpha = ImageChops.lighter(ring, mountain)
    # horizon line, longer than everything
    d = ImageDraw.Draw(alpha)
    lw = w * 0.85
    d.rectangle((cx - S * 0.46, base, cx + S * 0.46, base + lw), fill=255)
    im = Image.new("RGBA", (S, S), color)
    im.putalpha(alpha)
    im = im.crop(im.getbbox())
    # back onto a square, centred
    sq = Image.new("RGBA", (max(im.size), max(im.size)), (0, 0, 0, 0))
    sq.alpha_composite(im, ((sq.width - im.width) // 2, (sq.height - im.height) // 2))
    return sq.resize((size, size), Image.LANCZOS)


def text_img(txt, size, tracking=0.0, style="Bold Condensed", color=(255, 255, 255, 255)):
    f = font(size * SS, style)
    # measure with tracking
    widths = [f.getlength(ch) for ch in txt]
    total = sum(widths) + tracking * size * SS * (len(txt) - 1)
    asc, desc = f.getmetrics()
    im = Image.new("RGBA", (int(total) + 4, asc + desc), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    x = 0
    for ch, wch in zip(txt, widths):
        d.text((x, 0), ch, font=f, fill=color)
        x += wch + tracking * size * SS
    bbox = im.getbbox()
    im = im.crop(bbox)
    return im.resize((max(1, im.width // SS), max(1, im.height // SS)), Image.LANCZOS)


def shadowed(layer, radius, opacity):
    """a soft dark shadow under a white layer (legibility on bright skies), no glow"""
    a = layer.split()[3].filter(ImageFilter.GaussianBlur(radius))
    sh = Image.new("RGBA", layer.size, (10, 12, 22, 0))
    sh.putalpha(a.point(lambda v: int(v * opacity)))
    out = Image.new("RGBA", layer.size, (0, 0, 0, 0))
    out.alpha_composite(sh)
    out.alpha_composite(layer)
    return out


def grade(img, bottom_dark=0.45, top_dark=0.0):
    """a gentle vertical darkening (like an ND grad) so white type reads; keeps the photo natural"""
    w, h = img.size
    grad = Image.new("L", (1, h))
    for y in range(h):
        t = y / (h - 1)
        a = max(0.0, (t - 0.45) / 0.55) ** 1.6 * bottom_dark + max(0.0, (0.25 - t) / 0.25) ** 2 * top_dark
        grad.putpixel((0, y), int(255 * a))
    grad = grad.resize((w, h))
    dark = Image.new("RGB", (w, h), (8, 10, 20))
    return Image.composite(dark, img, grad)


def icon(src, x0, name, size=512, bottom_dark=0.55):
    im = Image.open(R + src).convert("RGB")
    sq = im.crop((x0, 0, x0 + 1440, 1440)).resize((size * 2, size * 2), Image.LANCZOS)
    sq = grade(sq, bottom_dark=bottom_dark)
    S2 = size * 2
    canvas = sq.convert("RGBA")
    m = mark(int(S2 * 0.30))
    t1 = text_img("EXTREME", int(S2 * 0.060), tracking=0.42, style="SemiBold Condensed")
    t2 = text_img("HORIZONS", int(S2 * 0.135), tracking=0.06)
    block_h = m.height + int(S2 * 0.02) + t1.height + int(S2 * 0.018) + t2.height
    y = S2 - block_h - int(S2 * 0.075)
    layer = Image.new("RGBA", (S2, S2), (0, 0, 0, 0))
    layer.alpha_composite(m, ((S2 - m.width) // 2, y))
    y += m.height + int(S2 * 0.02)
    layer.alpha_composite(t1, ((S2 - t1.width) // 2, y))
    y += t1.height + int(S2 * 0.018)
    layer.alpha_composite(t2, ((S2 - t2.width) // 2, y))
    canvas.alpha_composite(shadowed(layer, S2 * 0.012, 0.55))
    out = canvas.convert("RGB").resize((size, size), Image.LANCZOS)
    out.save(os.path.join(OUT, name))
    return out


def banner(src, name, w=1280, h=640, crop=None):
    im = Image.open(R + src).convert("RGB")
    if crop:
        im = im.crop(crop)
    im = im.resize((w * 2, h * 2), Image.LANCZOS)
    im = grade(im, bottom_dark=0.62)
    W, H = w * 2, h * 2
    canvas = im.convert("RGBA")
    m = mark(int(H * 0.26))
    t1 = text_img("EXTREME", int(H * 0.075), tracking=0.45, style="SemiBold Condensed")
    t2 = text_img("HORIZONS", int(H * 0.17), tracking=0.06)
    gap = int(H * 0.035)
    tw = max(t1.width, t2.width)
    total_w = m.width + gap + tw
    x = (W - total_w) // 2
    ycen = int(H * 0.74)
    layer = Image.new("RGBA", (W, H), (0, 0, 0, 0))
    layer.alpha_composite(m, (x, ycen - m.height // 2))
    tx = x + m.width + gap
    th = t1.height + int(H * 0.02) + t2.height
    ty = ycen - th // 2
    layer.alpha_composite(t1, (tx + (tw - t1.width) // 2, ty))
    layer.alpha_composite(t2, (tx + (tw - t2.width) // 2, ty + t1.height + int(H * 0.02)))
    canvas.alpha_composite(shadowed(layer, H * 0.012, 0.55))
    canvas.convert("RGB").resize((w, h), Image.LANCZOS).save(os.path.join(OUT, name))


if __name__ == "__main__":
    mark(512).save(os.path.join(OUT, "logo_mark.png"))
    a = icon("1128-013955-U_cine3/f_night_n.png", 700, "icon_aurora.png", bottom_dark=0.35)
    b = icon("1128-013955-U_cine3/e_high_w.png", 250, "icon_horizon.png")
    c = icon("1128-013520-U_cine2/c_wsw.png", 900, "icon_peak.png")
    d = icon("1128-013955-U_cine3/e_high_sw.png", 560, "icon_ridge.png")
    banner("1128-013955-U_cine3/e_high_w.png", "banner_horizon.png", crop=(0, 160, 2560, 1440))
    banner("1128-013955-U_cine3/f_night_n.png", "banner_aurora.png", crop=(0, 0, 2560, 1280))
    # preview sheet: the four icons + each at the sizes Mod Menu / a launcher show
    sheet = Image.new("RGB", (512 * 4 + 30, 512 + 140), (24, 24, 30))
    for i, ic in enumerate([a, b, c, d]):
        x = i * (512 + 10)
        sheet.paste(ic, (x, 0))
        for j, s in enumerate([128, 64, 32]):
            sheet.paste(ic.resize((s, s), Image.LANCZOS), (x + j * 140, 512 + 6))
    sheet.save(os.path.join(OUT, "icons_preview.png"))
    print("done")
