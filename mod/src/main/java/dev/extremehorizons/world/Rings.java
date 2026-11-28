package dev.extremehorizons.world;

import dev.extremehorizons.data.Levels;
import it.unimi.dsi.fastutil.longs.LongArrayList;

/**
 * Clipmap ring layout. Level L covers an N x N node square around the camera whose origin is snapped to an even node
 * coordinate (so it lines up with level L+1's grid); the ring of level L is that square minus level L-1's square.
 * Each ring's nodes therefore sit at distances proportional to their size: on screen, a voxel stays about the same
 * number of pixels at every level.
 */
public final class Rings {
	private Rings() {
	}

	/** coarsest level needed so that level's square reaches the LOD distance */
	public static int topLevel(int quality, long lodDistanceBlocks) {
		long reach = (long) (quality / 2) * Levels.SECTION;
		int l = 0;
		while (reach < lodDistanceBlocks && l < Levels.MAX_LEVELS - 1) {
			reach <<= 1;
			l++;
		}
		return l;
	}

	/**
	 * R135: the finest level worth drawing for a camera {@code height} blocks above the world's top. The rings are laid
	 * out flat, for a camera on the ground: from a million blocks up the finest levels lay under the camera a million
	 * blocks away, thousands of voxels a pixel - noise over the whole view. A level whose square reaches less than the
	 * camera's height is left out (its voxels there would be finer than the ground rule gives at that distance); the first
	 * level kept covers its whole square. 0 on the ground (height 0): nothing changes there.
	 */
	public static int minLevel(int quality, int top, double height) {
		int l = 0;
		while (l < top && ((long) (quality / 2) * Levels.SECTION << l) < height) {
			l++;
		}
		return l;
	}

	/** square origin (node coordinates, even) of level L for a camera at block (bx, bz) */
	public static int origin(double b, int level, int quality) {
		int shift = Levels.sectionBlockShift(level);
		int c = (int) Math.floor(b / (1 << shift));
		int o = c - quality / 2 + 1;
		return o & ~1; // floor to even (works for negatives in two's complement)
	}

	/**
	 * Appends the ring nodes of every level, finest first. Nodes whose nearest point is beyond the LOD distance
	 * (circular cut) are left out.
	 */
	public static void compute(double camX, double camZ, int quality, long lodDistanceBlocks, LongArrayList out, int[] perLevel) {
		compute(camX, camZ, quality, lodDistanceBlocks, out, perLevel, -1, 0, null, 0);
	}

	/**
	 * As above, with a ragged edge (R125) between level {@code ragged} - 1 and level {@code ragged}: a level-{@code ragged}
	 * node lying inside the finer square within {@code depth} of its own nodes from that square's edge stays whole (its
	 * four finer children are left out) at random - by a fixed hash of the node, likelier the nearer the edge (row 0:
	 * depth / (depth + 1), the last row 1 / (depth + 1)). Where the finer level differs in more than voxel size (the
	 * world's own trees, TreeLayer) the change is no straight square line. As the camera comes nearer a node it lies
	 * deeper inside and splits for good; moving away it joins again: each node changes once, like the plain rings.
	 */
	public static void compute(double camX, double camZ, int quality, long lodDistanceBlocks, LongArrayList out, int[] perLevel,
		int ragged, int depth) {
		compute(camX, camZ, quality, lodDistanceBlocks, out, perLevel, ragged, depth, null, 0);
	}

