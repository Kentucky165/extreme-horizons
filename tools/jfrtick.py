"""JFR: what the render thread's client tick spends its samples on (Minecraft.tick), by the method right under the tick
and by the first frame in a given package.
usage: python tools/jfrtick.py <file.jfr> [root method substring (default Minecraft.tick)] [depth below root (default 3)]"""
import collections
import json
import os
import subprocess
import sys

JFR = os.path.join(os.environ['EH_JDK'], 'bin', 'jfr.exe') if os.environ.get('EH_JDK') else 'jfr'  # EH_JDK: a JDK folder; else jfr on PATH
f = sys.argv[1]
root = sys.argv[2] if len(sys.argv) > 2 else 'net.minecraft.client.Minecraft.tick'
depth = int(sys.argv[3]) if len(sys.argv) > 3 else 3
out = subprocess.run([JFR, 'print', '--json', '--stack-depth', '200', '--events', 'jdk.ExecutionSample', f], capture_output=True,
                     text=True, encoding='utf-8', errors='replace').stdout
ev = json.loads(out)['recording']['events']


def name(fr):
    m = fr['method']
    return m['type']['name'].replace('/', '.') + '.' + m['name']


total = 0
inroot = 0
paths = collections.Counter()
leaves = collections.Counter()
for e in ev:
    t = e['values'].get('sampledThread') or {}
    if (t.get('javaName') or t.get('osName') or '') != 'Render thread':
        continue
    total += 1
    frames = [name(fr) for fr in e['values']['stackTrace']['frames']]  # leaf first
    idx = next((i for i, n in enumerate(frames) if n.startswith(root)), -1)
    if idx < 0:
        continue
    inroot += 1
    below = list(reversed(frames[:idx]))  # root's callee first
    paths[' > '.join(x.split('.')[-2] + '.' + x.split('.')[-1] for x in below[:depth])] += 1
    leaves[frames[0]] += 1
print('render thread samples %d, under %s %d (%.0f%%)' % (total, root, inroot, 100.0 * inroot / max(1, total)))
for p, n in paths.most_common(30):
    print('%5d %5.1f%%  %s' % (n, 100.0 * n / max(1, inroot), p))
print('-- leaves')
for p, n in leaves.most_common(15):
    print('%5d %5.1f%%  %s' % (n, 100.0 * n / max(1, inroot), p))
