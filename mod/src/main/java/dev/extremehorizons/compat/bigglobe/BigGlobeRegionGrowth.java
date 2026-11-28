package dev.extremehorizons.compat.bigglobe;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.Nullable;

/**
 * Big Globe's forest, the same every time: trees grown region by region in a fixed order. The world is cut into
 * REGION-block squares coloured 0-3 in a 2x2 pattern; all regions of colour 0 grow first, then 1, 2, 3, and inside a
 * region the trees grow one after another by position. A tree reaches at most REACH blocks sideways (measured 27,
 * half a region), so only adjacent regions can touch each other's trees and two regions of one colour never do: each
 * region's trees grow into a world holding the bushes (Big Globe places them in the feature step, before any tree)
 * and what its lower-coloured neighbours grew, and the result does not depend on any order of loading or ticking.
 * This class computes that forest from the seed (BigGlobeExactTrees: the spots, BigGlobeTreeGrower: the trees); the
 * LODs draw it, and the game pastes each tree from it when Big Globe's marker for it is ready (BigGlobeForest) - so
 * what the LOD shows is what grows, block for block (measured: 99.7% of tree blocks; two real worlds 99.98%).
 */
final class BigGlobeRegionGrowth implements BigGlobeForest.TreeSource {
	static final int REGION = 64, SHIFT = 6, REACH = REGION / 2;
	/** cached regions, by their blocks (a dense jungle region holds ~150k, at 8 bytes each) */
	private static final long MAX_CACHED_BLOCKS = 24_000_000L;

	/**
	 * A region's trees as grown: every block they placed that is still theirs at the end of the region (a later tree
	 * of the same region may have replaced it), with the tree it belongs to. Compact: positions packed relative to the
	 * region (sorted, for binary search), states through a small palette.
	 */
	static final class Result {
		final int rx, rz, minY;
		final BigGlobeExactTrees.Spawn[] trees;
		final int[] packed;
		final short[] stateIndex, owner;
		final BlockState[] palette;

		Result(int rx, int rz, int minY, BigGlobeExactTrees.Spawn[] trees, int[] packed, short[] stateIndex, short[] owner, BlockState[] palette) {
			this.rx = rx;
			this.rz = rz;
			this.minY = minY;
			this.trees = trees;
			this.packed = packed;
			this.stateIndex = stateIndex;
			this.owner = owner;
			this.palette = palette;
		}

		int size() {
			return packed.length;
		}

		int x(int i) {
			return (rx << SHIFT) + (packed[i] & 0xFF) - REGION;
		}

		int z(int i) {
			return (rz << SHIFT) + ((packed[i] >>> 8) & 0xFF) - REGION;
		}

		int y(int i) {
			return minY + (packed[i] >>> 16);
		}

		BlockState state(int i) {
			return palette[stateIndex[i]];
		}

		/** -1 if the position cannot be in this region's result */
		int pack(int x, int y, int z) {
			int lx = x - (rx << SHIFT) + REGION, lz = z - (rz << SHIFT) + REGION, ly = y - minY;
			if (lx < 0 || lx > 255 || lz < 0 || lz > 255 || ly < 0 || ly > 0x7FFF) {
				return -1;
			}
			return (ly << 16) | (lz << 8) | lx;
		}

		boolean contains(int x, int y, int z) {
			int p = pack(x, y, z);
			return p >= 0 && java.util.Arrays.binarySearch(packed, p) >= 0;
		}
	}

	/** a cached region: its result, and who computes it */
	private static final class Entry {
		final CompletableFuture<Result> result = new CompletableFuture<>();
		final AtomicBoolean claimed = new AtomicBoolean(), queued = new AtomicBoolean();
		volatile int blocks;
	}

	private final BigGlobeExactTrees trees;
	private final BigGlobeTreeGrower grower;

	BigGlobeExactTrees trees() {
		return trees;
	}

	BigGlobeTreeGrower grower() {
		return grower;
	}
	private final Map<Long, Entry> cache = new LinkedHashMap<>(256, 0.75f, true);
	private long cachedBlocks;
	// stats
	static volatile long regionsComputed, treesGrown, nanos, bushNanos, treeNanos;

	BigGlobeRegionGrowth(BigGlobeExactTrees trees, BigGlobeTreeGrower grower) {
		this.trees = trees;
		this.grower = grower;
	}

	/**
	 * map key of a region or chunk: ChunkPos.pack's Long hashes to x ^ z, so every diagonal collided and the maps'
	 * buckets turned into trees - the render thread's readiness checks stalled frames for up to 300 ms
	 */
	static long key(int x, int z) {
		return x * 0x9E3779B97F4A7C15L + z;
	}

