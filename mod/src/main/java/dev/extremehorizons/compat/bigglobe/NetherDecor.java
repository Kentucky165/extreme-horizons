package dev.extremehorizons.compat.bigglobe;

import builderb0y.bigglobe.blockdefs.BlockStates;
import builderb0y.bigglobe.chunkgen.BigGlobeScriptedChunkGenerator;
import builderb0y.bigglobe.columns.scripted.ScriptedColumn;
import builderb0y.bigglobe.columns.scripted.ScriptedColumnLookup;
import builderb0y.bigglobe.noise.Permuter;
import builderb0y.bigglobe.scripting.wrappers.WorldWrapper;
import builderb0y.bigglobe.util.SymmetricOffset;
import builderb0y.bigglobe.util.WorldOrChunk;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.ticks.BlackholeTickAccess;
import org.jspecify.annotations.Nullable;

/**
 * Big Globe's nether decoration, exactly, for the LODs: its normal feature dispatcher (the nether's one bubble
 * decorator: fungi, weeping / twisting vines, glowstone, roots and flowers, fire, the lava sea's magma crust and
 * obsidian spires, magma and hidden lava in the walls, chains and lanterns...) run per chunk as its chunk generator's
 * feature step runs it - the same compiled scripts, the same per-position seeds (its decorator draws nothing from the
 * chunk's shared random) - against a stand-in world: the chunk's raw terrain (BigGlobeSource's columns with the
 * structures' overriders, pocket fluid and rock replacers: block for block the real raw chunk) plus what the
 * decoration placed. What a chunk's decoration placed that can be seen (also past its edge) is kept per chunk, with
 * the spots of the trees (fungi, charred and pale trees) and huge eyeblossoms Big Globe grows later from a marker:
 * those grow in NetherForest's fixed order, in the real world too.
 */
final class NetherDecor {
	/** salt of a delayed feature's random (DelayedGenerationBlockEntity) */
	private static final long DELAYED_SALT = BigGlobeExactTrees.DELAYED_SALT;
	/** chunks around a node whose decoration can reach into it (glowstone, vines: one; lava falls spread: two; trees: NetherForest) */
	static final int REACH_CHUNKS = 2;

	/** the raw terrain of a chunk: per column (z * 16 + x) its runs, ascending: (top - minY) << 20 | block state id */
	interface Raw {
		/** null while it cannot be made yet (its structures are still being looked up) */
		int @Nullable [][] chunk(int cx, int cz);

		/** the structure starts reaching into the chunk (their pieces), null while they are being looked up */
		java.util.@Nullable List<builderb0y.bigglobe.scripting.wrappers.StructureStartWrapper> starts(int cx, int cz);
	}

	/**
	 * what a chunk's decoration placed that can be seen (also outside the chunk): packed positions, block state ids
	 * (air = removed); and its delayed features (trees): spot, feature, the block the marker replaced
	 */
	record Result(long[] pos, int[] state, long[] spawnPos, ConfiguredFeature<?, ?>[] spawnFeature, int[] spawnOld) {
	}

	/** a chunk's decoration cannot be made yet (its structures are still being looked up) */
	static final class NotYet extends RuntimeException {
		NotYet() {
			super(null, null, false, false);
		}
	}

	private final BigGlobeScriptedChunkGenerator gen;
	private final ServerLevel level;
	private final long worldSeed;
	private final int minY, maxY;
	private final Raw raw;
	/** per chunk: its decoration, computed once (a bounded cache: a long flight starts over) */
	private final dev.extremehorizons.core.ChunkKeyMap<java.util.concurrent.CompletableFuture<Result>> results = new dev.extremehorizons.core.ChunkKeyMap<>();
	/**
	 * the finished results, least recently used first, and their size (bytes, roughly): bounded by a 32nd of the heap
	 * (~315 MB of 10 GB). It used to drop every result past 8192 chunks - the level-1 ring alone is ~21k, so its
	 * chunks were decorated (and their raw neighbours made) again and again
	 */
	private final java.util.LinkedHashMap<Long, Integer> lru = new java.util.LinkedHashMap<>(16384, 0.75f, true);
	private long lruBytes;
	private static final long LRU_BYTES_MAX = Math.max(64L << 20, Runtime.getRuntime().maxMemory() / 32);
	/** harness: chunks decorated before (evicted since) */
	private final dev.extremehorizons.core.ChunkKeySet ever = new dev.extremehorizons.core.ChunkKeySet();
	static final java.util.concurrent.atomic.LongAdder REDONE = new java.util.concurrent.atomic.LongAdder();

