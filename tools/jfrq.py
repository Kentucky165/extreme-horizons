"""JFR execution samples of one thread, parsed once (cached next to the .jfr as .samples.pkl), then queried:
callers of a method (leaf-first chains), or the share of samples under a frame.
usage: python tools/jfrq.py <file.jfr> <thread> callers <method substring> [frames]
       python tools/jfrq.py <file.jfr> <thread> under <method substring> [depth]
       python tools/jfrq.py <file.jfr> <thread> leaves [n]"""
import collections
import json
import os
import pickle
import subprocess
import sys

JFR = os.path.join(os.environ['EH_JDK'], 'bin', 'jfr.exe') if os.environ.get('EH_JDK') else 'jfr'  # EH_JDK: a JDK folder; else jfr on PATH
f, thread, mode = sys.argv[1], sys.argv[2], sys.argv[3]
cache = f + '.' + thread.replace(' ', '_') + '.samples.pkl'
if os.path.exists(cache) and os.path.getmtime(cache) >= os.path.getmtime(f):
    stacks = pickle.load(open(cache, 'rb'))
else:
    out = subprocess.run([JFR, 'print', '--json', '--stack-depth', '128', '--events', 'jdk.ExecutionSample', f], capture_output=True,
                         text=True, encoding='utf-8', errors='replace').stdout
    stacks = []
    for e in json.loads(out)['recording']['events']:
        t = e['values'].get('sampledThread') or {}
        if t.get('javaName') != thread:
            continue
        st = e['values']['stackTrace']
        if not st:
            continue
        stacks.append(tuple(fr['method']['type']['name'].replace('/', '.') + '.' + fr['method']['name'] for fr in st['frames']))
    pickle.dump(stacks, open(cache, 'wb'))


def short(x):
    p = x.split('.')
    return p[-2] + '.' + p[-1]


print('%s: %d samples' % (thread, len(stacks)))
if mode == 'callers':
    q = sys.argv[4]
    n = int(sys.argv[5]) if len(sys.argv) > 5 else 8
    c = collections.Counter()
    for s in stacks:
        i = next((i for i, x in enumerate(s) if q in x), -1)
        if i >= 0:
            c[' < '.join(short(x) for x in s[i:i + n])] += 1
    tot = sum(c.values())
    print('%d samples (%.1f%%) in %s' % (tot, 100.0 * tot / max(1, len(stacks)), q))
    for k, v in c.most_common(15):
        print('%5d  %s' % (v, k))
elif mode == 'under':
    q = sys.argv[4]
    depth = int(sys.argv[5]) if len(sys.argv) > 5 else 2
    c = collections.Counter()
    tot = 0
    for s in stacks:
        i = next((i for i, x in enumerate(s) if q in x), -1)
        if i < 0:
            continue
        tot += 1
        below = list(reversed(s[max(0, i - depth):i]))
        c[' > '.join(short(x) for x in below)] += 1
    print('%d samples (%.1f%%) under %s' % (tot, 100.0 * tot / max(1, len(stacks)), q))
    for k, v in c.most_common(25):
        print('%5d %5.1f%%  %s' % (v, 100.0 * v / max(1, tot), k))
else:
    n = int(sys.argv[4]) if len(sys.argv) > 4 else 20
    c = collections.Counter(s[0] for s in stacks)
    for k, v in c.most_common(n):
        print('%5d %5.1f%%  %s' % (v, 100.0 * v / len(stacks), k))
