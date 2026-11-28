"""Pixel differences between screenshots of one view: for each A:B pair, pixels whose largest channel difference is
over 8 / 24 / 64, and the largest difference. Run with an off/off pair too: that is the noise floor (TAA, animation).
usage: python -I tools/pixdiff.py <dir> a:b [c:d ...]   (names without .png)"""
import sys
from pathlib import Path

import numpy as np
from PIL import Image

d = Path(sys.argv[1])
for pair in sys.argv[2:]:
    a, b = pair.split(':')
    x = np.asarray(Image.open(d / (a + '.png')).convert('RGB')).astype(np.int16)
    y = np.asarray(Image.open(d / (b + '.png')).convert('RGB')).astype(np.int16)
    if x.shape != y.shape:
        print('%-24s size differs %s %s' % (pair, x.shape, y.shape))
        continue
    m = np.abs(x - y).max(axis=2)
    print('%-24s >8 %7d  >24 %7d  >64 %7d  max %3d' % (pair, (m > 8).sum(), (m > 24).sum(), (m > 64).sum(), m.max()))