	static int colour(int rx, int rz) {
		return (rx & 1) | ((rz & 1) << 1);
	}

	private Entry entry(int rx, int rz) {
		long key = key(rx, rz);
		synchronized (cache) {
			Entry e = cache.get(key);
			if (e == null) {
				e = new Entry();
				cache.put(key, e);
				if (cachedBlocks > MAX_CACHED_BLOCKS) {
					var it = cache.entrySet().iterator();
					while (cachedBlocks > MAX_CACHED_BLOCKS * 3 / 4 && it.hasNext()) {
						var o = it.next();
						if (o.getValue().result.isDone() && o.getKey() != key) {
							cachedBlocks -= o.getValue().blocks;
							it.remove();
						}
					}
				}
			}
			return e;
		}
	}

	/**
	 * region (rx, rz) grown, computed once (its lower-coloured neighbours first); blocks until it is there. Waits only
	 * ever go to lower colours, so two threads never wait for each other.
	 */
	Result result(int rx, int rz) {
		Entry e = entry(rx, rz);
		run(e, rx, rz);
		return e.result.join();
	}

	/** the region if it is there, else null - and it is computed in the background */
	@Nullable Result ready(int rx, int rz) {
		Entry e = entry(rx, rz);
		if (e.result.isDone() && !e.result.isCompletedExceptionally()) {
			return e.result.join();
		}
		if (!e.claimed.get() && e.queued.compareAndSet(false, true)) {
			ForestPool.lod((rx << SHIFT) + REGION / 2, (rz << SHIFT) + REGION / 2, () -> run(e, rx, rz), true);
		}
		return null;
	}

	private void run(Entry e, int rx, int rz) {
		if (!e.claimed.compareAndSet(false, true)) {
			return;
		}
		try {
			Result r = compute(rx, rz);
			e.blocks = r.size();
			synchronized (cache) {
				cachedBlocks += r.size();
			}
			e.result.complete(r);
		} catch (Throwable t) {
			e.result.completeExceptionally(t);
			synchronized (cache) {
				cache.remove(key(rx, rz));
			}
		}
	}

	private Result compute(int rx, int rz) {
		// the lower-coloured neighbours first, applied in colour order: the world this region's trees grow into
		int c = colour(rx, rz);
		List<Result> lower = new ArrayList<>(8);
		for (int col = 0; col < c; col++) {
			for (int dz = -1; dz <= 1; dz++) {
				for (int dx = -1; dx <= 1; dx++) {
					if ((dx != 0 || dz != 0) && colour(rx + dx, rz + dz) == col) {
						lower.add(result(rx + dx, rz + dz));
					}
				}
			}
		}
		long t0 = System.nanoTime();
		BigGlobeTreeGrower.Shared world = grower.new Shared(null);
		BigGlobeGrowFlag.resetShared(); // a new region: the trees' shared column lookup starts empty
		// the bushes within reach: Big Globe places all of them in the feature step, before any tree grows
		int cx0 = rx << (SHIFT - 4), cz0 = rz << (SHIFT - 4), n = REGION >> 4, m = 2;
		for (int cz = cz0 - m; cz < cz0 + n + m; cz++) {
			for (int cx = cx0 - m; cx < cx0 + n + m; cx++) {
				for (BigGlobeTreeGrower.Block b : bushes(cx, cz)) {
					world.prefill(BlockPos.asLong(b.x(), b.y(), b.z()), b.state());
				}
			}
		}
		bushNanos += System.nanoTime() - t0;
		for (Result r : lower) {
			for (int i = 0; i < r.size(); i++) {
				world.prefill(BlockPos.asLong(r.x(i), r.y(i), r.z(i)), r.state(i));
			}
		}
		// this region's trees, by position
		List<BigGlobeExactTrees.Spawn> spawns = new ArrayList<>();
		for (int cz = cz0; cz < cz0 + n; cz++) {
			for (int cx = cx0; cx < cx0 + n; cx++) {
				for (BigGlobeExactTrees.Spawn s : trees.spawns(cx, cz)) {
					if (!s.bush()) {
						spawns.add(s);
					}
				}
			}
		}
		spawns.sort((a, b) -> Long.compare(BlockPos.asLong(a.x(), a.y(), a.z()), BlockPos.asLong(b.x(), b.y(), b.z())));
		long tt = System.nanoTime();
		// position -> (state, tree) of the last write
		Long2IntOpenHashMap index = new Long2IntOpenHashMap();
		index.defaultReturnValue(-1);
		IntArrayList packs = new IntArrayList();
		List<BlockState> states = new ArrayList<>();
		IntArrayList owners = new IntArrayList();
		int minY = trees.minY();
		Result probe = new Result(rx, rz, minY, null, null, null, null, null);
		for (int t = 0; t < spawns.size(); t++) {
			for (BigGlobeTreeGrower.Block b : grower.grow(spawns.get(t), world)) {
				int p = probe.pack(b.x(), b.y(), b.z());
				if (p < 0) {
					continue; // beyond the reach the order is built for (never seen)
				}
				int i = index.get(p);
				if (i < 0) {
					index.put(p, packs.size());
					packs.add(p);
					states.add(b.state());
					owners.add(t);
				} else {
					states.set(i, b.state());
					owners.set(i, t);
				}
			}
		}
		treeNanos += System.nanoTime() - tt;
		// sorted by packed position, states through a palette
		int count = packs.size();
		Integer[] order = new Integer[count];
		for (int i = 0; i < count; i++) {
			order[i] = i;
		}
		int[] pk = packs.toIntArray();
		java.util.Arrays.sort(order, (a, b) -> Integer.compare(pk[a], pk[b]));
		IdentityHashMap<BlockState, Integer> pal = new IdentityHashMap<>();
		List<BlockState> palette = new ArrayList<>();
		int[] packed = new int[count];
		short[] stateIndex = new short[count], owner = new short[count];
		for (int k = 0; k < count; k++) {
			int i = order[k];
			packed[k] = pk[i];
			BlockState st = states.get(i);
			Integer pi = pal.get(st);
			if (pi == null) {
				pi = palette.size();
				pal.put(st, pi);
				palette.add(st);
			}
			stateIndex[k] = (short) (int) pi;
			owner[k] = (short) owners.getInt(i);
		}
		regionsComputed++;
		treesGrown += spawns.size();
		nanos += System.nanoTime() - t0;
		return new Result(rx, rz, minY, spawns.toArray(new BigGlobeExactTrees.Spawn[0]), packed, stateIndex, owner, palette.toArray(new BlockState[0]));
	}

