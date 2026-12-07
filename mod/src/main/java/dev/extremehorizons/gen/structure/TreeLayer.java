package dev.extremehorizons.gen.structure;

import dev.extremehorizons.ExtremeHorizons;
import dev.extremehorizons.data.Levels;
import dev.extremehorizons.data.MaterialRegistry;
import dev.extremehorizons.data.NodeVolume;
import dev.extremehorizons.data.Voxel;
import dev.extremehorizons.gen.SeedContext;
import dev.extremehorizons.mixin.access.ChunkGeneratorFeaturesAccessor;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2LongMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.FeatureSorter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.feature.AbstractHugeMushroomFeature;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.FallenTreeFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.HugeFungusFeature;
import net.minecraft.world.level.levelgen.feature.TreeFeature;
import net.minecraft.world.level.levelgen.feature.WeightedPlacedFeature;
import net.minecraft.world.level.levelgen.feature.configurations.RandomBooleanFeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.RandomFeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.SimpleRandomFeatureConfiguration;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

/**
 * The world's own trees in the nearest LOD rings (R125: the hashed scatter put its trees anywhere, and flying in, every
 * tree jumped somewhere else as the real chunks came; R147: out to level 2, ordered).
 *
 * Per chunk, exactly what the game's decoration step does for trees: every tree feature of the vegetal step (TreeFeature,
 * huge mushrooms and fungi, fallen trees, and the selectors that choose among them - whatever datapacks and mods made of
 * them) with the random numbers the game seeds it with for that chunk (decoration seed of the chunk, feature seed of the
 * feature's index in the step), its placement modifiers (count, rarity, square, heightmap, water depth, biome, survival)
 * and its tree code - placed into a {@link StampWorld} over the seed sampler's ground (exact near the ground, the
 * lattice estimate over it). Every other feature is left out: each feature has its own seed, so leaving one out changes
 * no other's numbers. What differs from the real chunks: the order trees of neighbouring chunks meet in (a tree the game
 * finds blocked by another chunk's, or a canopy merged with it), what other features put there first (a boulder, a lake),
 * and wherever the predicted ground is off.
 *
 * The blocks of a chunk are kept (positions + materials, a few KiB) and laid into every node of the levels that draw
 * them; the hashed trees are left out there (SeedNodeGenerator, exactTrees).
 */
public final class TreeLayer {
	private static final int STEP = GenerationStep.Decoration.VEGETAL_DECORATION.ordinal();
	/** the coarsest level drawing the world's own trees (R147: 2 - 4-block voxels, 256 chunks at quality 64) */
	public static final int MAX_LEVEL = 2;
	/** blocks of a chunk's trees reach this far into its neighbours (the game's feature region: one chunk) */
	private static final int REACH = 16;

	/** a chunk's tree blocks: (x + 16) | (z + 16) << 6 | (y - minY) << 12 around the chunk's corner, and their materials */
	public static final class Trees {
		static final Trees EMPTY = new Trees(new int[0], new char[0], 0, 0);
		final int[] pos;
		final char[] mat;
		final int minY, maxY;
		/** R152: from here on the vegetal step's plants, lowest first (drawn at level 0 where the LOD's ground holds them) */
		final int plantStart;

		Trees(int[] pos, char[] mat, int minY, int maxY) {
			this(pos, mat, minY, maxY, pos.length);
		}

		Trees(int[] pos, char[] mat, int minY, int maxY, int plantStart) {
			this.pos = pos;
			this.mat = mat;
			this.minY = minY;
			this.maxY = maxY;
			this.plantStart = plantStart;
		}

		long bytes() {
			return 48L + pos.length * 6L;
		}
	}

	private static final class Entry {
		volatile Trees trees;
		volatile long lastUsed;
		/** R147 ordered: squared distance from the anchor when the chunk was first asked for (the server's order) */
		final long key;
		/**
		 * R147 ordered: every block the chunk's own features wrote (trees, plants, rocks; positions as in Trees), kept as
		 * the context of the chunks decided after it; seq: the order it was decided in
		 */
		volatile int @org.jspecify.annotations.Nullable [] ctxPos, ctxState;
		volatile long seq;
		/** decided chunks within 2: at 24 nobody needs this one's context any more (dropped) */
		final java.util.concurrent.atomic.AtomicInteger decidedAround = new java.util.concurrent.atomic.AtomicInteger();

		Entry(long key) {
			this.key = key;
		}
	}

	private final ServerLevel level;
	private final SeedContext seed;
	private final FastStructureGen gen;
	private final long levelSeed;
	private final BlockState body, fluid;
	private final int[] index;
	private final PlacedFeature[] features;
	private final String[] names;
	private final dev.extremehorizons.core.ChunkKeyMap<Entry> entries = new dev.extremehorizons.core.ChunkKeyMap<>();
	private final AtomicLong bytes = new AtomicLong();
	private final long bytesMax = Math.max(64L << 20, Runtime.getRuntime().maxMemory() / 16);
	private final Set<String> reported = ConcurrentHashMap.newKeySet();
	private final LongAdder chunksBuilt = new LongAdder(), chunkNanos = new LongAdder(), blocksKept = new LongAdder(), groundColumns = new LongAdder(),
		groundNanos = new LongAdder(), nodes = new LongAdder(), applyNanos = new LongAdder(), evicted = new LongAdder(), failures = new LongAdder();
	private volatile boolean closed;
	/**
	 * place a chunk's trees over the trees of the neighbours that come first in a fixed order (off: alone). Measured
	 * (treediff, 25 chunks each, trunk feet on the real ground): alone 68-69% of the real trunks at the same column
	 * (+15-20% within 2 blocks) with 3-25% too many in dense forests; in order 59-63% with 2-15% too many, at twice the
	 * cost (the neighbours' trees first). The game's order depends on how the chunks were loaded: a wrong guess drops a
	 * real tree, so both see about as many trees change when the chunks come - alone is the cheaper one
	 */
	public static volatile boolean neighbourOrder;

	/**
	 * R147: how a chunk's trees are made. 0: alone (R125). 1: ordered - in the order the server decorates chunks in
	 * (nearest the player first: ParallelSteps / GenOrder), each chunk over everything the chunks decided before it
	 * within 2 wrote, with the whole vegetal step (and the rocks before it) run, not the trees alone. What makes the
	 * world's trees differ from a chunk alone: a neighbour decorated earlier has put its canopy, its grass and flowers
	 * on this chunk's edge - the heightmap lands on the leaves (no sapling there), a plant on the ground fails the
	 * water-depth filter - and every attempt that fails draws fewer random numbers, so all later attempts of that
	 * feature in the chunk land elsewhere (a jungle chunk tries ~50 times)
	 */
	public static volatile int mode = 1;
	/**
	 * harness (R147): the order the server really decorated chunks in (ChunkStepTimingMixin records it while on), and
	 * mode 2 = the ordered trees with that order replayed - what the ordered trees could reach with the order known
	 */
	/** harness A/B (R147): ordered trees over the exact ground in every column (not the lattice estimate over NEAR) */
	public static volatile boolean exactGroundAll;
	/**
	 * R152: the ground's blocks from the world's surface rules (SurfaceRuleSampler), not the biome palettes - Terralith's
	 * shield was sand in the palette (no sapling survives on it: 2 trunks of 130), its forests grass where the world
	 * has coarse dirt and podzol. Off: the palettes (harness A/B)
	 */
	public static volatile boolean surfaceRules = true;
	private final LongAdder ruleBlocks = new LongAdder(), ruleNanos = new LongAdder();
	/** per feature (allFeatures): time placing it, rule runs it caused, times run - the costly ones in stats() */
	private java.util.concurrent.atomic.AtomicLongArray featureNanos, featureRules, featureRuns;
	/**
	 * R152: the plants of the vegetal step are kept with the trees (level 0 draws them, as it draws the real chunks'):
	 * before, the ring past the real chunks had no grass and no flowers until its real chunks came. Off: trees only
	 */
	public static volatile boolean plants = true;
	/** harness (featcmp v): every chunk's context kept (debugColumn rebuilds what a chunk's decoration found) */
	public static volatile boolean keepContext;
	private final LongAdder plantsKept = new LongAdder();
	public static volatile boolean recordOrder;
	private static final dev.extremehorizons.core.ChunkKeyMap<Long> REAL_ORDER = new dev.extremehorizons.core.ChunkKeyMap<>();
	private static final AtomicLong REAL_SEQ = new AtomicLong();

	public static void recordDecorated(int cx, int cz) {
		REAL_ORDER.putIfAbsent(net.minecraft.world.level.ChunkPos.pack(cx, cz), REAL_SEQ.incrementAndGet());
	}

	public static void clearRecorded() {
		REAL_ORDER.clear();
	}

	public static int recorded() {
		return REAL_ORDER.size();
	}

