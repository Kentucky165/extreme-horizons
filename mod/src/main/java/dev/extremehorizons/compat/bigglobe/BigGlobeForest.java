package dev.extremehorizons.compat.bigglobe;

import builderb0y.bigglobe.blockEntities.DelayedGenerationBlockEntity;
import builderb0y.bigglobe.chunkgen.BigGlobeScriptedChunkGenerator;
import builderb0y.bigglobe.features.SizedDelayedFeatureConfig;
import builderb0y.bigglobe.util.WorldUtil;
import dev.extremehorizons.ExtremeHorizons;
import dev.extremehorizons.core.EhConfig;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.jspecify.annotations.Nullable;

/**
 * Big Globe's trees grow from the fixed-order forest (BigGlobeRegionGrowth) instead of in whatever order their markers
 * tick: when a marker is ready (Big Globe's own rule: the area around it loaded), the forest is computed for it in the
 * background and the tree's final blocks are placed - the same blocks the LODs show. A marker that is not one of the
 * forest's spots (left by Big Globe before this existed) grows Big Globe's own way.
 */
public final class BigGlobeForest {
	/** where a marker's tree comes from: the overworld's forest (BigGlobeRegionGrowth) or the nether's (NetherForest) */
	interface TreeSource {
		/** is (x, y, z) one of this forest's spots for that feature (else a marker from before: Big Globe grows it) */
		boolean isSpot(int x, int y, int z, net.minecraft.resources.Identifier feature, ServerLevel level);

		/** the blocks of the tree at spot (x, y, z) in the final forest (blocking: computed if it is not there) */
		List<BigGlobeTreeGrower.Block> finalBlocksOf(int x, int y, int z);
	}

	/** the level's tree source: its nether forest under a roof, else the overworld forest (null: neither) */
	static @Nullable TreeSource treeSource(ServerLevel level) {
		if (level.dimensionType().hasCeiling()) {
			return BigGlobeSource.netherForest(level);
		}
		return forest(level);
	}

	private static final Map<ServerLevel, BigGlobeRegionGrowth> FORESTS = new WeakHashMap<>();
	/** markers whose forest could not be made yet (NetherDecor.NotYet): asked again after this time (ms) */
	private static final Map<ServerLevel, it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap> RETRY = new WeakHashMap<>();

	private static boolean notYet(Throwable e) {
		for (Throwable t = e; t != null; t = t.getCause()) {
			if (t instanceof NetherDecor.NotYet) {
				return true;
			}
		}
		return false;
	}
	private static final Map<ServerLevel, Long2ObjectOpenHashMap<CompletableFuture<List<BigGlobeTreeGrower.Block>>>> PENDING = new WeakHashMap<>();
	// stats
	public static volatile long pasted, stock, waiting;

	private BigGlobeForest() {
	}

	/** on for this level: Big Globe generates it and exact trees are on */
	public static boolean active(ServerLevel level) {
		return EhConfig.get().bigGlobeExactTrees && level.getChunkSource().getGenerator() instanceof BigGlobeScriptedChunkGenerator;
	}

	/** the level's forest (null: not an overworld with Big Globe's tree dispatcher); any thread */
	static @Nullable BigGlobeRegionGrowth forest(ServerLevel level) {
		synchronized (FORESTS) {
			BigGlobeRegionGrowth f = FORESTS.get(level);
			if (f == null && !FORESTS.containsKey(level)) {
				BigGlobeExactTrees t = BigGlobeExactTrees.create(level);
				BigGlobeTreeGrower g = t == null ? null : BigGlobeTreeGrower.create(t);
				f = g == null ? null : new BigGlobeRegionGrowth(t, g);
				FORESTS.put(level, f);
			}
			return f;
		}
	}

