"""Frame pacing from a perf CSV (present_at_ms / gpu_end_at_ms / content_ms columns): when each frame reaches the screen
(the later of its swap and the end of its GPU work), the gaps between those, and how far the game clock the frame was
drawn for moved against that (judder: content advancing unevenly against the display).
usage: python tools/pace.py <results dir> <label> [--show N]"""
import csv
import sys

d, lab = sys.argv[1], sys.argv[2]
show = int(sys.argv[sys.argv.index('--show') + 1]) if '--show' in sys.argv else 0
rows = list(csv.DictReader(open(d + '/perf-' + lab + '.csv')))
disp, cont, pres, gpu = [], [], [], []
acc = 0.0
for r in rows:
    # content_ms is the game clock's step from the frame before
    p, g = float(r['present_at_ms']), float(r['gpu_end_at_ms'])
    acc += float(r['content_ms'])
    if p == 0 and disp:
        continue
    pres.append(p)
    gpu.append(g)
    disp.append(max(p, g) if g != 0 else p)
    cont.append(acc)


def q(v, f):
    v = sorted(v)
    return v[min(len(v) - 1, int(len(v) * f))] if v else 0


dg = [disp[i] - disp[i - 1] for i in range(1, len(disp))]
cg = [cont[i] - cont[i - 1] for i in range(1, len(cont))]
jud = [abs(cg[i] - dg[i]) for i in range(len(dg))]
gpu_later = sum(1 for i in range(len(disp)) if gpu[i] > pres[i])
print('%s: %d frames, GPU end after the swap in %d%%' % (lab, len(disp), 100 * gpu_later // max(1, len(disp))))
print('  display gap  p50 %.1f p90 %.1f p99 %.1f max %.1f  >20ms %d' % (q(dg, .5), q(dg, .9), q(dg, .99), max(dg), sum(1 for x in dg if x > 20)))
print('  content gap  p50 %.1f p90 %.1f p99 %.1f max %.1f' % (q(cg, .5), q(cg, .9), q(cg, .99), max(cg)))
print('  |content - display| p50 %.1f p90 %.1f p99 %.1f max %.1f  >4ms %d' % (q(jud, .5), q(jud, .9), q(jud, .99), max(jud), sum(1 for x in jud if x > 4)))
for i in range(min(show, len(dg))):
    print('  %4d disp +%5.1f content +%5.1f | swap %8.1f gpu end %8.1f' % (i + 1, dg[i], cg[i], pres[i + 1], gpu[i + 1]))
