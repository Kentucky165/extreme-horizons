package dev.extremehorizons.gen;

import dev.extremehorizons.ExtremeHorizons;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import org.jspecify.annotations.Nullable;

/**
 * Everything seed generation needs from one dimension of the integrated server, captured once. Workers get their
 * own {@link ColumnSampler} (private caches) through {@link #sampler()}.
 */
public final class SeedContext {
	final RandomState randomState;
	final NoiseRouter router;
	final BiomeSource biomeSource;
	final NoiseGeneratorSettings settings;
	final DensityFunction terrain;
	public final int minY;
	public final int maxY;
	public final int seaLevel;
	public final long seed;
	public final boolean hasCeiling;
	public final String dimension;
	/** top of the noise generator's range (the Nether generates nothing above its roof) */
	public final int searchTop;
	/** material ids of the dimension's default block and fluid (0 = no fluid, e.g. the End) */
	public final int bodyMaterial;
	public final int fluidMaterial;
	/**
	 * no roof and no fluid (the End): terrain is floating islands, so a column is filled from the island's underside
	 * to its top instead of down to the world floor
	 */
	public final boolean floatingIslands;
	/** harness: the step of the search for an island's underside (see ColumnSampler.bottom) */
	public static volatile int islandBottomStep = 4;
	/** harness A/B (R89): islands searched from the preliminary estimate as before (0 in the End: from y 16) */
	public static volatile boolean debugOldIslandSearch;
	/** harness A/B (R124): NaN density taken as rock by the searches, as before */
	public static volatile boolean debugNanSolid;
	private volatile int islandCeil = Integer.MIN_VALUE;

	/**
	 * Floating islands: a height no island reaches, from which a column's top is searched downwards - the highest rock
	 * over a wide sample of columns (each searched from the top of the world), a step added. The End has no
	 * preliminary surface (0): the search started at y 16 and only climbed, so a column was found only where its rock
	 * reached down to y 16 - the outer part of every island, where the underside rises, was missing and what was left
	 * ended in a wall as tall as the island is thick (R89: islands cut off like slices of cake)
	 */
	/** the islands' ceiling once a search has worked it out, else MIN_VALUE */
	public int islandCeilIfKnown() {
		return islandCeil;
	}

	int islandCeil(ColumnSampler s) {
		int c = islandCeil;
		if (c != Integer.MIN_VALUE) {
			return c;
		}
		synchronized (this) {
			if (islandCeil != Integer.MIN_VALUE) {
				return islandCeil;
			}
			long t0 = System.nanoTime();
			int top = minY - 1;
			final int n = 40, spacing = 211; // 1600 columns over +-4200 blocks
			for (int j = 0; j < n && top < searchTop - 9; j++) {
				for (int i = 0; i < n; i++) {
					int x = (i - n / 2) * spacing + 37, z = (j - n / 2) * spacing + 91;
					for (int y = searchTop - 1; y > top; y -= 8) {
						if (s.density(x, y, z) > 0) {
							top = y;
							break;
						}
					}
				}
			}
			// (nothing found: an empty dimension - searched from the top of the world)
			c = top < minY ? searchTop - 1 : Math.min(searchTop - 1, top + 8);
			islandCeil = c;
			ExtremeHorizons.LOG.info("seed sampler for {}: islands reach y {} at most ({} columns looked at, {} ms): surfaces are searched from there", dimension, c,
				n * n, (System.nanoTime() - t0) / 1_000_000);
			return c;
		}
	}

	private final ThreadLocal<ColumnSampler> samplers;
	/** set by the LOD manager: told about biomes whose palette is still a guess */
	public volatile dev.extremehorizons.gen.exact.@Nullable BiomeLearning learning;

	/** R152: the level (the surface rules' sampler needs its registries and generator) */
	public final ServerLevel level;
	private volatile @Nullable RuleCache ruleCache;

	/** R152: the surface rules' top blocks per column, shared by the trees' stamp worlds (made when first asked for) */
	public RuleCache ruleCache() {
		RuleCache c = ruleCache;
		if (c == null) {
			synchronized (this) {
				c = ruleCache;
				if (c == null) {
					c = ruleCache = new RuleCache();
				}
			}
		}
		return c;
	}

	private SeedContext(ServerLevel level, NoiseBasedChunkGenerator gen) {
		this.level = level;
		this.randomState = level.getChunkSource().randomState();
		this.router = randomState.router();
		this.biomeSource = gen.getBiomeSource();
		this.settings = gen.generatorSettings().value();
		this.minY = level.getMinY();
		this.maxY = level.getMaxY() + 1;
		this.seaLevel = gen.getSeaLevel();
		this.seed = level.getSeed();
		this.hasCeiling = level.dimensionType().hasCeiling();
		this.dimension = level.dimension().identifier().toString();
		this.terrain = terrainSide(router.finalDensity());
		var noise = settings.noiseSettings();
		this.searchTop = Math.min(maxY, noise.minY() + noise.height());
		dev.extremehorizons.data.MaterialRegistry mats = dev.extremehorizons.data.MaterialRegistry.get();
		this.bodyMaterial = mats.idOf(settings.defaultBlock());
		this.fluidMaterial = settings.defaultFluid().isAir() ? 0 : mats.idOf(settings.defaultFluid());
		this.floatingIslands = !hasCeiling && fluidMaterial == 0;
		this.samplers = ThreadLocal.withInitial(() -> {
			long t0 = System.nanoTime();
			ColumnSampler cs = new ColumnSampler(this);
			long ns = System.nanoTime() - t0;
			samplerNanos.add(ns);
			samplersMade.increment();
			allSamplers.add(cs);
			return cs;
		});
	}