	/**
	 * a marker's tick (server thread): true = handled here (Big Globe's own tick does nothing), false = Big Globe grows
	 * it its own way. A tree ready to grow (Big Globe's rule: the area around it loaded, its blocks computed) grows
	 * at the end of the server tick, nearest to the player first (grow)
	 */
	public static boolean tick(DelayedGenerationBlockEntity d, ServerLevel level) {
		if (!active(level) || d.feature == null) {
			return false;
		}
		TreeSource forest = treeSource(level);
		if (forest == null) {
			return false;
		}
		ConfiguredFeature<?, ?> cf = level.registryAccess().lookupOrThrow(Registries.CONFIGURED_FEATURE).getOptional(d.feature).orElse(null);
		if (cf == null) {
			return false;
		}
		BlockPos pos = d.getBlockPos();
		int radius = (cf.config() instanceof SizedDelayedFeatureConfig s ? s.getMaxRadiusInBlocks() : 16) + 1;
		BoundingBox box = new BoundingBox(pos.getX() - radius, pos.getY() - radius, pos.getZ() - radius, pos.getX() + radius, pos.getY() + radius,
			pos.getZ() + radius);
		boolean early = EhConfig.get().bigGlobeEarlyTrees;
		if (!early && !WorldUtil.isAreaLoaded(level, box)) {
			return true; // Big Globe waits for this too
		}
		synchronized (MARKERS) {
			var retry = RETRY.get(level);
			if (retry != null) {
				long until = retry.get(pos.asLong());
				if (until != 0) {
					if (System.currentTimeMillis() < until) {
						return true;
					}
					retry.remove(pos.asLong());
				}
			}
		}
		// computed at once: its blocks go into the loaded chunks while the marker waits (early)
		CompletableFuture<List<BigGlobeTreeGrower.Block>> f = future(d, level, forest);
		if (early && !WorldUtil.isAreaLoaded(level, box)) {
			return true; // Big Globe waits for this too
		}
		if (!f.isDone()) {
			return true;
		}
		long key = pos.asLong();
		List<BigGlobeTreeGrower.Block> blocks;
		try {
			blocks = f.join();
		} catch (RuntimeException e) {
			if (notYet(e)) {
				// the nether forest there waits for its structure lookups: the marker waits too, asked again in a second
				forget(level, key);
				synchronized (MARKERS) {
					RETRY.computeIfAbsent(level, l -> new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap()).put(key, System.currentTimeMillis() + 1000);
				}
				return true;
			}
			ExtremeHorizons.LOG.warn("Big Globe forest at {} failed, growing it Big Globe's way", pos, e);
			forget(level, key);
			stock++;
			return false;
		}
		if (blocks == null) {
			forget(level, key);
			stock++;
			return false;
		}
		synchronized (MARKERS) {
			READY.computeIfAbsent(level, l -> new it.unimi.dsi.fastutil.longs.LongOpenHashSet()).add(key);
		}
		return true;
	}

	/** a marker's tree blocks (null: not one of the forest's spots), computed in the background once asked for */
	private static CompletableFuture<List<BigGlobeTreeGrower.Block>> future(DelayedGenerationBlockEntity d, ServerLevel level, TreeSource forest) {
		BlockPos pos = d.getBlockPos();
		long key = pos.asLong();
		synchronized (MARKERS) {
			Long2ObjectOpenHashMap<CompletableFuture<List<BigGlobeTreeGrower.Block>>> pending = PENDING.computeIfAbsent(level, l -> new Long2ObjectOpenHashMap<>());
			CompletableFuture<List<BigGlobeTreeGrower.Block>> f = pending.get(key);
			if (f == null) {
				var id = d.feature;
				int x = pos.getX(), y = pos.getY(), z = pos.getZ();
				// before anything the LODs asked for
				CompletableFuture<List<BigGlobeTreeGrower.Block>> nf = new CompletableFuture<>();
				ForestPool.urgent(x, z, () -> {
					try {
						nf.complete(forest.isSpot(x, y, z, id, level) ? forest.finalBlocksOf(x, y, z) : null);
					} catch (Throwable t) {
						nf.completeExceptionally(t);
					}
				});
				f = nf;
				pending.put(key, f);
				waiting = pending.size();
			}
			return f;
		}
	}