	private void touch(long k) {
		synchronized (lru) {
			lru.get(k);
		}
	}

	private void remember(long k, Result r) {
		int bytes = 64 + r.pos().length * 12 + r.spawnPos().length * 24;
		synchronized (lru) {
			Integer old = lru.put(k, bytes);
			lruBytes += bytes - (old == null ? 0 : old);
			var it = lru.entrySet().iterator();
			while (lruBytes > LRU_BYTES_MAX && it.hasNext()) {
				var e = it.next();
				if (e.getKey() == k) {
					continue;
				}
				lruBytes -= e.getValue();
				results.remove(e.getKey());
				it.remove();
			}
		}
	}
	private final dev.extremehorizons.core.ChunkKeySet queued = new dev.extremehorizons.core.ChunkKeySet();
	volatile boolean failed;

	/** harness: chunks decorated, time in it (ns), blocks placed, blocks placed outside their chunk by chunk distance */
	static final java.util.concurrent.atomic.LongAdder CHUNKS = new java.util.concurrent.atomic.LongAdder(), NANOS = new java.util.concurrent.atomic.LongAdder(),
		BLOCKS = new java.util.concurrent.atomic.LongAdder(), RAW_NANOS = new java.util.concurrent.atomic.LongAdder(),
		SPAWNS = new java.util.concurrent.atomic.LongAdder();
	static final java.util.concurrent.atomic.AtomicLongArray SPILL = new java.util.concurrent.atomic.AtomicLongArray(8);
	/** methods the stand-in was asked for and does not know (logged once each) */
	private static final Set<String> UNKNOWN = ConcurrentHashMap.newKeySet();

	NetherDecor(BigGlobeScriptedChunkGenerator gen, ServerLevel level, int minY, int maxY, Raw raw) {
		this.gen = gen;
		this.level = level;
		this.worldSeed = level.getSeed();
		this.minY = minY;
		this.maxY = maxY;
		this.raw = raw;
	}

	static long key(int cx, int cz) {
		return ChunkPos.pack(cx, cz);
	}

	/** chunk (cx, cz)'s decoration if it is there (else null) */
	@Nullable Result result(int cx, int cz) {
		long k = key(cx, cz);
		var f = results.get(k);
		if (f != null && f.isDone() && !f.isCompletedExceptionally()) {
			touch(k);
			return f.join();
		}
		return null;
	}

	/** being computed (or waiting for its turn) */
	boolean queued(int cx, int cz) {
		return queued.contains(key(cx, cz));
	}

	/** asks for chunk (cx, cz)'s decoration (in the background, nearest first); false when it is there already */
	boolean request(int cx, int cz) {
		long k = key(cx, cz);
		if (result(cx, cz) != null || failed) {
			return false;
		}
		if (queued.add(k)) {
			ForestPool.lod((cx << 4) + 8, (cz << 4) + 8, () -> {
				try {
					await(cx, cz);
				} catch (NotYet e) {
					// its structures are looked up: asked for again by the next build
				} catch (RuntimeException | LinkageError e) {
					if (!failed) {
						failed = true;
						dev.extremehorizons.ExtremeHorizons.LOG.warn("Big Globe nether decoration for the LODs failed; LODs go without it", e);
					}
				} finally {
					queued.remove(k);
				}
			});
		}
		return true;
	}

	/** chunk (cx, cz)'s decoration, computed here if no one is at it (else waited for); NotYet while it cannot be made */
	Result await(int cx, int cz) {
		long k = key(cx, cz);
		java.util.concurrent.CompletableFuture<Result> mine = new java.util.concurrent.CompletableFuture<>();
		var f = results.putIfAbsent(k, mine);
		if (f == null) {
			try {
				Result r = compute(cx, cz);
				if (r == null) {
					results.remove(k, mine);
					mine.completeExceptionally(new NotYet());
					throw new NotYet();
				}
				mine.complete(r);
				if (!ever.add(k)) {
					REDONE.increment();
				}
				remember(k, r);
				return r;
			} catch (RuntimeException | LinkageError e) {
				results.remove(k, mine);
				mine.completeExceptionally(e);
				throw e;
			}
		}
		try {
			Result r = f.join();
			touch(k);
			return r;
		} catch (java.util.concurrent.CompletionException e) {
			if (e.getCause() instanceof RuntimeException r) {
				throw r;
			}
			throw e;
		}
	}

