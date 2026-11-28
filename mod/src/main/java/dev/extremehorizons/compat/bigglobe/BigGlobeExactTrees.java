package dev.extremehorizons.compat.bigglobe;

import builderb0y.bigglobe.chunkgen.BigGlobeScriptedChunkGenerator;
import builderb0y.bigglobe.columns.scripted.ScriptedColumnLookup;
import builderb0y.bigglobe.structures.ScriptStructures;
import builderb0y.bigglobe.columns.scripted.ScriptedColumn;
import builderb0y.bigglobe.features.dispatch.FeatureDispatcher;
import builderb0y.bigglobe.features.dispatch.GroupFeatureDispatcher;
import builderb0y.bigglobe.features.dispatch.TagFeatureDispatcher;
import builderb0y.bigglobe.noise.Permuter;
import builderb0y.bigglobe.scripting.wrappers.WorldWrapper;
import builderb0y.bigglobe.util.SymmetricOffset;
import builderb0y.bigglobe.util.UnregisteredObjectException;
import builderb0y.bigglobe.util.WorldOrChunk;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import org.jspecify.annotations.Nullable;

/**
 * Big Globe's trees exactly, without generating chunks. Its overworld tree dispatcher is a script that, per chunk,
 * draws 4 spots from the chunk's random (seeded by the chunk alone, shared by the dispatchers that run before it) and
 * decides from column values alone (no blocks of the world, nothing a neighbour placed) whether and which tree goes
 * there. So the feature dispatchers are run here as Big Globe itself runs them in the chunk's feature step, in the
 * same order up to and including the trees - the same compiled scripts, the same seeds, the same column values -
 * against a stand-in world that only records which feature the tree script asks to place where. Each tree is then
 * grown (later, by Big Globe's delayed-generation block) from a random seeded by its position alone.
 */
final class BigGlobeExactTrees {
	/** salt of the normal feature dispatchers' seed (FeatureDispatchers.generateNormal) */
	static final long NORMAL_SALT = -2496769386563958079L;
	/** how far around a structure's box its column overriders can reach (Big Globe's search radii are smaller) */
	static final int STRUCTURE_REACH = 24;
	/** salt of the random of a feature placed in the feature step (WorldWrapper's featureSalt, set in its constructor) */
	static final long FEATURE_SALT = -5337702172222953477L;
	/** salt of a delayed feature's random (DelayedGenerationBlockEntity.tick) */
	static final long DELAYED_SALT = -3918586636870718228L;

	/** harness: feature-step columns made, how many overridden and the time that took */
	static final java.util.concurrent.atomic.LongAdder COLUMNS = new java.util.concurrent.atomic.LongAdder(), OVERRIDDEN = new java.util.concurrent.atomic.LongAdder(),
		OVERRIDE_NANOS = new java.util.concurrent.atomic.LongAdder();
	/** harness A/B: no structure search (the overriders see none) */
	static volatile boolean debugNoStructures;
	/** harness A/B: overriders on every column the dispatchers touch, as Big Globe does (else only after the lava spill) */
	static volatile boolean debugEagerOverrides;

	/** harness: time spent per part */
	static final java.util.concurrent.atomic.AtomicLong STRUCT_NANOS = new java.util.concurrent.atomic.AtomicLong();
	static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong> DISPATCH_NANOS = new java.util.concurrent.ConcurrentHashMap<>();

	/** one tree as the dispatcher asked for it: origin and configured feature */
	record Spawn(int x, int y, int z, ConfiguredFeature<?, ?> feature, boolean bush) {
	}

	private final BigGlobeScriptedChunkGenerator gen;
	private final long worldSeed;
	private final int minY, maxY;
	private final @Nullable ServerLevel level;
	/** the scripted dispatchers in the order Big Globe runs them, up to and including the trees (last) */
	private final List<Holder<FeatureDispatcher>> order;
	/** the ones after the trees, up to the last that places plants (foliage) */
	private final List<Holder<FeatureDispatcher>> after;
	/** the dispatchers whose features the foliage pass places: plants, bamboo, cacti, sugar cane, bushes */
	private static final java.util.Set<String> FOLIAGE = java.util.Set.of("bigglobe:overworld/bushes", "bigglobe:overworld/medium_foliage",
		"bigglobe:overworld/river_sugar_cane", "bigglobe:overworld/flowers", "bigglobe:overworld/small_foliage");
	/** per chunk: the seed of its shared random right after the trees dispatcher (computeSpawns) */
	private final java.util.concurrent.ConcurrentHashMap<Long, Long> afterTreesSeed = new java.util.concurrent.ConcurrentHashMap<>();
	/** harness: time in the foliage pass */
	static final java.util.concurrent.atomic.LongAdder FOLIAGE_NANOS = new java.util.concurrent.atomic.LongAdder(), FOLIAGE_CHUNKS = new java.util.concurrent.atomic.LongAdder();