	/** a marker that grew, went, or grows Big Globe's own way: nothing more kept for it */
	private static void forget(ServerLevel level, long key) {
		synchronized (MARKERS) {
			var pending = PENDING.get(level);
			if (pending != null) {
				pending.remove(key);
				waiting = pending.size();
			}
			var e = EARLY.get(level);
			if (e != null) {
				e.remove(key);
			}
			var r = READY.get(level);
			if (r != null) {
				r.remove(key);
			}
			var m = MARKERS.get(level);
			if (m != null) {
				m.remove(key);
			}
		}
	}

	// ------------------------------------------------------------------ growing, early trees

	/**
	 * Markers in loaded chunks (block entity load / unload events), and per marker the chunks its tree went into
	 * already. Big Globe grows a tree only once the whole area around its marker is loaded (65 blocks for oaks,
	 * cherries, mangroves, jungle trees) and the marker's chunk ticks: at render distance 12 the outer 3-4 chunks of
	 * real terrain stood without trees next to LODs with them, and the trees popped in as you moved. Here a tree's
	 * blocks go into each of its chunks as soon as that chunk is loaded; the marker still grows later (Big Globe's
	 * rule) and goes, placing only what was not placed yet. Only markers still there count: a tree that grew and was
	 * cut down is never put back.
	 */
	private static final Map<ServerLevel, it.unimi.dsi.fastutil.longs.LongOpenHashSet> MARKERS = new WeakHashMap<>();
	private static final Map<ServerLevel, it.unimi.dsi.fastutil.longs.LongOpenHashSet> READY = new WeakHashMap<>();
	private static final Map<ServerLevel, Long2ObjectOpenHashMap<Early>> EARLY = new WeakHashMap<>();
	private static final Map<ServerLevel, Order> ORDER = new WeakHashMap<>();
	public static volatile long earlyChunks, earlyTrees;
	public static volatile float growMsPerTick;

	private static final class Early {
		final Long2ObjectOpenHashMap<List<BigGlobeTreeGrower.Block>> byChunk = new Long2ObjectOpenHashMap<>();
		final it.unimi.dsi.fastutil.longs.LongOpenHashSet done = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
		/** blocks left out because a marker stood there (this one's, another tree's): placed when this one grows */
		final List<BigGlobeTreeGrower.Block> skipped = new java.util.ArrayList<>();
		long nextCheckMs;
	}

	/** the waiting markers nearest the players first, made again every second; a cursor walks it tick by tick */
	private static final class Order {
		long[] keys = new long[0];
		int cursor;
		long builtMs;
	}

	public static void markerLoaded(net.minecraft.world.level.block.entity.BlockEntity be, ServerLevel level) {
		if (be instanceof DelayedGenerationBlockEntity && active(level)) {
			synchronized (MARKERS) {
				MARKERS.computeIfAbsent(level, l -> new it.unimi.dsi.fastutil.longs.LongOpenHashSet()).add(be.getBlockPos().asLong());
			}
		}
	}

	public static void markerUnloaded(net.minecraft.world.level.block.entity.BlockEntity be, ServerLevel level) {
		if (be instanceof DelayedGenerationBlockEntity) {
			long key = be.getBlockPos().asLong();
			synchronized (MARKERS) {
				var s = MARKERS.get(level);
				if (s != null) {
					s.remove(key);
				}
				var e = EARLY.get(level);
				if (e != null) {
					e.remove(key);
				}
				var r = READY.get(level);
				if (r != null) {
					r.remove(key);
				}
			}
		}
	}

	/**
	 * harness (server thread): every loaded marker ticked once, as a ticking chunk ticks it (chunks held by a load
	 * ticket do not tick their block entities: their trees never grew in the harness's settled areas); markers left
	 */
	public static int tickAll(ServerLevel level) {
		long[] keys;
		synchronized (MARKERS) {
			var set = MARKERS.get(level);
			keys = set == null ? new long[0] : set.toLongArray();
		}
		for (long k : keys) {
			if (level.getBlockEntity(BlockPos.of(k)) instanceof DelayedGenerationBlockEntity d) {
				d.tick(); // through BigGlobeMarkerTickMixin: the forest's tree, else Big Globe's own way
			}
		}
		return keys.length;
	}

