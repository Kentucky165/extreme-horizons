package dev.extremehorizons.data;

import java.util.Arrays;

/**
 * Dense voxel volume of one node with a one-voxel border on every side, so the mesher can cull faces against the
 * neighbours without looking them up. Layout: index = (y * P + z) * P + x, P = 34. y = 0 is the border below
 * the lowest section, y = sections*32 + 1 the border above the highest. One instance per worker thread, reused.
 */
public final class NodeVolume {
	public static final int P = Levels.SECTION + 2;
	public static final int PLANE = P * P;

	public int level;
	public int nodeX, nodeZ;
	/** section y index (level units) of the lowest section */
	public int sectionMin;
	public int sections;
	public int[] data = new int[0];
	/** biome indices whose palette was a guess while building this volume (rebuilt once they are learned) */
	public final java.util.BitSet guessed = new java.util.BitSet(256);
	/**
	 * per section: 0 = may have faces, 1 = all solid with solid all around (no faces), 2 = all air (no faces).
	 */
	public byte[] sectionState = new byte[0];
	/** voxels below this padded y are solid stone (not stored explicitly) — always 0 here, everything is stored */
	public int heightVoxels;
	/**
	 * the cave region, one bit per voxel (same index as {@link #data}): below the cave line of real chunks, seen only
	 * from inside a cave. From outside, the mesher draws it as the solid stone it used to be filled with.
	 */
	public long[] cave = new long[0];
	public boolean anyCave;

	/** drawn with stand-in trees while the exact ones are computed (Big Globe's forest): rebuilt when they are there */
	public boolean forestPending;
	/**
	 * levels 0-2 built with the tree model, not the exact forest: too far from the player for it (R85). Built again with
	 * the exact forest once the player comes within bigGlobeExactForestBlocks
	 */
	public boolean treesFar;
	/**
	 * set by the caller before generate (not reset): the node has a mesh on screen already. A source may build a first
	 * version quickly and the exact one later (upgradePending) - not when something is shown already
	 */
	public boolean shown;
	/** a quick first version (Big Globe's nether level 1 from sample columns): built again exactly, after every node not shown yet */
	public boolean upgradePending;
	/** drawn without its plants while they are computed (Big Globe's foliage): rebuilt when they are there */
	public boolean foliagePending;
	/** the source carved its caves into it (NodeSource.carves) */
	public boolean carved;
	/** caves carved only in a band of heights (deep underground, fast): rock outside it - not for the surface view */
	public boolean deepOnly;
	/**
	 * padded rows 1 .. solidFloor - 1 are opaque in every column (Big Globe: the rock under the surface, written in one
	 * go): computeSectionStates and SnowTops skip them. 0 = unknown (anything else that writes there resets it)
	 */
	public int solidFloor;
	/**
	 * The volume holds only a band of heights around the node's terrain (BigGlobeSource): everything under it is rock,
	 * everything over it sky. A full-height volume is 2048 blocks of mostly buried stone (2.4 million voxels at level
	 * 0) that every pass - voxel writes, section scans, snow, meshing - walked through. bandOk() tells whether the band
	 * held everything; if not the node is built again at full height (LodManager.build)
	 */
	public boolean band;
	/** something above the band's top was cut off (a column, a tree): not a valid band */
	public boolean bandOverflow;
	/** set by the builder before generating: a band may be used (false = full height, the band did not fit) */
	public boolean allowBand = true;
	/** set by the builder: the node is near the camera (CpuBudget: its build keeps the LODs' reserve against real chunks) */
	public boolean nearCamera = true;
	/** set by the builder before generating: the band from an ancestor (world y), MIN_VALUE = none (work it out) */
	public int bandHintLo = Integer.MIN_VALUE, bandHintHi;
	/** where the band came from: 0 = the source worked it out, 1-4 = an ancestor that many levels up (harness stats) */
	public int bandHintUp;
	/** why bandOk failed last: 1 something cut off at the top (overflow), 2 not solid at the bottom, 3 not empty at the top */
	public int bandFail;
	/**
	 * the band's bottom / top is the world's (the volume holds the lowest / highest section anyway): nothing there to
	 * check, the full-height build has the same rows. At levels 5+ (1024-block sections) the band nearly always reached
	 * the world's floor, the row under it is outside the world (air): every one of those nodes was built twice
	 */
	public boolean bandAtFloor, bandAtTop;
	/** the source put its exact trees in (not stand-ins) */
	public boolean exactTrees;
	/** the source's lowest and highest ground over the node's columns (world y; lo > hi: not known) */
	public int groundMin = Integer.MAX_VALUE, groundMax = Integer.MIN_VALUE;