	private BigGlobeExactTrees(BigGlobeScriptedChunkGenerator gen, ServerLevel level, int minY, int maxY, List<Holder<FeatureDispatcher>> order,
		List<Holder<FeatureDispatcher>> after) {
		this.gen = gen;
		this.level = level;
		this.worldSeed = level.getSeed();
		this.minY = minY;
		this.maxY = maxY;
		this.order = order;
		this.after = after;
	}

	static @Nullable BigGlobeExactTrees create(ServerLevel level) {
		if (!(level.getChunkSource().getGenerator() instanceof BigGlobeScriptedChunkGenerator g) || g.feature_dispatcher == null) {
			return null;
		}
		List<Holder<FeatureDispatcher>> order = new ArrayList<>();
		if (!flatten(g.feature_dispatcher.normal, "bigglobe:overworld/trees", order, 0)) {
			return null;
		}
		List<Holder<FeatureDispatcher>> all = new ArrayList<>();
		flatten(g.feature_dispatcher.normal, "", all, 0);
		List<Holder<FeatureDispatcher>> after = new ArrayList<>();
		int lastFoliage = -1;
		for (int i = order.size(); i < all.size(); i++) {
			after.add(all.get(i));
			if (FOLIAGE.contains(idOf(all.get(i)))) {
				lastFoliage = after.size() - 1;
			}
		}
		after = new ArrayList<>(after.subList(0, lastFoliage + 1));
		StringBuilder names = new StringBuilder();
		for (Holder<FeatureDispatcher> h : all) {
			names.append(' ').append(idOf(h));
		}
		dev.extremehorizons.ExtremeHorizons.LOG.info("Big Globe feature dispatchers in run order:{}; foliage pass runs {} after the trees", names, after.size());
		return new BigGlobeExactTrees(g, level, level.getMinY(), level.getMaxY() + 1, order, after);
	}

	private static String idOf(Holder<FeatureDispatcher> h) {
		try {
			return String.valueOf(UnregisteredObjectException.getID(h));
		} catch (RuntimeException e) {
			return "?";
		}
	}

	private static boolean isBushes(Holder<FeatureDispatcher> h) {
		try {
			return "bigglobe:overworld/bushes".equals(UnregisteredObjectException.getID(h).toString());
		} catch (RuntimeException e) {
			return false;
		}
	}

	/**
	 * the random a feature placed at once in the feature step (a bush) grows with: WorldWrapper.placeFeature's, from
	 * the world seed, the feature's name and the position
	 */
	RandomSource immediateRandom(BlockPos pos, net.minecraft.resources.Identifier id) {
		return new Permuter(Permuter.permute(worldSeed ^ FEATURE_SALT, id.hashCode(), pos.getX(), pos.getY(), pos.getZ())).mojang();
	}

	private static boolean isDungeons(Holder<FeatureDispatcher> h) {
		try {
			return "bigglobe:overworld/small_dungeons".equals(UnregisteredObjectException.getID(h).toString());
		} catch (RuntimeException e) {
			return false;
		}
	}

	/** appends the leaf dispatchers in run order; true once the one named id was appended (and nothing after it) */
	private static boolean flatten(Holder<FeatureDispatcher> h, String id, List<Holder<FeatureDispatcher>> out, int depth) {
		if (depth > 8) {
			return false;
		}
		FeatureDispatcher d = h.value();
		if (!(d instanceof GroupFeatureDispatcher) && !(d instanceof TagFeatureDispatcher)) {
			out.add(h);
			try {
				return id.equals(UnregisteredObjectException.getID(h).toString());
			} catch (RuntimeException e) {
				return false; // an inline dispatcher without a name
			}
		}
		List<Holder<FeatureDispatcher>> children = new ArrayList<>();
		if (d instanceof GroupFeatureDispatcher g) {
			children.addAll(List.of(g.dispatchers));
		} else if (d instanceof TagFeatureDispatcher t) {
			for (Object o : t.tag.entryList()) {
				@SuppressWarnings("unchecked")
				Holder<FeatureDispatcher> c = (Holder<FeatureDispatcher>) o;
				children.add(c);
			}
		}
		for (Holder<FeatureDispatcher> c : children) {
			if (flatten(c, id, out, depth + 1)) {
				return true;
			}
		}
		return false;
	}

