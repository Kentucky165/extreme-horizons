"""The vanilla End island height function (DensityFunctions.EndIslandDensityFunction, seed 0 in every world), in Python,
for ground truth: share of land (height value > 8: density > 0 before the 3D noise) over random points in an area,
and the share of points in the int-overflow NaN bands. usage: python endtruth.py x0 x1 z0 z1 n"""
import math
import random
import struct
import sys

M48 = (1 << 48) - 1


class Rnd:
    def __init__(self, seed):
        self.s = (seed ^ 0x5DEECE66D) & M48

    def next(self, bits):
        self.s = (self.s * 0x5DEECE66D + 0xB) & M48
        r = self.s >> (48 - bits)
        if r & (1 << (bits - 1)):
            r -= 1 << bits  # signed int like Java's (int) cast for bits == 32
        return r

    def next_u(self, bits):
        self.s = (self.s * 0x5DEECE66D + 0xB) & M48
        return self.s >> (48 - bits)

    def next_int(self, bound=None):
        if bound is None:
            return self.next(32)
        if bound & (bound - 1) == 0:
            return (bound * self.next_u(31)) >> 31
        while True:
            bits = self.next_u(31)
            val = bits % bound
            if bits - val + (bound - 1) < (1 << 31):
                return val

    def next_double(self):
        return ((self.next_u(26) << 27) + self.next_u(27)) * 1.1102230246251565e-16


GRAD = [(1, 1, 0), (-1, 1, 0), (1, -1, 0), (-1, -1, 0), (1, 0, 1), (-1, 0, 1), (1, 0, -1), (-1, 0, -1), (0, 1, 1), (0, -1, 1),
        (0, 1, -1), (0, -1, -1), (1, 1, 0), (0, -1, 1), (-1, 1, 0), (0, -1, -1)]
SQ3 = math.sqrt(3.0)
F2 = 0.5 * (SQ3 - 1.0)
G2 = (3.0 - SQ3) / 6.0


class Simplex:
    def __init__(self, r):
        r.next_double(); r.next_double(); r.next_double()
        p = list(range(256))
        for ix in range(256):
            off = r.next_int(256 - ix)
            p[ix], p[off + ix] = p[off + ix], p[ix]
        self.p = p

    def pp(self, x):
        return self.p[x & 0xFF]

    def corner(self, g, x, y):
        t = 0.5 - x * x - y * y
        if t < 0:
            return 0.0
        t *= t
        gg = GRAD[g]
        return t * t * (gg[0] * x + gg[1] * y)

    def value(self, xin, yin):
        s = (xin + yin) * F2
        i = math.floor(xin + s)
        j = math.floor(yin + s)
        t = (i + j) * G2
        x0 = xin - (i - t)
        y0 = yin - (j - t)
        i1, j1 = (1, 0) if x0 > y0 else (0, 1)
        x1 = x0 - i1 + G2
        y1 = y0 - j1 + G2
        x2 = x0 - 1.0 + 2.0 * G2
        y2 = y0 - 1.0 + 2.0 * G2
        ii = i & 0xFF
        jj = j & 0xFF
        g0 = self.pp(ii + self.pp(jj)) % 12
        g1 = self.pp(ii + i1 + self.pp(jj + j1)) % 12
        g2 = self.pp(ii + 1 + self.pp(jj + 1)) % 12
        return 70.0 * (self.corner(g0, x0, y0) + self.corner(g1, x1, y1) + self.corner(g2, x2, y2))


rnd = Rnd(0)
for _ in range(17292):
    rnd.next(32)
NOISE = Simplex(rnd)


def f32(v):
    return struct.unpack('f', struct.pack('f', v))[0]


def i32(v):
    v &= 0xFFFFFFFF
    return v - (1 << 32) if v & 0x80000000 else v


def jdiv(a, b):
    q = abs(a) // abs(b)
    return q if (a >= 0) == (b >= 0) else -q


def jmod(a, b):
    return a - jdiv(a, b) * b


def height(sx, sz):
    cx, cz = jdiv(sx, 2), jdiv(sz, 2)
    ssx, ssz = jmod(sx, 2), jmod(sz, 2)
    sq = i32(sx * sx + sz * sz)
    if sq < 0:
        return float('nan')
    d = 100.0 - math.sqrt(float(sq)) * 8.0
    d = max(-100.0, min(80.0, d))
    for xo in range(-12, 13):
        for zo in range(-12, 13):
            tx, tz = cx + xo, cz + zo
            if tx * tx + tz * tz > 4096 and NOISE.value(tx, tz) < -0.9:
                size = math.fmod(abs(float(tx)) * 3439.0 + abs(float(tz)) * 147.0, 13.0) + 9.0
                xd, zd = ssx - xo * 2, ssz - zo * 2
                nd = 100.0 - math.sqrt(xd * xd + zd * zd) * size
                d = max(d, max(-100.0, min(80.0, nd)))
    return d


x0, x1, z0, z1, n = map(int, sys.argv[1:6])
random.seed(1)
land = nan = 0
for _ in range(n):
    x = random.randint(x0, x1)
    z = random.randint(z0, z1)
    h = height(jdiv(x, 8), jdiv(z, 8))
    if h != h:
        nan += 1
    elif h > 8:
        land += 1
print('points %d: land %.1f%%, NaN bands %.1f%%' % (n, 100 * land / n, 100 * nan / n))
