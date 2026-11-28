package dev.extremehorizons.gen;

import dev.extremehorizons.data.MaterialRegistry;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

/**
 * Stateless tree model for seed-generated terrain. The world is cut into 5x5-block cells; each cell holds at most
 * one tree whose existence, kind variant, offset and height come from a hash of (seed, cell). Any column can ask
 * "which canopy covers me" independently, in any order, on any thread.
 */
public final class Vegetation {
	public static final int NONE = 0, OAK = 1, OAK_BIRCH = 2, BIRCH = 3, TALL_BIRCH = 4, DARK_OAK = 5, PALE_OAK = 6,
		CHERRY = 7, SPRUCE = 8, TALL_SPRUCE = 9, ACACIA = 10, JUNGLE = 11, SWAMP_OAK = 12, MANGROVE = 13, CACTUS = 14,
		MUSHROOM = 15, CHORUS = 16;
	private static final int KINDS = 17;

	private static final int CELL = 5;

	private static final int SHAPE_BLOB = 0, SHAPE_CONE = 1, SHAPE_DISC = 2, SHAPE_COLUMN = 3;

	// per kind: shape, trunk min, trunk range, canopy radius, canopy half height, leaves, log
	private static final int[] SHAPE = new int[KINDS];
	private static final int[] TRUNK_MIN = new int[KINDS];
	private static final int[] TRUNK_RANGE = new int[KINDS];
	private static final float[] RADIUS = new float[KINDS];
	private static final float[] HALF_H = new float[KINDS];
	private static final int[] LEAVES = new int[KINDS];
	private static final int[] LOG = new int[KINDS];
	private static final int[] ALT_LEAVES = new int[KINDS];
	private static final int[] ALT_LOG = new int[KINDS];

	static {
		def(OAK, SHAPE_BLOB, 4, 3, 2.6f, 2.0f, Blocks.OAK_LEAVES, Blocks.OAK_LOG);
		def(OAK_BIRCH, SHAPE_BLOB, 4, 3, 2.6f, 2.0f, Blocks.OAK_LEAVES, Blocks.OAK_LOG);
		alt(OAK_BIRCH, Blocks.BIRCH_LEAVES, Blocks.BIRCH_LOG);
		def(BIRCH, SHAPE_BLOB, 5, 3, 2.4f, 2.2f, Blocks.BIRCH_LEAVES, Blocks.BIRCH_LOG);
		def(TALL_BIRCH, SHAPE_BLOB, 9, 5, 2.4f, 2.6f, Blocks.BIRCH_LEAVES, Blocks.BIRCH_LOG);
		def(DARK_OAK, SHAPE_BLOB, 6, 3, 3.8f, 1.8f, Blocks.DARK_OAK_LEAVES, Blocks.DARK_OAK_LOG);
		def(PALE_OAK, SHAPE_BLOB, 6, 3, 3.8f, 1.8f, Blocks.PALE_OAK_LEAVES, Blocks.PALE_OAK_LOG);
		def(CHERRY, SHAPE_BLOB, 5, 3, 3.6f, 2.0f, Blocks.CHERRY_LEAVES, Blocks.CHERRY_LOG);
		def(SPRUCE, SHAPE_CONE, 6, 5, 2.8f, 4.0f, Blocks.SPRUCE_LEAVES, Blocks.SPRUCE_LOG);
		def(TALL_SPRUCE, SHAPE_CONE, 14, 12, 3.4f, 8.0f, Blocks.SPRUCE_LEAVES, Blocks.SPRUCE_LOG);
		def(ACACIA, SHAPE_DISC, 5, 3, 3.6f, 1.0f, Blocks.ACACIA_LEAVES, Blocks.ACACIA_LOG);
		def(JUNGLE, SHAPE_BLOB, 8, 18, 3.2f, 2.4f, Blocks.JUNGLE_LEAVES, Blocks.JUNGLE_LOG);
		def(SWAMP_OAK, SHAPE_BLOB, 5, 2, 3.2f, 1.6f, Blocks.OAK_LEAVES, Blocks.OAK_LOG);
		def(MANGROVE, SHAPE_BLOB, 6, 4, 3.2f, 2.2f, Blocks.MANGROVE_LEAVES, Blocks.MANGROVE_LOG);
		def(CACTUS, SHAPE_COLUMN, 1, 3, 0.5f, 0f, Blocks.CACTUS, Blocks.CACTUS);
		def(MUSHROOM, SHAPE_DISC, 5, 3, 3.0f, 1.0f, Blocks.RED_MUSHROOM_BLOCK, Blocks.MUSHROOM_STEM);
		alt(MUSHROOM, Blocks.BROWN_MUSHROOM_BLOCK, Blocks.MUSHROOM_STEM);
		def(CHORUS, SHAPE_COLUMN, 3, 8, 0.5f, 0f, Blocks.CHORUS_PLANT, Blocks.CHORUS_PLANT);
		// (an upright piece of stem: the default state joins nothing - a knob)
		LOG[CHORUS] = ALT_LOG[CHORUS] = MaterialRegistry.get().chorusStem();
	}

	private static void def(int k, int shape, int tMin, int tRange, float r, float halfH, Block leaves, Block log) {
		MaterialRegistry m = MaterialRegistry.get();
		SHAPE[k] = shape;
		TRUNK_MIN[k] = tMin;
		TRUNK_RANGE[k] = tRange;
		RADIUS[k] = r;
		HALF_H[k] = halfH;
		LEAVES[k] = m.idOf(leaves.defaultBlockState());
		LOG[k] = m.idOf(log.defaultBlockState());
		ALT_LEAVES[k] = LEAVES[k];
		ALT_LOG[k] = LOG[k];
	}