	private final java.util.concurrent.ConcurrentHashMap<Long, List<Spawn>> spawnCache = new java.util.concurrent.ConcurrentHashMap<>();

	/** the trees (and bushes) Big Globe plants in chunk (cx, cz), computed once; any thread */
	List<Spawn> spawns(int cx, int cz) {
		long k = net.minecraft.world.level.ChunkPos.pack(cx, cz);
		List<Spawn> s = spawnCache.get(k);
		if (s == null) {
			s = List.copyOf(computeSpawns(cx, cz));
			if (spawnCache.size() > 100_000) {
				spawnCache.clear();
			}
			spawnCache.put(k, s);
		}
		return s;
	}

	private List<Spawn> computeSpawns(int cx, int cz) {
		Recorder rec = new Recorder();
		ChunkWorld w = chunkWorld(rec, cx, cz);
		long seed = Permuter.permute(w.seed() ^ NORMAL_SALT, cx, minY >> 4, cz);
		Permuter p = new Permuter(0L);
		int last = order.size() - 1;
		ScriptedColumnLookup.GLOBAL.run(w, () -> {
			for (int i = 0; i <= last; i++) {
				// the earlier ones only advance the chunk's random as they do in the real feature step; the dungeons
				// hand it back unchanged there (BigGlobeTreeOrderMixin), so they are left out
				Holder<FeatureDispatcher> h = order.get(i);
				if (isDungeons(h)) {
					continue;
				}
				// the bushes too: Big Globe places them in the feature step, before any tree grows
				rec.bush = isBushes(h);
				rec.recording = i == last || rec.bush;
				w.overrideNow = i > 0;
				long t0 = System.nanoTime();
				h.value().generate(w, p, seed, h);
				DISPATCH_NANOS.computeIfAbsent(String.valueOf(UnregisteredObjectException.getID(h)), k -> new java.util.concurrent.atomic.AtomicLong())
					.addAndGet(System.nanoTime() - t0);
			}
		});
		if (afterTreesSeed.size() > 200_000) {
			afterTreesSeed.clear();
		}
		afterTreesSeed.put(net.minecraft.world.level.ChunkPos.pack(cx, cz), ((Permuter) w.random).seed);
		return rec.spawns;
	}

	/**
	 * Big Globe's foliage in chunk (cx, cz): the dispatchers after the trees (bushes, bamboo and cacti, river sugar
	 * cane, flowers, grass) run as in the feature step - the chunk's shared random as the trees dispatcher left it,
	 * every feature with its own positional random - against the stand-in world over {@code terrain}; the others in
	 * between only advance the shared random (their features are not placed). The blocks they placed, any thread.
	 */
	List<BigGlobeTreeGrower.Block> foliage(int cx, int cz, BigGlobeTreeGrower grower, BigGlobeTreeGrower.Terrain terrain) {
		return foliage(cx, cz, grower, terrain, foliageHints);
	}

	/** the column hints of the foliage pass: Big Globe's feature step's, or (cheaper) without its caves */
	static volatile ScriptedColumn.Hints foliageHints = ScriptedColumn.ColumnUsage.FEATURES.normalHints();