	/** null when the dimension is not a vanilla-style noise world (flat, debug, custom generators) */
	public static @Nullable SeedContext create(ServerLevel level) {
		ChunkGenerator g = level.getChunkSource().getGenerator();
		if (!(g instanceof NoiseBasedChunkGenerator noise)) {
			ExtremeHorizons.LOG.info("seed generation off for {}: generator {}", level.dimension().identifier(), g.getClass().getSimpleName());
			return null;
		}
		try {
			SeedContext c = new SeedContext(level, noise);
			ExtremeHorizons.LOG.info("seed generation ready for {} (y {}..{}, sea {}, ceiling {})", c.dimension, c.minY, c.maxY, c.seaLevel, c.hasCeiling);
			return c;
		} catch (RuntimeException e) {
			ExtremeHorizons.LOG.warn("seed generation unavailable for {}", level.dimension().identifier(), e);
			return null;
		}
	}

	/** benchmark switch: cell blending for fine levels (on in normal use) */
	public static volatile boolean blendEnabled = true;

	/** harness (autoslots, R152): slots of the per-column caches of y-free density subtrees */
	public static void setAutoSlots(int n) {
		DensityWrap.setAutoSlots(n);
	}
	private volatile boolean autoLogged;
	/** harness: samplers made (one per thread that samples) and the time making them took */
	public final java.util.concurrent.atomic.LongAdder samplerNanos = new java.util.concurrent.atomic.LongAdder(), samplersMade = new java.util.concurrent.atomic.LongAdder();

	/** harness A/B: the trees rebuilt from lean functions (samplers made afterwards) */
	public static void leanNodes(boolean on) {
		DensityWrap.leanOn = on;
	}

	/** harness A/B: noise through FastNoise (samplers made afterwards) */
	public static void fastNoise(boolean on) {
		DensityWrap.fastNoiseOn = on;
	}

	/** harness A/B: flat caches per quart column, like the game's (samplers made afterwards) */
	public static void quartFlat(boolean on) {
		DensityWrap.quartFlat = on;
	}

	/** harness A/B: per-column caches for y-free subtrees (samplers made afterwards) */
	public static void autoColumns(boolean on) {
		DensityWrap.autoColumns = on;
	}

	public ColumnSampler sampler() {
		return samplers.get();
	}

	/** harness A/B (night 2): the End's island function through DensityWrap.FastEndIslands (samplers made afterwards) */
	public static void fastEnd(boolean on) {
		DensityWrap.fastEndOn = on;
	}

	/** night 2: the per-position node classes of this dimension's samplers (shared by every thread's) */
	final Specializer specializer = new Specializer();

	/** harness A/B (night 2): density trees with a class per position (Specializer; samplers made afterwards) */
	public static void specialize(boolean on) {
		Specializer.on = on;
	}

	/** harness A/B (night 2): splines through DensityWrap.SplineNode (samplers made afterwards) */
	public static void splinePort(boolean on) {
		DensityWrap.splinePortOn = on;
	}

	/** harness: per-position classes made for this dimension */
	public int specializedClasses() {
		return specializer.made;
	}

	/** harness A/B (night 2): sign-only density probes (samplers made afterwards) */
	public static volatile boolean signShortcutOn = true;
	volatile boolean signLogged;

	/** harness (night 2): signstat counters - probes, air, decided by s, by min(s, t), misses of each, ns in s, t, n, n over its max */
	public static volatile boolean debugSignStat;
	public static final java.util.concurrent.atomic.LongAdder[] SIGN = new java.util.concurrent.atomic.LongAdder[10];
	static {
		for (int i = 0; i < SIGN.length; i++) {
			SIGN[i] = new java.util.concurrent.atomic.LongAdder();
		}
	}
	public static volatile String signShape;

	/** harness A/B (night 2): the surface search probes the climb's last solid height again */
	public static volatile boolean debugNoClimbSkip;

	/** harness A/B (night 2): one noise memo per noise for a sampler's trees (samplers made afterwards) */
	public static void noiseMemo(boolean on) {
		DensityWrap.noiseMemoOn = on;
	}

	/** harness A/B (night 2): noise memos pause where they answer nothing */
	public static void noiseMemoAdaptive(boolean on) {
		DensityWrap.noiseMemoAdaptive = on;
	}

	/** harness (night 2): entries of each noise memo, a power of two (samplers made afterwards) */
	public static void noiseMemoSize(int n) {
		DensityWrap.noiseMemoSize = Integer.highestOneBit(Math.max(1, n));
	}

	/** harness A/B (night 2): BlendedNoise through FastNoise.Blended (samplers made afterwards) */
	public static void fastBlended(boolean on) {
		DensityWrap.fastBlendedOn = on;
	}

	/** harness: FastNoise.Blended against this dimension's own BlendedNoise */
	public String blendCheck(int samples) {
		DensityFunction b = DensityWrap.findBlended(router.finalDensity());
		return b == null ? "blendcheck: none in " + dimension : DensityWrap.blendCheck(b, samples);
	}

	/** night 2 (EndIslandsFastMixin): a FastEndIslands standing for the game's End island function, or null */
	public static DensityFunction fastEndFor(DensityFunction vanillaEnd) {
		var n = DensityWrap.FastEndIslands.noiseOf(vanillaEnd);
		// (standing for zero, not the game's function: the per-thread value must not reach the object holding its
		// ThreadLocal, or the entry could never be cleared - only compute is used here, and it reads the noise alone)
		return n == null ? null : new DensityWrap.FastEndIslands(net.minecraft.world.level.levelgen.DensityFunctions.zero(), n);
	}