	private final java.util.concurrent.ConcurrentHashMap<Long, List<BigGlobeTreeGrower.Block>> bushCache = new java.util.concurrent.ConcurrentHashMap<>();

	/** chunk (cx, cz)'s bushes (grown alone: they are small, and placed in the feature step); any thread */
	List<BigGlobeTreeGrower.Block> bushes(int cx, int cz) {
		long k = key(cx, cz);
		List<BigGlobeTreeGrower.Block> b = bushCache.get(k);
		if (b == null) {
			List<BigGlobeTreeGrower.Block> grown = new ArrayList<>();
			List<BigGlobeExactTrees.Spawn> bushSpots = new ArrayList<>();
			for (BigGlobeExactTrees.Spawn s : trees.spawns(cx, cz)) {
				if (s.bush()) {
					bushSpots.add(s);
				}
			}
			if (!bushSpots.isEmpty()) {
				// placed in the chunk's feature step: inside its world (columns with its overriders)
				trees.inFeatureStep(cx, cz, () -> {
					for (BigGlobeExactTrees.Spawn s : bushSpots) {
						grown.addAll(grower.grow(s, (BigGlobeExactTrees.Columns) null));
					}
				});
			}
			b = grown;
			if (bushCache.size() > 20_000) {
				bushCache.clear();
			}
			bushCache.put(k, b);
		}
		return b;
	}

	/**
	 * the blocks of the tree at spot (x, y, z) that are in the final forest: what it grew minus what later regions'
	 * trees replaced (the higher-coloured neighbours grow after it); empty if the spot is not one of the forest's
	 */
	@Override
	public List<BigGlobeTreeGrower.Block> finalBlocksOf(int x, int y, int z) {
		int rx = x >> SHIFT, rz = z >> SHIFT;
		Result r = result(rx, rz);
		int t = -1;
		for (int i = 0; i < r.trees.length; i++) {
			if (r.trees[i].x() == x && r.trees[i].y() == y && r.trees[i].z() == z) {
				t = i;
				break;
			}
		}
		List<BigGlobeTreeGrower.Block> out = new ArrayList<>();
		if (t < 0) {
			return out;
		}
		List<Result> higher = higher(rx, rz, true);
		for (int i = 0; i < r.size(); i++) {
			if (r.owner[i] != t) {
				continue;
			}
			int bx = r.x(i), by = r.y(i), bz = r.z(i);
			boolean replaced = false;
			for (Result h : higher) {
				if (h.contains(bx, by, bz)) {
					replaced = true;
					break;
				}
			}
			if (!replaced) {
				out.add(new BigGlobeTreeGrower.Block(bx, by, bz, r.state(i)));
			}
		}
		return out;
	}