	/**
	 * harness (orderdump, R152): the server's decoration order around a chunk as ranks (0 first, . not recorded), and of
	 * the neighbouring pairs (sides only) how often the one farther from (pcx, pcz) went first
	 */
	public static String orderDump(int pcx, int pcz, int r) {
		java.util.List<long[]> got = new java.util.ArrayList<>();
		for (int dz = -r; dz <= r; dz++) {
			for (int dx = -r; dx <= r; dx++) {
				Long s = REAL_ORDER.get(net.minecraft.world.level.ChunkPos.pack(pcx + dx, pcz + dz));
				if (s != null) {
					got.add(new long[] {s, dx, dz});
				}
			}
		}
		got.sort(java.util.Comparator.comparingLong(v -> v[0]));
		int w = 2 * r + 1;
		int[] rank = new int[w * w];
		java.util.Arrays.fill(rank, -1);
		for (int i = 0; i < got.size(); i++) {
			long[] v = got.get(i);
			rank[(int) (v[2] + r) * w + (int) (v[1] + r)] = i;
		}
		StringBuilder sb = new StringBuilder(String.format(Locale.ROOT, "orderdump %d (%d of %d recorded):", r, got.size(), w * w));
		int outerFirst = 0, innerFirst = 0, outerFirstZ = 0, pairsZ = 0, outerFirstX = 0, pairsX = 0;
		for (int z = 0; z < w; z++) {
			sb.append("\n ");
			for (int x = 0; x < w; x++) {
				int k = rank[z * w + x];
				sb.append(k < 0 ? "    ." : String.format(Locale.ROOT, "%5d", k));
				for (int axis = 0; axis < 2; axis++) {
					int nx = x + (axis == 0 ? 1 : 0), nz = z + (axis == 1 ? 1 : 0);
					if (nx >= w || nz >= w) {
						continue;
					}
					int kn = rank[nz * w + nx];
					if (k < 0 || kn < 0) {
						continue;
					}
					int d0 = (x - r) * (x - r) + (z - r) * (z - r), d1 = (nx - r) * (nx - r) + (nz - r) * (nz - r);
					if (d0 == d1) {
						continue;
					}
					boolean outer = d0 > d1 ? k < kn : kn < k;
					if (outer) {
						outerFirst++;
					} else {
						innerFirst++;
					}
					if (axis == 1) {
						pairsZ++;
						outerFirstZ += outer ? 1 : 0;
					} else {
						pairsX++;
						outerFirstX += outer ? 1 : 0;
					}
				}
			}
		}
		sb.append(String.format(Locale.ROOT, "\n neighbours (sides, unequal distance): the farther first %d, the nearer first %d (along x %d of %d, along z %d of %d)",
			outerFirst, innerFirst, outerFirstX, pairsX, outerFirstZ, pairsZ));
		return sb.toString();
	}

	/** where the order counts from: the camera (LodManager, every frame) */
	public static volatile double anchorX, anchorZ;
	/** how deep the chunks decided before a chunk are made first when they are missing (a chain toward the anchor) */
	private static final int DEPTH = 6;
	private final AtomicLong seqs = new AtomicLong();
	/** ordered: the features run per chunk - local modifications (forest rocks) and the whole vegetal step - in order */
	private final int[] allIndex, allStep;
	private final PlacedFeature[] allFeatures;
	private final boolean[] allTree, allRecolour;
	private final String[] allNames;
	private final LongAdder ordered = new LongAdder(), orderedNanos = new LongAdder(), contextBlocks = new LongAdder(), chainDecided = new LongAdder(),
		featuresRun = new LongAdder();

