"""Counts an entity type per chunk in a save's entity region files and prints the densest chunks with a mob's position.
usage: python -I tools/findmobs.py <dimension folder (…/dimensions/minecraft/overworld)> <entity id, e.g. minecraft:chicken>
Read only."""
import glob
import os
import struct
import sys
import zlib

dim, want = sys.argv[1], sys.argv[2].encode()
found = []
for path in glob.glob(os.path.join(dim, 'entities', 'r.*.mca')):
    raw = open(path, 'rb').read()
    if len(raw) < 8192:
        continue
    name = os.path.basename(path).split('.')
    rx, rz = int(name[1]), int(name[2])
    for i in range(1024):
        off = struct.unpack_from('>I', raw, i * 4)[0]
        sector, count = off >> 8, off & 255
        if sector == 0:
            continue
        at = sector * 4096
        length, kind = struct.unpack_from('>IB', raw, at)
        data = raw[at + 5:at + 4 + length]
        try:
            if kind == 2:
                nbt = zlib.decompress(data)
            elif kind == 1:
                import gzip
                nbt = gzip.decompress(data)
            elif kind == 3:
                nbt = data
            else:
                continue
        except Exception:
            continue
        n = nbt.count(want + bytes([8]))  # the id string followed by the next tag (rough but enough to rank)
        n = max(n, nbt.count(want))
        if n:
            # first Pos list of doubles after the first match
            k = nbt.find(want)
            p = nbt.rfind(bytes([9, 0, 3]) + b'Pos', 0, k)
            if p < 0:
                p = nbt.find(bytes([9, 0, 3]) + b'Pos', k)
            pos = None
            if p >= 0:
                q = p + 6
                if nbt[q] == 6:
                    pos = struct.unpack_from('>ddd', nbt, q + 5)
            found.append((n, rx * 32 + (i & 31), rz * 32 + (i >> 5), pos))
found.sort(reverse=True)
print('chunks with', want.decode(), ':', len(found), '| total', sum(f[0] for f in found))
for n, cx, cz, pos in found[:10]:
    print('%4d in chunk %d %d (blocks %d..%d, %d..%d)%s' % (n, cx, cz, cx * 16, cx * 16 + 15, cz * 16, cz * 16 + 15,
                                                            '' if pos is None else ' e.g. at %.1f %.1f %.1f' % pos))