	/** harness: DensityWrap.FastEndIslands against the game's End island function for this seed */
	public static String endCheck(long seed, int samples) {
		return DensityWrap.endCheck(net.minecraft.world.level.levelgen.DensityFunctions.endIslands(seed), samples);
	}

	/** harness A/B: surface searches without the shared result cache */
	public static volatile boolean debugNoSurfaceCache;
	/** harness: surface() calls answered from the shared cache / searched */
	public long surfaceHits() {
		long n = 0;
		for (ColumnSampler s : allSamplers) {
			n += s.surfaceHits;
		}
		return n;
	}

	public long surfaceMisses() {
		long n = 0;
		for (ColumnSampler s : allSamplers) {
			n += s.surfaceMisses;
		}
		return n;
	}

	/** every sampler made (one per thread): the harness sums their counters */
	private final java.util.concurrent.ConcurrentLinkedQueue<ColumnSampler> allSamplers = new java.util.concurrent.ConcurrentLinkedQueue<>();

	/**
	 * Night 2: surface() results shared by every sampler of this dimension. Neighbouring nodes of a level read the same
	 * columns (each node samples a voxel past its edge on every side: 34 x 34 columns for 32 x 32, a ninth of all its
	 * searches), and a node built again reads all of its own. The search is a function of the column, the precision and
	 * the blending mode only: a cached answer is the same number. Direct mapped, lock per stripe (a search is ~20 us,
	 * a lookup well under one).
	 */
	final SurfaceCache surfaceCache = new SurfaceCache();

	static final class SurfaceCache {
		private static final int BITS = 20, SIZE = 1 << BITS, STRIPES = 64;
		private final long[] keys = new long[SIZE];
		private final int[] values = new int[SIZE];
		private final Object[] locks = new Object[STRIPES];

		SurfaceCache() {
			java.util.Arrays.fill(keys, Long.MIN_VALUE);
			for (int i = 0; i < STRIPES; i++) {
				locks[i] = new Object();
			}
		}

		/** the key, or MIN_VALUE when the column cannot be keyed exactly (then it is searched every time) */
		static long key(int x, int z, int precision, boolean blend) {
			if (x < -(1 << 25) || x >= (1 << 25) || z < -(1 << 25) || z >= (1 << 25) || precision <= 0 || Integer.bitCount(precision) != 1) {
				return Long.MIN_VALUE;
			}
			return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | ((long) Integer.numberOfTrailingZeros(precision) << 1) | (blend ? 1L : 0L);
		}

		private static int slot(long key) {
			long h = key * 0x9E3779B97F4A7C15L;
			return (int) (h >>> (64 - BITS));
		}

		/** the value, or Integer.MIN_VALUE when not cached */
		int get(long key) {
			int i = slot(key);
			synchronized (locks[i & (STRIPES - 1)]) {
				return keys[i] == key ? values[i] : Integer.MIN_VALUE;
			}
		}

		void put(long key, int value) {
			int i = slot(key);
			synchronized (locks[i & (STRIPES - 1)]) {
				keys[i] = key;
				values[i] = value;
			}
		}

		/** harness: everything searched again */
		void clear() {
			for (Object l : locks) {
				synchronized (l) {
					java.util.Arrays.fill(keys, Long.MIN_VALUE);
				}
			}
		}
	}

	/** harness (R152f): the shared surface cache emptied (A/B runs over the same ground) */
	public void clearSurfaceCache() {
		surfaceCache.clear();
		for (ColumnSampler cs : allSamplers) {
			cs.clearL1();
		}
	}

	/**
	 * The overworld's final density is min(terrain-with-cave-entrances, noodle caves). Noodles only matter
	 * underground, so the surface search runs on the first argument. Anything else is used as is.
	 */
	private static DensityFunction terrainSide(DensityFunction f) {
		DensityFunction cur = f;
		for (int i = 0; i < 4 && cur instanceof DensityFunctions.HolderHolder h; i++) {
			cur = h.function().value();
		}
		if ("Ap2".equals(cur.getClass().getSimpleName())) {
			Object type = DensityWrap.component(cur, "type");
			Object a1 = DensityWrap.component(cur, "argument1");
			if (type != null && "MIN".equals(type.toString()) && a1 instanceof DensityFunction arg) {
				return arg;
			}
		}
		return f;
	}

	/** per-thread sampler with private caches */
	public static final class ColumnSampler {
		private final SeedContext ctx;
		private final DensityWrap.Ctx point = new DensityWrap.Ctx();
		private final DensityFunction terrain;
		private final DensityFunction preliminary;
		private final Climate.Sampler climate;
		/** biomes per quart position (a small direct-mapped table: fine levels sample each quart many times) */
		private final long[] biomeKeys = new long[1024];
		@SuppressWarnings("unchecked")
		private final Holder<Biome>[] biomeValues = new Holder[1024];
		private final DensityWrap.Blend blend = new DensityWrap.Blend();
		public long densityEvals;
		private final java.util.List<Object[]> fastNoises;

