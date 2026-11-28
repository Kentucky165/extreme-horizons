"""late frames vs GPU frame time and the nvidia-smi log. usage: python tools/gpucorr.py <results dir> [late ms]"""
import csv, sys, statistics, datetime, glob, os
d = sys.argv[1]
late_ms = float(sys.argv[2]) if len(sys.argv) > 2 else 17.5
log = []
if os.path.exists(d + '/gpulog.csv'):
    for r in csv.reader(open(d + '/gpulog.csv')):
        if len(r) < 5:
            continue
        try:
            t = datetime.datetime.strptime(r[0].strip(), '%Y/%m/%d %H:%M:%S.%f').timestamp() * 1000
        except Exception:
            continue
        def num(x):
            try:
                return float(x.strip().split()[0])
            except Exception:
                return float('nan')
        log.append((t, num(r[1]), num(r[3]), r[4].strip()))
for p in sorted(glob.glob(d + '/perf-*.csv')):
    lab = os.path.basename(p)[5:-4]
    rows = list(csv.reader(open(p))); h = rows[0]; data = [[float(x) for x in r] for r in rows[1:] if r]
    P = h.index('present_ms'); G = h.index('gpu_frame_ms'); E = h.index('end_epoch_ms'); R = h.index('render_ms'); T = h.index('tick_ms')
    g = sorted(r[G] for r in data if r[G] > 0)
    late = [r for r in data if r[P] > late_ms]
    t0, t1 = data[0][E], data[-1][E]
    seg = [x for x in log if t0 <= x[0] <= t1]
    gs = 'gpu p50 %.1f p90 %.1f p99 %.1f max %.1f, >16.7: %d' % (g[len(g) // 2], g[len(g) * 9 // 10], g[len(g) * 99 // 100], g[-1], sum(1 for x in g if x > 16.7)) if g else 'no gpu times'
    cs = ' | clock p50 %.0f util p50 %.0f%% %s' % (statistics.median(x[1] for x in seg), statistics.median(x[2] for x in seg), sorted(set(x[3] for x in seg))) if seg else ''
    lg = sum(1 for r in late if r[G] > 16.7)
    print('%-8s frames %d late %d (gpu > 16.7 in %d of them) %s%s' % (lab, len(data), len(late), lg, gs, cs))