	/** harness: structure pieces placed, and the ones that failed */
	static final java.util.concurrent.atomic.LongAdder PIECES = new java.util.concurrent.atomic.LongAdder(), PIECE_FAILS = new java.util.concurrent.atomic.LongAdder();

	/** one structure's pieces in a chunk, as Big Globe's generateStructures places them */
	private void placeStructure(WorldGenLevel world, builderb0y.bigglobe.scripting.wrappers.StructureStartWrapper start, BoundingBox chunkBox, ChunkPos cp) {
		List<net.minecraft.world.level.levelgen.structure.StructurePiece> children = start.start().getPieces();
		if (children.isEmpty()) {
			return;
		}
		long structureSeed = BigGlobeScriptedChunkGenerator.getStructureSeed(gen.columnSeed, start.originalID(), start);
		BoundingBox first = children.get(0).getBoundingBox();
		BlockPos pivot = new BlockPos(first.minX() + first.maxX() + 1 >> 1, first.minY(), first.minZ() + first.maxZ() + 1 >> 1);
		for (int i = 0; i < children.size(); i++) {
			var piece = children.get(i);
			if (!piece.getBoundingBox().intersects(chunkBox)) {
				continue;
			}
			try {
				piece.postProcess(world, level.structureManager(), gen, new builderb0y.bigglobe.noise.MojangPermuter(Permuter.permute(structureSeed, i)), chunkBox, cp, pivot);
				PIECES.increment();
			} catch (RuntimeException e) {
				PIECE_FAILS.increment();
				if (UNKNOWN.add("piece:" + piece.getClass().getName())) {
					dev.extremehorizons.ExtremeHorizons.LOG.warn("structure piece {} for the nether LODs failed", piece, e);
				}
			}
		}
		try {
			start.start().getStructure().afterPlace(world, level.structureManager(), gen, new builderb0y.bigglobe.noise.MojangPermuter(structureSeed), chunkBox, cp,
				((builderb0y.bigglobe.mixins.StructureStart_ChildrenGetter) (Object) start.start()).bigglobe_getChildren());
		} catch (RuntimeException e) {
			if (UNKNOWN.add("afterPlace:" + start.originalID())) {
				dev.extremehorizons.ExtremeHorizons.LOG.warn("structure {} after-placing for the nether LODs failed", start.originalID(), e);
			}
		}
	}

	/** a delayed feature the decoration asked for: grown later (NetherForest), as its marker grows it */
	private record Delayed(BlockPos pos, ConfiguredFeature<?, ?> feature, BlockState old) {
	}

	/** a new stand-in world (raw terrain, nothing placed) and the WorldGenLevel over it */
	Stand newStand() {
		return new Stand();
	}

	WorldGenLevel proxy(Stand stand) {
		return (WorldGenLevel) Proxy.newProxyInstance(WorldGenLevel.class.getClassLoader(), new Class<?>[] {WorldGenLevel.class}, stand);
	}

	/**
	 * a delayed feature grown into the stand as its marker grows it (the marker's random, Big Globe's growing at once);
	 * false if it failed
	 */
	boolean grow(Stand stand, WorldGenLevel world, BlockPos pos, ConfiguredFeature<?, ?> feature) {
		RandomSource r = RandomSource.create(Permuter.permute(worldSeed ^ DELAYED_SALT, pos));
		@SuppressWarnings({"unchecked", "rawtypes"})
		ConfiguredFeature<net.minecraft.world.level.levelgen.feature.configurations.FeatureConfiguration, ?> cf = (ConfiguredFeature) feature;
		try {
			boolean ok = cf.feature().place(new FeaturePlaceContext<>(Optional.of(cf), world, gen, r, pos, cf.config()));
			(ok ? GROW_OK : GROW_FALSE).increment();
			return ok;
		} catch (RuntimeException e) {
			GROW_THREW.increment();
			if (UNKNOWN.add("grow:" + e.getClass().getName())) {
				dev.extremehorizons.ExtremeHorizons.LOG.warn("Big Globe nether tree for the LODs failed at {}", pos, e);
			}
			return false;
		}
	}