	private static void alt(int k, Block leaves, Block log) {
		MaterialRegistry m = MaterialRegistry.get();
		ALT_LEAVES[k] = m.idOf(leaves.defaultBlockState());
		ALT_LOG[k] = m.idOf(log.defaultBlockState());
	}

	private Vegetation() {
	}

	/** canopy radius of a tree kind (blocks) */
	public static float radius(int kind) {
		return kind <= 0 || kind >= KINDS ? 2.6f : RADIUS[kind];
	}

	/** result of a canopy query for one column */
	public static final class Hit {
		/** world y range of leaves at this column, inclusive; bottom > top when none */
		public int leafBottom, leafTop;
		public int leaves;
		/** world y range of trunk at this column (only when the column is the trunk) */
		public int trunkBottom, trunkTop;
		public int log;

		void clear() {
			leafBottom = 1;
			leafTop = 0;
			trunkBottom = 1;
			trunkTop = 0;
		}

		public boolean hasLeaves() {
			return leafTop >= leafBottom;
		}

		public boolean hasTrunk() {
			return trunkTop >= trunkBottom;
		}
	}

	/** ground height lookup for tree bases near the column; MIN_VALUE where no tree can stand (cliff, water) */
	public interface Ground {
		int heightAt(int x, int z);
	}

	/**
	 * Fills {@code hit} with the tallest canopy over (x, z). {@code kind}/{@code density} come from the column's biome;
	 * {@code ground} gives the base height for a tree centred elsewhere.
	 */
	public static void query(long seed, int x, int z, int kind, float density, Ground ground, Hit hit) {
		hit.clear();
		if (kind == NONE || density <= 0) {
			return;
		}
		float p = Math.min(0.9f, density * (CELL * CELL) / 256f);
		int reach = (int) Math.ceil(RADIUS[kind] + 2);
		int cx0 = Math.floorDiv(x - reach, CELL), cx1 = Math.floorDiv(x + reach, CELL);
		int cz0 = Math.floorDiv(z - reach, CELL), cz1 = Math.floorDiv(z + reach, CELL);
		for (int cz = cz0; cz <= cz1; cz++) {
			for (int cx = cx0; cx <= cx1; cx++) {
				long h = hash(seed, cx, cz);
				if (unit(h) >= p) {
					continue;
				}
				h = mix(h);
				int tx = cx * CELL + 1 + (int) ((h >>> 8) % (CELL - 2));
				int tz = cz * CELL + 1 + (int) ((h >>> 20) % (CELL - 2));
				int dx = x - tx, dz = z - tz;
				float d2 = dx * dx + dz * dz;
				float r = RADIUS[kind] * (0.85f + 0.3f * unit(mix(h ^ 0x51L)));
				if (d2 > r * r && !(dx == 0 && dz == 0)) {
					continue;
				}
				int g = ground.heightAt(tx, tz);
				if (g == Integer.MIN_VALUE) {
					continue; // no tree on a cliff face or in water: its canopy floated beside the rock
				}
				int base = g + 1;
				int trunk = TRUNK_MIN[kind] + (int) ((h >>> 32) % (TRUNK_RANGE[kind] + 1));
				boolean alt = ((h >>> 40) & 1) != 0;
				int leaves = alt ? ALT_LEAVES[kind] : LEAVES[kind];
				int log = alt ? ALT_LOG[kind] : LOG[kind];
				int top = base + trunk;
				int lb, lt;
				float dn = (float) Math.sqrt(d2) / r;
				switch (SHAPE[kind]) {
					case SHAPE_CONE -> {
						// radius shrinks linearly to the tip: a column at normalised distance dn sees leaves from the
						// cone's bottom to where the cone narrows to it
						float hh = HALF_H[kind] * 2 * (0.8f + 0.4f * unit(mix(h ^ 0x77L)));
						if (dn > 1f) {
							continue;
						}
						lb = top - (int) hh;
						lt = top - (int) (hh * dn) + 1;
					}
					case SHAPE_DISC -> {
						if (dn > 1f) {
							continue;
						}
						lb = top - (int) HALF_H[kind];
						lt = top;
					}
					case SHAPE_COLUMN -> {
						lb = 1;
						lt = 0;
						if (dx == 0 && dz == 0) {
							// cactus / chorus: the "trunk" is the plant itself
							if (top - 1 > hit.trunkTop) {
								hit.trunkBottom = base;
								hit.trunkTop = top - 1;
								hit.log = log;
							}
						}
						continue;
					}
					default -> {
						if (dn > 1f) {
							continue;
						}
						float hh = HALF_H[kind] * (float) Math.sqrt(Math.max(0, 1 - dn * dn));
						int centre = top - 1;
						lb = centre - Math.max(0, (int) hh);
						lt = centre + Math.max(0, (int) (hh + 0.5f));
					}
				}
				if (dx == 0 && dz == 0 && top - 1 > hit.trunkTop) {
					hit.trunkBottom = base;
					hit.trunkTop = Math.max(base, lb - 1);
					hit.log = log;
				}
				if (lt > hit.leafTop) {
					hit.leafBottom = lb;
					hit.leafTop = lt;
					hit.leaves = leaves;
				}
			}
		}
	}

	static long hash(long seed, int cx, int cz) {
		long h = seed ^ 0x9E3779B97F4A7C15L;
		h ^= (long) cx * 0xC2B2AE3D27D4EB4FL;
		h ^= (long) cz * 0x165667B19E3779F9L;
		return mix(h);
	}

	static long mix(long z) {
		z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
		z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
		return z ^ (z >>> 31);
	}

	static float unit(long h) {
		return (h >>> 40) * 0x1.0p-24f;
	}
}