		/**
		 * harness: every noise taken over by FastNoise against the game's own at random points: how many noises, how
		 * many values with other bits, and the time of each side per sample (ns)
		 */
		public String noiseCheck(int samplesPerNoise) {
			java.util.Random r = new java.util.Random(12345);
			long different = 0, total = 0, tGame = 0, tFast = 0;
			double sink = 0;
			// (the game's own getValue, not the one it is given through FastNoise)
			boolean vanilla = FastNoise.vanillaOn;
			FastNoise.vanillaOn = false;
			try {
			for (int round = 0; round < 2; round++) {
				different = total = tGame = tFast = 0;
				for (Object[] pair : fastNoises) {
					DensityFunction.NoiseHolder game = (DensityFunction.NoiseHolder) pair[0];
					FastNoise fast = (FastNoise) pair[1];
					double[] xs = new double[samplesPerNoise], ys = new double[samplesPerNoise], zs = new double[samplesPerNoise];
					for (int i = 0; i < samplesPerNoise; i++) {
						// block coordinates far out and near, the scales noises are read at, the flat y of the 2D ones
						double scale = i % 3 == 0 ? 1.0 : i % 3 == 1 ? 0.25 : 0.0041;
						xs[i] = (r.nextInt(60_000_000) - 30_000_000) * scale + (i % 5 == 0 ? r.nextDouble() : 0);
						ys[i] = i % 2 == 0 ? 0.0 : (r.nextInt(4096) - 2048) * scale;
						zs[i] = (r.nextInt(60_000_000) - 30_000_000) * scale + (i % 7 == 0 ? r.nextDouble() : 0);
					}
					double[] a = new double[samplesPerNoise], b = new double[samplesPerNoise];
					long t0 = System.nanoTime();
					for (int i = 0; i < samplesPerNoise; i++) {
						a[i] = game.getValue(xs[i], ys[i], zs[i]);
					}
					long t1 = System.nanoTime();
					for (int i = 0; i < samplesPerNoise; i++) {
						b[i] = fast.getValue(xs[i], ys[i], zs[i]);
					}
					long t2 = System.nanoTime();
					tGame += t1 - t0;
					tFast += t2 - t1;
					for (int i = 0; i < samplesPerNoise; i++) {
						total++;
						if (Double.doubleToRawLongBits(a[i]) != Double.doubleToRawLongBits(b[i])) {
							different++;
						}
						sink += a[i];
					}
				}
			}
			} finally {
				FastNoise.vanillaOn = vanilla;
			}
			return String.format(java.util.Locale.ROOT, "%d noises, %d samples, %d with other bits | the game's %.0f ns a sample, fast %.0f ns (%.2fx)%s", fastNoises.size(), total,
				different, tGame / (double) Math.max(1, total), tFast / (double) Math.max(1, total), tGame / (double) Math.max(1, tFast), sink == 12345.678 ? "." : "");
		}

		ColumnSampler(SeedContext ctx) {
			this.ctx = ctx;
			java.util.Arrays.fill(biomeKeys, Long.MIN_VALUE);
			var noise = ctx.settings.noiseSettings();
			DensityWrap wrap = new DensityWrap(noise.getCellWidth(), noise.getCellHeight(), blend);
			DensityFunction t = wrap.root(ctx.terrain.mapAll(wrap));
			DensityFunction pr = wrap.root(ctx.router.preliminarySurfaceLevel().mapAll(wrap));
			DensityFunction[] cl = {wrap.root(ctx.router.temperature().mapAll(wrap)), wrap.root(ctx.router.vegetation().mapAll(wrap)),
				wrap.root(ctx.router.continents().mapAll(wrap)), wrap.root(ctx.router.erosion().mapAll(wrap)), wrap.root(ctx.router.depth().mapAll(wrap)),
				wrap.root(ctx.router.ridges().mapAll(wrap))};
			wrap.finish();
			// night 2: a class per tree position (Specializer: the same bytecode, inlined down the tree)
			java.util.IdentityHashMap<DensityFunction, DensityFunction> specMemo = new java.util.IdentityHashMap<>();
			this.terrain = ctx.specializer.specialize(wrap.lean(t), "terrain", specMemo);
			// night 2: the sign-only shortcut, where the part it skips is built of the game's own functions only (their
			// bounds are the game's, relied on by its MIN / MAX: another mod's function could report any bounds)
			DensityWrap.SignRoot sr = signShortcutOn && !ctx.hasCeiling ? DensityWrap.signRoot(terrain) : null;
			String untrusted = sr == null ? "no ADD(MIN) root" : DensityWrap.untrustedBounds(sr.n(), java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()));
			double nMax = sr == null ? Double.NaN : sr.n().maxValue();
			if (untrusted == null && nMax == nMax && nMax < 1e6) {
				this.sign = sr;
				// (a margin over the bound: an interpolation's rounding can step an ulp past its corners)
				this.signNMax = nMax + Math.abs(nMax) * 1e-6 + 1e-6;
			} else {
				this.sign = null;
				this.signNMax = Double.NaN;
			}
			if (!ctx.signLogged) {
				ctx.signLogged = true;
				ExtremeHorizons.LOG.info("seed sampler for {}: sign-only probes {}", ctx.dimension, sign != null ? "on (max of n " + nMax + ")" : "off: " + untrusted + (nMax == nMax ? " (max of n " + nMax + ")" : ""));
			}
			this.preliminary = ctx.specializer.specialize(wrap.lean(pr), "preliminary", specMemo);
			DensityFunction[] lc = new DensityFunction[6];
			for (int i = 0; i < 6; i++) {
				lc[i] = ctx.specializer.specialize(wrap.lean(cl[i]), "climate" + i, specMemo);
			}
			this.climate = new Climate.Sampler(lc[0], lc[1], lc[2], lc[3], lc[4], lc[5], java.util.List.of());
			this.fastNoises = wrap.fastNoises;
			if (!ctx.autoLogged) {
				ctx.autoLogged = true;
				ExtremeHorizons.LOG.info("seed sampler for {}: functions {}", ctx.dimension, wrap.census);
				ExtremeHorizons.LOG.info("seed sampler for {}: {} y-free subtrees, {} cached per column; {} point caches, {} of them read once (off)", ctx.dimension,
					wrap.autos(), wrap.autosKept + " (" + wrap.autosQuart + " per quart) + " + wrap.autosShared + " shared", wrap.pointCaches, wrap.pointCachesSingle);
				ExtremeHorizons.LOG.info("seed sampler for {}: {} functions rebuilt lean, {} wrappers left out", ctx.dimension, wrap.leanMade, wrap.leanSkipped);
			}
			copyFabricSeed(ctx.randomState.sampler(), climate);
		}

