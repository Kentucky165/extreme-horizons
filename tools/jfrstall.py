"""JFR: GC pauses, ZGC allocation stalls and safepoints, and how many late frames they overlap.
usage: python tools/jfrstall.py <results dir> <file.jfr> [late ms]"""
import csv
import datetime
import glob
import json
import os
import subprocess
import sys

JFR = os.path.join(os.environ['EH_JDK'], 'bin', 'jfr.exe') if os.environ.get('EH_JDK') else 'jfr'  # EH_JDK: a JDK folder; else jfr on PATH
d, f = sys.argv[1], sys.argv[2]
late_ms = float(sys.argv[3]) if len(sys.argv) > 3 else 17.5
EVENTS = ['jdk.ZAllocationStall', 'jdk.GCPhasePause', 'jdk.SafepointBegin', 'jdk.ZYoungGarbageCollection', 'jdk.ZOldGarbageCollection',
          'jdk.ThreadPark', 'jdk.JavaMonitorEnter']
out = subprocess.run([JFR, 'print', '--json', '--events', ','.join(EVENTS), os.path.join(d, f)], capture_output=True, text=True,
                     encoding='utf-8', errors='replace').stdout
ev = json.loads(out)['recording']['events']


def ts(s):
    # 2026-10-07T14:52:01.123456789+02:00
    s = s.replace('Z', '+00:00')
    main, frac = s.split('.', 1) if '.' in s else (s[:19], '0' + s[19:])
    n = 0
    while n < len(frac) and frac[n].isdigit():
        n += 1
    digits = frac[:n]
    tz = frac[len(digits):]
    base = datetime.datetime.fromisoformat(main + tz)
    return base.timestamp() * 1000 + float('0.' + digits) * 1000


def dur(s):
    # PT0.012345S
    s = s.replace('PT', '').replace('S', '')
    if 'M' in s:
        m, s = s.split('M')
        return float(m) * 60000 + float(s or 0) * 1000
    return float(s) * 1000


spans = []
by = {}
for e in ev:
    t = e['type']
    v = e['values']
    st = ts(v['startTime'])
    du = dur(v['duration']) if 'duration' in v and v['duration'] else 0.0
    thr = ((v.get('eventThread') or {}).get('javaName')) or ''
    if t in ('jdk.ThreadPark', 'jdk.JavaMonitorEnter') and thr != 'Render thread':
        continue
    key = t.split('.')[-1] + (' [' + thr + ']' if t in ('jdk.ZAllocationStall',) else '')
    by.setdefault(key, []).append(du)
    spans.append((st, st + du, key))
for k, v in sorted(by.items()):
    v.sort()
    print('%-48s n %5d  total %8.1f ms  p50 %6.2f  max %7.2f' % (k[:48], len(v), sum(v), v[len(v) // 2], v[-1]))
# late frames overlapping
for p in sorted(glob.glob(os.path.join(d, 'perf-*.csv'))):
    rows = list(csv.reader(open(p)))
    h = rows[0]
    data = [[float(x) for x in r] for r in rows[1:] if r]
    P = h.index('present_ms'); E = h.index('end_epoch_ms'); F = h.index('frame_ms')
    late = [r for r in data if r[P] > late_ms]
    hits = {}
    for r in late:
        a, b = r[E] - r[F], r[E]
        for s0, s1, k in spans:
            if s1 >= a and s0 <= b and (s1 - s0) > 0.5:
                hits[k] = hits.get(k, 0) + 1
    print(os.path.basename(p), 'late', len(late), 'overlapping (>0.5 ms):', hits)
