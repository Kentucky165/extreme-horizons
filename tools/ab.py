"""interleaved A/B summary: late frames and render/tick p99 per config. usage: python tools/ab.py <results dir>"""
import csv, glob, os, sys, collections
d = sys.argv[1]
agg = collections.defaultdict(lambda: [0, 0, [], []])
for p in sorted(glob.glob(os.path.join(d, 'perf-*.csv'))):
    lab = os.path.basename(p)[5:-4]
    if lab[0] not in 'AB' or not lab[1:].isdigit():
        continue
    rows = list(csv.reader(open(p))); h = rows[0]; data = [[float(x) for x in r] for r in rows[1:] if r]
    P = h.index('present_ms'); R = h.index('render_ms'); T = h.index('tick_ms')
    a = agg[lab[0]]
    a[0] += len(data); a[1] += sum(1 for r in data if r[P] > 17.5); a[2] += [r[R] for r in data]; a[3] += [r[P] for r in data]
    print('%s frames %d late %d' % (lab, len(data), sum(1 for r in data if r[P] > 17.5)))
for k, (n, late, rr, pr) in sorted(agg.items()):
    rr.sort(); pr.sort()
    print('%s total: frames %d late %d (%.2f%%) render p99 %.2f p999 %.2f present p999 %.1f' % (k, n, late, 100.0 * late / max(1, n), rr[int(len(rr) * .99)], rr[int(len(rr) * .999)], pr[int(len(pr) * .999)]))
