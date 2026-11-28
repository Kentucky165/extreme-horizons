"""GL probe (Sodium buffer calls) vs late frames: which calls happen in late frames vs on-time ones.
usage: python tools/probecorr.py <results dir> [late ms]"""
import collections
import csv
import glob
import os
import sys

d = sys.argv[1]
late_ms = float(sys.argv[2]) if len(sys.argv) > 2 else 17.5
ev = []
for r in list(csv.reader(open(os.path.join(d, 'glprobe.csv'))))[1:]:
    if r:
        ev.append((float(r[0]), r[1], int(r[2]), float(r[3])))
ev.sort()
frames = []
for p in sorted(glob.glob(os.path.join(d, 'perf-*.csv'))):
    rows = list(csv.reader(open(p)))
    h = rows[0]
    E = h.index('end_epoch_ms'); F = h.index('frame_ms'); P = h.index('present_ms')
    frames += [(float(r[E]) - float(r[F]), float(r[E]), float(r[P])) for r in rows[1:] if r]
frames.sort()
print('probe events: %d (%s)' % (len(ev), dict(collections.Counter(e[1] for e in ev))))
late = [f for f in frames if f[2] > late_ms]
ontime = [f for f in frames if f[2] <= late_ms]


def stats(fs):
    c = collections.Counter()
    b = collections.Counter()
    n = 0
    j = 0
    for a, e, _ in fs:
        # events within the frame or the one before it (the driver runs behind)
        hit = [x for x in ev if a - 17 <= x[0] <= e]
        for x in hit:
            c[x[1]] += 1
            b[x[1]] += x[2]
        n += 1 if hit else 0
    return n, c, b


n, c, b = stats(late)
print('late frames %d, with a probe event in them or the frame before: %d' % (len(late), n))
for k in c:
    print('   %-18s %5d events, %8.1f MiB' % (k, c[k], b[k] / 1048576))
n2, c2, b2 = stats(ontime[::10])
print('on-time frames (every 10th) %d, with an event: %d (%.0f%%)' % (len(ontime[::10]), n2, 100.0 * n2 / max(1, len(ontime[::10]))))
for k in c2:
    print('   %-18s %5d events, %8.1f MiB' % (k, c2[k], b2[k] / 1048576))
big = sorted(ev, key=lambda x: -x[3])[:8]
print('slowest calls:', ' '.join('%s %.1fms %.1fMiB' % (x[1], x[3], x[2] / 1048576) for x in big))