	private List<Result> higher(int rx, int rz, boolean block) {
		int c = colour(rx, rz);
		List<Result> higher = new ArrayList<>(8);
		for (int dz = -1; dz <= 1; dz++) {
			for (int dx = -1; dx <= 1; dx++) {
				if ((dx != 0 || dz != 0) && colour(rx + dx, rz + dz) > c) {
					higher.add(result(rx + dx, rz + dz));
				}
			}
		}
		return higher;
	}

	@Override
	public boolean isSpot(int x, int y, int z, net.minecraft.resources.Identifier feature, net.minecraft.server.level.ServerLevel level) {
		return isSpot(x, y, z, feature);
	}

	/** is (x, y, z) one of the forest's tree spots (else a marker from before - Big Globe grows it its own way) */
	boolean isSpot(int x, int y, int z, net.minecraft.resources.Identifier feature) {
		Result r = result(x >> SHIFT, z >> SHIFT);
		var reg = trees.level() != null ? trees.level().registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.CONFIGURED_FEATURE) : null;
		for (BigGlobeExactTrees.Spawn s : r.trees) {
			if (s.x() == x && s.y() == y && s.z() == z && (reg == null || feature.equals(reg.getKey(s.feature())))) {
				return true;
			}
		}
		return false;
	}

	/** what a forest block visitor gets: position and state, in the order they are laid down (later wins) */
	interface Visitor {
		void accept(int x, int y, int z, BlockState state);
	}

	/** are the regions the area needs computed (else they are computed in the background) */
	boolean areaReady(int x0, int z0, int x1, int z1) {
		int rx0 = (x0 - REACH) >> SHIFT, rx1 = (x1 - 1 + REACH) >> SHIFT, rz0 = (z0 - REACH) >> SHIFT, rz1 = (z1 - 1 + REACH) >> SHIFT;
		boolean all = true;
		for (int rz = rz0; rz <= rz1; rz++) {
			for (int rx = rx0; rx <= rx1; rx++) {
				all &= ready(rx, rz) != null;
			}
		}
		return all;
	}

	/**
	 * every forest block in [x0, x1) x [z0, z1), as the world ends up with them: the bushes, then the regions' trees in
	 * colour order (a later write replaces an earlier one at the same position) - or false, nothing visited, if a
	 * region it needs is not computed yet (it is then computed in the background)
	 */
	boolean visitArea(int x0, int z0, int x1, int z1, Visitor v) {
		int rx0 = (x0 - REACH) >> SHIFT, rx1 = (x1 - 1 + REACH) >> SHIFT, rz0 = (z0 - REACH) >> SHIFT, rz1 = (z1 - 1 + REACH) >> SHIFT;
		List<Result> rs = new ArrayList<>();
		boolean all = true;
		for (int rz = rz0; rz <= rz1; rz++) {
			for (int rx = rx0; rx <= rx1; rx++) {
				Result r = ready(rx, rz);
				if (r == null) {
					all = false;
				} else {
					rs.add(r);
				}
			}
		}
		if (!all) {
			return false;
		}
		for (int cz = z0 >> 4; cz <= (z1 - 1) >> 4; cz++) {
			for (int cx = x0 >> 4; cx <= (x1 - 1) >> 4; cx++) {
				for (BigGlobeTreeGrower.Block b : bushes(cx, cz)) {
					if (b.x() >= x0 && b.x() < x1 && b.z() >= z0 && b.z() < z1) {
						v.accept(b.x(), b.y(), b.z(), b.state());
					}
				}
			}
		}
		rs.sort((a, b) -> Integer.compare(colour(a.rx, a.rz), colour(b.rx, b.rz)));
		for (Result r : rs) {
			for (int i = 0; i < r.size(); i++) {
				int x = r.x(i), z = r.z(i);
				if (x >= x0 && x < x1 && z >= z0 && z < z1) {
					v.accept(x, r.y(i), z, r.state(i));
				}
			}
		}
		return true;
	}

	static String stats() {
		return String.format(java.util.Locale.ROOT, "regions grown %d, trees %d, %.2f ms/tree (bushes %.0f ms, trees %.0f ms, feature columns %d, overridden %d in %.0f ms)",
			regionsComputed, treesGrown, nanos / 1e6 / Math.max(1, treesGrown), bushNanos / 1e6, treeNanos / 1e6,
			BigGlobeExactTrees.COLUMNS.sum(), BigGlobeExactTrees.OVERRIDDEN.sum(), BigGlobeExactTrees.OVERRIDE_NANOS.sum() / 1e6);
	}
}