	/** harness: markers still waiting, per ring of chunks (chebyshev distance) around (cx, cz) */
	static int[] markerRings(ServerLevel level, int cx, int cz, int rd) {
		int[] out = new int[rd + 1];
		synchronized (MARKERS) {
			var set = MARKERS.get(level);
			if (set != null) {
				for (long k : set) {
					int d = Math.max(Math.abs((BlockPos.getX(k) >> 4) - cx), Math.abs((BlockPos.getZ(k) >> 4) - cz));
					if (d <= rd) {
						out[d]++;
					}
				}
			}
		}
		return out;
	}

	private static long chunkKey(int cx, int cz) {
		return (long) cz << 32 | (cx & 0xFFFFFFFFL);
	}

	private static double distance2(long key, List<net.minecraft.server.level.ServerPlayer> players) {
		int x = BlockPos.getX(key), z = BlockPos.getZ(key);
		double best = Double.MAX_VALUE;
		for (var p : players) {
			double dx = p.getX() - x, dz = p.getZ() - z;
			best = Math.min(best, dx * dx + dz * dz);
		}
		return best;
	}

	private static long[] nearestFirst(it.unimi.dsi.fastutil.longs.LongCollection keys, List<net.minecraft.server.level.ServerPlayer> players) {
		long[] k = keys.toLongArray();
		double[] d = new double[k.length];
		Integer[] idx = new Integer[k.length];
		for (int i = 0; i < k.length; i++) {
			d[i] = distance2(k[i], players);
			idx[i] = i;
		}
		java.util.Arrays.sort(idx, (a, b) -> Double.compare(d[a], d[b]));
		long[] out = new long[k.length];
		for (int i = 0; i < k.length; i++) {
			out[i] = k[idx[i]];
		}
		return out;
	}

	/**
	 * server thread, end of each server tick: the trees ready to grow, nearest first, then the waiting trees' blocks
	 * into the chunks loaded since (early), nearest first. Placing a tree is a few thousand blocks: the time goes by
	 * growthBudgetMs, more while the server tick has room (it was 4 ms of every 50: ~20 trees a second, fewer than
	 * flying at 20 blocks a second brings in).
	 */
	public static void grow(net.minecraft.server.MinecraftServer server) {
		if (!EhConfig.get().bigGlobeExactTrees) {
			return;
		}
		long start = System.nanoTime();
		double tickMs = server.getAverageTickTimeNanos() / 1e6;
		// at most 10 ms: every placed block is a section the client meshes again
		double budgetMs = Math.max(EhConfig.get().growthBudgetMs, Math.min(10.0, 50.0 - tickMs - 20.0));
		long budget = (long) (budgetMs * 1e6);
		long nowMs = System.currentTimeMillis();
		synchronized (MARKERS) {
			for (ServerLevel level : server.getAllLevels()) {
				var players = level.players();
				var ready = READY.get(level);
				if (ready != null && !ready.isEmpty()) {
					for (long key : nearestFirst(ready, players)) {
						if (System.nanoTime() - start > budget) {
							break;
						}
						growNow(level, key);
					}
				}
				if (EhConfig.get().bigGlobeEarlyTrees) {
					earlyPass(level, players, start, budget, nowMs);
				}
			}
		}
		growMsPerTick = growMsPerTick * 0.95f + (System.nanoTime() - start) / 1e6f * 0.05f;
	}