		/**
		 * Fabric's biome API gives every climate sampler a seed (its End biome picker needs it) through a mixin; a
		 * sampler built here has none until it is copied from the world's own sampler.
		 */
		private static void copyFabricSeed(Climate.Sampler from, Climate.Sampler to) {
			try {
				java.lang.reflect.Method get = from.getClass().getMethod("fabric_getSeed");
				java.lang.reflect.Method set = to.getClass().getMethod("fabric_setSeed", long.class);
				set.invoke(to, (long) get.invoke(from));
			} catch (NoSuchMethodException e) {
				// no Fabric biome API: nothing to copy
			} catch (ReflectiveOperationException | RuntimeException e) {
				ExtremeHorizons.LOG.warn("could not copy the biome sampler seed", e);
			}
		}

		private double density(int x, int y, int z) {
			densityEvals++;
			if (debugSignStat) {
				signStat(x, y, z);
			}
			double d;
			if (sign != null) {
				// night 2: every caller asks only whether this is > 0. terrain = ADD(MIN(s, t), n): with s + max(n) <= 0
				// it cannot be (min(s, t) <= s, sums round monotonically; a NaN anywhere is air as well) - t and n not
				// computed: air. Otherwise the root's own arithmetic in its own order, s not computed twice (LMin, LAdd)
				DensityWrap.Ctx c = point.set(x, y, z);
				double s = sign.s().compute(c);
				if (s + signNMax <= 0 && !debugNanSolid) {
					signSkips++;
					return -1.0;
				}
				double m = s < sign.tMin() ? s : Math.min(s, sign.t().compute(c));
				d = m + sign.n().compute(c);
			} else {
				d = terrain.compute(point.set(x, y, z));
			}
			// NaN is air, as in the game (its "density > 0" is false for it): the End's island function is NaN in bands
			// from 370,720 blocks out (int overflow in x * x + z * z under a square root - the End's rings), and the
			// searches' "<= 0 is air" took NaN for rock: flat land at the islands' ceiling over every such band (R124)
			return d == d || debugNanSolid ? d : -1.0;
		}

		/**
		 * World y of the highest solid block of column (x, z), searched from above so caves below never matter:
		 * start a little above the preliminary estimate, climb while solid, step down one noise cell at a time
		 * until solid, then bisect to the precision the level needs. Returns minY - 1 for an empty column.
		 */
		public int surface(int x, int z, int precision) {
			long key = debugNoSurfaceCache ? Long.MIN_VALUE : SurfaceCache.key(x, z, precision, blend.on);
			if (key == Long.MIN_VALUE) {
				return surface0(x, z, precision);
			}
			// R152: this thread's own small cache first (no lock): the trees' stamp worlds ask for the same columns over and
			// over (a chunk's 3 x 3, the next chunk's 3 x 3 overlapping it) - the shared cache's striped locks were the
			// most of a tree chunk's 2.4 ms of ground
			int l1 = (int) ((key * 0x9E3779B97F4A7C15L) >>> 51);
			if (l1Keys[l1] == key) {
				surfaceHits++;
				return l1Values[l1];
			}
			int v = ctx.surfaceCache.get(key);
			if (v != Integer.MIN_VALUE) {
				surfaceHits++; // (night 2: the sampler's own count - a shared LongAdder here was 2% of a worker's time)
				l1Keys[l1] = key;
				l1Values[l1] = v;
				return v;
			}
			surfaceMisses++;
			v = hinted && precision <= HINT_MAX_PRECISION && !ctx.hasCeiling && !ctx.floatingIslands ? surfaceHinted(x, z, precision) : surface0(x, z, precision);
			ctx.surfaceCache.put(key, v);
			l1Keys[l1] = key;
			l1Values[l1] = v;
			return v;
		}