	/**
	 * R135 (the whole world): when even the coarsest level's square falls short of the LOD distance (distances past what
	 * {@link Levels#MAX_LEVELS} levels reach at this detail), that level's square grows to the distance - its nodes are a
	 * million blocks across, a few thousand of them cover the world. {@code border} (min x, min z, max x, max z in blocks,
	 * or null): nodes wholly outside the world border are left out - nothing exists there, and it bounds the work.
	 */
	public static void compute(double camX, double camZ, int quality, long lodDistanceBlocks, LongArrayList out, int[] perLevel,
		int ragged, int depth, double @org.jspecify.annotations.Nullable [] border, double height) {
		int top = topLevel(quality, lodDistanceBlocks);
		int minL = minLevel(quality, top, height);
		boolean extend = ((long) (quality / 2) * Levels.SECTION << top) < lodDistanceBlocks;
		// whole nodes stay clear of the square two levels finer (its edge lies quality / 8 of them in)
		depth = Math.min(depth, quality / 8 - 1);
		boolean rag = ragged >= 1 && ragged > minL && ragged <= top && depth > 0;
		int rx0 = 0, rz0 = 0, rn = 0;
		if (rag) {
			// the finer square in units of level `ragged`
			rx0 = origin(camX, ragged - 1, quality) >> 1;
			rz0 = origin(camZ, ragged - 1, quality) >> 1;
			rn = quality / 2;
		}
		double maxD2 = (double) lodDistanceBlocks * lodDistanceBlocks;
		for (int l = minL; l <= top; l++) {
			int ox = origin(camX, l, quality), oz = origin(camZ, l, quality), n = quality;
			if (l == top && extend) {
				// the coarsest level reaches the distance itself: its square from the camera's node, the distance out
				int sb = Levels.sectionBlocks(l);
				int r = (int) Math.min(1 << 20, lodDistanceBlocks / sb + 2);
				int cx = (int) Math.floor(camX / sb), cz = (int) Math.floor(camZ / sb);
				ox = Math.min(ox, cx - r);
				oz = Math.min(oz, cz - r);
				n = Math.max(ox + quality, cx + r + 1) - ox;
				n = Math.max(n, Math.max(oz + quality, cz + r + 1) - oz);
			}
			int ix0 = Integer.MIN_VALUE, iz0 = Integer.MIN_VALUE, ix1 = Integer.MIN_VALUE, iz1 = Integer.MIN_VALUE;
			if (l > minL) {
				// inner square = level l-1's square, in level-l units (its origin is even, so this is exact)
				int iox = origin(camX, l - 1, quality), ioz = origin(camZ, l - 1, quality);
				ix0 = iox >> 1;
				iz0 = ioz >> 1;
				ix1 = ix0 + quality / 2;
				iz1 = iz0 + quality / 2;
			}
			int size = Levels.sectionBlocks(l);
			int before = out.size();
			for (int z = oz; z < oz + n; z++) {
				if (border != null && ((double) (z + 1) * size <= border[1] || (double) z * size >= border[3])) {
					continue;
				}
				for (int x = ox; x < ox + n; x++) {
					if (border != null && ((double) (x + 1) * size <= border[0] || (double) x * size >= border[2])) {
						continue;
					}
					if (x >= ix0 && x < ix1 && z >= iz0 && z < iz1) {
						// inside the finer square: there only where the edge is ragged and this node stays whole
						if (!(rag && l == ragged && whole(x, z, rx0, rz0, rn, depth, l))) {
							continue;
						}
					} else if (rag && l == ragged - 1 && whole(x >> 1, z >> 1, rx0, rz0, rn, depth, ragged)) {
						continue; // its parent stays whole
					}
					double nx = clamp(camX, (double) x * size, (double) (x + 1) * size) - camX;
					double nz = clamp(camZ, (double) z * size, (double) (z + 1) * size) - camZ;
					if (nx * nx + nz * nz > maxD2) {
						continue;
					}
					out.add(Levels.nodeKey(l, x, z));
				}
			}
			if (perLevel != null && l < perLevel.length) {
				perLevel[l] = out.size() - before;
			}
		}
	}

	/** ragged edge: does the level-{@code l} node (x, z) inside the finer square (rx0, rz0, rn of its nodes) stay whole */
	static boolean whole(int x, int z, int rx0, int rz0, int rn, int depth, int l) {
		int d = Math.min(Math.min(x - rx0, rx0 + rn - 1 - x), Math.min(z - rz0, rz0 + rn - 1 - z));
		if (d < 0 || d >= depth) {
			return false;
		}
		long h = (long) x * 0x9E3779B97F4A7C15L ^ (long) z * 0xC2B2AE3D27D4EB4FL ^ (long) l * 0x165667B19E3779F9L;
		h ^= h >>> 31;
		h *= 0xBF58476D1CE4E5B9L;
		h ^= h >>> 29;
		double u = (h >>> 11) * 0x1.0p-53;
		return u * (depth + 1) < depth - d;
	}

	private static double clamp(double v, double lo, double hi) {
		return v < lo ? lo : Math.min(v, hi);
	}
}
