package dev.extremehorizons.gen.exact;

import dev.extremehorizons.ExtremeHorizons;
import dev.extremehorizons.ingest.ChunkIngestor;
import dev.extremehorizons.ingest.RealChunk;
import dev.extremehorizons.mixin.access.NoiseGeneratorInvoker;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.ChunkPos;

/**
 * Exact LOD data: runs the dimension's own chunk generator - whatever mods made of it - through biomes, noise,
 * surface, carvers and features on private proto chunks, one tile of {@link #TILE} x {@link #TILE} chunks at a time,
 * and reduces the result to {@link RealChunk}s. The chunks never reach the server: the world save is untouched.
 *
 * Features of a chunk reach into its neighbours (a tree on a chunk edge), so a tile is generated with a one-chunk
 * ring around it whose features run too; only the inner chunks are kept.
 */
public final class ExactGenerator {
	public static final int TILE = 8;
	private static final int RING = 1;
	private static final EnumSet<Heightmap.Types> FEATURE_HEIGHTMAPS = EnumSet.of(Heightmap.Types.MOTION_BLOCKING,
		Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, Heightmap.Types.OCEAN_FLOOR, Heightmap.Types.WORLD_SURFACE);
	/** generator steps that failed once (a modded feature that needs the live world): logged once each */
	private static final Set<String> REPORTED = ConcurrentHashMap.newKeySet();

	/** time per step, summed over all tiles (ns): starts, references, biomes, noise, surface, carvers, features, convert */
	private static final String[] STEPS = {"starts", "refs", "biomes", "noise", "surface", "carvers", "features", "convert"};
	private final java.util.concurrent.atomic.AtomicLongArray stepNanos = new java.util.concurrent.atomic.AtomicLongArray(STEPS.length);

	private final ServerLevel level;
	private final net.minecraft.world.level.biome.BiomeManager noiseBiomes;
	private final ChunkGenerator generator;
	/** surface probe (the seed sampler): lets noise, biomes and surface skip the deep underground and empty sky */
	private final dev.extremehorizons.gen.@org.jspecify.annotations.Nullable SeedContext probe;
	private final RandomState randomState;
	private final long seed;
	private final boolean structuresOn;
	/** learns modded biomes' palettes from what this generator makes */
	public volatile @org.jspecify.annotations.Nullable BiomeLearning learning;
	/** structure starts per chunk: depend only on seed and position, shared by every tile that needs them */
	private final dev.extremehorizons.core.ChunkKeyMap<Map<Structure, StructureStart>> starts = new dev.extremehorizons.core.ChunkKeyMap<>();

	public ExactGenerator(ServerLevel level, dev.extremehorizons.gen.@org.jspecify.annotations.Nullable SeedContext probe) {
		this.level = level;
		this.probe = probe;
		this.generator = level.getChunkSource().getGenerator();
		this.randomState = level.getChunkSource().randomState();
		this.seed = level.getSeed();
		this.structuresOn = level.getServer().getWorldGenSettings().options().generateStructures();
		// biomes straight from the biome source: the level's own BiomeManager asks the server for the chunk (a hop onto
		// its main thread for every lookup, waiting there for chunks it is generating - "can't keep up" stalls of 4-5 s)
		var biomeSource = generator.getBiomeSource();
		var sampler = randomState.sampler();
		this.noiseBiomes = level.getBiomeManager().withDifferentSource((x, y, z) -> biomeSource.getNoiseBiome(x, y, z, sampler));
	}

	/** the world's structures grouped by generation step, in registry order (the order vanilla seeds them in) */
	private volatile Map<Integer, List<Structure>> structuresByStep;