	/** the decoration of chunk (cx, cz), any thread; null while its terrain cannot be made yet */
	@Nullable Result compute(int cx, int cz) {
		long t0 = System.nanoTime();
		Stand stand = new Stand();
		if (stand.rawChunk(cx, cz) == null) {
			return null;
		}
		WorldGenLevel world = (WorldGenLevel) Proxy.newProxyInstance(WorldGenLevel.class.getClassLoader(), new Class<?>[] {WorldGenLevel.class}, stand);
		ChunkPos cp = new ChunkPos(cx, cz);
		BoundingBox chunkBox = new BoundingBox(cx << 4, minY, cz << 4, (cx << 4) | 15, maxY - 1, (cz << 4) | 15);
		BoundingBox around = new BoundingBox((cx - 1) << 4, minY, (cz - 1) << 4, ((cx + 1) << 4) | 15, maxY - 1, ((cz + 1) << 4) | 15);
		List<Delayed> delayed = new ArrayList<>();
		// delayed features leave their marker (ScriptedFeature.delay), recorded (BigGlobeDecorSpawnMixin)
		List<Object[]> markers = new ArrayList<>();
		WorldOrChunk.WorldDelegator delegator = new WorldOrChunk.WorldDelegator(world);
		// the feature step's view of the chunk (BigGlobeScriptedChunkGenerator.applyBiomeDecoration): its own blocks
		// writable through the scripts, the 3 x 3 chunks around through the world
		stand.limit(around);
		WorldWrapper ww = new WorldWrapper(delegator, gen, new Permuter(Permuter.permute(gen.columnSeed, cp)),
			new WorldWrapper.Coordination(SymmetricOffset.IDENTITY, chunkBox, around), ScriptedColumn.ColumnUsage.FEATURES.normalHints());
		var starts = raw.starts(cx, cz);
		if (starts == null) {
			return null;
		}
		BigGlobeGrowFlag.set(true);
		BigGlobeGrowFlag.decorating(markers);
		try {
			// the structures first (BigGlobeScriptedChunkGenerator.generateStructures): every piece in the chunk, with the
			// structure's and the piece's seeds
			for (var start : starts) {
				placeStructure(world, start, chunkBox, cp);
			}
			ScriptedColumnLookup.GLOBAL.run(ww, () -> gen.feature_dispatcher.generateNormal(ww));
			if (stand.missing) {
				return null;
			}
		} finally {
			BigGlobeGrowFlag.decorating(null);
			BigGlobeGrowFlag.set(false);
			BigGlobeGrowFlag.resetShared();
		}
		for (Object[] m : markers) {
			delayed.add(new Delayed((BlockPos) m[0], (ConfiguredFeature<?, ?>) m[1], (BlockState) m[2]));
		}
		// the markers' blocks back (the trees grow in NetherForest, into a world without markers)
		for (Delayed d : delayed) {
			stand.set(d.pos(), d.old());
		}
		// the lava Big Globe spilled with a fluid tick (hidden lava breaking into a cavern) flows once the chunk is loaded:
		// the falls and the pools under them
		stand.limit(null);
		for (BlockPos t : stand.fluidTicks) {
			flow(stand, t);
		}
		int n = stand.order.size();
		long[] pos = new long[n];
		int[] st = new int[n];
		int k = 0;
		BlockPos.MutableBlockPos q = new BlockPos.MutableBlockPos();
		for (long p : stand.order) {
			BlockState s = stand.placed.get(p);
			if (s == null || s == BlockStates.DELAYED_GENERATION) {
				continue;
			}
			// only what can be seen: the magma and hidden lava blobs Big Globe sets into the rock (~20k blocks a chunk)
			// are walled in, and they change nothing the trees or the LODs look at
			int x = BlockPos.getX(p), y = BlockPos.getY(p), z = BlockPos.getZ(p);
			if (s.isSolidRender() && sealed(stand, q, x, y, z)) {
				continue;
			}
			pos[k] = p;
			st[k] = Block.getId(s);
			k++;
			int d = Math.max(Math.abs((x >> 4) - cx), Math.abs((z >> 4) - cz));
			SPILL.incrementAndGet(Math.min(d, 7));
		}
		long[] sp = new long[delayed.size()];
		ConfiguredFeature<?, ?>[] sf = new ConfiguredFeature<?, ?>[delayed.size()];
		int[] so = new int[delayed.size()];
		for (int i = 0; i < delayed.size(); i++) {
			sp[i] = delayed.get(i).pos().asLong();
			sf[i] = delayed.get(i).feature();
			so[i] = Block.getId(delayed.get(i).old());
		}
		CHUNKS.increment();
		BLOCKS.add(k);
		SPAWNS.add(delayed.size());
		NANOS.add(System.nanoTime() - t0);
		return new Result(java.util.Arrays.copyOf(pos, k), java.util.Arrays.copyOf(st, k), sp, sf, so);
	}

