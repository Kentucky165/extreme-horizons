"""Turns cheats on in a COPY of a save (level.dat: allowCommands 0 -> 1) so harness scripts can use commands there.
usage: python -I tools/allowcmds.py <save folder>     (never on a real save: harness copies only)"""
import gzip
import sys

p = sys.argv[1] + '/level.dat'
assert 'eh-harness' in p.replace(chr(92), '/'), 'only on harness copies'
raw = gzip.decompress(open(p, 'rb').read())
key = bytes([1, 0, 13]) + b'allowCommands'
i = raw.find(key)
assert i >= 0 and raw.count(key) == 1, 'allowCommands not found'
j = i + len(key)
print('allowCommands was', raw[j])
raw = raw[:j] + bytes([1]) + raw[j + 1:]
open(p, 'wb').write(gzip.compress(raw))
