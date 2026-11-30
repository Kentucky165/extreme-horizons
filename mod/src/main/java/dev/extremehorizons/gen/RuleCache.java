package dev.extremehorizons.gen;

import java.util.Arrays;

/**
 * R152: the surface rules' blocks of the top DEPTH blocks of a column, shared by every thread (direct-mapped, striped
 * locks, like SurfaceCache). A tree chunk's stamp world covers its 3 x 3 chunks, so each column's ground was worked out
 * by the rules in up to nine chunk builds; the answer only depends on the column (its predicted ground, the slope
 * around it, the biomes). Values are block state ids + 1; 0 = not cached.
 */
public final class RuleCache {
	public static final int DEPTH = 4;
	private static final int BITS = 18, SIZE = 1 << BITS, STRIPES = 64;
	private final long[] keys = new long[SIZE];
	private final int[] values = new int[SIZE * DEPTH];
	private final Object[] locks = new Object[STRIPES];

	RuleCache() {
		Arrays.fill(keys, Long.MIN_VALUE);
		for (int i = 0; i < STRIPES; i++) {
			locks[i] = new Object();
		}
	}

	private static long key(int x, int z) {
		return (long) x << 32 | (z & 0xFFFFFFFFL);
	}

	private static int slot(long key) {
		return (int) ((key * 0x9E3779B97F4A7C15L) >>> (64 - BITS));
	}

	/** the state id + 1 at depth d (0 = the top block) of column (x, z), 0 when not cached */
	public int get(int x, int z, int d) {
		long k = key(x, z);
		int i = slot(k);
		synchronized (locks[i & (STRIPES - 1)]) {
			return keys[i] == k ? values[i * DEPTH + d] : 0;
		}
	}

	/** ids are stored + 1 (air is id 0, and 0 means not cached) */
	public void put(int x, int z, int d, int stateIdPlusOne) {
		long k = key(x, z);
		int i = slot(k);
		synchronized (locks[i & (STRIPES - 1)]) {
			if (keys[i] != k) {
				keys[i] = k;
				Arrays.fill(values, i * DEPTH, i * DEPTH + DEPTH, 0);
			}
			values[i * DEPTH + d] = stateIdPlusOne;
		}
	}
}