	/** harness: delayed features grown: placed something / returned false / threw */
	static final java.util.concurrent.atomic.LongAdder GROW_OK = new java.util.concurrent.atomic.LongAdder(), GROW_FALSE = new java.util.concurrent.atomic.LongAdder(),
		GROW_THREW = new java.util.concurrent.atomic.LongAdder();

	/** harness: lava blocks laid down by flowing */
	static final java.util.concurrent.atomic.LongAdder FLOWED = new java.util.concurrent.atomic.LongAdder();

	/** can flowing lava go into this block */
	private static boolean open(BlockState s) {
		return s.isAir() || s.getFluidState().isEmpty() && s.canBeReplaced();
	}

	/**
	 * A lava source flows as vanilla's FlowingFluid spreads it, once its tick runs: straight down while it can (a fall),
	 * then sideways from where it lands, one level less a block (the nether's lava: one), towards the nearest drop
	 * within the slope distance (four) if there is one, else every way - and down again wherever it can.
	 */
	private void flow(Stand stand, BlockPos src) {
		BlockState s0 = stand.state(src);
		net.minecraft.world.level.material.FluidState f0 = s0.getFluidState();
		if (f0.isEmpty() || !(f0.getType() instanceof net.minecraft.world.level.material.FlowingFluid ff) || !f0.is(net.minecraft.tags.FluidTags.LAVA)) {
			return;
		}
		int dropOff = ff instanceof net.minecraft.world.level.material.LavaFluid lf ? lf.getDropOff(level) : 1;
		int slope = ff instanceof net.minecraft.world.level.material.LavaFluid lf2 ? lf2.getSlopeFindDistance(level) : 4;
		java.util.ArrayDeque<long[]> queue = new java.util.ArrayDeque<>();
		queue.add(new long[] {src.asLong(), f0.getAmount(), f0.isSource() ? 1 : 0, 0});
		BlockPos.MutableBlockPos q = new BlockPos.MutableBlockPos();
		int budget = 2048;
		while (!queue.isEmpty() && budget-- > 0) {
			long[] e = queue.poll();
			BlockPos p = BlockPos.of(e[0]);
			int amount = (int) e[1];
			boolean falling = e[3] != 0;
			BlockPos below = p.below();
			if (below.getY() < minY) {
				continue;
			}
			BlockState bs = stand.state(below);
			if (open(bs)) {
				// over a drop it only falls (vanilla: a source spreads sideways too only with 3 source neighbours)
				stand.set(below, ff.getFlowing(8, true).createLegacyBlock());
				FLOWED.increment();
				queue.add(new long[] {below.asLong(), 8, 0, 1});
				continue;
			}
			if (bs.getFluidState().getType().isSame(ff)) {
				continue; // into the same lava (the lava sea, a pool): vanilla's "water hole", no spreading over it
			}
			int next = (falling ? 8 : amount) - dropOff;
			if (next <= 0) {
				continue;
			}
			// which ways: towards the nearest drop within the slope distance, else all
			int best = Integer.MAX_VALUE;
			int[] dist = new int[4];
			net.minecraft.core.Direction[] dirs = {net.minecraft.core.Direction.NORTH, net.minecraft.core.Direction.SOUTH, net.minecraft.core.Direction.WEST,
				net.minecraft.core.Direction.EAST};
			for (int d = 0; d < 4; d++) {
				BlockPos n = p.relative(dirs[d]);
				if (!open(stand.state(n))) {
					dist[d] = Integer.MAX_VALUE;
					continue;
				}
				dist[d] = open(stand.state(q.set(n.getX(), n.getY() - 1, n.getZ()))) ? 0 : slopeDistance(stand, n, 1, dirs[d].getOpposite(), slope, q);
				best = Math.min(best, dist[d]);
			}
			for (int d = 0; d < 4; d++) {
				if (dist[d] == Integer.MAX_VALUE || dist[d] != best && best <= slope) {
					continue;
				}
				BlockPos n = p.relative(dirs[d]);
				BlockState cur = stand.state(n);
				if (!cur.getFluidState().isEmpty() && cur.getFluidState().getAmount() >= next) {
					continue;
				}
				stand.set(n, ff.getFlowing(next, false).createLegacyBlock());
				FLOWED.increment();
				queue.add(new long[] {n.asLong(), next, 0, 0});
			}
		}
	}

