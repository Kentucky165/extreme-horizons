"""LOD fidelity: compare LOD screenshots against the real-chunk screenshot of the same view.

usage: python tools/fidelity.py <results dir> [pairs...]
default pairs: a_seed/b_exact vs c_real, and the *_hi variants.

Two numbers per pair, over terrain pixels (sky excluded, using the real shot):
  mae8   mean absolute RGB difference after 8x8 block averaging (tolerates sub-voxel shifts and texture noise;
         what a viewer perceives as "something moved/changed")
  big8   share of 8x8 blocks whose mean colour differs by more than 24 (visible changes: a tree that is not there)
Writes <name>_vs_<real>.png: top LOD, middle real, bottom the changed blocks in magenta over the real shot.
"""
import sys
import os
import numpy as np
from PIL import Image


def load(p):
    return np.asarray(Image.open(p).convert('RGB')).astype(np.float32)


def block_mean(a, k=8):
    h, w, _ = a.shape
    h2, w2 = h // k * k, w // k * k
    return a[:h2, :w2].reshape(h2 // k, k, w2 // k, k, 3).mean(axis=(1, 3))


def sky_mask(real):
    # sky: bright and bluish, in the upper part; terrain is everything else
    r, g, b = real[..., 0], real[..., 1], real[..., 2]
    sky = (b > 150) & (b > r + 20) & (b >= g)
    return ~sky


def compare(d, lod_name, real_name):
    lod = load(os.path.join(d, lod_name + '.png'))
    real = load(os.path.join(d, real_name + '.png'))
    if lod.shape != real.shape:
        return None
    k = 8
    lb, rb = block_mean(lod, k), block_mean(real, k)
    terrain = block_mean(sky_mask(real)[..., None].repeat(3, axis=2).astype(np.float32), k)[..., 0] > 0.5
    diff = np.abs(lb - rb).mean(axis=2)
    mae = float(diff[terrain].mean()) if terrain.any() else 0.0
    big = float((diff[terrain] > 24).mean()) if terrain.any() else 0.0
    vis = real.copy()
    bigmask = np.zeros(diff.shape, bool)
    bigmask[terrain] = diff[terrain] > 24
    up = np.kron(bigmask, np.ones((k, k), bool))
    vis[:up.shape[0], :up.shape[1]][up] = vis[:up.shape[0], :up.shape[1]][up] * 0.4 + np.array([255, 0, 255]) * 0.6
    h, w, _ = real.shape
    out = Image.new('RGB', (w // 2, h * 3 // 2))
    for i, a in enumerate((lod, real, vis)):
        out.paste(Image.fromarray(a.astype(np.uint8)).resize((w // 2, h // 2)), (0, i * (h // 2)))
    out.save(os.path.join(d, f'{lod_name}_vs_{real_name}.png'))
    return mae, big


def main():
    d = sys.argv[1]
    pairs = sys.argv[2:] or ['a_seed:c_real', 'b_exact:c_real', 'a_seed_hi:c_real_hi', 'b_exact_hi:c_real_hi']
    for p in pairs:
        lod, real = p.split(':')
        if not (os.path.exists(os.path.join(d, lod + '.png')) and os.path.exists(os.path.join(d, real + '.png'))):
            continue
        r = compare(d, lod, real)
        if r:
            print(f'{lod:>12} vs {real:<10} mae8={r[0]:6.2f}  big8={r[1] * 100:5.1f}%')


if __name__ == '__main__':
    main()