	/**
	 * harness: the foliage of n x n chunks from (cx0, cz0) with the feature step's column hints and with the
	 * underground filled (no caves): blocks that differ, time of each
	 */
	String foliageCheck(int cx0, int cz0, int n, BigGlobeTreeGrower grower) {
		ScriptedColumn.Hints full = ScriptedColumn.ColumnUsage.FEATURES.normalHints();
		long tFull = 0, tFill = 0;
		int blocks = 0, differ = 0;
		for (int dz = 0; dz < n; dz++) {
			for (int dx = 0; dx < n; dx++) {
				int cx = cx0 + dx, cz = cz0 + dz;
				spawns(cx, cz);
				long t0 = System.nanoTime();
				List<BigGlobeTreeGrower.Block> a = foliage(cx, cz, grower, null, full);
				long t1 = System.nanoTime();
				int keep = foliageReach;
				foliageReach = checkReach;
				List<BigGlobeTreeGrower.Block> b;
				try {
					b = foliage(cx, cz, grower, null, full);
				} finally {
					foliageReach = keep;
				}
				long t2 = System.nanoTime();
				tFull += t1 - t0;
				tFill += t2 - t1;
				java.util.Set<BigGlobeTreeGrower.Block> sa = new java.util.HashSet<>(a), sb = new java.util.HashSet<>(b);
				blocks += sa.size();
				for (BigGlobeTreeGrower.Block x : sa) {
					if (!sb.contains(x)) {
						differ++;
					}
				}
				for (BigGlobeTreeGrower.Block x : sb) {
					if (!sa.contains(x)) {
						differ++;
					}
				}
			}
		}
		int c = n * n;
		return String.format(java.util.Locale.ROOT, "foliagecheck %d chunks: %d blocks, %d differ; overrides within %d of structures %.1f ms/chunk, within %d %.1f ms/chunk",
			c, blocks, differ, foliageReach, tFull / 1e6 / c, checkReach, tFill / 1e6 / c);
	}

	/** how far around a structure's box the foliage pass overrides columns (the trees: STRUCTURE_REACH) */
	static volatile int foliageReach = STRUCTURE_REACH;
	/** harness: the reach foliagecheck compares with */
	static volatile int checkReach = 0;

	static void setCheckReach(int r) {
		checkReach = r;
	}

	private List<BigGlobeTreeGrower.Block> foliage(int cx, int cz, BigGlobeTreeGrower grower, BigGlobeTreeGrower.@Nullable Terrain terrain,
		ScriptedColumn.Hints hints) {
		long k = net.minecraft.world.level.ChunkPos.pack(cx, cz);
		Long r = afterTreesSeed.get(k);
		if (r == null) {
			spawnCache.remove(k);
			spawns(cx, cz);
			r = afterTreesSeed.get(k);
		}
		long t0 = System.nanoTime();
		BigGlobeTreeGrower.Placer placer = grower.new Placer(terrain);
		FoliageWorld fw = new FoliageWorld(placer.world);
		ChunkWorld w = chunkWorld(fw, cx, cz, new Permuter(r), hints, foliageReach);
		w.overrideNow = true;
		long seed = Permuter.permute(w.seed() ^ NORMAL_SALT, cx, minY >> 4, cz);
		Permuter p = new Permuter(0L);
		BigGlobeGrowFlag.set(true);
		try {
			ScriptedColumnLookup.GLOBAL.run(w, () -> {
				for (Holder<FeatureDispatcher> h : after) {
					String id = idOf(h);
					if (BigGlobeGrowFlag.ISOLATED.contains(id)) {
						continue; // hands the chunk's random back (the cave decorators): nothing to place or draw here
					}
					fw.execute = FOLIAGE.contains(id);
					long d0 = System.nanoTime();
					h.value().generate(w, p, seed, h);
					DISPATCH_NANOS.computeIfAbsent("f:" + id, q -> new java.util.concurrent.atomic.AtomicLong()).addAndGet(System.nanoTime() - d0);
				}
			});
		} finally {
			BigGlobeGrowFlag.set(false);
		}
		FOLIAGE_NANOS.add(System.nanoTime() - t0);
		FOLIAGE_CHUNKS.increment();
		return placer.blocks();
	}

	/** harness: the foliage pass's time per dispatcher, ms per chunk */
	static String foliageBreakdown() {
		long n = Math.max(1, FOLIAGE_CHUNKS.sum());
		StringBuilder sb = new StringBuilder();
		for (var e : DISPATCH_NANOS.entrySet()) {
			if (e.getKey().startsWith("f:")) {
				sb.append(String.format(java.util.Locale.ROOT, " %s %.2f", e.getKey().substring(2).replace("bigglobe:overworld/", ""), e.getValue().get() / 1e6 / n));
			}
		}
		return sb.toString();
	}

