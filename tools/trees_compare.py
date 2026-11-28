#!/usr/bin/env python3
"""
Puts the Big Globe tree look shots side by side: per row a label and its images (real / LOD shots of one camera from
different runs), each scaled to the same width, into one PNG; with --pair it also copies <name>_real/_lod/_levels into
a folder and runs tools/seam/compare.py pair on it.
usage:
  python tools/trees_compare.py strip <out.png> <label>=<png> [<label>=<png> ...]
  python tools/trees_compare.py pair <out dir> <name> <real.png> <lod.png> <levels.png>
"""
import shutil
import subprocess
import sys
from pathlib import Path

from PIL import Image, ImageDraw


def strip(out, items, width=960):
	ims = []
	for label, path in items:
		im = Image.open(path).convert('RGB')
		im = im.resize((width, int(im.height * width / im.width)))
		ImageDraw.Draw(im).rectangle((0, 0, 8 * len(label) + 12, 22), fill=(0, 0, 0))
		ImageDraw.Draw(im).text((6, 5), label, fill=(255, 255, 255))
		ims.append(im)
	h = max(i.height for i in ims)
	sheet = Image.new('RGB', (width * len(ims) + 8 * (len(ims) - 1), h), (30, 30, 30))
	for k, im in enumerate(ims):
		sheet.paste(im, (k * (width + 8), 0))
	sheet.save(out)
	print('wrote', out)


def pair(out, name, real, lod, levels):
	out = Path(out)
	out.mkdir(parents=True, exist_ok=True)
	for src, kind in ((real, 'real'), (lod, 'lod'), (levels, 'levels')):
		shutil.copy(src, out / f'{name}_{kind}.png')
	here = Path(__file__).parent
	subprocess.run([sys.executable, str(here / 'seam' / 'compare.py'), 'pair', str(out), name], check=False)


if __name__ == '__main__':
	if sys.argv[1] == 'strip':
		strip(sys.argv[2], [a.split('=', 1) for a in sys.argv[3:]])
	else:
		pair(*sys.argv[2:7])