	/** a ready marker grows: it goes, and its tree's blocks not placed early are */
	private static void growNow(ServerLevel level, long key) {
		var ready = READY.get(level);
		ready.remove(key);
		BlockPos pos = BlockPos.of(key);
		var pending = PENDING.get(level);
		CompletableFuture<List<BigGlobeTreeGrower.Block>> f = pending == null ? null : pending.get(key);
		if (!(level.getBlockEntity(pos) instanceof DelayedGenerationBlockEntity d) || f == null || !f.isDone()) {
			forget(level, key);
			return;
		}
		List<BigGlobeTreeGrower.Block> blocks = f.join();
		var early = EARLY.get(level);
		Early e = early == null ? null : early.get(key);
		d.revert(level);
		var p = new BlockPos.MutableBlockPos();
		for (BigGlobeTreeGrower.Block b : blocks) {
			if (e != null && e.done.contains(chunkKey(b.x() >> 4, b.z() >> 4))) {
				continue; // placed early, by the same rule
			}
			placeOne(level, p, b);
		}
		if (e != null) {
			for (BigGlobeTreeGrower.Block b : e.skipped) {
				placeOne(level, p, b);
			}
		}
		forget(level, key);
		pasted++;
	}

	/**
	 * the forest was grown over Big Globe's terrain and bushes: what the world has on top of that (plants, bamboo,
	 * small rocks: nothing a full block) gives way to the tree, as it did there; full solid blocks (terrain the column
	 * surface did not see, a structure) stay
	 */
	private static boolean placeOne(ServerLevel level, BlockPos.MutableBlockPos p, BigGlobeTreeGrower.Block b) {
		p.set(b.x(), b.y(), b.z());
		BlockState cur = level.getBlockState(p);
		if (cur.isAir() || cur.canBeReplaced() || cur.is(BlockTags.LEAVES) || cur.is(BlockTags.LOGS) || !cur.getFluidState().isEmpty()
			|| !cur.isCollisionShapeFullBlock(level, p)) {
			level.setBlock(p, b.state(), 2 | 16);
			return true;
		}
		return false;
	}

	private static void earlyPass(ServerLevel level, List<net.minecraft.server.level.ServerPlayer> players, long start, long budget, long nowMs) {
		var set = MARKERS.get(level);
		TreeSource forest = set == null || set.isEmpty() ? null : treeSource(level);
		if (forest == null) {
			return;
		}
		var early = EARLY.computeIfAbsent(level, l -> new Long2ObjectOpenHashMap<>());
		var ready = READY.get(level);
		Order order = ORDER.computeIfAbsent(level, l -> new Order());
		if (order.cursor >= order.keys.length) {
			if (nowMs - order.builtMs < 1000) {
				return;
			}
			order.keys = nearestFirst(set, players);
			order.cursor = 0;
			order.builtMs = nowMs;
		}
		var p = new BlockPos.MutableBlockPos();
		while (order.cursor < order.keys.length && System.nanoTime() - start < budget) {
			long key = order.keys[order.cursor++];
			if (!set.contains(key) || ready != null && ready.contains(key)) {
				continue;
			}
			Early e = early.get(key);
			if (e != null && nowMs < e.nextCheckMs) {
				continue;
			}
			BlockPos pos = BlockPos.of(key);
			if (level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null) {
				continue;
			}
			if (!(level.getBlockEntity(pos) instanceof DelayedGenerationBlockEntity d) || d.feature == null) {
				forget(level, key);
				continue;
			}
			if (e == null) {
				CompletableFuture<List<BigGlobeTreeGrower.Block>> f = future(d, level, forest);
				if (!f.isDone()) {
					continue;
				}
				List<BigGlobeTreeGrower.Block> blocks;
				try {
					blocks = f.join();
				} catch (RuntimeException ex) {
					if (notYet(ex)) {
						continue; // the marker's own tick asks again
					}
					blocks = null;
				}
				if (blocks == null) {
					set.remove(key); // grows Big Globe's own way (its tick says so)
					continue;
				}
				e = new Early();
				for (BigGlobeTreeGrower.Block b : blocks) {
					e.byChunk.computeIfAbsent(chunkKey(b.x() >> 4, b.z() >> 4), k -> new java.util.ArrayList<>()).add(b);
				}
				early.put(key, e);
				earlyTrees++;
			}
			boolean all = true;
			for (var entry : e.byChunk.long2ObjectEntrySet()) {
				long ck = entry.getLongKey();
				if (e.done.contains(ck)) {
					continue;
				}
				if (level.getChunkSource().getChunkNow((int) ck, (int) (ck >> 32)) == null) {
					all = false;
					continue;
				}
				for (BigGlobeTreeGrower.Block b : entry.getValue()) {
					p.set(b.x(), b.y(), b.z());
					if (level.getBlockState(p).getBlock() instanceof builderb0y.bigglobe.blocks.DelayedGenerationBlock) {
						e.skipped.add(b); // a marker: it must stay to grow
					} else {
						placeOne(level, p, b);
					}
				}
				e.done.add(ck);
				earlyChunks++;
			}
			// all in: nothing more until the marker grows (and goes); else look again in a second
			e.nextCheckMs = all ? Long.MAX_VALUE : nowMs + 1000;
		}
	}

