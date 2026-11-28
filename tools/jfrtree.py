"""JFR (streamed): one thread's samples (java + native) under a root method, grouped by the frames below the root.
usage: python -I tools/jfrtree.py <file.jfr> <thread name> <root method (Class.method)> [depth below root, default 2] [n]
(env JFR_DEPTH: frames per stack, default 96)"""
import collections
import os
import re
import subprocess
import sys

JFR = os.path.join(os.environ['EH_JDK'], 'bin', 'jfr.exe') if os.environ.get('EH_JDK') else 'jfr'  # EH_JDK: a JDK folder; else jfr on PATH
f, want, root = sys.argv[1], sys.argv[2], sys.argv[3]
depth = int(sys.argv[4]) if len(sys.argv) > 4 else 2
n = int(sys.argv[5]) if len(sys.argv) > 5 else 30
proc = subprocess.Popen([JFR, 'print', '--stack-depth', os.environ.get('JFR_DEPTH', '96'), '--events',
                         'jdk.ExecutionSample,jdk.NativeMethodSample', f], stdout=subprocess.PIPE, text=True, encoding='utf-8',
                        errors='replace', bufsize=1 << 20)
frame_re = re.compile(r'^\s+([\w.$/]+)\.([\w$<>]+)\(')
paths = collections.Counter()
leaves = collections.Counter()
total = under = 0
thread = None
frames = None


def flush():
    global total, under
    if thread != want or frames is None:
        return
    total += 1
    names = [c.replace('/', '.').split('.')[-1] + '.' + m for c, m in frames]
    idx = None
    for i in range(len(names) - 1, -1, -1):
        if names[i] == root:
            idx = i
            break
    if idx is None:
        return
    under += 1
    paths[' > '.join(reversed(names[max(0, idx - depth):idx])) or '(root itself)'] += 1
    leaves[' < '.join(names[:3])] += 1


for line in proc.stdout:
    if line.startswith('jdk.ExecutionSample') or line.startswith('jdk.NativeMethodSample'):
        flush()
        thread, frames = None, None
    elif 'sampledThread = "' in line:
        thread = line.split('"')[1]
    elif 'stackTrace = [' in line:
        frames = []
    elif frames is not None:
        mm = frame_re.match(line)
        if mm:
            frames.append((mm.group(1), mm.group(2)))
flush()
proc.wait()
print('%s: %d samples, %d under %s' % (want, total, under, root))
for k, c in paths.most_common(n):
    print('%6d %5.1f%%  %s' % (c, 100.0 * c / max(1, under), k))
print('-- leaves')
for k, c in leaves.most_common(n // 2):
    print('%6d %5.1f%%  %s' % (c, 100.0 * c / max(1, under), k))
