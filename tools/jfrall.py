"""JFR execution samples aggregated over every thread whose name starts with a prefix (streamed: constant memory).
usage: python -I tools/jfrall.py <file.jfr> <thread prefix> [n]   (env JFR_DEPTH: frames per stack, default 128)
prints: samples per thread group, the n heaviest frames inclusive (method in any frame of the stack, counted once per
sample) restricted to dev.extremehorizons / builderb0y / net.minecraft, and the n heaviest leaves"""
import collections
import os
import re
import subprocess
import sys

JFR = os.path.join(os.environ['EH_JDK'], 'bin', 'jfr.exe') if os.environ.get('EH_JDK') else 'jfr'  # EH_JDK: a JDK folder; else jfr on PATH
f, prefix = sys.argv[1], sys.argv[2]
n = int(sys.argv[3]) if len(sys.argv) > 3 else 40
depth = os.environ.get('JFR_DEPTH', '128')
proc = subprocess.Popen([JFR, 'print', '--stack-depth', depth, '--events', 'jdk.ExecutionSample', f], stdout=subprocess.PIPE,
                        text=True, encoding='utf-8', errors='replace', bufsize=1 << 20)
groups = collections.Counter()
incl = collections.Counter()
leaves = collections.Counter()
total = 0
thread = None
frames = None
frame_re = re.compile(r'^\s+([\w.$]+)\.([\w$<>]+)\(')


def flush():
    global total
    if thread is None or frames is None:
        return
    groups[thread.rstrip('0123456789 ')] += 1
    if not thread.startswith(prefix) or not frames:
        return
    total += 1
    names = [c.split('.')[-1] + '.' + m for c, m in frames]
    leaves[names[0]] += 1
    seen = set()
    for (c, m), name in zip(frames, names):
        if name in seen:
            continue
        seen.add(name)
        if c.startswith(('dev.extremehorizons', 'builderb0y', 'net.minecraft')):
            incl[name] += 1


for line in proc.stdout:
    if line.startswith('jdk.ExecutionSample'):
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
print('samples by thread group:', ', '.join(f'{k}={v}' for k, v in groups.most_common(12)))
print(f'\n{prefix}*: {total} samples; inclusive:')
for k, v in incl.most_common(n):
    print(f'  {100 * v / max(1, total):5.1f}%  {k}')
print('\nleaves:')
for k, v in leaves.most_common(n // 2):
    print(f'  {100 * v / max(1, total):5.1f}%  {k}')