		/**
		 * R152f: the search started from the surface of a fixed 16-block lattice around the column (bilinear between the
		 * four lattice columns, each searched as before and cached) - 2 over it, in steps of 4 - instead of 16 over the
		 * preliminary estimate in steps of 8, for the fine levels. Same rule (from above, the first solid probe, bisected),
		 * a start that is nearly always right next to the surface: fewer probes. The lattice is the same for every node,
		 * so a column gets the same answer whichever node asks.
		 */
		private int surfaceHinted(int x, int z, int precision) {
			// (level 3, precision 4: a 32-block lattice searched at that precision, start 4 over, steps of 8)
			int cell = precision <= 2 ? HINT_CELL : 2 * HINT_CELL, ap = precision <= 2 ? 1 : precision;
			int ax = Math.floorDiv(x, cell) * cell, az = Math.floorDiv(z, cell) * cell;
			if (x == ax && z == az) {
				return surface0(x, z, precision); // (a lattice column itself)
			}
			int a = anchor(ax, az, ap), b = anchor(ax + cell, az, ap), c = anchor(ax, az + cell, ap), d = anchor(ax + cell, az + cell, ap);
			int lo = Math.min(Math.min(a, b), Math.min(c, d)), hi = Math.max(Math.max(a, b), Math.max(c, d));
			if (lo < ctx.minY || hi - lo > HINT_MAX_SPREAD * cell / HINT_CELL) {
				hintFallbacks++;
				return surface0(x, z, precision); // (an edge, a cliff: the lattice says little)
			}
			float fx = (x - ax) / (float) cell, fz = (z - az) / (float) cell;
			float top = a + (b - a) * fx, bottom = c + (d - c) * fx;
			int hint = Math.round(top + (bottom - top) * fz);
			hintSearches++;
			int over = Math.max(2, precision), step = Math.max(4, 2 * precision);
			if (nearSearch) {
				return searchNear(x, z, precision, Math.min(ctx.searchTop - 2, Math.max(ctx.minY, hint)), step);
			}
			return search(x, z, precision, Math.min(ctx.searchTop - 1, Math.max(ctx.minY, hint + over)), step);
		}

		/** harness A/B (R152, surfnear): hinted columns probed at the hint first (searchNear) */
		public static volatile boolean nearSearch = true;

		/**
		 * R152: the search from a close guess h. The guess is nearly always within a block or two (the lattice is 16
		 * blocks): one probe precision over it (air?) and one at it (solid?) settle most columns - 2 probes where the
		 * fixed start 2 over it in steps of 4 took 4. Off the guess: steps of precision, doubling up to maxStep (never
		 * wider than the old search's steps: a thin roof over a cave is no more likely to be stepped over), then bisected.
		 * Same rule as search: the first solid probe going down from the first air, to the level's precision.
		 */
		private int searchNear(int x, int z, int precision, int h, int maxStep) {
			int minY = ctx.minY, maxY = ctx.searchTop;
			int p = Math.max(1, precision);
			int y = Math.min(maxY - 1, h + p);
			if (density(x, y, z) > 0) {
				// solid over the guess: up to the first air
				int solid = y, step = p;
				while (true) {
					step = Math.min(maxStep, step * 2);
					if (solid >= maxY - 1) {
						return maxY - 1;
					}
					y = Math.min(maxY - 1, solid + step);
					if (density(x, y, z) <= 0) {
						return bisect(x, z, precision, solid, y);
					}
					solid = y;
				}
			}
			// air over the guess: down to the first solid
			int air = y, step = p;
			y = Math.max(minY, air - p);
			while (true) {
				if (density(x, y, z) > 0) {
					return bisect(x, z, precision, y, air);
				}
				if (y <= minY) {
					return minY - 1;
				}
				air = y;
				step = Math.min(maxStep, step * 2);
				y = Math.max(minY, air - step);
			}
		}

		/** solid at solid, air at air (above): halved until they are precision apart; the solid end */
		private int bisect(int x, int z, int precision, int solid, int air) {
			while (air - solid > precision) {
				int mid = Math.floorDiv(air + solid, 2);
				if (mid == solid) {
					break;
				}
				if (density(x, mid, z) > 0) {
					solid = mid;
				} else {
					air = mid;
				}
			}
			return solid;
		}

		/** a lattice column's surface: searched as before (never hinted), at full precision, cached */
		private int anchor(int x, int z, int precision) {
			long key = SurfaceCache.key(x, z, precision, blend.on);
			int v = key == Long.MIN_VALUE ? Integer.MIN_VALUE : ctx.surfaceCache.get(key);
			if (v != Integer.MIN_VALUE) {
				return v;
			}
			v = surface0(x, z, precision);
			if (key != Long.MIN_VALUE) {
				ctx.surfaceCache.put(key, v);
			}
			return v;
		}

		/** harness surfdiff (R152f): a column searched both ways, uncached: before, hinted, and their density probes */
		public int[] surfaceBoth(int x, int z, int precision) {
			long e0 = densityEvals;
			int o = surface0(x, z, precision);
			long e1 = densityEvals;
			// (the lattice columns first: their searches are not the column's own)
			int cell = precision <= 2 ? HINT_CELL : 2 * HINT_CELL, ap = precision <= 2 ? 1 : precision;
			int ax = Math.floorDiv(x, cell) * cell, az = Math.floorDiv(z, cell) * cell;
			anchor(ax, az, ap);
			anchor(ax + cell, az, ap);
			anchor(ax, az + cell, ap);
			anchor(ax + cell, az + cell, ap);
			long e2 = densityEvals;
			int h = surfaceHinted(x, z, precision);
			long e3 = densityEvals;
			return new int[] {o, h, (int) (e1 - e0), (int) (e3 - e2)};
		}

		/** R152: this thread's surface answers (8192 slots, direct-mapped by the shared cache's key) */
		private final long[] l1Keys = filled(new long[8192]);
		private final int[] l1Values = new int[8192];

		private static long[] filled(long[] a) {
			java.util.Arrays.fill(a, Long.MIN_VALUE);
			return a;
		}

		/** harness (surfcache clear): this thread's cache emptied too (the next time it searches) */
		void clearL1() {
			java.util.Arrays.fill(l1Keys, Long.MIN_VALUE);
		}

