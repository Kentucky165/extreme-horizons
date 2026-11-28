"""Reads a gzipped NBT file (level.dat, a player's .dat) and prints the tags whose path contains one of the given words.
usage: python -I tools/nbtpeek.py <file> [word ...]      (read only)"""
import gzip
import struct
import sys


def read(buf, pos, tag):
    if tag == 1:
        return struct.unpack_from('>b', buf, pos)[0], pos + 1
    if tag == 2:
        return struct.unpack_from('>h', buf, pos)[0], pos + 2
    if tag == 3:
        return struct.unpack_from('>i', buf, pos)[0], pos + 4
    if tag == 4:
        return struct.unpack_from('>q', buf, pos)[0], pos + 8
    if tag == 5:
        return struct.unpack_from('>f', buf, pos)[0], pos + 4
    if tag == 6:
        return struct.unpack_from('>d', buf, pos)[0], pos + 8
    if tag == 7:
        n = struct.unpack_from('>i', buf, pos)[0]
        return '<%d bytes>' % n, pos + 4 + n
    if tag == 8:
        n = struct.unpack_from('>H', buf, pos)[0]
        return buf[pos + 2:pos + 2 + n].decode('utf-8', 'replace'), pos + 2 + n
    if tag == 9:
        t = buf[pos]
        n = struct.unpack_from('>i', buf, pos + 1)[0]
        pos += 5
        out = []
        for _ in range(n):
            v, pos = read(buf, pos, t)
            out.append(v)
        return out, pos
    if tag == 10:
        out = {}
        while True:
            t = buf[pos]
            pos += 1
            if t == 0:
                return out, pos
            n = struct.unpack_from('>H', buf, pos)[0]
            name = buf[pos + 2:pos + 2 + n].decode('utf-8', 'replace')
            pos += 2 + n
            out[name], pos = read(buf, pos, t)
    if tag == 11:
        n = struct.unpack_from('>i', buf, pos)[0]
        return '<%d ints>' % n, pos + 4 + 4 * n
    if tag == 12:
        n = struct.unpack_from('>i', buf, pos)[0]
        return '<%d longs>' % n, pos + 4 + 8 * n
    raise ValueError('tag %d' % tag)


def walk(v, path, words):
    if isinstance(v, dict):
        for k, x in v.items():
            walk(x, path + '/' + k, words)
    elif not words or any(w.lower() in path.lower() for w in words):
        s = repr(v)
        print(path, '=', s if len(s) < 200 else s[:200] + '...')


raw = open(sys.argv[1], 'rb').read()
try:
    raw = gzip.decompress(raw)
except OSError:
    pass
assert raw[0] == 10
n = struct.unpack_from('>H', raw, 1)[0]
root, _ = read(raw, 3 + n, 10)
walk(root, '', sys.argv[2:])
