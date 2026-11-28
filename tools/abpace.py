"""Display pacing of interleaved A/B perf windows: per group (label prefix letter), frames, display gaps > 18 / > 20 /
> 25 ms, p90 / p99, mean GPU frame.
usage: python tools/abpace.py <results dir> [groups, default ab]"""
import csv
import glob
import os
import sys

d = sys.argv[1]
groups = sys.argv[2] if len(sys.argv) > 2 else 'ab'


def q(v, f):
    v = sorted(v)
    return v[min(len(v) - 1, int(len(v) * f))] if v else 0


for g in groups:
    gaps, gpu, n = [], [], 0
    for p in sorted(glob.glob(os.path.join(d, 'perf-%s*.csv' % g))):
        rows = list(csv.DictReader(open(p)))
        disp = []
        for r in rows:
            pr, ge = float(r['present_at_ms']), float(r['gpu_end_at_ms'])
            if pr == 0 and disp:
                continue
            disp.append(max(pr, ge) if ge != 0 else pr)
            gpu.append(float(r['gpu_frame_ms']))
        gaps += [disp[i] - disp[i - 1] for i in range(1, len(disp))]
        n += 1
    if not gaps:
        continue
    print('%s: %d windows, %d frames | gaps >18 %d >20 %d >25 %d | p90 %.1f p99 %.1f max %.1f | gpu mean %.2f p90 %.2f' % (
        g, n, len(gaps), sum(x > 18 for x in gaps), sum(x > 20 for x in gaps), sum(x > 25 for x in gaps), q(gaps, .9), q(gaps, .99),
        max(gaps), sum(gpu) / len(gpu), q(gpu, .9)))