		/** harness A/B (R152f): fine levels' searches start from the lattice's surface (surfaceHinted) */
		public static volatile boolean hinted = true;
		static final int HINT_CELL = 16, HINT_MAX_PRECISION = 4, HINT_MAX_SPREAD = 24;
		public long hintSearches, hintFallbacks;

		private int surface0(int x, int z, int precision) {
			if (ctx.hasCeiling) {
				return caveFloor(x, z, precision);
			}
			int minY = ctx.minY, maxY = ctx.searchTop;
			int y;
			if (ctx.floatingIslands && !debugOldIslandSearch) {
				// no surface to estimate: from above every island (SeedContext.islandCeil: a step over the highest rock of
				// its sample; a column that is rock even there climbs, below), downwards
				y = Math.min(maxY - 1, ctx.islandCeil(this));
			} else {
				int est = (int) Math.floor(preliminary.compute(point.set(x, 0, z)));
				y = Math.min(maxY - 1, Math.max(minY, est + 16));
			}
			return search(x, z, precision, y, 8);
		}

		/** from y: climb while solid, step down while air (step blocks at a time), then bisect to precision */
		private int search(int x, int z, int precision, int y, int step) {
			int minY = ctx.minY, maxY = ctx.searchTop;
			// night 2: the climb's last solid probe - the step back down lands on it (known solid: no second probe)
			int climbed = Integer.MIN_VALUE;
			while (y < maxY - 1 && density(x, y, z) > 0) {
				climbed = y;
				y = Math.min(maxY - 1, y + step);
			}
			if (y >= maxY - 1 && density(x, y, z) > 0) {
				return maxY - 1;
			}
			int air = y;
			y -= step;
			if (debugNoClimbSkip) {
				climbed = Integer.MIN_VALUE;
			}
			while (y >= minY && y != climbed && density(x, y, z) <= 0) {
				air = y;
				y -= step;
			}
			if (y < minY) {
				// nothing solid above the floor in coarse steps: check the floor itself
				return density(x, minY, z) > 0 ? minY : minY - 1;
			}
			int solid = y;
			while (air - solid > precision) {
				int mid = Math.floorDiv(air + solid, 2); // signed: surfaces can be below y = 0
				if (mid == solid) {
					break;
				}
				if (density(x, mid, z) > 0) {
					solid = mid;
				} else {
					air = mid;
				}
			}
			return solid;
		}

		/**
		 * Biomes with floating rock (Terralith's mirage isles, skylands, ...): the top of the highest solid run above
		 * {@code h} up to {@code reach} blocks higher (stepping down from there, then bisecting), or MIN_VALUE when
		 * that air is empty. {@link #surface} starts from the preliminary terrain height, so it either missed such a
		 * rock or, starting inside it, returned its top as the ground (a pillar down to the sea).
		 */
		public int topAbove(int x, int z, int h, int reach, int precision) {
			int maxY = ctx.searchTop;
			int y = Math.min(maxY - 1, h + reach);
			int step = 8;
			while (y > h + 4 && density(x, y, z) <= 0) {
				y -= step;
			}
			if (y <= h + 4) {
				return Integer.MIN_VALUE;
			}
			// solid at y: climb to the run's top
			int solid = y, air = y + step;
			while (air < maxY - 1 && density(x, Math.min(maxY - 1, air), z) > 0) {
				solid = air;
				air += step;
			}
			air = Math.min(maxY - 1, air);
			while (air - solid > precision) {
				int mid = Math.floorDiv(air + solid, 2);
				if (mid == solid) {
					break;
				}
				if (density(x, mid, z) > 0) {
					solid = mid;
				} else {
					air = mid;
				}
			}
			return solid;
		}

		/** one density sample: solid at (x, y, z)? */
		public boolean solidAt(int x, int y, int z) {
			return density(x, y, z) > 0;
		}

		/** the top of the next solid below {@code from} (searched down in steps, then bisected), or minY - 1 */
		public int surfaceBelow(int x, int z, int from, int precision) {
			int minY = ctx.minY;
			int step = 8;
			int air = from, y = from;
			while (y >= minY && density(x, y, z) <= 0) {
				air = y;
				y -= step;
			}
			if (y < minY) {
				return density(x, minY, z) > 0 ? minY : minY - 1;
			}
			int solid = y;
			while (air - solid > precision) {
				int mid = Math.floorDiv(air + solid, 2);
				if (mid == solid) {
					break;
				}
				if (density(x, mid, z) > 0) {
					solid = mid;
				} else {
					air = mid;
				}
			}
			return solid;
		}

		/**
		 * Floating islands: world y of the lowest solid block of the island whose top is {@code top}, found by
		 * stepping down until air and bisecting.
		 */
		public int bottom(int x, int z, int top, int precision) {
			int minY = ctx.minY;
			// (island dimensions: steps of 8 were 15% faster and 1.5x as often 3+ blocks off against real chunks, 16 ten times: 4 it stays)
			int step = ctx.floatingIslands && !debugOldIslandSearch ? islandBottomStep : 4;
			int solid = top;
			int y = top - step;
			while (y > minY && density(x, y, z) > 0) {
				solid = y;
				y -= step;
			}
			if (y <= minY) {
				return minY;
			}
			int air = y;
			while (solid - air > precision) {
				int mid = Math.floorDiv(air + solid, 2); // signed: surfaces can be below y = 0
				if (mid == air) {
					break;
				}
				if (density(x, mid, z) > 0) {
					solid = mid;
				} else {
					air = mid;
				}
			}
			return solid;
		}

