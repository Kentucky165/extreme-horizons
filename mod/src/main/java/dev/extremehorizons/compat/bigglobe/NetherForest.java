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
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import org.jspecify.annotations.Nullable;

/**
 * Big Globe's nether trees (crimson and warped fungi, charred and pale oak trees, huge eyeblossoms), the same every
 * time - BigGlobeRegionGrowth's fixed order for the nether. Big Globe grows each one later from a marker, once 65
 * blocks around it are loaded, in whatever order the markers tick: a fungus whose trunk runs into another tree, a
 * glowstone blob or a vine aborts, so which trees stand depended on that order (the LODs' trees, grown one chunk at a
 * time, were half again as many as the real ones). Here the world is cut into REGION-block squares coloured 0-3 in a
 * 2x2 pattern; colour 0 grows first, then 1, 2, 3, and inside a region the trees grow by position into the nether's
 * raw terrain with every chunk's decoration around them (NetherDecor: placed in the feature step, before any tree)
 * and what the lower-coloured neighbours grew. A tree reaches less than REACH blocks sideways (measured: under a
 * chunk), so two regions of one colour never touch. The LODs draw this forest, and the game grows each marker's tree
 * from it (BigGlobeForest) - so what the LOD shows is what grows.
 */
final class NetherForest implements BigGlobeForest.TreeSource {
	static final int REGION = 64, SHIFT = 6, REACH = REGION / 2;
	/** cached regions, by their blocks */
	private static final long MAX_CACHED_BLOCKS = 16_000_000L;

	/** one tree spot: where, which feature */
	record Spawn(int x, int y, int z, ConfiguredFeature<?, ?> feature) {
	}

	/** a region's trees as grown: every block still theirs at the end of the region, with its tree */
	static final class Result {
		final int rx, rz, minY;
		final Spawn[] trees;
		final int[] packed;
		final short[] owner;
		final int[] state;

		Result(int rx, int rz, int minY, Spawn[] trees, int[] packed, short[] owner, int[] state) {
			this.rx = rx;
			this.rz = rz;
			this.minY = minY;
			this.trees = trees;
			this.packed = packed;
			this.owner = owner;
			this.state = state;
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
			return Block.stateById(state[i]);
		}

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

	private static final class Entry {
		final CompletableFuture<Result> result = new CompletableFuture<>();
		final AtomicBoolean claimed = new AtomicBoolean(), queued = new AtomicBoolean();
		volatile int blocks;
	}

	private final NetherDecor decor;
	private final int minY;
	private final Map<Long, Entry> cache = new LinkedHashMap<>(256, 0.75f, true);
	private long cachedBlocks;
	// harness
	static final java.util.concurrent.atomic.LongAdder REGIONS = new java.util.concurrent.atomic.LongAdder(), TREES = new java.util.concurrent.atomic.LongAdder(),
		NANOS = new java.util.concurrent.atomic.LongAdder(), GROW_NANOS = new java.util.concurrent.atomic.LongAdder(), FAILED = new java.util.concurrent.atomic.LongAdder();

	NetherForest(NetherDecor decor, int minY) {
		this.decor = decor;
		this.minY = minY;
	}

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

	/** region (rx, rz) grown (its lower-coloured neighbours first), blocking; NetherDecor.NotYet while it cannot be made */
	Result result(int rx, int rz) {
		Entry e = entry(rx, rz);
		run(e, rx, rz);
		try {
			return e.result.join();
		} catch (java.util.concurrent.CompletionException ex) {
			if (ex.getCause() instanceof RuntimeException r) {
				throw r;
			}
			throw ex;
		}
	}

	/** the region if it is there, else null - and it is computed in the background */
	@Nullable Result ready(int rx, int rz) {
		Entry e = entry(rx, rz);
		if (e.result.isDone() && !e.result.isCompletedExceptionally()) {
			return e.result.join();
		}
		if (!e.claimed.get() && e.queued.compareAndSet(false, true)) {
			ForestPool.lod((rx << SHIFT) + REGION / 2, (rz << SHIFT) + REGION / 2, () -> {
				try {
					run(e, rx, rz);
				} finally {
					e.queued.set(false);
				}
			}, true);
		}
		return null;
	}

	/** being computed or queued (a build waiting for it waits) */
	boolean pending(int rx, int rz) {
		Entry e = entry(rx, rz);
		return !e.result.isDone() && (e.claimed.get() || e.queued.get());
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
			// gone from the cache: asked for again later (NotYet: its chunks' structures are still being looked up)
			synchronized (cache) {
				cache.remove(key(rx, rz));
			}
			e.result.completeExceptionally(t);
			if (!(t instanceof NetherDecor.NotYet)) {
				FAILED.increment();
				if (FAILED.sum() <= 3) {
					dev.extremehorizons.ExtremeHorizons.LOG.warn("Big Globe nether forest region {} {} failed", rx, rz, t);
				}
			}
		}
	}