	public void reset(int level, int nodeX, int nodeZ, int sectionMin, int sections) {
		guessed.clear();
		forestPending = false;
		treesFar = false;
		upgradePending = false;
		foliagePending = false;
		carved = false;
		deepOnly = false;
		solidFloor = 0;
		band = false;
		bandOverflow = false;
		bandAtFloor = false;
		bandAtTop = false;
		exactTrees = false;
		groundMin = Integer.MAX_VALUE;
		groundMax = Integer.MIN_VALUE;
		this.level = level;
		this.nodeX = nodeX;
		this.nodeZ = nodeZ;
		this.sectionMin = sectionMin;
		this.sections = sections;
		this.heightVoxels = sections * Levels.SECTION + 2;
		int n = heightVoxels * PLANE;
		if (data.length < n) {
			data = new int[n];
		}
		Arrays.fill(data, 0, n, Voxel.SKY_AIR);
		int words = (n + 63) >> 6;
		if (cave.length < words) {
			cave = new long[words];
		} else if (anyCave) {
			Arrays.fill(cave, 0L); // all of it: the last volume may have been taller
		}
		anyCave = false;
		if (sectionState.length < sections) {
			sectionState = new byte[sections];
		}
		Arrays.fill(sectionState, 0, sections, (byte) 0);
	}

	/**
	 * Recomputes {@link #sectionState} by looking at the voxels: 2 when a section holds nothing drawable, 1 when it
	 * and everything around it is opaque, else 0. Used after real data replaced columns.
	 */
	public void computeSectionStates(byte[] cls) {
		// every finished volume passes here before it is meshed: thin snow folds into the block under it first
		SnowTops.apply(this);
		cls = MaterialRegistry.get().classes(); // snow-topped variants may have just been added
		for (int k = 0; k < sections; k++) {
			int y0 = 1 + k * Levels.SECTION;
			if (y0 - 1 >= 1 && y0 + Levels.SECTION < solidFloor) {
				sectionState[k] = 1; // inside the rock floor, its borders too: solid, nothing to scan
				continue;
			}
			boolean anyVisible = false, allOpaque = true;
			for (int y = y0 - 1; y <= y0 + Levels.SECTION && (allOpaque || !anyVisible); y++) {
				boolean inner = y >= y0 && y < y0 + Levels.SECTION;
				int base = y * PLANE;
				for (int i = 0; i < PLANE; i++) {
					int mat = data[base + i] & Voxel.MATERIAL_MASK;
					byte c = mat == 0 ? MaterialRegistry.CLASS_AIR : mat < cls.length ? cls[mat] : MaterialRegistry.CLASS_OPAQUE;
					if (c != MaterialRegistry.CLASS_OPAQUE) {
						allOpaque = false;
					}
					if (inner && (c != MaterialRegistry.CLASS_AIR || anyCave && isCave(base + i))) {
						anyVisible = true;
					}
				}
			}
			sectionState[k] = (byte) (!anyVisible ? 2 : allOpaque ? 1 : 0);
		}
	}

	/**
	 * A band volume is valid when nothing was cut off: its bottom two rows are rock (or the cave region, drawn as rock
	 * from outside) in every column and its top two rows empty.
	 */
	public boolean bandOk(byte[] cls) {
		if (!band) {
			return true;
		}
		bandFail = 0;
		if (bandOverflow) {
			bandFail = 1;
			return false;
		}
		int h = heightVoxels;
		for (int y = 0; y < (bandAtFloor ? 0 : 2); y++) {
			int base = y * PLANE;
			for (int i = 0; i < PLANE; i++) {
				int mat = data[base + i] & Voxel.MATERIAL_MASK;
				byte c = mat == 0 ? MaterialRegistry.CLASS_AIR : mat < cls.length ? cls[mat] : MaterialRegistry.CLASS_OPAQUE;
				if (c != MaterialRegistry.CLASS_OPAQUE && !(anyCave && isCave(base + i))) {
					bandFail = 2;
					return false;
				}
			}
		}
		for (int y = bandAtTop ? h : h - 2; y < h; y++) {
			int base = y * PLANE;
			for (int i = 0; i < PLANE; i++) {
				if ((data[base + i] & Voxel.MATERIAL_MASK) != 0) {
					bandFail = 3;
					return false;
				}
			}
		}
		return true;
	}

	public void setCave(int idx) {
		cave[idx >> 6] |= 1L << idx;
		anyCave = true;
	}

	public boolean isCave(int idx) {
		return (cave[idx >> 6] & (1L << idx)) != 0;
	}

	public static int index(int x, int y, int z) {
		return (y * P + z) * P + x;
	}

	/** padded y of world voxel row vy (level units) */
	public int paddedY(int vy) {
		return vy - sectionMin * Levels.SECTION + 1;
	}

	/** world block y of the volume's lowest stored voxel row (the bottom border) */
	public int worldVoxelBottom() {
		return sectionMin * Levels.SECTION - 1;
	}
}