	/** the stand-in world for the foliage pass: places what the foliage dispatchers ask for, nothing for the others */
	private static final class FoliageWorld extends WorldOrChunk.WorldDelegator {
		boolean execute;

		FoliageWorld(net.minecraft.world.level.WorldGenLevel world) {
			super(world);
		}

		@Override
		public boolean placeFeature(BlockPos pos, ConfiguredFeature<?, ?> feature, RandomSource random) {
			return !execute || super.placeFeature(pos, feature, random);
		}

		@Override
		public boolean placeBlockState(BlockPos pos, BlockState state) {
			return !execute || super.placeBlockState(pos, state);
		}

		@Override
		public void setBlockState(BlockPos pos, BlockState state) {
			if (execute) {
				super.setBlockState(pos, state);
			}
		}
	}

	/**
	 * Chunk (cx, cz) as Big Globe's feature step sees it: the chunk's random, its box, and the feature-time column value
	 * overriders with the structures there (around a structure they move the surface: the trees' y, whether one grows)
	 */
	/** harness: cached lookups checked against a new one, and how many differed */
	static final java.util.concurrent.atomic.AtomicLong STRUCT_CHECKS = new java.util.concurrent.atomic.AtomicLong(), STRUCT_DIFFS = new java.util.concurrent.atomic.AtomicLong();

	/** the same structures in the same order per overrider (elements compared by identity of their start's box) */
	private static boolean sameStructures(ScriptStructures[] a, ScriptStructures[] b) {
		if (a == null || b == null || a.length != b.length) {
			return a == b;
		}
		for (int i = 0; i < a.length; i++) {
			if (a[i] == b[i]) {
				continue;
			}
			if (a[i].elements.length != b[i].elements.length) {
				return false;
			}
			for (int j = 0; j < a[i].elements.length; j++) {
				var x = a[i].elements[j];
				var y = b[i].elements[j];
				if (x != y && (x.minX() != y.minX() || x.minZ() != y.minZ() || x.maxX() != y.maxX() || x.maxZ() != y.maxZ() || x.minY() != y.minY()
					|| x.maxY() != y.maxY())) {
					return false;
				}
			}
		}
		return true;
	}

	/** harness */
	static String structureCacheStats() {
		return "structure cache checks " + STRUCT_CHECKS.get() + ", differed " + STRUCT_DIFFS.get();
	}

	/** per chunk: the structures Big Globe's feature-time overriders see there (read only, shared) */
	private final java.util.concurrent.ConcurrentHashMap<Long, ScriptStructures[]> structureCache = new java.util.concurrent.ConcurrentHashMap<>();

	private ChunkWorld chunkWorld(WorldOrChunk world, int cx, int cz) {
		return chunkWorld(world, cx, cz, new Permuter(Permuter.permute(gen.columnSeed, new net.minecraft.world.level.ChunkPos(cx, cz))));
	}

	private ChunkWorld chunkWorld(WorldOrChunk world, int cx, int cz, Permuter random) {
		return chunkWorld(world, cx, cz, random, ScriptedColumn.ColumnUsage.FEATURES.normalHints());
	}

	private ChunkWorld chunkWorld(WorldOrChunk world, int cx, int cz, Permuter random, ScriptedColumn.Hints hints) {
		return chunkWorld(world, cx, cz, random, hints, STRUCTURE_REACH);
	}