	/**
	 * steps to the nearest drop from p (within the slope distance; MAX_VALUE: none), not going back the way it came.
	 * Vanilla searches every path depth first; the nearest drop over open blocks is the same found breadth first, each
	 * block read once (the way back is lava - never open - so it needs no rule here). It was ~12% of the decoration
	 */
	private int slopeDistance(Stand stand, BlockPos p, int pass, net.minecraft.core.Direction from, int slope, BlockPos.MutableBlockPos q) {
		if (pass >= slope) {
			return Integer.MAX_VALUE;
		}
		final int r = slope, w = 2 * r + 1;
		long[] seen = new long[(w * w + 63) >> 6];
		int[] cur = new int[w * w], next = new int[w * w];
		int nc = 1, nn;
		cur[0] = r * w + r;
		seen[(r * w + r) >> 6] |= 1L << ((r * w + r) & 63);
		int px = p.getX(), py = p.getY(), pz = p.getZ();
		for (int depth = pass; depth < slope; depth++) {
			nn = 0;
			for (int k = 0; k < nc; k++) {
				int cx = cur[k] / w - r, cz = cur[k] % w - r;
				for (int d = 0; d < 4; d++) {
					int dx = cx + (d == 2 ? -1 : d == 3 ? 1 : 0), dz = cz + (d == 0 ? -1 : d == 1 ? 1 : 0);
					if (dx < -r || dx > r || dz < -r || dz > r) {
						continue;
					}
					int idx = (dx + r) * w + (dz + r);
					if ((seen[idx >> 6] & 1L << (idx & 63)) != 0) {
						continue;
					}
					seen[idx >> 6] |= 1L << (idx & 63);
					if (!open(stand.state(q.set(px + dx, py, pz + dz)))) {
						continue;
					}
					if (open(stand.state(q.set(px + dx, py - 1, pz + dz)))) {
						return depth;
					}
					next[nn++] = idx;
				}
			}
			int[] t = cur;
			cur = next;
			next = t;
			nc = nn;
			if (nc == 0) {
				break;
			}
		}
		return Integer.MAX_VALUE;
	}

	/** every neighbour of (x, y, z) a full solid block (nothing of it can be seen) */
	private static boolean sealed(Stand stand, BlockPos.MutableBlockPos q, int x, int y, int z) {
		return stand.state(q.set(x - 1, y, z)).isSolidRender() && stand.state(q.set(x + 1, y, z)).isSolidRender()
			&& stand.state(q.set(x, y - 1, z)).isSolidRender() && stand.state(q.set(x, y + 1, z)).isSolidRender()
			&& stand.state(q.set(x, y, z - 1)).isSolidRender() && stand.state(q.set(x, y, z + 1)).isSolidRender();
	}

	/** harness */
	static String stats() {
		long c = Math.max(1, CHUNKS.sum());
		StringBuilder sb = new StringBuilder(String.format(java.util.Locale.ROOT,
			"nether decoration: %d chunks (%d again), %.1f ms each (raw terrain %.1f ms of it), %.0f blocks (seen) and %.2f tree spots each, structure pieces %d (%d failed), lava flowed %d; rock replacers %.1f us a column (%d columns); by chunk distance:",
			CHUNKS.sum(), REDONE.sum(), NANOS.sum() / 1e6 / c, RAW_NANOS.sum() / 1e6 / c, BLOCKS.sum() / (double) c, SPAWNS.sum() / (double) c, PIECES.sum(), PIECE_FAILS.sum(), FLOWED.sum(),
			NetherRock.NANOS.sum() / 1e3 / Math.max(1, NetherRock.COLUMNS.sum()), NetherRock.COLUMNS.sum()));
		for (int i = 0; i < 8; i++) {
			sb.append(' ').append(i).append('=').append(SPILL.get(i));
		}
		return sb.toString();
	}