		/**
		 * Dimensions with a roof (the Nether): the LOD shows the floor of the topmost open space under the roof, so
		 * far terrain reads as caverns, lava seas and ridges instead of one flat bedrock lid.
		 */
		private int caveFloor(int x, int z, int precision) {
			int minY = ctx.minY;
			int y = ctx.searchTop - 1;
			int step = 4;
			// through the roof
			while (y > minY && density(x, y, z) > 0) {
				y -= step;
			}
			if (y <= minY) {
				return minY - 1;
			}
			// down through the open space to the floor
			int air = y;
			while (y > minY && density(x, y, z) <= 0) {
				air = y;
				y -= step;
			}
			if (y <= minY) {
				return minY - 1;
			}
			int solid = y;
			while (air - solid > precision) {
				int mid = Math.floorDiv(air + solid, 2); // signed: surfaces can be below y = 0
				if (mid == solid) {
					break;
				}
				if (density(x, mid, z) > 0) {
					solid = mid;
				} else {
					air = mid;
				}
			}
			return solid;
		}

		/** the game's preliminary surface level at (x, z) (NoiseChunk.preliminarySurfaceLevel: floored, unquantized here) */
		public int preliminary(int x, int z) {
			return (int) Math.floor(preliminary.compute(point.set(x, 0, z)));
		}

		public Holder<Biome> biome(int x, int y, int z) {
			int qx = x >> 2, qy = y >> 2, qz = z >> 2;
			long key = ((long) (qx & 0xFFFFFF) << 40) | ((long) (qz & 0xFFFFFF) << 16) | (qy & 0xFFFF);
			int i = (int) ((qx * 0x9E3779B1L + qy * 0xC2B2AE3DL + qz * 0x85EBCA77L) >>> 9) & (biomeKeys.length - 1);
			if (biomeKeys[i] != key || biomeValues[i] == null) {
				biomeValues[i] = ctx.biomeSource.getNoiseBiome(qx, qy, qz, climate);
				biomeKeys[i] = key;
			}
			return biomeValues[i];
		}

		/** harness: the y-dependent skeletons of the preliminary surface and the terrain density */
		public String describe(int maxDepth) {
			StringBuilder sb = new StringBuilder("preliminary surface:" + System.lineSeparator());
			DensityWrap.describe(DensityWrap.unwrap(preliminary), 1, maxDepth, sb, new java.util.IdentityHashMap<>());
			sb.append("terrain:").append(System.lineSeparator());
			DensityWrap.describe(terrain, 1, maxDepth, sb, new java.util.IdentityHashMap<>());
			return sb.toString();
		}

		/**
		 * Blend the terrain between noise-cell corners like vanilla (exact vanilla terrain, and far fewer noise
		 * evaluations when sample points are closer together than a cell); worth it up to one point per cell.
		 */
		/** R152: whether the terrain is blended now (saved and put back around work for another spacing) */
		public boolean blended() {
			return blend.on;
		}

		public void setBlended(boolean on) {
			if (on != blend.on) {
				blend.on = on;
				blend.epoch++;
			}
		}

		public void setSampleSpacing(int blocks) {
			boolean on = blendEnabled && blocks <= ctx.settings.noiseSettings().getCellWidth();
			if (on != blend.on) {
				blend.on = on;
				blend.epoch++;
			}
		}

		public SeedContext context() {
			return ctx;
		}

		private DensityFunction[] signParts;
		private boolean signPartsLooked;
		/** harness: surface() answered from the shared cache / searched (this thread's; read racily, summed) */
		long surfaceHits, surfaceMisses;
		/** night 2: the terrain root's parts for sign-only probes (density), null where not used */
		private final DensityWrap.SignRoot sign;
		private final double signNMax;
		/** harness: probes the shortcut answered */
		public long signSkips;

		/**
		 * harness (night 2): could a probe be decided by part of the root? terrain = ADD(MIN(s, t), n): when
		 * s + max(n) <= 0 it is air whatever t and n are (min(s, t) <= s, IEEE sums monotone); when min(s, t) + max(n)
		 * <= 0 the same without n. Counts both, their misses (a decided probe that came out solid: bounds that lie), and
		 * the time of each part
		 */
		private void signStat(int x, int y, int z) {
			if (!signPartsLooked) {
				signPartsLooked = true;
				signParts = DensityWrap.signParts(terrain);
				if (signParts == null) {
					signShape = DensityWrap.rootShape(terrain);
				}
			}
			if (signParts == null) {
				return;
			}
			DensityWrap.Ctx c = point.set(x, y, z);
			long t0 = System.nanoTime();
			double sv = signParts[0].compute(c);
			long t1 = System.nanoTime();
			double tv = signParts[1].compute(c);
			long t2 = System.nanoTime();
			double nv = signParts[2].compute(c);
			long t3 = System.nanoTime();
			double d = terrain.compute(c);
			double nMax = signParts[2].maxValue();
			boolean air = !(d > 0);
			boolean c1 = sv + nMax <= 0, c2 = Math.min(sv, tv) + nMax <= 0;
			SIGN[0].increment();
			if (air) {
				SIGN[1].increment();
			}
			if (c1) {
				SIGN[2].increment();
			}
			if (c2) {
				SIGN[3].increment();
			}
			if (c1 && !air) {
				SIGN[4].increment();
			}
			if (c2 && !air) {
				SIGN[5].increment();
			}
			SIGN[6].add(t1 - t0);
			SIGN[7].add(t2 - t1);
			SIGN[8].add(t3 - t2);
			if (nv > nMax) {
				SIGN[9].increment();
			}
		}
	}
}
