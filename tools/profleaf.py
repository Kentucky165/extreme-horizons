"""Frame profiler: the deepest frames (leaf + a few callers) of the render thread in late frames, pacing wait excluded.
usage: python tools/profleaf.py <results dir> [label] [--depth N] [--top N] [--late MS] [--grep TEXT]"""
import collections
import csv
import glob
import os
import sys

args = sys.argv[1:]
opts = {'--depth': 4, '--top': 10, '--late': 17.5, '--grep': None}
for k in list(opts):
    if k in args:
        i = args.index(k)
        opts[k] = type(opts[k])(args[i + 1]) if opts[k] is not None else args[i + 1]
        del args[i:i + 2]
d = args[0]
only = args[1] if len(args) > 1 else None
for pp in sorted(glob.glob(os.path.join(d, 'prof-*.txt'))):
    lab = os.path.basename(pp)[5:-4]
    if only and lab != only:
        continue
    stacks = {}
    samples = collections.defaultdict(list)
    for line in open(pp, encoding='utf-8'):
        line = line.rstrip('\n')
        if line.startswith('#stack\t'):
            _, sid, st = line.split('\t', 2)
            stacks[int(sid)] = st
        elif line:
            fr, us, sid = line.split('\t')
            samples[int(fr)].append((int(us), int(sid)))
    rows = list(csv.reader(open(os.path.join(d, 'perf-' + lab + '.csv'))))
    h = rows[0]
    data = [[float(x) for x in r] for r in rows[1:] if r]
    P = h.index('present_ms')
    late = [i for i in range(len(data)) if data[i][P] > opts['--late']]
    c = collections.Counter()
    for i in late:
        for us, sid in samples.get(i, ()):
            st = stacks[sid]
            if 'PreciseLimiter' in st or 'FramePacer' in st:
                continue
            if opts['--grep'] and opts['--grep'] not in st:
                continue
            f = st.split(';')
            c[' < '.join(reversed(f[-opts['--depth']:]))] += us / 1000
    print('== %s: %d late' % (lab, len(late)))
    for k, v in c.most_common(opts['--top']):
        print('%7.1f %s' % (v, k[:300]))