	public TreeLayer(ServerLevel level, SeedContext seed) {
		this.level = level;
		this.seed = seed;
		MaterialRegistry mats = MaterialRegistry.get();
		this.body = mats.stateOf(seed.bodyMaterial);
		this.fluid = seed.fluidMaterial == 0 ? net.minecraft.world.level.block.Blocks.AIR.defaultBlockState() : mats.stateOf(seed.fluidMaterial);
		ChunkGenerator real = level.getChunkSource().getGenerator();
		this.gen = new FastStructureGen(real, seed, body, fluid);
		this.levelSeed = level.getSeed();
		IntArrayList idx = new IntArrayList();
		List<PlacedFeature> fs = new ArrayList<>();
		List<String> ns = new ArrayList<>();
		IntArrayList aIdx = new IntArrayList(), aStep = new IntArrayList();
		List<PlacedFeature> aFs = new ArrayList<>();
		List<Boolean> aTree = new ArrayList<>(), aRecolour = new ArrayList<>();
		List<String> aNames = new ArrayList<>();
		try {
			List<FeatureSorter.StepFeatureData> steps = ((ChunkGeneratorFeaturesAccessor) real).eh$featuresPerStep().get();
			var registry0 = level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.PLACED_FEATURE);
			Map<Object, Boolean> memo0 = new IdentityHashMap<>();
			// R152: every step in order - local modifications (rocks) and the vegetal step whole, the tree features of the
			// others alone (Terralith's Siberian taiga plants its trees in the lakes step, the fractured savanna in the
			// springs step: none of them were drawn). Leaving a feature out changes no other's numbers (each its own seed)
			int lm = GenerationStep.Decoration.LOCAL_MODIFICATIONS.ordinal();
			boolean old = legacy;
			for (int step = 0; step < steps.size(); step++) {
				boolean whole = step == lm || step == STEP;
				if (old && !whole) {
					continue; // (harness treelegacy: local modifications and the vegetal step only, as before R152)
				}
				List<PlacedFeature> list = steps.get(step).features();
				for (int i = 0; i < list.size(); i++) {
					PlacedFeature f = list.get(i);
					boolean tree = treeLike(f, memo0, 0) && (!old || step == STEP);
					// R152: and what the other steps put on the surface before the trees - Terralith sculpts its ground
					// in RAW_GENERATION (ashen savanna's grass over the gravel the surface rules leave, cliff grass, slabs),
					// beaches and podzol patches in later steps, the fractured savanna's whole vegetation in FLUID_SPRINGS:
					// features placed at a heightmap or by a scan for a surface. Not the top layer (after the trees), not
					// what lies by height range alone (ores, geodes, springs, rooms: underground, and costly here)
					// (the top layer too, when asked: it comes after this chunk's trees, but what it lays over the edge of
					// the next chunk - Terralith's fix_snow reaches 7 blocks over - is there before that chunk's trees)
					boolean top = step >= GenerationStep.Decoration.TOP_LAYER_MODIFICATION.ordinal();
					// (of the top layer only what can land past its own chunk - a random offset: fix_snow / fix_grass. The
					// rest stays in its chunk, after that chunk's trees: nothing a tree ever sees. Terralith's three snow
					// layers were 2400 tries a snowy chunk; freeze_top_layer covers its own chunk only)
					boolean surface = !whole && allSteps && (!top || topLayer && (topLayerAll || reachesOut(f)))
						&& (surfacePlaced(f) || top && topLayerAll && f.feature().value().feature() instanceof net.minecraft.world.level.levelgen.feature.SnowAndFreezeFeature);
					if (!whole && !tree && !surface) {
						continue;
					}
					if (whole && !tree && skipUnderground && !old && underground(f)) {
						continue; // R152: glow lichen, geodes - by height range alone, under the ground: nothing on it
					}
					aIdx.add(i);
					aStep.add(step);
					aFs.add(f);
					aTree.add(tree && step != lm);
					// R152: blobs turning one plain block into another (Terralith's snowy badlands: 1628 a chunk) - left out of
					// the trees' chunks, kept for the ground's colours (sampleTops)
					aRecolour.add(!tree && !old && recolourOnly(f.feature().value(), 0));
					final int st = step;
					aNames.add(registry0.getResourceKey(f).map(k -> k.identifier().toString()).orElse("#" + st + ":" + aIdx.size()));
				}
			}
			if (STEP < steps.size()) {
				List<PlacedFeature> list = steps.get(STEP).features();
				var registry = level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.PLACED_FEATURE);
				Map<Object, Boolean> memo = new IdentityHashMap<>();
				for (int i = 0; i < list.size(); i++) {
					PlacedFeature f = list.get(i);
					if (treeLike(f, memo, 0)) {
						idx.add(i);
						fs.add(f);
						ns.add(registry.getResourceKey(f).map(k -> k.identifier().toString()).orElse("#" + i));
					}
				}
			}
		} catch (RuntimeException e) {
			ExtremeHorizons.LOG.warn("LOD trees: the generator's features could not be read; the hashed trees stay", e);
		}
		this.index = idx.toIntArray();
		this.features = fs.toArray(PlacedFeature[]::new);
		this.names = ns.toArray(String[]::new);
		this.allIndex = aIdx.toIntArray();
		this.allStep = aStep.toIntArray();
		this.allFeatures = aFs.toArray(PlacedFeature[]::new);
		this.allTree = new boolean[aTree.size()];
		this.allRecolour = new boolean[aTree.size()];
		for (int i = 0; i < allTree.length; i++) {
			allTree[i] = aTree.get(i);
			allRecolour[i] = aRecolour.get(i);
		}
		this.allNames = aNames.toArray(String[]::new);
		this.featureNanos = new java.util.concurrent.atomic.AtomicLongArray(allNames.length);
		this.featureRules = new java.util.concurrent.atomic.AtomicLongArray(allNames.length);
		this.featureRuns = new java.util.concurrent.atomic.AtomicLongArray(allNames.length);
		StringBuilder rec = new StringBuilder();
		for (int i = 0; i < allRecolour.length; i++) {
			if (allRecolour[i]) {
				rec.append(' ').append(allNames[i]);
			}
		}
		ExtremeHorizons.LOG.info("LOD trees for {}: {} features run per chunk, recolouring only (not for the trees):{}", level.dimension().identifier(),
			allFeatures.length, rec.length() == 0 ? " none" : rec);
		ExtremeHorizons.LOG.info("LOD trees for {}: {} tree features of the vegetal step ({})", level.dimension().identifier(), index.length,
			String.join(" ", ns.size() > 40 ? ns.subList(0, 40) : ns) + (ns.size() > 40 ? " ..." : ""));
	}

	/** any features to place: else the layer does nothing (and the hashed trees stay) */
	public boolean active() {
		return index.length > 0 && !closed;
	}

	public void close() {
		closed = true;
		entries.clear();
		bytes.set(0);
	}

	/**
	 * R152: which of allFeatures the game runs for a chunk with these biomes: a feature runs in a step only for the
	 * biomes that list it in THAT step (ChunkGenerator.applyBiomeDecoration), not for every biome that has it somewhere -
	 * Terralith lists freeze_top_layer in the vegetal step of some biome, so it stands in that step's list, and the flat
	 * hasFeature() ran it there for every snowy biome: snow layers over the ground before the trees (wintry forest 276
	 * trunks -> 1, snowy taiga 87 -> 0, grove 110 -> 0)
	 */
	private java.util.BitSet presentIn(java.util.Set<Holder<net.minecraft.world.level.biome.Biome>> biomes) {
		java.util.BitSet out = new java.util.BitSet(allFeatures.length);
		if (legacy) {
			// (harness treelegacy: any biome having it anywhere, as before R152)
			for (int k = 0; k < allFeatures.length; k++) {
				for (Holder<net.minecraft.world.level.biome.Biome> b : biomes) {
					if (b.value().getGenerationSettings().hasFeature(allFeatures[k])) {
						out.set(k);
						break;
					}
				}
			}
			return out;
		}
		for (Holder<net.minecraft.world.level.biome.Biome> b : biomes) {
			out.or(biomeFeatures.computeIfAbsent(b.value(), this::featuresOf));
		}
		return out;
	}

	private final ConcurrentHashMap<net.minecraft.world.level.biome.Biome, java.util.BitSet> biomeFeatures = new ConcurrentHashMap<>();

	/** the positions in allFeatures of the features a biome lists, each in the step it lists it in */
	private java.util.BitSet featuresOf(net.minecraft.world.level.biome.Biome biome) {
		java.util.BitSet out = new java.util.BitSet(allFeatures.length);
		var perStep = biome.getGenerationSettings().features();
		for (int k = 0; k < allFeatures.length; k++) {
			int step = allStep[k];
			if (step < perStep.size()) {
				for (Holder<PlacedFeature> h : perStep.get(step)) {
					if (h.value() == allFeatures[k]) {
						out.set(k);
						break;
					}
				}
			}
		}
		return out;
	}

	/** harness A/B (R152): the surface features of every step (surfacePlaced), or the trees alone outside LM / VEG */
	public static volatile boolean allSteps = true;

	/**
	 * harness (treelegacy, before the world opens): the trees as before R152 - biome palettes for the ground, LM + VEG
	 * only, any biome having a feature runs it, the old heightmaps, no plants - for before / after sweeps with this build
	 */
	public static volatile boolean legacy;

	/**
	 * harness A/B (R152, treesub on|off): the biomes 8 and 20 blocks under the ground count for the chunk's features. Off:
	 * birch forest 72 -> 93% with it, but dark forest 44 -> 39, moonlight grove 98 -> 94 (dbg14) - cave features scanning
	 * for floors in a stamp world without caves find the surface instead
	 */
	public static volatile boolean subsurfaceBiomes = false;

	/**
	 * R152, before the world opens: the top layer's features that reach past their chunk run too (Terralith's fix_snow
	 * lays snow up to 7 blocks into the next chunks - decorated after it, their trees find it: a snow layer is no room
	 * for a trunk; wintry forest / grove / snowy taiga had 20-35% more trees than the world). harness treetop on|off|all
	 */
	public static volatile boolean topLayer = true;
	/** harness (treetop all): every surface feature of the top layer and freeze_top_layer, as the first A/B ran */
	public static volatile boolean topLayerAll;

	/**
	 * R152: a feature that only turns one plain solid block into another (replace blobs, or a selector of nothing else):
	 * the snowy badlands' terracotta colours - 1628 blob attempts a chunk, each a sphere of 7-12 - and nothing a tree or a
	 * plant could tell apart. Not when either block is soil, sand, snow, ice or not solid (those decide what grows)
	 */
	private static boolean recolourOnly(ConfiguredFeature<?, ?> cf, int depth) {
		if (depth > 4) {
			return false;
		}
		if (cf.config() instanceof net.minecraft.world.level.levelgen.feature.configurations.ReplaceSphereConfiguration rs) {
			return plain(rs.targetState) && plain(rs.replaceState);
		}
		if (cf.config() instanceof net.minecraft.world.level.levelgen.feature.configurations.SimpleRandomFeatureConfiguration sr) {
			if (sr.features.size() == 0) {
				return false;
			}
			for (var h : sr.features) {
				if (!recolourOnly(h.value().feature().value(), depth + 1)) {
					return false;
				}
			}
			return true;
		}
		return false;
	}

	private static boolean plain(BlockState st) {
		return st.isSolid() && st.getFluidState().isEmpty() && !st.is(net.minecraft.tags.BlockTags.DIRT) && !st.is(net.minecraft.tags.BlockTags.SAND)
			&& !st.is(net.minecraft.tags.BlockTags.SNOW) && !st.is(net.minecraft.tags.BlockTags.ICE) && !st.is(net.minecraft.world.level.block.Blocks.GRAVEL)
			&& !st.is(net.minecraft.tags.BlockTags.LEAVES) && !st.is(net.minecraft.tags.BlockTags.LOGS);
	}

	/** a placement that can move its position out of the chunk (RandomOffsetPlacement) */
	private static boolean reachesOut(PlacedFeature f) {
		for (var m : f.placement()) {
			if (m instanceof net.minecraft.world.level.levelgen.placement.RandomOffsetPlacement) {
				return true;
			}
		}
		return false;
	}

	/** harness A/B (R152): the underground features of the whole steps left out (underground) */
	public static volatile boolean skipUnderground = true;

	/**
	 * placed by height range alone, no heightmap and no scan for a surface: underground (glow lichen's 100+ tries a chunk,
	 * geodes) - in a stamp world every block under the ground is rock, they find nothing there anyway, and writing a
	 * geode's shells cost more than a chunk's trees
	 */
	private static boolean underground(PlacedFeature f) {
		boolean range = false;
		for (var m : f.placement()) {
			if (m instanceof net.minecraft.world.level.levelgen.placement.HeightmapPlacement
				|| m instanceof net.minecraft.world.level.levelgen.placement.EnvironmentScanPlacement
				|| m instanceof net.minecraft.world.level.levelgen.placement.BlockPredicateFilter) {
				return false; // (a predicate may look for a cliff face: Terralith's highland vines)
			}
			range |= m instanceof net.minecraft.world.level.levelgen.placement.HeightRangePlacement;
		}
		return range;
	}

	/**
	 * placed on the surface: at a heightmap, by a scan for one, or by height range with a block test (Terralith's moss,
	 * clay and podzol disks of the ores step test for the ground they cover: desert spires' oases had no moss, their
	 * palms nothing to grow on). The game's ores have no block test: left out
	 */
	private static boolean surfacePlaced(PlacedFeature f) {
		boolean range = false, test = false;
		for (var m : f.placement()) {
			if (m instanceof net.minecraft.world.level.levelgen.placement.HeightmapPlacement
				|| m instanceof net.minecraft.world.level.levelgen.placement.EnvironmentScanPlacement) {
				return true;
			}
			range |= m instanceof net.minecraft.world.level.levelgen.placement.HeightRangePlacement;
			test |= m instanceof net.minecraft.world.level.levelgen.placement.BlockPredicateFilter;
		}
		return range && test;
	}

	/** a tree, a huge mushroom or fungus, a fallen tree - or a selector that may choose one */
	private static boolean treeLike(PlacedFeature f, Map<Object, Boolean> memo, int depth) {
		return treeLike(f.feature().value(), memo, depth);
	}

	private static boolean treeLike(ConfiguredFeature<?, ?> cf, Map<Object, Boolean> memo, int depth) {
		Boolean known = memo.get(cf);
		if (known != null) {
			return known;
		}
		if (depth > 8) {
			return false;
		}
		memo.put(cf, false); // (cycles)
		Feature<?> feature = cf.feature();
		boolean tree = feature instanceof TreeFeature || feature instanceof AbstractHugeMushroomFeature || feature instanceof HugeFungusFeature
			|| feature instanceof FallenTreeFeature;
		if (!tree) {
			Object config = cf.config();
			if (config instanceof RandomFeatureConfiguration r) {
				for (WeightedPlacedFeature w : r.features) {
					tree |= treeLike(w.feature.value(), memo, depth + 1);
				}
				tree |= treeLike(r.defaultFeature.value(), memo, depth + 1);
			} else if (config instanceof SimpleRandomFeatureConfiguration r) {
				for (Holder<PlacedFeature> h : r.features) {
					tree |= treeLike(h.value(), memo, depth + 1);
				}
			} else if (config instanceof RandomBooleanFeatureConfiguration r) {
				tree |= treeLike(r.featureTrue.value(), memo, depth + 1) || treeLike(r.featureFalse.value(), memo, depth + 1);
			} else if (!feature.getClass().getName().startsWith("net.minecraft.")) {
				// a mod's own tree feature class
				String n = feature.getClass().getSimpleName().toLowerCase(Locale.ROOT);
				tree = n.contains("tree") || n.contains("mushroom") || n.contains("fungus") || n.contains("fungi");
			}
		}
		memo.put(cf, tree);
		return tree;
	}

	// ------------------------------------------------------------------ per chunk

	/** the trees the game places from chunk (cx, cz), made the first time a node asks */
	public Trees trees(int cx, int cz) {
		Entry e = entry(cx, cz);
		Trees t = e.trees;
		if (t == null) {
			t = mode >= 1 ? decide(cx, cz, e, 0) : buildAlone(cx, cz, e);
		}
		e.lastUsed = System.nanoTime();
		return t;
	}

	private Entry entry(int cx, int cz) {
		long k = net.minecraft.world.level.ChunkPos.pack(cx, cz);
		Entry e = entries.get(k);
		if (e == null) {
			double dx = (cx << 4) + 8 - anchorX, dz = (cz << 4) + 8 - anchorZ;
			Long real = mode == 2 ? REAL_ORDER.get(k) : null;
			// (replay: the recorded order first, unrecorded chunks after all of them by distance)
			Entry fresh = new Entry(real != null ? real : mode == 2 ? (1L << 40) + (long) (dx * dx + dz * dz) : (long) (dx * dx + dz * dz));
			e = entries.putIfAbsent(k, fresh);
			if (e == null) {
				e = fresh;
			}
		}
		return e;
	}

	private Trees buildAlone(int cx, int cz, Entry e) {
		Trees t;
		boolean over = false;
		synchronized (e) {
			t = e.trees;
			if (t == null) {
				t = build(cx, cz);
				e.trees = t;
				over = bytes.addAndGet(t.bytes()) > bytesMax;
			}
		}
		if (over) {
			evict(); // (never under a chunk's lock: evict takes other chunks' locks - two threads deadlocked, R147)
		}
		return t;
	}

	/**
	 * ordered: the chunks of a whole request (a node's, a harness area) decided nearest the anchor first, as the server
	 * makes them - asked for in rows, a far corner came first and was decided before the nearer chunks it should have
	 * come after (jungle trunks 31% at the same column; in order, see the R147 notes)
	 */
	public void prepare(int cx0, int cz0, int cx1, int cz1) {
		if (mode < 1) {
			return;
		}
		List<long[]> want = new ArrayList<>();
		for (int cz = cz0; cz <= cz1; cz++) {
			for (int cx = cx0; cx <= cx1; cx++) {
				Entry e = entry(cx, cz);
				if (e.trees == null) {
					want.add(new long[] {e.key, cx, cz});
				}
			}
		}
		if (mode != 2 && liveOrder && dev.extremehorizons.core.GenOrder.priority(net.minecraft.world.level.ChunkPos.pack(cx0, cz0)) >= 0) {
			// (R152: the order before() decides by; the priorities taken once - the player moves while this sorts)
			java.util.IdentityHashMap<long[], Double> pr = new java.util.IdentityHashMap<>();
			for (long[] w : want) {
				pr.put(w, dev.extremehorizons.core.GenOrder.priority(net.minecraft.world.level.ChunkPos.pack((int) w[1], (int) w[2])));
			}
			want.sort((a, b) -> {
				int ax = (int) a[1], az = (int) a[2], bx = (int) b[1], bz = (int) b[2];
				if (ax == bx && az == bz) {
					return 0;
				}
				return dev.extremehorizons.core.ParallelSteps.decoratedBefore(pr.get(a), ax, az, pr.get(b), bx, bz) ? -1 : 1;
			});
		} else {
			want.sort((a, b) -> a[0] != b[0] ? Long.compare(a[0], b[0]) : a[1] != b[1] ? Long.compare(a[1], b[1]) : Long.compare(a[2], b[2]));
		}
		for (long[] w : want) {
			trees((int) w[1], (int) w[2]);
		}
	}

	/**
	 * a before b in the server's order (nearer the anchor first; ties by position: one total order, no lock cycles).
	 * R152: by GenOrder's priority now (the player's place and way, as the server orders its chunks' features -
	 * ParallelSteps waits for the nearer ones, EhConfig.orderedFeatures): along a straight flight the order of two
	 * chunks is the same seen from far behind (when the LOD decides them) as from close by (when the server does). The
	 * stored key without a player (another server), and in the replay (mode 2)
	 */
	private static boolean before(Entry a, int ax, int az, Entry b, int bx, int bz) {
		if (mode != 2 && liveOrder) {
			double pa = dev.extremehorizons.core.GenOrder.priority(net.minecraft.world.level.ChunkPos.pack(ax, az));
			if (pa >= 0) {
				double pb = dev.extremehorizons.core.GenOrder.priority(net.minecraft.world.level.ChunkPos.pack(bx, bz));
				return dev.extremehorizons.core.ParallelSteps.decoratedBefore(pa, ax, az, pb, bx, bz);
			}
		}
		return a.key != b.key ? a.key < b.key : ax != bx ? ax < bx : az < bz;
	}

	/** harness A/B (R152, treelive): the order by GenOrder's live priority (before) or by the keys made with the entries */
	public static volatile boolean liveOrder = true;

	/**
	 * ordered: the chunks within 2 that come before this one and are not decided yet are decided first (to DEPTH), then
	 * this one over all decided chunks within 2. Locks are never held while waiting for another chunk: a chunk's lock
	 * is taken only for its own build, after its earlier neighbours are done
	 */
	private Trees decide(int cx, int cz, Entry e, int depth) {
		Trees t = e.trees;
		if (t != null) {
			return t;
		}
		if (depth < DEPTH) {
			for (int dz = -2; dz <= 2; dz++) {
				for (int dx = -2; dx <= 2; dx++) {
					if ((dx | dz) == 0) {
						continue;
					}
					int nx = cx + dx, nz = cz + dz;
					Entry n = entry(nx, nz);
					if (n.trees == null && before(n, nx, nz, e, cx, cz)) {
						chainDecided.increment();
						decide(nx, nz, n, depth + 1);
					}
				}
			}
		}
		boolean over = false, decidedNow = false;
		synchronized (e) {
			t = e.trees;
			if (t == null) {
				t = buildOrdered(cx, cz, e);
				e.seq = seqs.incrementAndGet();
				e.trees = t;
				long b = t.bytes() + (e.ctxPos == null ? 0 : e.ctxPos.length * 8L);
				over = bytes.addAndGet(b) > bytesMax;
				decidedNow = true;
			}
		}
		if (decidedNow) {
			// its neighbours within 2 count one more decided chunk around them; this one starts with those decided already
			int around = 0;
			for (int dz = -2; dz <= 2; dz++) {
				for (int dx = -2; dx <= 2; dx++) {
					if ((dx | dz) == 0) {
						continue;
					}
					Entry n = entries.get(net.minecraft.world.level.ChunkPos.pack(cx + dx, cz + dz));
					if (n != null && n.trees != null) {
						around++;
						if (n.decidedAround.incrementAndGet() >= 24) {
							dropContext(n);
						}
					}
				}
			}
			if (e.decidedAround.addAndGet(around) >= 24) {
				dropContext(e);
			}
		}
		if (over) {
			evict(); // (never under a chunk's lock: evict takes other chunks' locks - two threads deadlocked, R147)
		}
		return t;
	}

	/** every chunk within 2 is decided: nothing will read this chunk's writes as context any more */
	private void dropContext(Entry n) {
		if (keepContext) {
			return;
		}
		int[] cp;
		synchronized (n) {
			cp = n.ctxPos;
			n.ctxPos = null;
			n.ctxState = null;
		}
		if (cp != null) {
			bytes.addAndGet(-cp.length * 8L);
			contextDropped.increment();
		}
	}

	private final LongAdder contextDropped = new LongAdder();
	private final java.util.concurrent.atomic.AtomicBoolean evicting = new java.util.concurrent.atomic.AtomicBoolean();

	private void evict() {
		if (!evicting.compareAndSet(false, true)) {
			return;
		}
		try {
			evict0();
		} finally {
			evicting.set(false);
		}
	}

	private void evict0() {
		long now = System.nanoTime();
		for (long age = 30_000_000_000L; age >= 0 && bytes.get() > bytesMax * 3 / 4; age = age == 0 ? -1 : age / 4) {
			var it = entries.values().iterator();
			while (it.hasNext()) {
				Entry en = it.next();
				Trees t = en.trees;
				if (t != null && now - en.lastUsed >= age) {
					synchronized (en) {
						if (en.trees == t) {
							it.remove();
							int[] cp = en.ctxPos;
							bytes.addAndGet(-t.bytes() - (cp == null ? 0 : cp.length * 8L));
							evicted.increment();
						}
					}
				}
			}
		}
	}

	private Trees build(int cx, int cz) {
		if (closed || index.length == 0) {
			return Trees.EMPTY;
		}
		long t0 = System.nanoTime();
		int x0 = cx << 4, z0 = cz << 4;
		int minY = level.getMinY();
		BoundingBox writable = new BoundingBox(x0 - REACH, minY, z0 - REACH, x0 + 15 + REACH, level.getMaxY(), z0 + 15 + REACH);
		StampWorld world = new StampWorld(level, seed, gen, body, fluid, writable, true, true);
		world.rules = surfaceRules ? dev.extremehorizons.gen.SurfaceRuleSampler.forThread(level, seed) : null;
		// the trees of the neighbours that come first (a fixed order: the chunk's colour in a 2x2 pattern, lower first).
		// The game places a chunk's trees after some of its neighbours', and their canopies take ground: the heightmap
		// lands on the leaves there and the sapling check fails - in a dark forest half of the attempts. Alone, every
		// chunk had them all (twice the trunks of the real dark forest). Which neighbour came first in the world depends
		// on how the chunks were loaded; the pattern gives each pair of neighbours one order, as the world does
		int colour = (cx & 1) + 2 * (cz & 1);
		world.piece = -1;
		MaterialRegistry mats0 = MaterialRegistry.get();
		BlockPos.MutableBlockPos fp = new BlockPos.MutableBlockPos();
		if (neighbourOrder) {
			for (int dz = -1; dz <= 1; dz++) {
				for (int dx = -1; dx <= 1; dx++) {
					int nx = cx + dx, nz = cz + dz;
					if ((dx | dz) == 0 || (nx & 1) + 2 * (nz & 1) >= colour) {
						continue;
					}
					Trees n = trees(nx, nz);
					int ox = (nx << 4) - REACH, oz = (nz << 4) - REACH;
					for (int k = 0; k < n.pos.length; k++) {
						int v = n.pos[k];
						int wx = ox + (v & 63), wz = oz + (v >> 6 & 63);
						if (wx < writable.minX() || wx > writable.maxX() || wz < writable.minZ() || wz > writable.maxZ()) {
							continue;
						}
						fp.set(wx, minY + (v >>> 12), wz);
						world.chunk(wx >> 4, wz >> 4).setBlockState(fp, mats0.stateOf(mats0.baseOf(n.mat[k])), 0);
					}
				}
			}
		}
		StampWorld.Region region = world.region(cx, cz);
		// the game's numbers for this chunk: its decoration seed, each feature's seed by its index in the step
		WorldgenRandom random = new WorldgenRandom(new XoroshiroRandomSource(0L));
		long decorationSeed = random.setDecorationSeed(levelSeed, x0, z0);
		BlockPos origin = new BlockPos(x0, minY, z0);
		StampWorld.PLACING.set(true);
		try {
			for (int k = 0; k < index.length; k++) {
				random.setFeatureSeed(decorationSeed, index[k], STEP);
				world.piece = k;
				try {
					features[k].placeWithBiomeCheck(region, gen, random, origin);
				} catch (RuntimeException ex) {
					failures.increment();
					if (reported.add(names[k] + ":" + ex.getClass().getName())) {
						ExtremeHorizons.LOG.warn("LOD trees: {} failed in a predicted chunk (shown once; the rest is drawn)", names[k], ex);
					}
				}
			}
		} finally {
			StampWorld.PLACING.set(false);
		}
		// the blocks, around the chunk's corner
		MaterialRegistry mats = MaterialRegistry.get();
		IntArrayList pos = new IntArrayList();
		it.unimi.dsi.fastutil.chars.CharArrayList mat = new it.unimi.dsi.fastutil.chars.CharArrayList();
		// the highest tree block per column (snow lands on it where it is cold up there)
		Int2IntOpenHashMap topIndex = new Int2IntOpenHashMap();
		topIndex.defaultReturnValue(-1);
		int lo = Integer.MAX_VALUE, hi = Integer.MIN_VALUE;
		for (StampWorld.Chunk c : world.chunks()) {
			int dx = (c.cx - cx) * 16 + REACH, dz = (c.cz - cz) * 16 + REACH;
			if (dx < 0 || dz < 0 || dx > 2 * REACH || dz > 2 * REACH) {
				continue;
			}
			for (Int2LongMap.Entry b : c.blocks.int2LongEntrySet()) {
				if ((int) (b.getLongValue() >>> 32) < 0) {
					continue; // a neighbour's tree, written before this chunk's
				}
				BlockState state = Block.stateById((int) b.getLongValue());
				if (state.isAir()) {
					continue;
				}
				int k = b.getIntKey();
				int x = dx + (k & 15), z = dz + (k >> 4 & 15), y = k >>> 8;
				int id = mats.idOf(state);
				if (id == 0 || id > Character.MAX_VALUE) {
					continue;
				}
				int col = x | z << 6;
				int at = pos.size();
				pos.add(col | y << 12);
				mat.add((char) id);
				lo = Math.min(lo, y);
				hi = Math.max(hi, y);
				int prev = topIndex.get(col);
				if (prev < 0 || (pos.getInt(prev) >>> 12) < y) {
					topIndex.put(col, at);
				}
			}
		}
		if (pos.isEmpty()) {
			chunkNanos.add(System.nanoTime() - t0);
			chunksBuilt.increment();
			return Trees.EMPTY;
		}
		// snow on the top leaves where it is cold enough (the game's freeze_top_layer, R121)
		if (!seed.hasCeiling) {
			BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
			var sampler = seed.sampler();
			int sea = seed.seaLevel;
			for (var te : topIndex.int2IntEntrySet()) {
				int at = te.getIntValue();
				int id = mat.getChar(at);
				if ((mats.flagsOf(id) & MaterialRegistry.FLAG_LEAVES) == 0) {
					continue;
				}
				int col = te.getIntKey();
				int wx = x0 - REACH + (col & 63), wz = z0 - REACH + (col >> 6), wy = minY + (pos.getInt(at) >>> 12);
				if (sampler.biome(wx, wy + 1, wz).value().coldEnoughToSnow(p.set(wx, wy + 1, wz), sea)) {
					mat.set(at, (char) mats.snowyOf(id));
				}
			}
		}
		Trees t = new Trees(pos.toIntArray(), mat.toCharArray(), lo, hi);
		chunksBuilt.increment();
		blocksKept.add(t.pos.length);
		groundColumns.add(world.groundColumns);
		groundNanos.add(world.groundNanos);
		ruleBlocks.add(world.ruleBlocks);
		ruleNanos.add(world.ruleNanos);
		chunkNanos.add(System.nanoTime() - t0);
		return t;
	}

	/** ordered (R147): this chunk's decoration over the blocks of the chunks decided before it within 2 */
	private Trees buildOrdered(int cx, int cz, Entry self) {
		if (closed || allFeatures.length == 0) {
			return Trees.EMPTY;
		}
		long t0 = System.nanoTime();
		int x0 = cx << 4, z0 = cz << 4;
		int minY = level.getMinY();
		BoundingBox writable = new BoundingBox(x0 - REACH, minY, z0 - REACH, x0 + 15 + REACH, level.getMaxY(), z0 + 15 + REACH);
		StampWorld world = new StampWorld(level, seed, gen, body, fluid, writable, true, !exactGroundAll);
		world.rules = surfaceRules ? dev.extremehorizons.gen.SurfaceRuleSampler.forThread(level, seed) : null;
		// the context: what the decided chunks within 2 wrote into this chunk's 3x3, oldest first (a later one wrote over
		// an earlier one knowing it was there)
		world.piece = -1;
		List<Entry> ctx = new ArrayList<>();
		IntArrayList ctxX = new IntArrayList(), ctxZ = new IntArrayList();
		for (int dz = -2; dz <= 2; dz++) {
			for (int dx = -2; dx <= 2; dx++) {
				if ((dx | dz) == 0) {
					continue;
				}
				Entry n = entries.get(net.minecraft.world.level.ChunkPos.pack(cx + dx, cz + dz));
				if (n != null && n.trees != null && n.ctxPos != null) {
					ctx.add(n);
					ctxX.add(cx + dx);
					ctxZ.add(cz + dz);
				}
			}
		}
		Integer[] order = new Integer[ctx.size()];
		for (int i = 0; i < order.length; i++) {
			order[i] = i;
		}
		java.util.Arrays.sort(order, java.util.Comparator.comparingLong(i -> ctx.get(i).seq));
		BlockPos.MutableBlockPos fp = new BlockPos.MutableBlockPos();
		long inserted = 0;
		for (int oi : order) {
			Entry n = ctx.get(oi);
			int[] cp = n.ctxPos, cs = n.ctxState;
			if (cp == null || cs == null) {
				continue;
			}
			int ox = (ctxX.getInt(oi) << 4) - REACH, oz = (ctxZ.getInt(oi) << 4) - REACH;
			for (int k = 0; k < cp.length; k++) {
				int v = cp[k];
				int wx = ox + (v & 63), wz = oz + (v >> 6 & 63);
				if (wx < writable.minX() || wx > writable.maxX() || wz < writable.minZ() || wz > writable.maxZ()) {
					continue;
				}
				fp.set(wx, minY + (v >>> 12), wz);
				world.chunk(wx >> 4, wz >> 4).setBlockState(fp, Block.stateById(cs[k]), 0);
				inserted++;
			}
		}
		contextBlocks.add(inserted);
		var sampler = seed.sampler();
		int sea = seed.seaLevel;
		featuresRun.add(runFeatures(world, cx, cz, true));
		// this chunk's own writes: all of them as context, the tree features' as its trees
		MaterialRegistry mats = MaterialRegistry.get();
		IntArrayList cpos = new IntArrayList(), cstate = new IntArrayList(), pos = new IntArrayList();
		it.unimi.dsi.fastutil.chars.CharArrayList mat = new it.unimi.dsi.fastutil.chars.CharArrayList();
		Int2IntOpenHashMap topIndex = new Int2IntOpenHashMap();
		topIndex.defaultReturnValue(-1);
		// the plants: position << 16 | material, put after the trees' blocks lowest first (a tall plant's lower half first)
		it.unimi.dsi.fastutil.longs.LongArrayList plantList = new it.unimi.dsi.fastutil.longs.LongArrayList();
		int lo = Integer.MAX_VALUE, hi = Integer.MIN_VALUE;
		for (StampWorld.Chunk c : world.chunks()) {
			int dx = (c.cx - cx) * 16 + REACH, dz = (c.cz - cz) * 16 + REACH;
			if (dx < 0 || dz < 0 || dx > 2 * REACH || dz > 2 * REACH) {
				continue;
			}
			for (Int2LongMap.Entry b : c.blocks.int2LongEntrySet()) {
				int piece = (int) (b.getLongValue() >>> 32);
				if (piece < 0) {
					continue; // a neighbour's block, written before this chunk's
				}
				int k = b.getIntKey();
				int x = dx + (k & 15), z = dz + (k >> 4 & 15), y = k >>> 8;
				int col = x | z << 6;
				int stateId = (int) b.getLongValue();
				cpos.add(col | y << 12);
				cstate.add(stateId);
				if (piece >= allTree.length) {
					continue;
				}
				boolean treeBlock = allTree[piece];
				if (!treeBlock && !(plants && allStep[piece] != GenerationStep.Decoration.LOCAL_MODIFICATIONS.ordinal())) {
					continue;
				}
				BlockState state = Block.stateById(stateId);
				if (state.isAir()) {
					continue;
				}
				int id = mats.idOf(state);
				if (id == 0 || id > Character.MAX_VALUE) {
					continue;
				}
				if (!treeBlock) {
					// R152: the vegetal step's plants (grass, ferns, flowers, mushrooms, berry bushes, cane) over the
					// ground - drawn at level 0 only (apply), as over the real chunks; ground blocks a patch changed stay
					if (mats.classOf(id) != MaterialRegistry.CLASS_PLANT || y + minY <= c.ground(k & 255)) {
						continue;
					}
					plantsKept.increment();
					plantList.add((long) (col | y << 12) << 16 | id);
					lo = Math.min(lo, y);
					hi = Math.max(hi, y);
					continue;
				}
				int at = pos.size();
				pos.add(col | y << 12);
				mat.add((char) id);
				lo = Math.min(lo, y);
				hi = Math.max(hi, y);
				int prev = topIndex.get(col);
				if (prev < 0 || (pos.getInt(prev) >>> 12) < y) {
					topIndex.put(col, at);
				}
			}
		}
		self.ctxPos = cpos.toIntArray();
		self.ctxState = cstate.toIntArray();
		ordered.increment();
		orderedNanos.add(System.nanoTime() - t0);
		groundColumns.add(world.groundColumns);
		groundNanos.add(world.groundNanos);
		ruleBlocks.add(world.ruleBlocks);
		ruleNanos.add(world.ruleNanos);
		if (pos.isEmpty() && plantList.isEmpty()) {
			chunkNanos.add(System.nanoTime() - t0);
			chunksBuilt.increment();
			return Trees.EMPTY;
		}
		if (!seed.hasCeiling) {
			BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
			for (var te : topIndex.int2IntEntrySet()) {
				int at = te.getIntValue();
				int id = mat.getChar(at);
				if ((mats.flagsOf(id) & MaterialRegistry.FLAG_LEAVES) == 0) {
					continue;
				}
				int col = te.getIntKey();
				int wx = x0 - REACH + (col & 63), wz = z0 - REACH + (col >> 6), wy = minY + (pos.getInt(at) >>> 12);
				if (sampler.biome(wx, wy + 1, wz).value().coldEnoughToSnow(p.set(wx, wy + 1, wz), sea)) {
					mat.set(at, (char) mats.snowyOf(id));
				}
			}
		}
		int plantStart = pos.size();
		if (!plantList.isEmpty()) {
			long[] pl = plantList.toLongArray();
			java.util.Arrays.sort(pl);
			for (long v : pl) {
				pos.add((int) (v >>> 16));
				mat.add((char) (v & 0xFFFF));
			}
		}
		Trees t = new Trees(pos.toIntArray(), mat.toCharArray(), lo, hi, plantStart);
		chunksBuilt.increment();
		blocksKept.add(t.pos.length);
		chunkNanos.add(System.nanoTime() - t0);
		return t;
	}

	/**
	 * the features the game runs for chunk (cx, cz) into world (biome-filtered like the game, each with its own seed); how
	 * many ran
	 */
	private int runFeatures(StampWorld world, int cx, int cz, boolean forTrees) {
		int x0 = cx << 4, z0 = cz << 4, minY = level.getMinY();
		// the features the game runs for this chunk: those of the biomes in its 3x3 (at the surface, on the terrain's 4-block
		// cells), in step and index order, each with its own seed
		java.util.Set<Holder<net.minecraft.world.level.biome.Biome>> biomes = new java.util.HashSet<>();
		var sampler = seed.sampler();
		int sea = seed.seaLevel;
		for (int z = z0 - REACH; z <= z0 + 15 + REACH; z += 4) {
			for (int x = x0 - REACH; x <= x0 + 15 + REACH; x += 4) {
				int g = world.lattice(x, z);
				biomes.add(sampler.biome(x, Math.max(g == Integer.MIN_VALUE ? sea : g + 1, sea - 1), z));
				if (subsurfaceBiomes && g != Integer.MIN_VALUE && ((x | z) & 7) == 0) {
					// R152: and the biomes just under the ground (the game runs the features of every biome in the chunks'
					// sections): a cave biome reaching up to the surface puts its moss, vines and dripleaf on it -
					// Terralith's birch forest had 2292 columns of moss the LOD did not
					biomes.add(sampler.biome(x, g - 8, z));
					biomes.add(sampler.biome(x, g - 20, z));
				}
			}
		}
		WorldgenRandom random = new WorldgenRandom(new XoroshiroRandomSource(0L));
		long decorationSeed = random.setDecorationSeed(levelSeed, x0, z0);
		BlockPos origin = new BlockPos(x0, minY, z0);
		StampWorld.Region region = world.region(cx, cz);
		StampWorld.PLACING.set(true);
		int run = 0;
		java.util.BitSet present = presentIn(biomes);
		try {
			for (int k = present.nextSetBit(0); k >= 0; k = present.nextSetBit(k + 1)) {
				if (forTrees && allRecolour[k]) {
					continue;
				}
				PlacedFeature f = allFeatures[k];
				run++;
				random.setFeatureSeed(decorationSeed, allIndex[k], allStep[k]);
				world.piece = k;
				long tf = System.nanoTime();
				int rb = world.ruleBlocks;
				try {
					f.placeWithBiomeCheck(region, gen, random, origin);
				} catch (RuntimeException ex) {
					failures.increment();
					if (reported.add(allNames[k] + ":" + ex.getClass().getName())) {
						ExtremeHorizons.LOG.warn("LOD trees: {} failed in a predicted chunk (shown once; the rest is drawn)", allNames[k], ex);
					}
				}
				featureNanos.addAndGet(k, System.nanoTime() - tf);
				featureRules.addAndGet(k, world.ruleBlocks - rb);
				featureRuns.incrementAndGet(k);
			}
		} finally {
			StampWorld.PLACING.set(false);
		}
		return run;
	}

	/**
	 * R152 (RuleGround): chunk (cx, cz) decorated alone - the surface rules' ground, the surface features of every step and
	 * the trees - and per column its top block (state id), the block under it and 1 where water covers it (-1: no ground):
	 * the biome's ground as the world will have it, not the rules' alone (Terralith lays grass over its ashen savanna's
	 * gravel in RAW_GENERATION)
	 */
	public int[] sampleTops(int cx, int cz) {
		int x0 = cx << 4, z0 = cz << 4, minY = level.getMinY();
		BoundingBox writable = new BoundingBox(x0 - REACH, minY, z0 - REACH, x0 + 15 + REACH, level.getMaxY(), z0 + 15 + REACH);
		StampWorld world = new StampWorld(level, seed, gen, body, fluid, writable, true, true);
		world.rules = dev.extremehorizons.gen.SurfaceRuleSampler.forThread(level, seed);
		world.piece = 0;
		runFeatures(world, cx, cz, false);
		MaterialRegistry mats = MaterialRegistry.get();
		int[] out = new int[256 * 3];
		StampWorld.Chunk c = world.chunk(cx, cz);
		BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
		int sea = seed.seaLevel;
		for (int col = 0; col < 256; col++) {
			int x = x0 + (col & 15), z = z0 + (col >> 4);
			int g = c.ground(col);
			if (g < minY) {
				out[col * 3] = -1;
				continue;
			}
			int top = g;
			for (int y = g + 24; y > g; y--) {
				BlockState st = c.getBlockState(p.set(x, y, z));
				if (!st.isAir() && st.getFluidState().isEmpty() && st.blocksMotion() && !st.is(net.minecraft.tags.BlockTags.LOGS)
					&& !st.is(net.minecraft.tags.BlockTags.LEAVES) && mats.classOf(mats.idOf(st)) != MaterialRegistry.CLASS_PLANT) {
					top = y;
					break;
				}
			}
			out[col * 3] = Block.getId(c.getBlockState(p.set(x, top, z)));
			out[col * 3 + 1] = Block.getId(c.getBlockState(p.set(x, top - 1, z)));
			out[col * 3 + 2] = world.hasFluid && top < sea - 1 ? 1 : 0;
		}
		return out;
	}

	// ------------------------------------------------------------------ into a node

	/**
	 * the trees reaching into the node, into its voxels (levels with voxels of 1-2 blocks; coarser ones keep the hashed
	 * trees). topVoxel: each padded column's terrain top (world voxel row); biome: each column's biome index. True when
	 * anything was written.
	 */
	public boolean apply(NodeVolume vol, int[] topVoxel, int[] biome) {
		int lvl = vol.level;
		if (!active() || lvl > MAX_LEVEL) {
			return false;
		}
		long t0 = System.nanoTime();
		final int s = 1 << lvl, P = NodeVolume.P, plane = NodeVolume.PLANE, h = vol.heightVoxels, span = Levels.sectionBlocks(lvl);
		final int x0 = vol.nodeX << Levels.sectionBlockShift(lvl), z0 = vol.nodeZ << Levels.sectionBlockShift(lvl);
		// the padded columns, in blocks
		final int bx0 = x0 - s, bz0 = z0 - s, bx1 = x0 + span + s - 1, bz1 = z0 + span + s - 1;
		final int nvy = vol.worldVoxelBottom();
		final int minY = level.getMinY();
		int[] data = vol.data;
		MaterialRegistry mats = MaterialRegistry.get();
		int lo = Integer.MAX_VALUE, hi = Integer.MIN_VALUE;
		// coarser voxels: blocks counted per voxel, the highest block's material wins (what is seen from above)
		Int2IntOpenHashMap count = lvl == 0 ? null : new Int2IntOpenHashMap();
		Int2IntOpenHashMap top = lvl == 0 ? null : new Int2IntOpenHashMap();
		// the chunks in the order they were decided (ordered: a later trunk or crown was placed over the earlier ones)
		prepare((bx0 - REACH) >> 4, (bz0 - REACH) >> 4, (bx1 + REACH) >> 4, (bz1 + REACH) >> 4);
		List<long[]> list = new ArrayList<>();
		for (int cz = (bz0 - REACH) >> 4; cz <= (bz1 + REACH) >> 4; cz++) {
			for (int cx = (bx0 - REACH) >> 4; cx <= (bx1 + REACH) >> 4; cx++) {
				trees(cx, cz);
				Entry en = entries.get(net.minecraft.world.level.ChunkPos.pack(cx, cz));
				list.add(new long[] {en == null ? 0 : en.seq, cx, cz});
			}
		}
		list.sort(java.util.Comparator.comparingLong(a -> a[0]));
		for (long[] li : list) {
			{
				int cx = (int) li[1], cz = (int) li[2];
				Trees t = trees(cx, cz);
				if (t.pos.length == 0) {
					continue;
				}
				int ox = (cx << 4) - REACH, oz = (cz << 4) - REACH;
				int[] pos = t.pos;
				char[] mat = t.mat;
				// (coarser levels: no plants - the vegetal step's are the last ones)
				int end = lvl == 0 ? pos.length : t.plantStart;
				for (int k = 0; k < end; k++) {
					int v = pos[k];
					int wx = ox + (v & 63), wz = oz + (v >> 6 & 63);
					if (wx < bx0 || wx > bx1 || wz < bz0 || wz > bz1) {
						continue;
					}
					int wy = minY + (v >>> 12);
					int i = Math.floorDiv(wx - bx0, s), j = Math.floorDiv(wz - bz0, s);
					int py = Math.floorDiv(wy, s) - nvy;
					if (py < 0 || py >= h) {
						continue;
					}
					int c = j * P + i;
					if (lvl == 0) {
						int id = mat[k];
						int idx = c + py * plane;
						int cur = Voxel.material(data[idx]);
						byte cls = mats.classOf(id);
						if (cls == MaterialRegistry.CLASS_PLANT && cur != 0) {
							continue; // a vine or a carpet never takes a solid block's place
						}
						if (k >= t.plantStart && (py == 0 || Voxel.material(data[idx - plane]) == 0)) {
							continue; // a plant only where the LOD's ground (or the plant's lower half) holds it
						}
						// D: a plant (vine, cocoa, fern, flower) is drawn with its own light - the light of the air it
						// takes the place of (plants only ever go into air here). With 0 every vine of a jungle tree and
						// every flower of a meadow was drawn black, and so were the leaf / grass faces behind them
						data[idx] = cls == MaterialRegistry.CLASS_PLANT ? (mats.voxel(id, biome[c], 0) & Voxel.SURFACE_MASK) | (data[idx] & Voxel.LIGHT_MASK)
							: mats.voxel(id, biome[c], 0);
						lo = Math.min(lo, py);
						hi = Math.max(hi, py);
					} else {
						int id = mat[k];
						if (mats.classOf(id) == MaterialRegistry.CLASS_PLANT) {
							continue; // no plants in voxels of 2+ blocks
						}
						int key = c | py << 11;
						count.addTo(key, 1);
						int prev = top.get(key);
						// the highest block's material: wy kept in the high bits
						int packed = (wy - minY) << 16 | id;
						if (!top.containsKey(key) || (prev >>> 16) < (wy - minY)) {
							top.put(key, packed);
						}
					}
				}
			}
		}
		if (lvl > 0) {
			// R147: a voxel is a tree's when at least half its blocks are - the rule the real chunks are reduced by
			// (RealOverlay), so a node changes no density when its real chunks arrive (before: 2 of 8 blocks at level 1)
			int need = Math.max(2, (s * s * s + 1) / 2);
			for (var e : count.int2IntEntrySet()) {
				if (e.getIntValue() < need) {
					continue; // a voxel a leaf's corner reaches into stays as it was
				}
				int key = e.getIntKey();
				int c = key & 2047, py = key >>> 11;
				if (py + nvy < topVoxel[c]) {
					continue; // inside the coarse terrain
				}
				int id = top.get(key) & 0xFFFF;
				data[c + py * plane] = mats.voxel(id, biome[c], 0);
				lo = Math.min(lo, py);
				hi = Math.max(hi, py);
			}
		}
		nodes.increment();
		applyNanos.add(System.nanoTime() - t0);
		if (lo > hi) {
			return false;
		}
		for (int k = 0; k < vol.sections; k++) {
			int r0 = 1 + k * Levels.SECTION, r1 = r0 + Levels.SECTION - 1;
			if (r1 >= lo - 1 && r0 <= hi + 1) {
				vol.sectionState[k] = 0;
			}
		}
		return true;
	}

	// ------------------------------------------------------------------ harness

	/** the chunk's tree blocks as world positions and materials (harness treecmp): x, y, z, material per entry */
	public int[] blocksOf(int cx, int cz) {
		Trees t = trees(cx, cz);
		int[] out = new int[t.pos.length * 4];
		int ox = (cx << 4) - REACH, oz = (cz << 4) - REACH, minY = level.getMinY();
		for (int k = 0; k < t.pos.length; k++) {
			int v = t.pos[k];
			out[k * 4] = ox + (v & 63);
			out[k * 4 + 1] = minY + (v >>> 12);
			out[k * 4 + 2] = oz + (v >> 6 & 63);
			out[k * 4 + 3] = t.mat[k];
		}
		return out;
	}

	/** harness (R152 treecmp): the ground the trees are placed on at (x, z): its height and top block */
	public String debugGround(int x, int z) {
		StampWorld world = new StampWorld(level, seed, gen, body, fluid, new BoundingBox(x, level.getMinY(), z, x, level.getMaxY(), z), true, false);
		world.rules = surfaceRules ? dev.extremehorizons.gen.SurfaceRuleSampler.forThread(level, seed) : null;
		int g = world.ground(x, z);
		BlockState top = world.chunk(x >> 4, z >> 4).getBlockState(new BlockPos(x, g, z));
		return g + " " + net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(top.getBlock()).getPath();
	}

	/**
	 * harness (R152 featcmp): column (x, z) as the chunk's own decoration found it - the ground, the context of the chunks
	 * decided before it within 2 - its ground and top block, the heightmaps there and the blocks at y - 1 and y
	 */
	public String debugColumn(int x, int y, int z) {
		int cx = x >> 4, cz = z >> 4;
		Entry self = entries.get(net.minecraft.world.level.ChunkPos.pack(cx, cz));
		long seq = self == null || self.trees == null ? Long.MAX_VALUE : self.seq;
		int minY = level.getMinY();
		BoundingBox writable = new BoundingBox((cx << 4) - REACH, minY, (cz << 4) - REACH, (cx << 4) + 15 + REACH, level.getMaxY(), (cz << 4) + 15 + REACH);
		StampWorld world = new StampWorld(level, seed, gen, body, fluid, writable, true, true);
		world.rules = surfaceRules ? dev.extremehorizons.gen.SurfaceRuleSampler.forThread(level, seed) : null;
		int ctxChunks = insertContext(world, cx, cz);
		BlockPos.MutableBlockPos fp = new BlockPos.MutableBlockPos();
		StampWorld.Chunk c = world.chunk(cx, cz);
		int g = world.ground(x, z);
		java.util.function.Function<BlockState, String> nm = s -> net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath();
		return String.format(Locale.ROOT, " | lod: ground %d %s, ws %d wswg %d mb %d of %d, at y-1 %s, y %s (%d earlier chunks)", g, nm.apply(c.getBlockState(fp.set(x, g, z))),
			c.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, x, z) + 1,
			c.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE_WG, x, z) + 1,
			c.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, x, z) + 1,
			c.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.OCEAN_FLOOR, x, z) + 1, nm.apply(c.getBlockState(fp.set(x, y - 1, z))),
			nm.apply(c.getBlockState(fp.set(x, y, z))), ctxChunks);
	}

	/** the writes of the chunks decided before (cx, cz) within 2 into world, oldest first; how many chunks */
	private int insertContext(StampWorld world, int cx, int cz) {
		Entry self = entries.get(net.minecraft.world.level.ChunkPos.pack(cx, cz));
		long seq = self == null || self.trees == null ? Long.MAX_VALUE : self.seq;
		int minY = level.getMinY();
		BoundingBox writable = world.writable;
		world.piece = -1;
		BlockPos.MutableBlockPos fp = new BlockPos.MutableBlockPos();
		List<long[]> list = new ArrayList<>();
		for (int dz = -2; dz <= 2; dz++) {
			for (int dx = -2; dx <= 2; dx++) {
				if ((dx | dz) == 0) {
					continue;
				}
				Entry n = entries.get(net.minecraft.world.level.ChunkPos.pack(cx + dx, cz + dz));
				if (n != null && n.trees != null && n.seq < seq && n.ctxPos != null) {
					list.add(new long[] {n.seq, cx + dx, cz + dz});
				}
			}
		}
		list.sort(java.util.Comparator.comparingLong(a -> a[0]));
		for (long[] li : list) {
			Entry n = entries.get(net.minecraft.world.level.ChunkPos.pack((int) li[1], (int) li[2]));
			int[] cp = n == null ? null : n.ctxPos, cs = n == null ? null : n.ctxState;
			if (cp == null || cs == null) {
				continue;
			}
			int ox = ((int) li[1] << 4) - REACH, oz = ((int) li[2] << 4) - REACH;
			for (int k = 0; k < cp.length; k++) {
				int v = cp[k];
				int wx = ox + (v & 63), wz = oz + (v >> 6 & 63);
				if (wx < writable.minX() || wx > writable.maxX() || wz < writable.minZ() || wz > writable.maxZ()) {
					continue;
				}
				fp.set(wx, minY + (v >>> 12), wz);
				world.chunk(wx >> 4, wz >> 4).setBlockState(fp, Block.stateById(cs[k]), 0);
			}
		}
		return list.size();
	}

	/**
	 * harness (R152 featdebug): the placed features whose name contains {@code name}, run for chunk (cx, cz) alone, modifier
	 * by modifier: how many positions are left after each (the feature itself is not placed), and the biome set the chunk
	 * runs features of
	 */
	public String debugFeature(String name, int cx, int cz, boolean withContext) {
		int x0 = cx << 4, z0 = cz << 4, minY = level.getMinY();
		BoundingBox writable = new BoundingBox(x0 - REACH, minY, z0 - REACH, x0 + 15 + REACH, level.getMaxY(), z0 + 15 + REACH);
		StampWorld world = new StampWorld(level, seed, gen, body, fluid, writable, true, true);
		world.rules = surfaceRules ? dev.extremehorizons.gen.SurfaceRuleSampler.forThread(level, seed) : null;
		StringBuilder sb = new StringBuilder("featdebug " + name + " chunk " + cx + " " + cz + (withContext ? " over the chunks decided before it" : " alone") + ":");
		if (withContext) {
			// the area decided as the layer does (the chunk too: its own writes are left out), the earlier ones' writes in
			keepContext = true;
			try {
				forget();
				prepare(cx - 3, cz - 3, cx + 3, cz + 3);
				sb.append(" (").append(insertContext(world, cx, cz)).append(" earlier chunks)");
			} finally {
				keepContext = false;
			}
		}
		java.util.Set<Holder<net.minecraft.world.level.biome.Biome>> biomes = new java.util.LinkedHashSet<>();
		var sampler = seed.sampler();
		int sea = seed.seaLevel;
		for (int z = z0 - REACH; z <= z0 + 15 + REACH; z += 4) {
			for (int x = x0 - REACH; x <= x0 + 15 + REACH; x += 4) {
				int g = world.lattice(x, z);
				biomes.add(sampler.biome(x, Math.max(g == Integer.MIN_VALUE ? sea : g + 1, sea - 1), z));
			}
		}
		sb.append(" biomes");
		for (var b : biomes) {
			sb.append(' ').append(b.unwrapKey().map(k -> k.identifier().getPath()).orElse("?"));
		}
		StampWorld.Region region = world.region(cx, cz);
		WorldgenRandom random = new WorldgenRandom(new XoroshiroRandomSource(0L));
		long decorationSeed = random.setDecorationSeed(levelSeed, x0, z0);
		boolean ranEarlier = false;
		for (int k = 0; k < allFeatures.length; k++) {
			if (!allNames[k].contains(name)) {
				if (withContext && !ranEarlier) {
					// (ctx: the chunk's own earlier features too, as the layer runs them - up to the first one asked about)
					if (presentIn(biomes).get(k)) {
						random.setFeatureSeed(decorationSeed, allIndex[k], allStep[k]);
						StampWorld.PLACING.set(true);
						int before = world.written;
						try {
							allFeatures[k].placeWithBiomeCheck(region, gen, random, new BlockPos(x0, minY, z0));
						} catch (RuntimeException ex) {
							sb.append("\n  (").append(allNames[k]).append(" threw ").append(ex).append(')');
						} finally {
							StampWorld.PLACING.set(false);
						}
						if (world.written > before) {
							sb.append("\n  earlier ").append(allNames[k]).append(" wrote ").append(world.written - before);
						}
					}
				}
				continue;
			}
			ranEarlier = true;
			PlacedFeature f = allFeatures[k];
			boolean present = presentIn(biomes).get(k);
			sb.append("\n  ").append(allNames[k]).append(" step ").append(allStep[k]).append(present ? " (in the biomes)" : " (NOT in the biomes)").append(':');
			random.setFeatureSeed(decorationSeed, allIndex[k], allStep[k]);
			var context = new net.minecraft.world.level.levelgen.placement.PlacementContext(region, gen, java.util.Optional.of(f));
			List<BlockPos> ps = List.of(new BlockPos(x0, minY, z0));
			for (var m : f.placement()) {
				List<BlockPos> next = new ArrayList<>();
				for (BlockPos p : ps) {
					m.getPositions(context, random, p).forEach(q -> next.add(q.immutable()));
				}
				String mn = m.getClass().getSimpleName().replace("Placement", "").replace("Filter", "F");
				if (next.isEmpty() && !ps.isEmpty()) {
					// everything left was dropped here: what the first one saw
					BlockPos q = ps.get(0);
					sb.append(" [dropped at ").append(q.toShortString()).append(": biome ")
						.append(region.getBiome(q).unwrapKey().map(kk -> kk.identifier().getPath()).orElse("?")).append(", below ")
						.append(net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(region.getBlockState(q.below()).getBlock()).getPath()).append(", at ")
						.append(net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(region.getBlockState(q).getBlock()).getPath()).append(']');
				}
				ps = next;
				sb.append(' ').append(mn).append('=').append(ps.size());
				if (ps.size() <= 3 && !ps.isEmpty()) {
					sb.append(ps.stream().map(q -> q.getX() + "," + q.getY() + "," + q.getZ()).toList());
				}
			}
			if (!ps.isEmpty()) {
				BlockPos q = ps.get(0);
				sb.append(" | biome at ").append(q.toShortString()).append(' ').append(region.getBiome(q).unwrapKey().map(kk -> kk.identifier().getPath()).orElse("?"));
				// the first positions placed, traced (every configured feature that ran inside, and how it ended)
				StampWorld.PLACING.set(true);
				try {
					for (int i = 0; i < Math.min(3, ps.size()); i++) {
						dev.extremehorizons.harness.FeatureRecord.traceStart();
						boolean ok;
						try {
							ok = f.feature().value().place(region, gen, random, ps.get(i));
						} catch (RuntimeException ex) {
							ok = false;
							sb.append(" (threw ").append(ex).append(')');
						}
						sb.append("\n    place ").append(ps.get(i).toShortString()).append(ok ? " ok:" : " FAILED:").append(dev.extremehorizons.harness.FeatureRecord.traceStop());
						if (!ok) {
							// what stood around it: each column's ground against the spot's y, and the first block that is
							// not air from the spot up 40 blocks (radius 2)
							BlockPos o = ps.get(i);
							sb.append("\n      around (ground-y / first solid above):");
							for (int dz = -2; dz <= 2; dz++) {
								sb.append(' ');
								for (int dx = -2; dx <= 2; dx++) {
									int gx = o.getX() + dx, gz = o.getZ() + dz;
									int gg = world.ground(gx, gz);
									int firstY = Integer.MIN_VALUE;
									String firstB = "-";
									for (int y = o.getY(); y < o.getY() + 41; y++) {
										BlockState st = region.getBlockState(new BlockPos(gx, y, gz));
										if (!st.isAir() && !st.is(net.minecraft.tags.BlockTags.REPLACEABLE_BY_TREES)) {
											firstY = y - o.getY();
											firstB = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
											break;
										}
									}
									sb.append(gg - o.getY()).append('/').append(firstY == Integer.MIN_VALUE ? "." : firstY + firstB).append(dx < 2 ? "," : "");
								}
							}
						}
					}
				} finally {
					StampWorld.PLACING.set(false);
				}
			}
		}
		return sb.toString();
	}

	/** harness (R152 treecmp): the predicted ground of an area, per column (z-major): height << 32 | top block state id */
	public long[] groundArea(int x0, int z0, int w, int d) {
		StampWorld world = new StampWorld(level, seed, gen, body, fluid, new BoundingBox(x0, level.getMinY(), z0, x0 + w - 1, level.getMaxY(), z0 + d - 1), true,
			false);
		world.rules = surfaceRules ? dev.extremehorizons.gen.SurfaceRuleSampler.forThread(level, seed) : null;
		long[] out = new long[w * d];
		BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
		for (int z = 0; z < d; z++) {
			for (int x = 0; x < w; x++) {
				int g = world.ground(x0 + x, z0 + z);
				BlockState top = g < level.getMinY() ? net.minecraft.world.level.block.Blocks.AIR.defaultBlockState()
					: world.chunk((x0 + x) >> 4, (z0 + z) >> 4).getBlockState(p.set(x0 + x, g, z0 + z));
				out[z * w + x] = (long) g << 32 | (Block.getId(top) & 0xFFFFFFFFL);
			}
		}
		return out;
	}

	/** harness: everything made again when next asked for */
	public void forget() {
		entries.clear();
		bytes.set(0);
	}

	public String stats() {
		long n = chunksBuilt.sum();
		return String.format(Locale.ROOT,
			"trees: %d features, %d chunks made (%.2f ms each, ground %.2f ms of it, %.0f columns), %.0f blocks each, %d failures, %d kept (%.1f MiB, %d evicted); nodes %d (%.2f ms each)",
			index.length, n, n == 0 ? 0 : chunkNanos.sum() / 1e6 / n, n == 0 ? 0 : groundNanos.sum() / 1e6 / n, n == 0 ? 0 : (double) groundColumns.sum() / n,
			n == 0 ? 0 : (double) blocksKept.sum() / n, failures.sum(), entries.size(), bytes.get() / 1048576.0, evicted.sum(), nodes.sum(),
			nodes.sum() == 0 ? 0 : applyNanos.sum() / 1e6 / nodes.sum())
			+ String.format(Locale.ROOT, " | mode %d: ordered %d chunks (%.2f ms each, %.0f features run, %.0f context blocks), %d decided first as earlier neighbours, %d contexts dropped",
				mode, ordered.sum(), ordered.sum() == 0 ? 0 : orderedNanos.sum() / 1e6 / ordered.sum(),
				ordered.sum() == 0 ? 0 : (double) featuresRun.sum() / ordered.sum(), ordered.sum() == 0 ? 0 : (double) contextBlocks.sum() / ordered.sum(),
				chainDecided.sum(), contextDropped.sum())
			+ String.format(Locale.ROOT, " | surface rules %s: %.0f blocks a chunk (%.2f ms) | plants %s: %.0f a chunk", surfaceRules && !dev.extremehorizons.gen.SurfaceRuleSampler.broken() ? "on" : "off",
				n == 0 ? 0 : (double) ruleBlocks.sum() / n, n == 0 ? 0 : ruleNanos.sum() / 1e6 / n, plants ? "on" : "off", n == 0 ? 0 : (double) plantsKept.sum() / n)
			+ costliest(n);
	}

	/** the features that cost the most, ms a chunk made (rule runs a chunk, share of chunks they ran in) */
	private String costliest(long chunks) {
		if (chunks == 0 || featureNanos == null) {
			return "";
		}
		Integer[] order = new Integer[allNames.length];
		for (int i = 0; i < order.length; i++) {
			order[i] = i;
		}
		java.util.Arrays.sort(order, (a, b) -> Long.compare(featureNanos.get(b), featureNanos.get(a)));
		StringBuilder sb = new StringBuilder(" | costliest:");
		for (int i = 0; i < Math.min(12, order.length); i++) {
			int k = order[i];
			if (featureNanos.get(k) == 0) {
				break;
			}
			sb.append(String.format(Locale.ROOT, " %s %.2f ms (%.0f rules, %.0f%%)", allNames[k], featureNanos.get(k) / 1e6 / chunks, (double) featureRules.get(k) / chunks,
				100.0 * featureRuns.get(k) / chunks));
		}
		return sb.toString();
	}
}
