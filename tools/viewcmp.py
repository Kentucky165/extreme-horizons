"""Real vs LOD, the same view: how much of what the real chunks show the LODs show.

usage: python -I tools/viewcmp.py <dir> <name>[:<real name>] ...
  for each name: <dir>/<name>_lod.png (LODs, the player's render distance), <dir>/<real name>_real.png (real chunks
  out further, LODs off, the LOD view's fog held: harness foghold), optional <dir>/<real name>_mask.png (the LOD view
  with LOD fragments magenta: which pixels are LOD) and <dir>/<real name>_realmask.png (the real view's render distance
  with LODs on, magenta: the pixels still LOD there, past the real chunks - left out). <real name> defaults to <name>
  (a timeline: t20:a t40:a ... compares each early LOD view with the one real view)

Only pixels that are LOD in the LOD view and real in the real view count (the masks; without them, the frame). Per view:
  colour   mean CIE76 delta E between the two (a block's colour off by a shade is ~3-5, lava vs netherrack ~60)
  detail   edge energy of the LOD view / the real one (mean Sobel magnitude of the luminance): 1.0 = as busy as the
           real chunks, 0.3 = the plain smooth surface next to vines and glowstone
  bright   recall of the real view's bright features (glowstone, shroomlights, lava falls: pixels well above their
           surroundings) by bright pixels of the LOD view within 3 px
  match    share of pixels within delta E 10
A side-by-side (lod | real | |difference|) goes to <dir>/<name>_cmp.png.
"""
import sys
from pathlib import Path

import numpy as np
from PIL import Image


def lab(rgb):
    c = rgb.astype(np.float64) / 255.0
    c = np.where(c > 0.04045, ((c + 0.055) / 1.055) ** 2.4, c / 12.92)
    m = np.array([[0.4124, 0.3576, 0.1805], [0.2126, 0.7152, 0.0722], [0.0193, 0.1192, 0.9505]])
    xyz = c @ m.T / np.array([0.95047, 1.0, 1.08883])
    f = np.where(xyz > 0.008856, np.cbrt(xyz), 7.787 * xyz + 16 / 116)
    return np.stack([116 * f[..., 1] - 16, 500 * (f[..., 0] - f[..., 1]), 200 * (f[..., 1] - f[..., 2])], -1)


def sobel(lum):
    p = np.pad(lum, 1, mode="edge")
    gx = (p[:-2, 2:] + 2 * p[1:-1, 2:] + p[2:, 2:]) - (p[:-2, :-2] + 2 * p[1:-1, :-2] + p[2:, :-2])
    gy = (p[2:, :-2] + 2 * p[2:, 1:-1] + p[2:, 2:]) - (p[:-2, :-2] + 2 * p[:-2, 1:-1] + p[:-2, 2:])
    return np.hypot(gx, gy)


def box(a, r):
    """mean over a (2r+1)^2 box"""
    c = np.cumsum(np.cumsum(np.pad(a, ((r + 1, r), (r + 1, r)), mode="edge"), 0), 1)
    k = 2 * r + 1
    return (c[k:, k:] - c[:-k, k:] - c[k:, :-k] + c[:-k, :-k]) / (k * k)


def dilate(b, r):
    return box(b.astype(np.float64), r) > 0


def bright(lum):
    """pixels well above their surroundings and bright themselves: glowing blocks against the cavern"""
    return (lum > 55) & (lum - box(lum, 12) > 18)


def load(p):
    return np.asarray(Image.open(p).convert("RGB"))


def magenta(p, shape):
    m = load(p)[: shape[0], : shape[1]].astype(int)
    return (m[..., 0] > 200) & (m[..., 1] < 60) & (m[..., 2] > 200)


def compare(d, spec):
    name, _, real = spec.partition(":")
    real = real or name
    a, b = load(d / f"{name}_lod.png"), load(d / f"{real}_real.png")
    if a.shape != b.shape:
        h, w = min(a.shape[0], b.shape[0]), min(a.shape[1], b.shape[1])
        a, b = a[:h, :w], b[:h, :w]
    mp, rp = d / f"{real}_mask.png", d / f"{real}_realmask.png"
    mask = magenta(mp, a.shape) if mp.exists() else np.ones(a.shape[:2], bool)
    if rp.exists():
        mask &= ~magenta(rp, a.shape)
    # the hotbar / hand area is not the world
    mask[int(a.shape[0] * 0.9):, :] = False
    n = int(mask.sum())
    if n < 1000:
        return f"{name}: only {n} LOD pixels"
    la, lb = lab(a), lab(b)
    de = np.sqrt(((la - lb) ** 2).sum(-1))
    lum_a, lum_b = la[..., 0] * 2.55, lb[..., 0] * 2.55
    ea, eb = sobel(lum_a), sobel(lum_b)
    detail = ea[mask].mean() / max(1e-6, eb[mask].mean())
    ba, bb = bright(lum_a) & mask, bright(lum_b) & mask
    recall = (bb & dilate(ba, 3)).sum() / max(1, bb.sum())
    precision = (ba & dilate(bb, 3)).sum() / max(1, ba.sum())
    out = np.concatenate([a, b, np.clip(de * 4, 0, 255).astype(np.uint8)[..., None].repeat(3, -1)], 1)
    out[:, : a.shape[1]][~mask] //= 3
    Image.fromarray(out).resize((out.shape[1] // 2, out.shape[0] // 2)).save(d / f"{name}_cmp.png")
    return (f"{name}: {n / mask.size:.0%} LOD pixels | colour dE {de[mask].mean():.1f} | match {np.mean(de[mask] < 10):.0%} | "
            f"detail {detail:.2f} (edge {ea[mask].mean():.1f} vs {eb[mask].mean():.1f}) | bright recall {recall:.0%} precision {precision:.0%} "
            f"({int(bb.sum())} real / {int(ba.sum())} lod px)")


def main():
    d = Path(sys.argv[1])
    for name in sys.argv[2:]:
        print(compare(d, name))


if __name__ == "__main__":
    main()
