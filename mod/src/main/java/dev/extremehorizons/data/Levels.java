package dev.extremehorizons.data;

/**
 * LOD level math. Level L: voxel edge 2^L blocks, section = 32^3 voxels = 32*2^L blocks per side.
 * A node is the column of sections at (L, sx, sz).
 */
public final class Levels {
	public static final int SECTION_BITS = 5;
	public static final int SECTION = 1 << SECTION_BITS;
	/**
	 * 16 since R135 (the whole world: level 15's sections are 1,048,576 blocks, its ring at detail 64 reaches 33.5 million
	 * blocks; the node key keeps 4 bits of level, so 16 is the most); 14 since R124, 12 before
	 */
	public static final int MAX_LEVELS = 16;

	private Levels() {
	}

	/** blocks per section side at level L */
	public static int sectionBlocks(int level) {
		return SECTION << level;
	}

	public static int sectionBlockShift(int level) {
		return SECTION_BITS + level;
	}

	/** packed node key: level(4) | x(30, signed) | z(30, signed) */
	public static long nodeKey(int level, int x, int z) {
		return ((long) level << 60) | ((x & 0x3FFFFFFFL) << 30) | (z & 0x3FFFFFFFL);
	}

	public static int keyLevel(long key) {
		return (int) (key >>> 60);
	}

	public static int keyX(long key) {
		return (int) ((key << 4) >> 34);
	}

	public static int keyZ(long key) {
		return (int) ((key << 34) >> 34);
	}

	/** lowest section y index (in level-L section units) that covers world y minY */
	public static int minSectionY(int level, int minY) {
		return Math.floorDiv(minY, sectionBlocks(level));
	}

	/** one past the highest section y index covering world y maxY (exclusive bound) */
	public static int maxSectionY(int level, int maxYExclusive) {
		return Math.floorDiv(maxYExclusive - 1, sectionBlocks(level)) + 1;
	}

	public static String keyString(long key) {
		return "L" + keyLevel(key) + "[" + keyX(key) + "," + keyZ(key) + "]";
	}
}