	/**
	 * The stand-in world: the raw terrain where nothing was placed, what the decoration placed over it. Writes past
	 * the limit (the 3 x 3 chunks of the feature step) are refused, as the real feature step's region refuses them.
	 */
	final class Stand implements InvocationHandler {
		final Long2ObjectOpenHashMap<BlockState> placed = new Long2ObjectOpenHashMap<>();
		final LongLinkedOpenHashSet order = new LongLinkedOpenHashSet();
		/** positions written since the last mark() (a tree's blocks, NetherForest) */
		final LongLinkedOpenHashSet recent = new LongLinkedOpenHashSet();
		/** fluid ticks scheduled (spilled lava: it flows once loaded) */
		final List<BlockPos> fluidTicks = new ArrayList<>();

		void mark() {
			recent.clear();
		}

		/** a block already there (decoration, earlier trees): not one this stand's work placed */
		void prefill(long pos, BlockState state) {
			placed.put(pos, state);
		}
		private final Long2ObjectOpenHashMap<int[][]> chunks = new Long2ObjectOpenHashMap<>();
		private @Nullable BoundingBox limit;
		boolean missing;

		void limit(@Nullable BoundingBox box) {
			limit = box;
		}

		int @Nullable [][] rawChunk(int cx, int cz) {
			long k = key(cx, cz);
			int[][] c = chunks.get(k);
			if (c == null && !chunks.containsKey(k)) {
				long t0 = System.nanoTime();
				c = raw.chunk(cx, cz);
				RAW_NANOS.add(System.nanoTime() - t0);
				chunks.put(k, c);
				if (c == null) {
					missing = true;
				}
			}
			return c;
		}

		BlockState rawState(int x, int y, int z) {
			if (y < minY || y >= maxY) {
				return Blocks.AIR.defaultBlockState();
			}
			int[][] c = rawChunk(x >> 4, z >> 4);
			if (c == null) {
				return Blocks.NETHERRACK.defaultBlockState();
			}
			int[] runs = c[(z & 15) << 4 | (x & 15)];
			int rel = y - minY;
			int lo = 0, hi = runs.length - 1;
			while (lo < hi) {
				int mid = (lo + hi) >>> 1;
				if ((runs[mid] >>> 20) < rel) {
					lo = mid + 1;
				} else {
					hi = mid;
				}
			}
			if (runs.length == 0 || (runs[lo] >>> 20) < rel) {
				return Blocks.AIR.defaultBlockState();
			}
			return Block.stateById(runs[lo] & 0xFFFFF);
		}

		BlockState state(BlockPos pos) {
			BlockState p = placed.get(pos.asLong());
			return p != null ? p : rawState(pos.getX(), pos.getY(), pos.getZ());
		}

		void set(BlockPos pos, BlockState s) {
			long k = pos.asLong();
			placed.put(k, s);
			order.add(k);
			recent.add(k);
		}

		/** heightmap: first free block over the column's highest block */
		int top(int x, int z) {
			int[][] c = rawChunk(x >> 4, z >> 4);
			if (c == null) {
				return maxY;
			}
			int[] runs = c[(z & 15) << 4 | (x & 15)];
			for (int i = runs.length - 1; i >= 0; i--) {
				if (!Block.stateById(runs[i] & 0xFFFFF).isAir()) {
					return (runs[i] >>> 20) + minY + 1;
				}
			}
			return minY;
		}