	private Result compute(int rx, int rz) {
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
		NetherDecor.Stand stand = decor.newStand();
		WorldGenLevel world = decor.proxy(stand);
		// every chunk's decoration within reach (the feature step placed it before any tree grew)
		int cx0 = rx << (SHIFT - 4), cz0 = rz << (SHIFT - 4), n = REGION >> 4, m = (REACH >> 4) + 1;
		List<Spawn> spawns = new ArrayList<>();
		for (int cz = cz0 - m; cz < cz0 + n + m; cz++) {
			for (int cx = cx0 - m; cx < cx0 + n + m; cx++) {
				NetherDecor.Result d = decor.await(cx, cz);
				for (int i = 0; i < d.pos().length; i++) {
					stand.prefill(d.pos()[i], Block.stateById(d.state()[i]));
				}
				if (cx >= cx0 && cx < cx0 + n && cz >= cz0 && cz < cz0 + n) {
					for (int i = 0; i < d.spawnPos().length; i++) {
						long p = d.spawnPos()[i];
						spawns.add(new Spawn(BlockPos.getX(p), BlockPos.getY(p), BlockPos.getZ(p), d.spawnFeature()[i]));
					}
				}
			}
		}
		for (Result r : lower) {
			for (int i = 0; i < r.size(); i++) {
				stand.prefill(BlockPos.asLong(r.x(i), r.y(i), r.z(i)), r.state(i));
			}
		}
		spawns.sort((a, b) -> Long.compare(BlockPos.asLong(a.x(), a.y(), a.z()), BlockPos.asLong(b.x(), b.y(), b.z())));
		long tg = System.nanoTime();
		Long2IntOpenHashMap index = new Long2IntOpenHashMap();
		index.defaultReturnValue(-1);
		IntArrayList packs = new IntArrayList(), states = new IntArrayList(), owners = new IntArrayList();
		Result probe = new Result(rx, rz, minY, null, null, null, null);
		BigGlobeGrowFlag.set(true);
		try {
			BigGlobeGrowFlag.resetShared();
			for (int t = 0; t < spawns.size(); t++) {
				Spawn s = spawns.get(t);
				stand.mark();
				decor.grow(stand, world, new BlockPos(s.x(), s.y(), s.z()), s.feature());
				if (stand.missing) {
					throw new NetherDecor.NotYet();
				}
				for (long k : stand.recent) {
					int x = BlockPos.getX(k), y = BlockPos.getY(k), z = BlockPos.getZ(k);
					int p = probe.pack(x, y, z);
					if (p < 0) {
						continue;
					}
					int sid = Block.getId(stand.placed.get(k));
					int i = index.get(p);
					if (i < 0) {
						index.put(p, packs.size());
						packs.add(p);
						states.add(sid);
						owners.add(t);
					} else {
						states.set(i, sid);
						owners.set(i, t);
					}
				}
			}
		} finally {
			BigGlobeGrowFlag.set(false);
			BigGlobeGrowFlag.resetShared();
		}
		GROW_NANOS.add(System.nanoTime() - tg);
		int count = packs.size();
		Integer[] order = new Integer[count];
		for (int i = 0; i < count; i++) {
			order[i] = i;
		}
		int[] pk = packs.toIntArray();
		java.util.Arrays.sort(order, (a, b) -> Integer.compare(pk[a], pk[b]));
		int[] packed = new int[count], st = new int[count];
		short[] owner = new short[count];
		for (int k = 0; k < count; k++) {
			int i = order[k];
			packed[k] = pk[i];
			st[k] = states.getInt(i);
			owner[k] = (short) owners.getInt(i);
		}
		REGIONS.increment();
		TREES.add(spawns.size());
		NANOS.add(System.nanoTime() - t0);
		return new Result(rx, rz, minY, spawns.toArray(new Spawn[0]), packed, owner, st);
	}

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
		int c = colour(rx, rz);
		List<Result> higher = new ArrayList<>(8);
		for (int dz = -1; dz <= 1; dz++) {
			for (int dx = -1; dx <= 1; dx++) {
				if ((dx != 0 || dz != 0) && colour(rx + dx, rz + dz) > c) {
					higher.add(result(rx + dx, rz + dz));
				}
			}
		}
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

	@Override
	public boolean isSpot(int x, int y, int z, Identifier feature, net.minecraft.server.level.ServerLevel level) {
		Result r = result(x >> SHIFT, z >> SHIFT);
		var reg = level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.CONFIGURED_FEATURE);
		for (Spawn s : r.trees) {
			if (s.x() == x && s.y() == y && s.z() == z && feature.equals(reg.getKey(s.feature()))) {
				return true;
			}
		}
		return false;
	}

	/** what an area's tree visitor gets: position and state, in the order they are laid down (later wins) */
	interface Visitor {
		void accept(int x, int y, int z, BlockState state);
	}

	/**
	 * every tree block in [x0, x1) x [z0, z1) as the world ends up with them (the regions in colour order), or false -
	 * nothing visited - if a region it needs is not there yet (it is then computed in the background)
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

	/** is any region the area needs being computed (or queued) - so a build waiting for it is not done yet */
	boolean areaPending(int x0, int z0, int x1, int z1) {
		int rx0 = (x0 - REACH) >> SHIFT, rx1 = (x1 - 1 + REACH) >> SHIFT, rz0 = (z0 - REACH) >> SHIFT, rz1 = (z1 - 1 + REACH) >> SHIFT;
		for (int rz = rz0; rz <= rz1; rz++) {
			for (int rx = rx0; rx <= rx1; rx++) {
				if (pending(rx, rz)) {
					return true;
				}
			}
		}
		return false;
	}

	static String stats() {
		long r = Math.max(1, REGIONS.sum());
		return String.format(java.util.Locale.ROOT, "nether forest: %d regions, %d trees (grew %d, gave up %d, threw %d), %.0f ms a region (growing %.0f ms), %d failed", REGIONS.sum(),
			TREES.sum(), NetherDecor.GROW_OK.sum(), NetherDecor.GROW_FALSE.sum(), NetherDecor.GROW_THREW.sum(), NANOS.sum() / 1e6 / r, GROW_NANOS.sum() / 1e6 / r, FAILED.sum());
	}
}
