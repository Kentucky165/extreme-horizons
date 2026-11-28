#!/usr/bin/env python3
"""
Writes the Big Globe tree look scripts (tools/scripts/trees_*.txt). Per site the same camera, 90 blocks south of a
dense forest of one species, 30 above the ground, looking at it (fov ~70, a common player setting: zoom 2), in a fresh world of
seed 4242 each run, so tools/seam/compare.py can pair the shots:
  trees_real_<sites>   render distance 12, the real chunks with their trees grown: <site>_real
  trees_lod_<sites>    render distance 2, the forest all LOD (Big Globe's forest exactly, levels 0-2): <site>_lod,
                       <site>_levels (LOD levels tinted)
  trees_model_<sites>  the same with the exact forest off: the model trees drawn while it is computed: <site>_model
  trees_far_<sites>    a camera 700 blocks out (levels 1-3 by the quality setting): far canopy vs the exact forest
Each run stays under 3 minutes (one harness at a time, shared with other work).
usage: python tools/trees_scripts.py
"""
from pathlib import Path

SEED = 4242
# bgfind 9000 64 around the spawn (results/1014-182645-BG_trees_find): species x z ground foliage
SITES = {
	"acacia": (3687, 7784),
	"birch": (2279, 6376),
	"cherry": (2215, 7144),
	"darkoak": (4199, 8168),
	"jungle": (3047, 7080),
	"mangrove": (4647, 8808),
	"oak": (2599, 7976),
	"spruce": (5671, 3880),
}
DIST, HEIGHT, PITCH = 90, 30, 14
# per site camera height and pitch where 30 / 14 puts the camera inside or among the trees (jungle trees reach 80)
CAMS = {"jungle": (70, 24), "spruce": (50, 20), "birch": (40, 16), "oak": (45, 18), "cherry": (60, 22), "mangrove": (60, 22), "darkoak": (50, 20)}

HEAD = """# Big Globe tree look ({what}: {names}). Written by tools/trees_scripts.py
set pregen=false
set exactGeneration=false
set saveLods=false
set zoomDetail=false
set bigGlobeStructureTerrain=false
{extra}world eh-trees {seed} preset=bigglobe:bigglobe
waitworld 200
cmd gamemode spectator
cmd time set 6000
cmd gamerule advance_time false
cmd weather clear
hud off
shaders off
fps 60
zoom 2
"""


def cam(name, dist=DIST, height=None, pitch=None, old=False):
	# old: the first camera (30 above the ground, pitch 14) the before/after shots of oak, jungle and spruce used
	x, z = SITES[name]
	h, p = (HEIGHT, PITCH) if old else CAMS.get(name, (HEIGHT, PITCH))
	return f"tpground {x} {z + dist} {height or h} 180 {pitch or p}\n"


def real(names, old=False):
	out = HEAD.format(what="real chunks", names=", ".join(names), seed=SEED, extra="")
	for n in names:
		out += "rd 2\n" + cam(n, old=old) + "wait 3\nrd 12\nwait 70\nbgstats\n" + f"shot {n}_real\n"
	return out + "quit\n"


def lod(names, first=45, later=40, model=False, old=False):
	out = HEAD.format(what="model trees" if model else "LOD forest", names=", ".join(names), seed=SEED,
		extra="set bigGlobeExactTrees=false\n" if model else "")
	suffix = "model" if model else "lod"
	for i, n in enumerate(names):
		out += "rd 2\n" + cam(n, old=old) + f"wait {first if i == 0 else later}\nbgstats\nshot {n}_{suffix}\n"
		if not model:
			out += f"set debugLevels=true\nwait 2\nshot {n}_levels\nset debugLevels=false\n"
	return out + "quit\n"


def far(names, wait=35):
	# first above the forest (its regions computed and cached), then 700 blocks south of it: quality 8 makes it level 3
	# there (level 0 reaches 128 blocks, 1 256, 2 512, 3 1024) - the canopy, old rule (bgoldcanopy) and new - then
	# quality 32 (default) makes it level 1: the exact forest from the cache. zoom 4: ~35 degrees, the far forest larger
	out = HEAD.format(what="far canopy", names=", ".join(names), seed=SEED, extra="")
	for n in names:
		out += "rd 2\n" + cam(n, dist=0, height=60, pitch=20) + "wait 40\nbgstats\nzoom 4\nset quality=8\nbgoldcanopy on\n"
		out += cam(n, dist=700, height=200, pitch=15) + f"wait {wait}\nshot {n}_canopyold\nbgoldcanopy off\nset trees=true\nwait 30\n"
		out += f"shot {n}_canopy\nset debugLevels=true\nwait 2\nshot {n}_canopylevels\nset debugLevels=false\nset quality=32\nwait 30\n"
		out += f"bgstats\nshot {n}_exactfar\nset debugLevels=true\nwait 2\nshot {n}_exactfarlevels\nset debugLevels=false\n"
	return out + "quit\n"


GROUPS = [("oak", "jungle"), ("spruce", "birch"), ("acacia", "cherry"), ("darkoak", "mangrove")]

LOD_GROUPS = [("oak", "jungle", "spruce"), ("birch", "acacia", "cherry"), ("darkoak", "mangrove")]

if __name__ == "__main__":
	d = Path(__file__).parent / "scripts"
	names = []
	# first set: the first camera everywhere (before/after shots); second set ("2"): the per-site cameras (CAMS)
	for gen, old in (("", True), ("2", False)):
		for g in GROUPS:
			tag = "_".join(g)
			(d / f"trees_real{gen}_{tag}.txt").write_text(real(g, old=old))
			names.append(f"trees_real{gen}_{tag}")
		for g in LOD_GROUPS:
			tag = "_".join(g)
			(d / f"trees_lod{gen}_{tag}.txt").write_text(lod(g, old=old))
			(d / f"trees_model{gen}_{tag}.txt").write_text(lod(g, first=35, later=30, model=True, old=old))
			names += [f"trees_lod{gen}_{tag}", f"trees_model{gen}_{tag}"]
	for n in ("jungle", "oak", "spruce", "birch"):
		(d / f"trees_far_{n}.txt").write_text(far([n]))
		names.append(f"trees_far_{n}")
	print("wrote", ", ".join(names))