	/**
	 * worker thread: the structures starting in chunk (cx, cz), placed onto the predicted surface - the seed sampler's
	 * ground with the biome palette on top - instead of generating their whole area with the world's generator (some
	 * 50x cheaper: no noise, carvers or features). The pieces, their layout and their random choices are the world's
	 * own (same starts, same per-chunk seeds); only the ground under them is predicted. Returns the chunks a piece
	 * was written into (empty when nothing valid starts there).
	 */
	public List<RealChunk> stampStructures(int cx, int cz) {
		if (!structuresOn || probe == null || probe.hasCeiling) {
			return List.of();
		}
		long startKey = ChunkPos.pack(cx, cz);
		Map<Structure, StructureStart> starts = startsAt(startKey);
		net.minecraft.world.level.levelgen.structure.BoundingBox box = null;
		for (StructureStart s : starts.values()) {
			if (s.isValid()) {
				box = box == null ? s.getBoundingBox() : net.minecraft.world.level.levelgen.structure.BoundingBox.encapsulatingBoxes(List.of(box, s.getBoundingBox())).orElse(box);
			}
		}
		if (box == null) {
			return List.of();
		}
		int bx0 = Math.max(box.minX() >> 4, cx - 12), bx1 = Math.min(box.maxX() >> 4, cx + 12);
		int bz0 = Math.max(box.minZ() >> 4, cz - 12), bz1 = Math.min(box.maxZ() >> 4, cz + 12);
		int size = Math.max(bx1 - bx0, bz1 - bz0) + 3;
		TileChunks tile = new TileChunks(level, bx0 - 1, bz0 - 1, size, k -> k == startKey ? starts : Map.of());
		// only the chunks a piece touches (a village's box is mostly fields between its houses), and a ring of ground
		// around them for pieces that look at their neighbours' height
		boolean[] piece = new boolean[size * size];
		boolean[] ground = new boolean[size * size];
		for (StructureStart s : starts.values()) {
			if (!s.isValid()) {
				continue;
			}
			for (var pc : s.getPieces()) {
				var b = pc.getBoundingBox();
				for (int pz = Math.max(bz0, b.minZ() >> 4); pz <= Math.min(bz1, b.maxZ() >> 4); pz++) {
					for (int px = Math.max(bx0, b.minX() >> 4); px <= Math.min(bx1, b.maxX() >> 4); px++) {
						int i = px - (bx0 - 1), j = pz - (bz0 - 1);
						piece[j * size + i] = true;
						for (int dj = -1; dj <= 1; dj++) {
							for (int di = -1; di <= 1; di++) {
								int ii = i + di, jj = j + dj;
								if (ii >= 0 && jj >= 0 && ii < size && jj < size) {
									ground[jj * size + ii] = true;
								}
							}
						}
					}
				}
			}
		}
		var mats = dev.extremehorizons.data.MaterialRegistry.get();
		var cs = probe.sampler();
		cs.setSampleSpacing(1);
		net.minecraft.world.level.block.state.BlockState stone = net.minecraft.world.level.block.Blocks.STONE.defaultBlockState();
		net.minecraft.world.level.block.state.BlockState water = net.minecraft.world.level.block.Blocks.WATER.defaultBlockState();
		net.minecraft.core.BlockPos.MutableBlockPos p = new net.minecraft.core.BlockPos.MutableBlockPos();
		int sea = probe.seaLevel;
		for (int ci = 0; ci < tile.chunks.length; ci++) {
			ProtoChunk c = tile.chunks[ci];
			if (!ground[ci]) {
				continue;
			}
			int x0 = c.getPos().getMinBlockX(), z0 = c.getPos().getMinBlockZ();
			// the predicted ground: a few blocks of body, the biome's filler and top block, water up to sea level
			for (int z = 0; z < 16; z++) {
				for (int x = 0; x < 16; x++) {
					int wx = x0 + x, wz = z0 + z;
					int h = cs.surface(wx, wz, 1);
					if (h < level.getMinY()) {
						continue;
					}
					dev.extremehorizons.gen.SurfacePalette pal = dev.extremehorizons.gen.SurfacePalette.of(cs.biome(wx, Math.max(h, sea - 1), wz));
					boolean under = h < sea - 1;
					net.minecraft.world.level.block.state.BlockState top = mats.stateOf(under ? pal.floor : pal.top);
					net.minecraft.world.level.block.state.BlockState filler = mats.stateOf(under ? pal.floor : pal.filler);
					int depth = Math.max(1, pal.fillerDepth);
					for (int y = Math.max(level.getMinY(), h - depth - 4); y <= h; y++) {
						c.setBlockState(p.set(wx, y, wz), y == h ? top : (y >= h - depth ? filler : stone), 0);
					}
					for (int y = h + 1; y < sea; y++) {
						c.setBlockState(p.set(wx, y, wz), water, 0);
					}
				}
			}
			Heightmap.primeHeightmaps(c, STAMP_HEIGHTMAPS);
			for (var e : starts.entrySet()) {
				StructureStart s = e.getValue();
				if (s.isValid() && s.getBoundingBox().intersects(x0, z0, x0 + 15, z0 + 15)) {
					c.addReferenceForStructure(e.getKey(), startKey);
				}
			}
			c.setPersistedStatus(ChunkStatus.SURFACE);
		}
		Map<Integer, List<Structure>> byStep = structuresByStep;
		if (byStep == null) {
			byStep = level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.STRUCTURE).stream()
				.collect(java.util.stream.Collectors.groupingBy(st -> st.step().ordinal()));
			structuresByStep = byStep;
		}
		int steps = net.minecraft.world.level.levelgen.GenerationStep.Decoration.values().length;
		for (int j = 1; j < size - 1; j++) {
			for (int i = 1; i < size - 1; i++) {
				if (!piece[j * size + i]) {
					continue;
				}
				ProtoChunk c = tile.chunks[j * size + i];
				LodGenRegion region = new LodGenRegion(level, tile, c);
				StructureManager sm = level.structureManager().forWorldGenRegion(region);
				net.minecraft.core.SectionPos sp = net.minecraft.core.SectionPos.of(c.getPos(), level.getMinSectionY());
				net.minecraft.world.level.levelgen.WorldgenRandom random = new net.minecraft.world.level.levelgen.WorldgenRandom(
					new net.minecraft.world.level.levelgen.XoroshiroRandomSource(net.minecraft.world.level.levelgen.RandomSupport.generateUniqueSeed()));
				long decorationSeed = random.setDecorationSeed(seed, sp.origin().getX(), sp.origin().getZ());
				int minX = c.getPos().getMinBlockX(), minZ = c.getPos().getMinBlockZ();
				var writable = new net.minecraft.world.level.levelgen.structure.BoundingBox(minX, level.getMinY() + 1, minZ, minX + 15, level.getMaxY(), minZ + 15);
				// vanilla's order and seeds: per step, every structure of the step in registry order (index counts
				// them all), each one's starts referenced by this chunk placed with the feature seed of its index
				for (int step = 0; step < steps; step++) {
					int index = 0;
					for (Structure st : byStep.getOrDefault(step, List.of())) {
						random.setFeatureSeed(decorationSeed, index, step);
						try {
							sm.startsForStructure(sp, st).forEach(s -> s.placeInChunk(region, sm, generator, random, writable, c.getPos()));
						} catch (RuntimeException e) {
							if (REPORTED.add("stamp " + st)) {
								ExtremeHorizons.LOG.info("structure stamp: {} failed in an LOD region ({}); skipped", st, e.toString());
							}
						}
						index++;
					}
				}
			}
		}
		List<RealChunk> out = new ArrayList<>();
		for (int j = 1; j < size - 1; j++) {
			for (int i = 1; i < size - 1; i++) {
				if (tile.dirty[j * size + i] && piece[j * size + i]) {
					out.add(ChunkIngestor.convertGenerated(tile.chunks[j * size + i]));
				}
			}
		}
		return out;
	}

	private static final EnumSet<Heightmap.Types> STAMP_HEIGHTMAPS = EnumSet.of(Heightmap.Types.WORLD_SURFACE_WG, Heightmap.Types.OCEAN_FLOOR_WG,
		Heightmap.Types.MOTION_BLOCKING, Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, Heightmap.Types.OCEAN_FLOOR, Heightmap.Types.WORLD_SURFACE);

	/** the structures that start in chunk {@code key} (computed once; villages and the like take a few ms) */
	private Map<Structure, StructureStart> startsAt(long key) {
		Map<Structure, StructureStart> m = starts.get(key);
		if (m != null) {
			return m;
		}
		if (starts.size() > 400_000) {
			starts.clear();
		}
		long t0 = System.nanoTime();
		TileChunks one = new TileChunks(level, ChunkPos.getX(key), ChunkPos.getZ(key), 1, null);
		LodGenRegion region = new LodGenRegion(level, one, one.chunks[0]);
		StructureManager sm = level.structureManager().forWorldGenRegion(region);
		Runnable create = () -> generator.createStructures(level.registryAccess(), level.getChunkSource().getGeneratorState(), sm,
			one.chunks[0], level.getServer().getStructureManager(), level.dimension());
		try {
			create.run();
		} catch (RuntimeException e) {
			// structure templates cache their block lists in plain HashMaps: two threads assembling the same template
			// at once can trip over each other. One more go, alone, before caching "no structure here" for good.
			synchronized (ExactGenerator.class) {
				one.chunks[0].setAllStarts(Map.of());
				step("structure starts", create);
			}
		}
		m = Map.copyOf(one.chunks[0].getAllStarts());
		stepNanos.addAndGet(0, System.nanoTime() - t0);
		Map<Structure, StructureStart> prev = starts.putIfAbsent(key, m);
		return prev != null ? prev : m;
	}

	/**
	 * worker thread: the tile whose first chunk is (tx * TILE, tz * TILE). (refX, refZ): where the player was when the
	 * tile was scheduled. Features are order dependent - a tree overhanging from a decorated neighbour blocks a sapling
	 * spot, and every later tree of the chunk then draws different random numbers - and the server decorates chunks
	 * nearest to the player first, so the tile does the same.
	 */
	public List<RealChunk> generate(int tx, int tz, double refX, double refZ) {
		int size = TILE + 2 * RING;
		TileChunks tile = new TileChunks(level, tx * TILE - RING, tz * TILE - RING, size, structuresOn ? this::startsAt : null);
		int n = tile.chunks.length;
		LodGenRegion[] regions = new LodGenRegion[n];
		StructureManager[] structures = new StructureManager[n];
		for (int i = 0; i < n; i++) {
			regions[i] = new LodGenRegion(level, tile, tile.chunks[i]);
			structures[i] = level.structureManager().forWorldGenRegion(regions[i]);
		}
		// one step at a time over the whole tile, like the server's pyramid: every step sees its neighbours done
		for (int i = 0; i < n; i++) {
			tile.chunks[i].setPersistedStatus(ChunkStatus.STRUCTURE_STARTS);
		}
		long t = System.nanoTime();
		if (structuresOn) {
			for (int i = 0; i < n; i++) {
				ProtoChunk c = tile.chunks[i];
				LodGenRegion region = regions[i];
				StructureManager sm = structures[i];
				step("structure references", () -> generator.createReferences(region, sm, c));
			}
		}
		t = lap(1, t);
		long tb = 0, tn = 0;
		int[] range = noiseRange(tile);
		for (int i = 0; i < n; i++) {
			ProtoChunk c = tile.chunks[i];
			c.setPersistedStatus(ChunkStatus.STRUCTURE_REFERENCES);
			dev.extremehorizons.core.CpuBudget.exactAcquire();
			long a = System.nanoTime(), b;
			try {
				if (range != null) {
					limitNoise(c, structures[i], range[0], range[1]);
				}
				biomes(c, structures[i], range);
				c.setPersistedStatus(ChunkStatus.BIOMES);
				b = System.nanoTime();
				noise(c, structures[i], range);
				c.setPersistedStatus(ChunkStatus.NOISE);
			} finally {
				dev.extremehorizons.core.CpuBudget.exactRelease();
			}
			tb += b - a;
			tn += System.nanoTime() - b;
		}
		stepNanos.addAndGet(2, tb);
		stepNanos.addAndGet(3, tn);
		t = System.nanoTime();
		for (int i = 0; i < n; i++) {
			ProtoChunk c = tile.chunks[i];
			LodGenRegion region = regions[i];
			StructureManager sm = structures[i];
			step("surface", () -> generator.buildSurface(region, sm, randomState, c));
			c.setPersistedStatus(ChunkStatus.SURFACE);
		}
		t = lap(4, t);
		for (int i = 0; i < n; i++) {
			ProtoChunk c = tile.chunks[i];
			LodGenRegion region = regions[i];
			StructureManager sm = structures[i];
			step("carvers", () -> generator.applyCarvers(region, seed, randomState, noiseBiomes, sm, c));
			c.setPersistedStatus(ChunkStatus.CARVERS);
			// the noise chunk's last use: the tile's chunks wait for their neighbours' features (NoiseChunkReleaseMixin)
			if (dev.extremehorizons.core.EhConfig.get().releaseNoiseChunks) {
				((dev.extremehorizons.mixin.access.ChunkAccessNoiseAccessor) c).eh$setNoiseChunk(null);
			}
		}
		t = lap(5, t);
		Integer[] order = new Integer[n];
		for (int i = 0; i < n; i++) {
			order[i] = i;
		}
		java.util.Arrays.sort(order, java.util.Comparator.comparingDouble(i -> {
			double dx = (tile.chunks[i].getPos().x() * 16 + 8) - refX, dz = (tile.chunks[i].getPos().z() * 16 + 8) - refZ;
			return dx * dx + dz * dz;
		}));
		for (int k = 0; k < n; k++) {
			int i = order[k];
			ProtoChunk c = tile.chunks[i];
			LodGenRegion region = regions[i];
			StructureManager sm = structures[i];
			// as the server does: heightmaps primed right before the chunk's own features (they then include what
			// decorated neighbours already put into it), status FEATURES right after
			Heightmap.primeHeightmaps(c, FEATURE_HEIGHTMAPS);
			step("features", () -> generator.applyBiomeDecoration(region, c, sm));
			c.setPersistedStatus(ChunkStatus.FEATURES);
		}
		t = lap(6, t);
		List<RealChunk> out = new ArrayList<>(TILE * TILE);
		for (int j = RING; j < RING + TILE; j++) {
			for (int i = RING; i < RING + TILE; i++) {
				ProtoChunk c = tile.chunks[j * size + i];
				BiomeLearning l = learning;
				dev.extremehorizons.core.CpuBudget.exactAcquire();
				try {
					if (l != null) {
						l.observe(c);
					}
					out.add(ChunkIngestor.convertGenerated(c, range == null));
				} finally {
					dev.extremehorizons.core.CpuBudget.exactRelease();
				}
			}
		}
		lap(7, t);
		return out;
	}

	private long lap(int step, long since) {
		long now = System.nanoTime();
		stepNanos.addAndGet(step, now - since);
		return now;
	}

	/** where the time went, in ms summed over all threads */
	public String timings() {
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < STEPS.length; i++) {
			sb.append(i == 0 ? "" : " ").append(STEPS[i]).append('=').append(stepNanos.get(i) / 1_000_000);
		}
		return sb.toString();
	}

	/**
	 * every tile of this dimension is generated at its full height (no surface to stay near: a roof, floating
	 * islands; or no noise generator to limit): its chunks are complete (ChunkIngestor.convertGenerated)
	 */
	public boolean wholeHeight() {
		return probe == null || probe.hasCeiling || probe.floatingIslands || !(generator instanceof NoiseBasedChunkGenerator);
	}

	/**
	 * World y range [lo, hi) worth generating for this tile: from 48 blocks under its lowest surface to 64 over its
	 * highest (and the sea), cell aligned - the LOD keeps nothing deeper (everything under the surface cut is stone to
	 * it) and nothing grows that high. Typically a third of the world's height: noise, biomes and surface rules are the
	 * bulk of generation time. Null = whole height (roofed or floating-island dimensions, non-noise generators).
	 */
	private int @org.jspecify.annotations.Nullable [] noiseRange(TileChunks tile) {
		if (wholeHeight()) {
			return null;
		}
		dev.extremehorizons.gen.SeedContext.ColumnSampler cs = probe.sampler();
		int lo = Integer.MAX_VALUE, hi = Math.max(Integer.MIN_VALUE, probe.seaLevel);
		int bx0 = tile.x0 << 4, bz0 = tile.z0 << 4, span = tile.size << 4;
		for (int z = 4; z < span; z += 8) {
			for (int x = 4; x < span; x += 8) {
				int h = cs.surface(bx0 + x, bz0 + z, 4);
				if (h < probe.minY) {
					continue;
				}
				lo = Math.min(lo, h);
				hi = Math.max(hi, h);
				// floating rock can hang well above the surface found there: generate up to it
				if (dev.extremehorizons.gen.SeedNodeGenerator.aerial(cs.biome(bx0 + x, Math.max(h, probe.seaLevel - 1), bz0 + z))) {
					int t = cs.topAbove(bx0 + x, bz0 + z, h, 160, 4);
					if (t != Integer.MIN_VALUE) {
						hi = Math.max(hi, t);
					}
				}
			}
		}
		if (lo == Integer.MAX_VALUE) {
			return null;
		}
		int min = Math.max(level.getMinY(), Math.floorDiv(lo - 48, 16) * 16);
		int max = Math.min(level.getMaxY() + 1, Math.floorDiv(hi + 64 + 15, 16) * 16);
		return max - min >= level.getHeight() - 16 ? null : new int[] {min, max};
	}

	/** installs the chunk's noise chunk over [lo, hi) only; every later step asks the chunk for it and gets this one */
	private void limitNoise(ProtoChunk c, StructureManager sm, int lo, int hi) {
		NoiseBasedChunkGenerator noise = (NoiseBasedChunkGenerator) generator;
		net.minecraft.world.level.levelgen.NoiseGeneratorSettings settings = noise.generatorSettings().value();
		NoiseSettings full = settings.noiseSettings();
		NoiseSettings part = new NoiseSettings(lo, hi - lo, full.noiseSizeHorizontal(), full.noiseSizeVertical());
		net.minecraft.world.level.levelgen.NoiseChunk nc = new net.minecraft.world.level.levelgen.NoiseChunk(16 / part.getCellWidth(), randomState,
			c.getPos().getMinBlockX(), c.getPos().getMinBlockZ(), part,
			net.minecraft.world.level.levelgen.Beardifier.forStructuresInChunk(sm, c.getPos()), settings,
			((NoiseGeneratorInvoker) (Object) noise).eh$fluidPicker().get(), Blender.empty());
		c.getOrCreateNoiseChunk(x -> nc);
	}

	private void biomes(ProtoChunk c, StructureManager sm, int @org.jspecify.annotations.Nullable [] range) {
		if (generator instanceof NoiseBasedChunkGenerator noise) {
			if (range == null) {
				((NoiseGeneratorInvoker) (Object) noise).eh$doCreateBiomes(Blender.empty(), randomState, sm, c);
				return;
			}
			// what doCreateBiomes does, for the sections in range only
			net.minecraft.world.level.levelgen.NoiseChunk nc = c.getOrCreateNoiseChunk(x -> {
				throw new IllegalStateException("noise chunk not installed");
			});
			net.minecraft.world.level.biome.Climate.Sampler sampler = ((dev.extremehorizons.mixin.access.NoiseChunkInvoker) nc)
				.eh$cachedClimateSampler(randomState.router(), noise.generatorSettings().value().spawnTarget());
			int qx = net.minecraft.core.QuartPos.fromBlock(c.getPos().getMinBlockX());
			int qz = net.minecraft.core.QuartPos.fromBlock(c.getPos().getMinBlockZ());
			int s0 = (range[0] >> 4) - c.getMinSectionY(), s1 = ((range[1] - 1) >> 4) - c.getMinSectionY();
			for (int i = Math.max(0, s0); i <= Math.min(c.getSectionsCount() - 1, s1); i++) {
				c.getSection(i).fillBiomesFromNoise(generator.getBiomeSource(), sampler, qx,
					net.minecraft.core.QuartPos.fromSection(c.getMinSectionY() + i), qz);
			}
		} else {
			generator.createBiomes(randomState, Blender.empty(), sm, c).join();
		}
	}

	private void noise(ProtoChunk c, StructureManager sm, int @org.jspecify.annotations.Nullable [] range) {
		if (generator instanceof NoiseBasedChunkGenerator noise) {
			NoiseSettings ns = range != null
				? new NoiseSettings(range[0], range[1] - range[0], noise.generatorSettings().value().noiseSettings().noiseSizeHorizontal(),
					noise.generatorSettings().value().noiseSettings().noiseSizeVertical())
				: noise.generatorSettings().value().noiseSettings().clampToHeightAccessor(c.getHeightAccessorForGeneration());
			int cellMinY = Mth.floorDiv(ns.minY(), ns.getCellHeight());
			int cellCountY = Mth.floorDiv(ns.height(), ns.getCellHeight());
			if (cellCountY > 0) {
				((NoiseGeneratorInvoker) (Object) noise).eh$doFill(Blender.empty(), sm, randomState, c, cellMinY, cellCountY);
			}
		} else {
			generator.fillFromNoise(Blender.empty(), randomState, sm, c).join();
		}
	}

	/** a failing step leaves the chunk as it is (the rest of the tile still counts) */
	public ServerLevel level() {
		return level;
	}

	private static void step(String name, Runnable r) {
		try {
			dev.extremehorizons.core.CpuBudget.exactStep(r);
		} catch (java.util.concurrent.CancellationException e) {
			throw e; // shutting down
		} catch (Throwable t) {
			String key = name + ":" + t.getClass().getName() + ":" + t.getMessage();
			if (REPORTED.add(key)) {
				ExtremeHorizons.LOG.warn("exact LOD generation: {} step failed (shown once)", name, t);
			}
		}
	}
}
