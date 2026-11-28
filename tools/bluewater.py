"""Frames of a burst where LOD water (harness dhdebug 2: drawn solid blue) covers the near field (lower 45% of the
screen) - the LOD's water over real water. usage: python -I tools/bluewater.py <results dir> [prefix]"""
import glob
import os
import sys

import numpy as np
from PIL import Image

d = sys.argv[1]
pre = sys.argv[2] if len(sys.argv) > 2 else ''
hits = 0
files = sorted(glob.glob(os.path.join(d, pre + '*_[0-9][0-9].png')))
for f in files:
    a = np.asarray(Image.open(f).convert('RGB')).astype(np.int16)
    h = a.shape[0]
    near = a[int(h * 0.55):]
    r, g, b = near[..., 0], near[..., 1], near[..., 2]
    blue = ((b > r + 70) & (b > g + 45)).sum()
    if blue > 2000:
        hits += 1
        print('%-16s blue near-field pixels %d' % (os.path.basename(f), blue))
print('%d of %d frames with LOD water over the near field' % (hits, len(files)))
