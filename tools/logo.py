"""
Extreme Horizons logo: a voxel sunset. Mountain ridges step back to the horizon and get blockier with distance
(8, 4, 2 px steps on a 64 px grid) - what the mod does to terrain. Drawn on a 64 x 64 grid, scaled 2x / 8x with
nearest neighbour (crisp pixels in Mod Menu at any size).

python tools/logo.py  ->  mod/src/main/resources/assets/extremehorizons/icon.png (128 px) + tools/logo-512.png
"""
import math
import os
import random

from PIL import Image

N = 64
HERE = os.path.dirname(os.path.abspath(__file__))
OUT_ICON = os.path.join(HERE, '..', 'mod', 'src', 'main', 'resources', 'assets', 'extremehorizons', 'icon.png')
OUT_BIG = os.path.join(HERE, 'logo-512.png')


def lerp(a, b, t):
    return tuple(round(a[i] + (b[i] - a[i]) * t) for i in range(3))


def grad(stops, t):
    for i in range(len(stops) - 1):
        t0, c0 = stops[i]
        t1, c1 = stops[i + 1]
        if t <= t1:
            return lerp(c0, c1, (t - t0) / max(1e-9, t1 - t0))
    return stops[-1][1]


SKY = [(0.0, (22, 18, 58)), (0.35, (70, 32, 110)), (0.62, (196, 72, 108)), (0.80, (250, 146, 84)), (1.0, (255, 214, 120))]
HORIZON = 40  # sky ends here (rows below are terrain / glow)


def ridge(peaks, step, base):
    """heights per column: mountain peaks (x, height above base, slope), sampled every `step` columns and stepped
    to `step` rows - big blocks far away, small ones near (coarser LOD with distance)"""
    hs = []
    for x in range(N):
        sx = (x // step) * step + step / 2
        top = 0.0
        for (px, ph, sl) in peaks:
            top = max(top, ph - sl * abs(sx - px))
        h = base - top
        hs.append(int(round(h / step)) * step)
    return hs


def main():
    img = Image.new('RGB', (N, N))
    px = img.load()
    # sky with dithered bands (pixel-art gradient)
    for y in range(N):
        for x in range(N):
            t = y / HORIZON
            d = ((x * 7 + y * 13) % 4) / 4 - 0.375
            px[x, y] = grad(SKY, min(1, max(0, t + d * 0.035)))
    # a few stars high up
    for (sx, sy, br) in [(9, 6, 1.0), (21, 11, 0.6), (40, 5, 0.8), (55, 12, 0.6), (31, 3, 0.5), (49, 20, 0.45)]:
        px[sx, sy] = lerp(px[sx, sy], (255, 250, 230), br)
    # sun: a disc sitting on the horizon, banded like a retro sunset
    cx, cy, r = 32, 37, 15
    for y in range(N):
        for x in range(N):
            dx, dy = x + 0.5 - cx, y + 0.5 - cy
            dd = math.hypot(dx, dy)
            if dd <= r:
                t = (y - (cy - r)) / (2 * r)
                c = grad([(0, (255, 244, 170)), (0.5, (255, 196, 92)), (1, (255, 120, 70))], t)
                # cut bands across the lower half
                if y > cy - 3 and (y - cy + 3) % 4 == 3:
                    continue
                px[x, y] = c
            elif dd <= r + 2.5:
                glow = 1 - (dd - r) / 2.5
                px[x, y] = lerp(px[x, y], (255, 190, 110), 0.35 * glow)
    # ridges, far to near: coarser steps far away, finer near (the LOD idea)
    layers = [
        # far: big blocks, tall snowy peaks
        dict(peaks=[(14, 30, 1.45), (48, 34, 1.35)], step=4, base=50, top=(236, 220, 244), body=(150, 108, 178), deep=(112, 80, 150), snow=7),
        # middle: half the block size
        dict(peaks=[(30, 20, 1.25), (62, 14, 1.1), (-2, 13, 1.0)], step=2, base=55, top=(170, 140, 206), body=(96, 70, 140), deep=(52, 40, 96), snow=0),
        # near: single pixels, grassy hills
        dict(peaks=[(44, 11, 0.55), (8, 9, 0.5)], step=1, base=63, top=(126, 214, 112), body=(44, 96, 72), deep=(16, 34, 36), snow=0),
    ]
    for L in layers:
        hs = ridge(L['peaks'], L['step'], L['base'])
        peak = min(hs)
        for x in range(N):
            h = max(6, min(N - 2, hs[x]))
            for y in range(h, N):
                t = (y - h) / 20
                c = lerp(L['body'], L['deep'], min(1, t))
                if L['snow'] and y < peak + L['snow'] + (y - h) // 3:
                    c = lerp(L['top'], L['body'], min(1, (y - peak) / (L['snow'] * 1.6)))
                elif y < h + max(1, L['step'] // 2):
                    c = L['top']
                # block seams on the blocky layers
                if L['step'] >= 2 and (x % L['step'] == 0 or (y - L['base']) % L['step'] == 0) and y > h:
                    c = lerp(c, (0, 0, 0), 0.10)
                px[x, y] = c
    # rounded-corner frame: transparent corners, dark rim
    out = Image.new('RGBA', (N, N))
    o = out.load()
    rad = 9
    for y in range(N):
        for x in range(N):
            ex = max(0, rad - x - 0.5, x + 0.5 - (N - rad))
            ey = max(0, rad - y - 0.5, y + 0.5 - (N - rad))
            dist = math.hypot(ex, ey)
            if dist > rad:
                continue
            c = px[x, y]
            if dist > rad - 1.2 or x == 0 or y == 0 or x == N - 1 or y == N - 1:
                c = (14, 12, 30)
            o[x, y] = c + (255,)
    os.makedirs(os.path.dirname(OUT_ICON), exist_ok=True)
    out.resize((128, 128), Image.NEAREST).save(OUT_ICON)
    out.resize((512, 512), Image.NEAREST).save(OUT_BIG)
    print('wrote', os.path.normpath(OUT_ICON), 'and', OUT_BIG)


if __name__ == '__main__':
    main()
