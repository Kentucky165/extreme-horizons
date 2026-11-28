# one-frame pops in a burst taken while the camera turns: a pixel that differs from both neighbouring frames (each
# aligned to it by the best horizontal shift) while the two neighbours agree. Usage: popcount.py <prefix> [n]
import sys, glob
import numpy as np
from PIL import Image

def load(f):
    return np.asarray(Image.open(f).convert('L').resize((640, 360)), dtype=np.int16)

def shift(a, dx):
    out = np.full_like(a, -1000)
    if dx > 0:
        out[:, dx:] = a[:, :-dx]
    elif dx < 0:
        out[:, :dx] = a[:, -dx:]
    else:
        out[:] = a
    return out

def best(a, b):
    errs = []
    for dx in range(-12, 13):
        s = shift(b, dx)
        m = s > -1000
        errs.append((np.abs(a[m] - s[m]).mean(), dx))
    return min(errs)[1]

prefix = sys.argv[1]
fs = sorted(glob.glob(prefix + '_*.png'))
fr = [load(f) for f in fs]
tot = []
worst = []
for i in range(1, len(fr) - 1):
    p = shift(fr[i - 1], best(fr[i], fr[i - 1]))
    n = shift(fr[i + 1], best(fr[i], fr[i + 1]))
    valid = (p > -1000) & (n > -1000)
    pop = valid & (np.abs(fr[i] - p) > 25) & (np.abs(fr[i] - n) > 25) & (np.abs(p - n) < 10)
    tot.append(int(pop.sum()))
    worst.append((int(pop.sum()), i))
worst.sort(reverse=True)
print(prefix, 'frames', len(fr), 'pop px (640x360) mean %.0f median %.0f' % (np.mean(tot), np.median(tot)), 'worst', worst[:6])
