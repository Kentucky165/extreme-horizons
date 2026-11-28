"""Chunks of a save whose WORLD_SURFACE heightmap reaches above a height (floating islands, towers). Read only.
usage: python -I tools/findhigh.py <dimension folder> <min y> [region x] [region z]"""
import glob, os, struct, sys, zlib
dim, miny = sys.argv[1], int(sys.argv[2])
pat = 'r.%s.%s.mca' % (sys.argv[3] if len(sys.argv) > 3 else '*', sys.argv[4] if len(sys.argv) > 4 else '*')
key = bytes([12, 0, 13]) + b'WORLD_SURFACE'
out = []
for path in glob.glob(os.path.join(dim, 'region', pat)):
    raw = open(path, 'rb').read()
    if len(raw) < 8192:
        continue
    name = os.path.basename(path).split('.')
    rx, rz = int(name[1]), int(name[2])
    for i in range(1024):
        off = struct.unpack_from('>I', raw, i * 4)[0]
        if off >> 8 == 0:
            continue
        at = (off >> 8) * 4096
        length, kind = struct.unpack_from('>IB', raw, at)
        if kind != 2:
            continue
        try:
            nbt = zlib.decompress(raw[at + 5:at + 4 + length])
        except Exception:
            continue
        p = nbt.find(key)
        if p < 0:
            continue
        n = struct.unpack_from('>i', nbt, p + len(key))[0]
        longs = struct.unpack_from('>%dQ' % n, nbt, p + len(key) + 4)
        best = (-999, 0)
        per = -(-256 // n)  # entries per long
        bits = 64 // per
        for j in range(256):
            v = (longs[j // per] >> ((j % per) * bits)) & ((1 << bits) - 1)
            y = v - 64 - 1
            if y > best[0]:
                best = (y, j)
        if best[0] >= miny:
            cx, cz = rx * 32 + (i & 31), rz * 32 + (i >> 5)
            out.append((best[0], cx * 16 + (best[1] & 15), cz * 16 + (best[1] >> 4)))
out.sort(reverse=True)
for y, x, z in out[:40]:
    print('top %d at %d %d' % (y, x, z))