	/** the server stops: the forests (their caches) and all queued work go */
	public static void stop() {
		ForestPool.stop();
		BigGlobeSource.stopStructureLookups();
		synchronized (FORESTS) {
			FORESTS.clear();
		}
		synchronized (MARKERS) {
			PENDING.clear();
			RETRY.clear();
			MARKERS.clear();
			READY.clear();
			EARLY.clear();
			ORDER.clear();
		}
	}

	/** server thread, end of each server tick: where the player is (the LOD regions nearest to them go first) */
	public static void trackPlayer(net.minecraft.server.MinecraftServer server) {
		var players = server.getPlayerList().getPlayers();
		if (!players.isEmpty()) {
			ForestPool.playerX = players.get(0).getX();
			ForestPool.playerZ = players.get(0).getZ();
		}
	}

	public static String stats() {
		return "Big Globe forest: trees placed from it " + pasted + ", grown Big Globe's way " + stock + ", waiting " + waiting + ", early " + earlyTrees
			+ " trees into " + earlyChunks + " chunks, growing " + String.format(java.util.Locale.ROOT, "%.1f", growMsPerTick) + " ms/tick, queued "
			+ ForestPool.queued() + ", "
			+ BigGlobeRegionGrowth.stats()
			+ String.format(java.util.Locale.ROOT, ", lod structures: %d nodes, %d columns overridden, %.0f ms in nodes, %d regions %.1f ms each", BigGlobeSource.STRUCT_NODES.sum(),
				BigGlobeSource.STRUCT_COLUMNS.sum(), BigGlobeSource.STRUCT_NANOS.sum() / 1e6, BigGlobeSource.STRUCT_REGIONS.sum(),
				BigGlobeSource.STRUCT_REGION_NANOS.sum() / 1e6 / Math.max(1, BigGlobeSource.STRUCT_REGIONS.sum()))
			+ String.format(java.util.Locale.ROOT, ", foliage %d chunks %.1f ms each", BigGlobeExactTrees.FOLIAGE_CHUNKS.sum(),
				BigGlobeExactTrees.FOLIAGE_NANOS.sum() / 1e6 / Math.max(1, BigGlobeExactTrees.FOLIAGE_CHUNKS.sum())) + " (" + BigGlobeExactTrees.foliageBreakdown() + " )"
			+ ", trees into nodes ms/node (nodes) exact L0-2 " + treeTimes(0) + " model L0-2 " + treeTimes(3);
	}

	private static String treeTimes(int first) {
		StringBuilder sb = new StringBuilder();
		for (int l = 0; l < 3; l++) {
			long n = BigGlobeSource.TREE_NODES[first + l].sum();
			sb.append(String.format(java.util.Locale.ROOT, "%.1f (%d) ", BigGlobeSource.TREE_NANOS[first + l].sum() / 1e6 / Math.max(1, n), n));
		}
		return sb.toString().trim();
	}
}
