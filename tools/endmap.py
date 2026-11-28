# top-down map of a dimension's saved chunks: python -I tools/endmap.py <region dir> <out.png> [x0 z0 x1 z1 (blocks)]
# per block the WORLD_SURFACE height (bright = high), void black; chunks not in the files dark red, not "full" dark blue.
# prints per-chunk facts: status counts, chunks with no blocks at all
import io, os, struct, sys, zlib
import numpy as np
from PIL import Image


def parse_nbt(data):
    pos = [0]

    def rd(fmt):
        n = struct.calcsize(fmt)
        v = struct.unpack_from(fmt, data, pos[0])
        pos[0] += n
        return v[0]

    def s():
        n = rd('>H')
        v = data[pos[0]:pos[0] + n].decode('utf-8', 'replace')
        pos[0] += n
        return v

    def payload(t):
        if t == 1: return rd('>b')
        if t == 2: return rd('>h')
        if t == 3: return rd('>i')
        if t == 4: return rd('>q')
        if t == 5: return rd('>f')
        if t == 6: return rd('>d')
        if t == 7:
            n = rd('>i'); v = data[pos[0]:pos[0] + n]; pos[0] += n; return v
        if t == 8: return s()
        if t == 9:
            et = rd('>b'); n = rd('>i')
            return [payload(et) for _ in range(n)]
        if t == 10:
            d = {}
            while True:
                tt = rd('>b')
                if tt == 0: return d
                k = s()
                d[k] = payload(tt)
        if t == 11:
            n = rd('>i'); v = np.frombuffer(data, '>i4', n, pos[0]); pos[0] += 4 * n; return v
        if t == 12:
            n = rd('>i'); v = np.frombuffer(data, '>i8', n, pos[0]); pos[0] += 8 * n; return v
        raise ValueError(t)

    t = rd('>b')
    s()
    return payload(t)


def chunks(region_dir):
    for f in sorted(os.listdir(region_dir)):
        if not f.endswith('.mca'):
            continue
        p = os.path.join(region_dir, f)
        raw = open(p, 'rb').read()
        if len(raw) < 8192:
            continue
        locs = struct.unpack('>1024I', raw[:4096])
        for i, loc in enumerate(locs):
            off, cnt = loc >> 8, loc & 255
            if off == 0:
                continue
            a = off * 4096
            n, comp = struct.unpack_from('>IB', raw, a)
            body = raw[a + 5:a + 4 + n]
            try:
                if comp == 2:
                    data = zlib.decompress(body)
                elif comp == 1:
                    import gzip
                    data = gzip.decompress(body)
                elif comp == 3:
                    data = body
                else:
                    print('compression', comp, 'in', f, file=sys.stderr)
                    continue
                yield parse_nbt(data)
            except Exception as e:
                print('bad chunk', f, i, e, file=sys.stderr)


def heights(tag, min_y, height):
    """WORLD_SURFACE as 16x16 (z, x) world y of the highest block, min_y - 1 where empty"""
    hm = tag.get('Heightmaps', {}).get('WORLD_SURFACE')
    if hm is None:
        return None
    bits = max(1, int(np.ceil(np.log2(height + 1))))
    per = 64 // bits
    vals = np.zeros(256, dtype=np.int64)
    longs = hm.astype(np.uint64)
    for i in range(256):
        vals[i] = (int(longs[i // per]) >> ((i % per) * bits)) & ((1 << bits) - 1)
    return (vals + min_y - 1).reshape(16, 16)


def main():
    region_dir, out = sys.argv[1], sys.argv[2]
    box = [int(v) for v in sys.argv[3:7]] if len(sys.argv) >= 7 else None
    cs = {}
    status = {}
    for c in chunks(region_dir):
        st = c.get('Status', '?')
        status[st] = status.get(st, 0) + 1
        cs[(c['xPos'], c['zPos'])] = c
    print('chunks', len(cs), status)
    if not cs:
        return
    xs = [k[0] for k in cs]; zs = [k[1] for k in cs]
    if box:
        cx0, cz0, cx1, cz1 = box[0] >> 4, box[1] >> 4, box[2] >> 4, box[3] >> 4
    else:
        cx0, cx1, cz0, cz1 = min(xs), max(xs), min(zs), max(zs)
    W, H = (cx1 - cx0 + 1) * 16, (cz1 - cz0 + 1) * 16
    img = np.zeros((H, W, 3), dtype=np.uint8)
    img[:, :] = (70, 0, 0)
    empty_full = 0
    full = 0
    for (cx, cz), c in cs.items():
        if not (cx0 <= cx <= cx1 and cz0 <= cz <= cz1):
            continue
        px, pz = (cx - cx0) * 16, (cz - cz0) * 16
        if not str(c.get('Status', '')).endswith('full'):
            img[pz:pz + 16, px:px + 16] = (0, 0, 80)
            continue
        full += 1
        secs = c.get('sections', [])
        ys = [s['Y'] for s in secs] or [0]
        min_y = c.get('yPos', min(ys)) * 16
        height = len(secs) * 16
        h = heights(c, min_y, height)
        if h is None:
            img[pz:pz + 16, px:px + 16] = (0, 80, 80)
            continue
        solid = h >= min_y
        if not solid.any():
            empty_full += 1
        v = np.clip((h - min_y) * 255 // max(1, height), 0, 255).astype(np.uint8)
        tile = np.zeros((16, 16, 3), dtype=np.uint8)
        tile[..., 0] = np.where(solid, 60 + v * 3 // 4, 0)
        tile[..., 1] = np.where(solid, 60 + v * 3 // 4, 0)
        tile[..., 2] = np.where(solid, 40 + v // 2, 12)
        img[pz:pz + 16, px:px + 16] = tile
    # chunk grid every 8 chunks (faint)
    for gx in range(cx0, cx1 + 1):
        if gx % 8 == 0:
            x = (gx - cx0) * 16
            img[:, x] = np.maximum(img[:, x], (40, 40, 90))
    for gz in range(cz0, cz1 + 1):
        if gz % 8 == 0:
            z = (gz - cz0) * 16
            img[z, :] = np.maximum(img[z, :], (40, 40, 90))
    Image.fromarray(img).save(out)
    print('full', full, 'full with no block at all', empty_full, 'image', W, 'x', H, 'blocks from chunk', cx0, cz0)


main()