		@Override
		public Object invoke(Object proxy, Method m, Object[] a) throws Throwable {
			String n = m.getName();
			int argc = a == null ? 0 : a.length;
			switch (n) {
				case "getBlockState":
					return state((BlockPos) a[0]);
				case "getFluidState":
					return state((BlockPos) a[0]).getFluidState();
				case "setBlock": {
					BlockPos p = (BlockPos) a[0];
					if (limit != null && !limit.isInside(p)) {
						return false;
					}
					if (p.getY() < minY || p.getY() >= maxY) {
						return false;
					}
					set(p, (BlockState) a[1]);
					return true;
				}
				case "removeBlock":
				case "destroyBlock": {
					BlockPos p = (BlockPos) a[0];
					if (limit != null && !limit.isInside(p)) {
						return false;
					}
					set(p, Blocks.AIR.defaultBlockState());
					return true;
				}
				case "isStateAtPosition": {
					@SuppressWarnings("unchecked")
					Predicate<BlockState> p = (Predicate<BlockState>) a[1];
					return p.test(state((BlockPos) a[0]));
				}
				case "isFluidAtPosition": {
					@SuppressWarnings("unchecked")
					Predicate<net.minecraft.world.level.material.FluidState> p = (Predicate<net.minecraft.world.level.material.FluidState>) a[1];
					return p.test(state((BlockPos) a[0]).getFluidState());
				}
				case "getMinY":
					return minY;
				case "getHeight":
					if (argc == 0) {
						return maxY - minY;
					}
					return top((Integer) a[1], (Integer) a[2]);
				case "getSeed":
					return worldSeed;
				case "getSeaLevel":
					return level.getSeaLevel();
				case "registryAccess":
					return level.registryAccess();
				case "enabledFeatures":
					return level.enabledFeatures();
				case "dimensionType":
					return level.dimensionType();
				case "getLevel":
					return level;
				case "getServer":
					return level.getServer();
				case "getChunkSource":
					return level.getChunkSource();
				case "getRandom":
					return RandomSource.create(0L);
				case "getBlockEntity": {
					// a throwaway block entity for whatever placed block has one (markers, spawners, chests, lanterns,
					// campfires: the scripts fill them in, nothing reads them back here) - null made Big Globe log a
					// warning for every one (~130 lines a minute in the nether)
					BlockPos p = (BlockPos) a[0];
					BlockState st = state(p);
					if (st == BlockStates.DELAYED_GENERATION) {
						return new builderb0y.bigglobe.blockEntities.DelayedGenerationBlockEntity(p.immutable(), st);
					}
					if (st.hasBlockEntity() && st.getBlock() instanceof net.minecraft.world.level.block.EntityBlock eb) {
						try {
							return eb.newBlockEntity(p.immutable(), st);
						} catch (RuntimeException e) {
							return null;
						}
					}
					return null;
				}
				case "isClientSide":
					return false;
				case "getCurrentDifficultyAt":
					// structure templates' entities (bastion piglins) ask before they are dropped (addFreshEntity): the
					// level's difficulty, no chunk read off the server thread
					return new net.minecraft.world.DifficultyInstance(level.getDifficulty(), 0L, 0L, 0f);
				case "getBlockTicks":
				case "getFluidTicks":
					return BlackholeTickAccess.emptyLevelList();
				case "hasChunk":
				case "ensureCanWrite":
					return Boolean.TRUE;
				case "addFreshEntity":
					return Boolean.FALSE;
				case "players":
				case "getEntities":
				case "getEntitiesOfClass":
					return List.of();
				case "playSound":
				case "addParticle":
				case "levelEvent":
				case "gameEvent":
				case "blockUpdated":
				case "updateNeighborsAt":
					return null;
				case "getWorldBorder":
					return level.getWorldBorder();
				case "environmentAttributes":
					return level.environmentAttributes();
				case "getLevelData":
					return level.getLevelData();
				case "nextSubTickCount":
					return 0L;
				case "scheduleTick":
					if (argc >= 2 && a[0] instanceof BlockPos p && a[1] instanceof net.minecraft.world.level.material.Fluid) {
						fluidTicks.add(p.immutable());
					}
					return null;
				case "getBiome":
				case "getNoiseBiome": {
					int bx, by, bz;
					if (n.equals("getBiome")) {
						BlockPos p = (BlockPos) a[0];
						bx = p.getX() >> 2;
						by = p.getY() >> 2;
						bz = p.getZ() >> 2;
					} else {
						bx = (Integer) a[0];
						by = (Integer) a[1];
						bz = (Integer) a[2];
					}
					return gen.getBiomeSource().getNoiseBiome(bx, by, bz, level.getChunkSource().randomState().sampler());
				}
				case "getChunk":
					if (argc == 4 && Boolean.FALSE.equals(a[3])) {
						return null;
					}
					break;
				case "toString":
					return "EH nether stand-in world";
				case "hashCode":
					return System.identityHashCode(proxy);
				case "equals":
					return proxy == a[0];
				default:
					break;
			}
			if (m.isDefault()) {
				return InvocationHandler.invokeDefault(proxy, m, a);
			}
			if (UNKNOWN.add(n)) {
				dev.extremehorizons.ExtremeHorizons.LOG.warn("Big Globe nether decoration asked the LOD stand-in world for {}", m);
			}
			throw new UnsupportedOperationException("EH nether stand-in world: " + n);
		}
	}
}