	private ChunkWorld chunkWorld(WorldOrChunk world, int cx, int cz, Permuter random, ScriptedColumn.Hints hints, int reach) {
		int bx = cx << 4, bz = cz << 4;
		BoundingBox chunkBox = new BoundingBox(bx, minY, bz, bx + 15, maxY - 1, bz + 15);
		BoundingBox around = new BoundingBox(bx - 16, minY, bz - 16, bx + 31, maxY - 1, bz + 31);
		ChunkWorld w = new ChunkWorld(world, random, new WorldWrapper.Coordination(SymmetricOffset.IDENTITY, chunkBox, around), bx, bz, hints);
		var sorted = gen.getOverriders();
		var overriders = sorted.featureColumnValues.overriders();
		long tStruct = System.nanoTime();
		ScriptStructures[] structures = null;
		if (level != null && !debugNoStructures) {
			// per chunk, shared: a forest region, its spawns, bushes, foliage and every Columns helper asked for the same
			// chunks again and again (Big Globe's lookup builds streams each time: ~10% of all allocation, flying)
			long sk = net.minecraft.world.level.ChunkPos.pack(cx, cz);
			structures = structureCache.get(sk);
			if (structures != null && dev.extremehorizons.core.EhConfig.get().debugStructureCacheCheck) {
				ScriptStructures[] again = ScriptStructures.getStructures(gen, w.getSource(), level.structureManager(), new net.minecraft.world.level.ChunkPos(cx, cz),
					sorted.featureColumnValues);
				STRUCT_CHECKS.incrementAndGet();
				if (!sameStructures(structures, again)) {
					if (STRUCT_DIFFS.incrementAndGet() <= 5) {
						dev.extremehorizons.ExtremeHorizons.LOG.info("structure cache differs at chunk {} {}", cx, cz);
					}
				}
			}
			if (structures == null) {
				structures = ScriptStructures.getStructures(gen, w.getSource(), level.structureManager(), new net.minecraft.world.level.ChunkPos(cx, cz),
					sorted.featureColumnValues);
				if (structures != null) {
					if (structureCache.size() > 65536) {
						structureCache.clear();
					}
					structureCache.put(sk, structures);
				}
			}
		}
		if (structures == null) {
			structures = new ScriptStructures[overriders.length];
			java.util.Arrays.fill(structures, ScriptStructures.EMPTY_SCRIPT_STRUCTURES);
		}
		STRUCT_NANOS.addAndGet(System.nanoTime() - tStruct);
		boolean any = false;
		it.unimi.dsi.fastutil.ints.IntArrayList boxes = new it.unimi.dsi.fastutil.ints.IntArrayList();
		for (ScriptStructures st : structures) {
			if (st != ScriptStructures.EMPTY_SCRIPT_STRUCTURES) {
				any = true;
				for (var start : st.elements) {
					boxes.add(start.minX() - reach);
					boxes.add(start.minZ() - reach);
					boxes.add(start.maxX() + reach);
					boxes.add(start.maxZ() + reach);
				}
			}
		}
		w.structureBoxes = boxes.toIntArray();
		// without a structure near the chunk the overriders change nothing (and cost most of the columns' time)
		w.overriders = any || debugEagerOverrides ? new WorldWrapper.AutoOverride(structures.clone(), overriders, sorted.featureColumnValueDependencies) : null;
		return w;
	}

	/**
	 * Feature-time columns anywhere (each with its chunk's overriders, as the feature step and Big Globe's later tree
	 * growth see them); one per caller, not shared between threads
	 */
	final class Columns {
		private final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<ChunkWorld> chunks = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();

		ScriptedColumn at(int x, int z) {
			long k = net.minecraft.world.level.ChunkPos.pack(x >> 4, z >> 4);
			ChunkWorld w = chunks.get(k);
			if (w == null) {
				if (chunks.size() > 64) {
					chunks.clear(); // per thread and long-lived: keep only the latest chunks' columns
				}
				w = chunkWorld(new Recorder(), x >> 4, z >> 4);
				w.overrideNow = true;
				chunks.put(k, w);
			}
			return w.lookupColumn(x, z);
		}
	}

	/**
	 * runs r as inside chunk (cx, cz)'s feature step: Big Globe's scripted features made there take the chunk's
	 * world as their columns (with its overriders) - as bushes do in the real feature step
	 */
	void inFeatureStep(int cx, int cz, Runnable r) {
		ChunkWorld w = chunkWorld(new Recorder(), cx, cz);
		w.overrideNow = true;
		ScriptedColumnLookup.GLOBAL.run(w, r);
	}

	int minY() {
		return minY;
	}

	int maxY() {
		return maxY;
	}

	@Nullable ServerLevel level() {
		return level;
	}

	long worldSeed() {
		return worldSeed;
	}

	/**
	 * The feature step's view of a chunk: its 256 columns get the overriders (made when first asked for, as only a
	 * handful are), columns outside it do not.
	 */
	private final class ChunkWorld extends WorldWrapper {
		private final int bx, bz;
		/**
		 * The lava spill (first, every column) only reads deep values the overriders never change: overriding all 256
		 * columns for it (pre-computing their surface values) was 70 ms a chunk. Columns get them from the next
		 * dispatcher on; one the lava spill made is overridden when first asked for after it.
		 */
		boolean overrideNow;
		private final it.unimi.dsi.fastutil.longs.LongOpenHashSet bare = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
		/**
		 * the chunk's structures' boxes grown by STRUCTURE_REACH (minX, minZ, maxX, maxZ each): only columns in one
		 * are overridden. Overriding is what makes a column expensive (its overriders' inputs include 3D cave noise
		 * over the whole height); away from every structure it changes nothing
		 */
		int[] structureBoxes = new int[0];

