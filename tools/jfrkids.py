"""JFR execution samples of every thread whose name starts with a prefix: under a method (any frame of the stack), the
callee chains below it to a depth, counted once per sample (streamed: constant memory).
usage: python -I tools/jfrkids.py <file.jfr> <thread prefix> <Class.method> [depth, default 1; 0 = leaves] [n, default 30]
(env JFR_DEPTH: frames per stack, default 160)"""
import collections
import os
import re
import subprocess
import sys

JFR = os.path.join(os.environ['EH_JDK'], 'bin', 'jfr.exe') if os.environ.get('EH_JDK') else 'jfr'  # EH_JDK: a JDK folder; else jfr on PATH
f, prefix, root = sys.argv[1], sys.argv[2], sys.argv[3]
depth = int(sys.argv[4]) if len(sys.argv) > 4 else 1
n = int(sys.argv[5]) if len(sys.argv) > 5 else 30
proc = subprocess.Popen([JFR, 'print', '--stack-depth', os.environ.get('JFR_DEPTH', '160'), '--events', 'jdk.ExecutionSample', f],
                        stdout=subprocess.PIPE, text=True, encoding='utf-8', errors='replace', bufsize=1 << 20)
FRAME = re.compile(r'^\s+([\w$.<>/]+)\(')
THREAD = re.compile(r'sampledThread = "([^"]*)"')
kids = collections.Counter()
total = under = 0
stack, thread, in_trace = [], None, False


def short(m):
    parts = m.split('.')
    return '.'.join(parts[-2:]) if len(parts) >= 2 else m


def flush():
    global total, under
    if thread is None or not thread.startswith(prefix):
        return
    total += 1
    # stack is leaf first: find the outermost frame matching root, take the frames below it (towards the leaf)
    names = [short(s) for s in stack]
    idx = -1
    for i in range(len(names) - 1, -1, -1):
        if names[i] == root:
            idx = i
            break
    if idx < 0:
        return
    under += 1
    if depth == 0:
        # depth 0: the leaf (the frame that was running) under the root
        kids[names[0]] += 1
        return
    chain = names[max(0, idx - depth):idx][::-1]
    kids[' > '.join(chain) if chain else '(self)'] += 1


for line in proc.stdout:
    if line.startswith('jdk.ExecutionSample'):
        flush()
        stack, thread, in_trace = [], None, False
        continue
    m = THREAD.search(line)
    if m:
        thread = m.group(1)
        continue
    if 'stackTrace = [' in line:
        in_trace = True
        continue
    if in_trace:
        fm = FRAME.match(line)
        if fm:
            stack.append(fm.group(1))
        elif line.strip().startswith(']'):
            in_trace = False
flush()
print(f'{prefix}*: {total} samples, {under} under {root} ({100.0 * under / max(1, total):.1f}%)')
for k, c in kids.most_common(n):
    print(f'  {100.0 * c / max(1, under):5.1f}%  {k}')
