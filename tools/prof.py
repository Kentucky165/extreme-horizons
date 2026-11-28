"""Frame profiler report: where the render thread spent late frames (harness "hitch start 0 all" + perf runs).

usage: python tools/prof.py <results dir> [label] [--late MS] [--frames N] [--depth N]

For each perf-<label>.csv with a prof-<label>.txt next to it: every render-thread sample (1 ms) is tagged with the frame
it belongs to (index of the csv row). A frame is late when its present interval is over --late ms (default 17.5, a 60
fps cap). The report gives, per category, the time in late frames beyond what an average on-time frame spends there
(the excess is what made them late), and the worst frames one by one.
"""
import collections
import csv
import glob
import os
import statistics
import sys


def category(stack, depth):
    f = stack.split(';')
    names = [x for x in f]

    def after(marker, skip=()):
        for i, x in enumerate(names):
            if x == marker or x.endswith('.' + marker.split('.')[-1]) and x.startswith(marker.split('.')[0]):
                rest = [y for y in names[i + 1:] if not any(y.startswith(s) for s in skip)]
                return rest
        return None

    def has(sub):
        return any(sub in x for x in names)

    if has('PreciseLimiter') or has('FramePacer.wait') or has('FramePacer.beforeTick'):
        return 'wait (pacing)'
    if has('PacketProcessor.processQueuedPackets'):
        h = next((x for x in names if x.startswith('ClientPacketListener.handle') or x.startswith('ClientCommonPacketListenerImpl.handle')), '?')
        sub = ''
        if depth > 1:
            i = names.index(h) if h in names else -1
            tail = names[i + 1:i + 1 + depth - 1] if i >= 0 else []
            sub = ' > ' + ' > '.join(tail) if tail else ''
        return 'packets: ' + h.split('.')[-1] + sub
    if has('ClientLevel.update'):
        if has('swapSectionMap'):
            return 'light: swapSectionMap (map copy)'
        if has('markNewInconsistencies'):
            return 'light: markNewInconsistencies'
        if has('propagateIncreases'):
            return 'light: propagateIncreases'
        if has('propagateDecreases'):
            return 'light: propagateDecreases'
        if has('checkNode'):
            return 'light: checkNode'
        if has('pollLightUpdates'):
            r = after('ClientLevel.pollLightUpdates') or []
            return 'light: pollLightUpdates > ' + ' > '.join(r[:depth])
        return 'light: other'
    if has('Minecraft.tick'):
        r = after('Minecraft.tick') or []
        return 'tick: ' + ' > '.join(r[:depth])
    if has('ShadowRenderer.renderShadows'):
        r = after('ShadowRenderer.renderShadows') or []
        return 'iris shadow: ' + ' > '.join(r[:depth])
    eh = [x for x in names if x.split('.')[0] in ('LodManager', 'LodRenderer', 'GeometryArena', 'VanillaCoverage', 'IrisDhPath', 'DhProgram', 'LodHooks', 'FogBridge', 'RealOverlay', 'ChunkIngestor', 'Occlusion', 'GlStaging')]
    if eh:
        return 'eh: ' + ' > '.join(eh[-depth:]) if depth > 1 else 'eh: ' + eh[-1]
    if has('SodiumWorldRenderer.setupTerrain'):
        r = after('SodiumWorldRenderer.setupTerrain') or []
        return 'sodium setupTerrain: ' + ' > '.join(r[:depth])
    if has('SodiumWorldRenderer.drawChunkLayer') or has('DefaultChunkRenderer'):
        return 'sodium draw'
    if has('IrisRenderingPipeline'):
        r = after('IrisRenderingPipeline') or []
        x = next((y for y in names if y.startswith('IrisRenderingPipeline.')), 'IrisRenderingPipeline')
        return 'iris: ' + x.split('.')[-1]
    if has('Window.updateDisplay') or has('nglfwSwapBuffers') or has('glfwSwapBuffers'):
        return 'swap (present)'
    if has('GameRenderer.render'):
        r = after('GameRenderer.render') or []
        return 'render: ' + ' > '.join(r[:depth])
    if has('Minecraft.runTick'):
        r = after('Minecraft.runTick') or []
        return 'runTick: ' + ' > '.join(r[:depth])
    return 'other: ' + ' > '.join(names[-depth:])


def main():
    args = sys.argv[1:]
    late_ms = 17.5
    nframes = 12
    depth = 1
    if '--late' in args:
        i = args.index('--late'); late_ms = float(args[i + 1]); del args[i:i + 2]
    if '--frames' in args:
        i = args.index('--frames'); nframes = int(args[i + 1]); del args[i:i + 2]
    if '--depth' in args:
        i = args.index('--depth'); depth = int(args[i + 1]); del args[i:i + 2]
    d = args[0]
    only = args[1] if len(args) > 1 else None
    for pp in sorted(glob.glob(os.path.join(d, 'prof-*.txt'))):
        label = os.path.basename(pp)[5:-4]
        if only and label != only:
            continue
        cp = os.path.join(d, 'perf-' + label + '.csv')
        if not os.path.exists(cp):
            continue
        rows = list(csv.reader(open(cp)))
        hdr = rows[0]
        data = [[float(x) if x else 0.0 for x in r] for r in rows[1:] if r]
        P = hdr.index('present_ms'); F = hdr.index('frame_ms'); T = hdr.index('tick_ms'); R = hdr.index('render_ms')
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
        cat_cache = {}

        def cat(sid):
            if sid not in cat_cache:
                cat_cache[sid] = category(stacks.get(sid, '?'), depth)
            return cat_cache[sid]

        per_frame = []
        for i in range(len(data)):
            c = collections.Counter()
            for us, sid in samples.get(i, ()):
                c[cat(sid)] += us / 1000.0
            per_frame.append(c)
        late = [i for i in range(1, len(data)) if data[i][P] > late_ms]
        ontime = [i for i in range(1, len(data)) if data[i][P] <= late_ms]
        cats = set()
        for c in per_frame:
            cats.update(c)
        base = {k: statistics.mean(per_frame[i].get(k, 0.0) for i in ontime) if ontime else 0.0 for k in cats}
        excess = collections.Counter()
        total_late = collections.Counter()
        for i in late:
            for k, v in per_frame[i].items():
                total_late[k] += v
                if v > base.get(k, 0):
                    excess[k] += v - base.get(k, 0)
        print('== %s: %d frames, %d late (present > %.1f ms)' % (label, len(data), len(late), late_ms))
        print('   sampled ms per on-time frame: ' + ', '.join('%s %.2f' % (k, v) for k, v in sorted(base.items(), key=lambda x: -x[1])[:8]))
        print('   excess in late frames (ms over an on-time frame, summed over the late frames):')
        for k, v in excess.most_common(18):
            print('   %8.1f  %s' % (v, k))
        worst = sorted(late, key=lambda i: -data[i][P])[:nframes]
        print('   worst frames: present / frame / tick / render ms, then the categories of its samples')
        for i in worst:
            c = per_frame[i]
            print('   #%-5d %6.1f %6.1f %6.1f %6.1f  %s' % (i, data[i][P], data[i][F], data[i][T], data[i][R],
                  ', '.join('%s %.1f' % (k, v) for k, v in c.most_common(5) if k != 'wait (pacing)')))


main()
