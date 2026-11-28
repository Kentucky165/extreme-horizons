"""frame segment distributions per perf run. usage: python tools/segs.py <results dir> [...]"""
import csv, glob, os, sys
for d in sys.argv[1:]:
    for p in sorted(glob.glob(os.path.join(d, 'perf-*.csv'))):
        rows = list(csv.reader(open(p))); h = rows[0]; data = [[float(x) for x in r] for r in rows[1:] if r]
        def col(n): return sorted(r[h.index(n)] for r in data)
        def q(v, f): return v[min(len(v) - 1, int(len(v) * f))]
        t = col('tick_ms'); r = col('render_ms'); pr = col('present_ms')
        late = sum(1 for x in pr if x > 17.5)
        print('%-26s %-7s late %3d | tick p50 %.2f p99 %.2f p999 %.2f max %.1f | render p50 %.2f p99 %.2f p999 %.2f max %.1f | present p99 %.1f p999 %.1f' % (
            os.path.basename(d)[-26:], os.path.basename(p)[5:-4], late, q(t, .5), q(t, .99), q(t, .999), t[-1], q(r, .5), q(r, .99), q(r, .999), r[-1], q(pr, .99), q(pr, .999)))