		boolean nearStructure(int x, int z) {
			for (int i = 0; i < structureBoxes.length; i += 4) {
				if (x >= structureBoxes[i] && z >= structureBoxes[i + 1] && x <= structureBoxes[i + 2] && z <= structureBoxes[i + 3]) {
					return true;
				}
			}
			return false;
		}

		ChunkWorld(WorldOrChunk world, Permuter random, Coordination coordination, int bx, int bz, ScriptedColumn.Hints hints) {
			super(world, gen, random, coordination, hints);
			this.bx = bx;
			this.bz = bz;
		}

		@Override
		public ScriptedColumn lookupColumn(int x, int z) {
			long k = net.minecraft.server.level.ColumnPos.asLong(x, z);
			ScriptedColumn c = columns.get(k);
			if (c != null && overrideNow && overriders != null && bare.remove(k)) {
				overriders.override(c);
			}
			if (c == null) {
				COLUMNS.increment();
				c = getSource().createAt(x, z);
				if (overriders != null && (x >> 4) == (bx >> 4) && (z >> 4) == (bz >> 4) && (debugEagerOverrides || nearStructure(x, z))) {
					if (overrideNow || debugEagerOverrides) {
						long t0 = System.nanoTime();
						overriders.override(c);
						OVERRIDE_NANOS.add(System.nanoTime() - t0);
						OVERRIDDEN.increment();
					} else {
						bare.add(k);
					}
				}
				columns.put(k, c);
			}
			return c;
		}
	}

	/** the random a delayed feature at pos grows with */
	RandomSource delayedRandom(BlockPos pos) {
		return RandomSource.create(Permuter.permute(worldSeed ^ DELAYED_SALT, pos));
	}

	BigGlobeScriptedChunkGenerator generator() {
		return gen;
	}

	/** the world as the tree dispatcher sees it: it only reads column values and asks for features to be placed */
	private final class Recorder implements WorldOrChunk {
		final List<Spawn> spawns = new ArrayList<>(4);
		boolean recording, bush;

		@Override
		public boolean placeFeature(BlockPos pos, ConfiguredFeature<?, ?> feature, RandomSource random) {
			if (recording) {
				spawns.add(new Spawn(pos.getX(), pos.getY(), pos.getZ(), feature, bush));
			}
			return true;
		}

		@Override
		public long getSeed() {
			return worldSeed;
		}

		@Override
		public BlockState getBlockState(BlockPos pos) {
			// nothing before the trees decides its draws from blocks (the dungeons, which did, are skipped: their
			// random is isolated, BigGlobeTreeOrderMixin)
			return Blocks.AIR.defaultBlockState();
		}

		@Override
		public FluidState getFluidState(BlockPos pos) {
			return Fluids.EMPTY.defaultFluidState();
		}

		@Override
		public @Nullable BlockEntity getBlockEntity(BlockPos pos) {
			return null;
		}

		@Override
		public int getHeight() {
			return maxY - minY;
		}

		@Override
		public int getMinY() {
			return minY;
		}

		@Override
		public void setBlockState(BlockPos pos, BlockState state) {
		}

		@Override
		public boolean placeBlockState(BlockPos pos, BlockState state) {
			return true;
		}

		@Override
		public void updateBlockState(BlockPos pos) {
		}

		@Override
		public boolean canPlace(BlockPos pos, BlockState state) {
			return true;
		}

		@Override
		public void scheduleFluidTick(BlockPos pos, FluidState fluid) {
		}

		@Override
		public void spawnEntity(Function<ServerLevel, Entity> factory) {
		}

		@Override
		public builderb0y.bigglobe.util.coordinators.@Nullable Coordinator coordinator() {
			return null;
		}

		@Override
		public void placeStructureTemplate(int x, int y, int z, StructureTemplate template, StructurePlaceSettings settings, java.util.random.RandomGenerator random) {
		}
	}
}
