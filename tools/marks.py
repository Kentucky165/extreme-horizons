"""GPU marks per frame segment (harness "gputimers on"): median, p90, p99 per segment, and the same in late frames.
usage: python tools/marks.py <results dir> [label] [--late MS]"""
import csv
import glob
import os
import statistics
import sys

args = sys.argv[1:]
late_ms = 17.5
prefix = 'gpumarks-'
if '--cpu' in args:
    # the render thread's time between the same marks (cpumarks-*.csv)
    args.remove('--cpu'); prefix = 'cpumarks-'
if '--late' in args:
    i = args.index('--late'); late_ms = float(args[i + 1]); del args[i:i + 2]
d = args[0]
only = args[1] if len(args) > 1 else None


def q(v, f):
    v = sorted(v)
    return v[min(len(v) - 1, int(len(v) * f))] if v else 0.0


for mp in sorted(glob.glob(os.path.join(d, prefix + '*.csv'))):
    lab = os.path.basename(mp)[len(prefix):-4]
    if only and lab != only:
        continue
    m = list(csv.reader(open(mp)))
    h = m[0]
    rows = [r for r in m[1:] if len(r) == len(h) and r[1] != '']
    pp = os.path.join(d, 'perf-' + lab + '.csv')
    pd = []
    P = G = 0
    if os.path.exists(pp):
        p = list(csv.reader(open(pp)))
        ph = p[0]
        pd = [[float(x) for x in r] for r in p[1:] if r]
        P = ph.index('present_ms'); G = ph.index('gpu_frame_ms')
    cols = h[1:]
    vals = {c: [float(r[i + 1]) for r in rows] for i, c in enumerate(cols)}
    used = [c for c in cols if any(x > 0 for x in vals[c])]
    late = [r for r in rows if pd and int(r[0]) < len(pd) and pd[int(r[0])][P] > late_ms]
    print('== %s: %d frames with marks, %d late' % (lab, len(rows), len(late)))
    print('   %-18s %7s %7s %7s %7s | %s' % ('segment (ends at)', 'p50', 'p90', 'p99', 'max', 'late p50'))
    tot = [sum(float(r[i + 1]) for i in range(len(cols))) for r in rows]
    for c in used:
        i = cols.index(c)
        lv = [float(r[i + 1]) for r in late]
        print('   %-18s %7.2f %7.2f %7.2f %7.2f | %7.2f' % (c, statistics.median(vals[c]), q(vals[c], .9), q(vals[c], .99), max(vals[c]), statistics.median(lv) if lv else 0))
    print('   %-18s %7.2f %7.2f %7.2f %7.2f' % ('sum', statistics.median(tot), q(tot, .9), q(tot, .99), max(tot)))
