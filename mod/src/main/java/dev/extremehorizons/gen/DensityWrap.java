package dev.extremehorizons.gen;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;

/**
 * Rewrites a seeded density function tree for single-column sampling (one thread owns one rewritten tree):
 * - flat_cache / cache_2d markers become a cache of the last (x, z): every 2D input (continentalness, erosion, the
 *   offset/factor/jaggedness splines) is computed once per column however many Y probes the search makes;
 * - cache_once markers and shared registry functions (holders) become a cache of the last (x, y, z), so a function
 *   referenced several times in the tree (sloped_cheese) is evaluated once per probe;
 * - interpolated markers blend between cached values at the corners of vanilla's noise cells (4 x 8 x 4 blocks in
 *   the overworld), exactly like vanilla's NoiseChunk, while {@link Blend#on} is set (fine LOD levels, where many sample
 *   points share a cell); otherwise they evaluate directly. cache_all_in_cell markers are dropped;
 * - the beardifier (structure terrain adaptation) is zero;
 * - every subtree that cannot depend on y (splines over continentalness / erosion / ridges, 2D noises, a
 *   find_top_surface walk) is cached per column where a y-dependent function reads it ({@link Auto}), marked or not.
 *   Data-pack terrain (Tectonic) keeps such stacks in plain references: they were computed again for every y probe of a
 *   column - a third of the time went into the preliminary surface's walk alone. The values are the same ones.
 * Equal subtrees map to one wrapper, like vanilla's own wiring.
 */
final class DensityWrap implements DensityFunction.Visitor {
	private static Method markerType;

	private final Map<DensityFunction, DensityFunction> memo = new HashMap<>();
	private final int cellWidth, cellHeight;
	private final Blend blend;
	/** harness A/B: per-column caches for unmarked y-free subtrees (read when a sampler is made) */
	static volatile boolean autoColumns = true;
	private final boolean auto = autoColumns;
	/**
	 * flat_cache the way the game's NoiseChunk has it: one value per quart column, taken at the quart's corner
	 * ((x &amp; ~3, 0, z &amp; ~3) - NoiseChunk.FlatCache indexes by QuartPos.fromBlock). It was read at every block's own
	 * position here: smoother than the world wherever a data pack reads a flat cache outside an interpolator
	 * (Tectonic does), and 16 times the 2D noise work at level 0. Read when a sampler is made (harness A/B)
	 */
	static volatile boolean quartFlat = true;
	private final boolean quart = quartFlat;
	/** per function: depends on x and z only through whole quart columns (y as it likes) */
	private final java.util.IdentityHashMap<DensityFunction, Boolean> quartOnly = new java.util.IdentityHashMap<>();
	int autosQuart, autosShared;
	/** harness: how many functions of each kind the wrapped trees hold */
	String census = "";
	/** per function this visitor returned: cannot depend on y */
	private final java.util.IdentityHashMap<DensityFunction, Boolean> yFree = new java.util.IdentityHashMap<>();
	private final java.util.ArrayList<Auto> autos = new java.util.ArrayList<>();
	/** every function this visitor returned (by identity) */
	private final java.util.Set<DensityFunction> visited = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
	int autosKept;

	/** harness (autoslots): Auto's slot count, a power of 2 */
	public static void setAutoSlots(int n) {
		Auto.SLOTS = Integer.highestOneBit(Math.max(1, Math.min(1024, n)));
	}

	/** per-sampler switch: blend interpolated functions between cell corners (set per node by the generator) */
	static final class Blend {
		boolean on;
		/** counts the switches: values cached per column were made in one mode */
		int epoch;
	}

	DensityWrap(int cellWidth, int cellHeight, Blend blend) {
		this.cellWidth = cellWidth;
		this.cellHeight = cellHeight;
		this.blend = blend;
	}

	@Override
	public DensityFunction apply(DensityFunction f) {
		DensityFunction m = memo.get(f);
		if (m == null) {
			m = wrap(f);
			memo.put(f, m);
			visited.add(m);
		}
		return m;
	}

	private final java.util.ArrayList<DensityFunction> roots = new java.util.ArrayList<>();
	int pointCaches, pointCachesSingle;

	/** a tree's root: what it reads per column stays cached */
	DensityFunction root(DensityFunction mapped) {
		if (mapped instanceof Auto a) {
			a.needed = true;
		}
		roots.add(mapped);
		return mapped;
	}

	/**
	 * after the last tree: caches nothing y-dependent reads are switched off (their parent holds the value), and so
	 * are point caches only one function reads (a reference used once: nothing to share - three compares and three
	 * stores per call for nothing, and Tectonic nests references three deep)
	 */
	void finish() {
		for (Auto a : autos) {
			a.on = a.needed;
			if (a.needed) {
				autosKept++;
				if (quart && quartOnly(a.inner)) {
					// the same value for the 16 columns of a quart: one entry for them (level 0 reads each quart 16 times)
					a.quartKey = true;
					autosQuart++;
				}
			}
		}
		if (!auto) {
			return;
		}
		java.util.IdentityHashMap<DensityFunction, Integer> readers = new java.util.IdentityHashMap<>();
		java.util.Set<DensityFunction> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
		java.util.ArrayDeque<DensityFunction> stack = new java.util.ArrayDeque<>();
		for (DensityFunction r : roots) {
			readers.merge(r, 1, Integer::sum);
			if (seen.add(r)) {
				stack.push(r);
			}
		}
		java.util.TreeMap<String, Integer> kinds = new java.util.TreeMap<>();
		while (!stack.isEmpty()) {
			DensityFunction f = stack.pop();
			kinds.merge(f.getClass().getSimpleName(), 1, Integer::sum);
			for (DensityFunction k : children(f)) {
				readers.merge(k, 1, Integer::sum);
				if (seen.add(k)) {
					stack.push(k);
				}
			}
		}
		census = kinds.toString();
		for (var e : readers.entrySet()) {
			if (e.getKey() instanceof PointCache pc) {
				pointCaches++;
				if (e.getValue() == 1) {
					pc.single = true;
					pointCachesSingle++;
				}
			} else if (e.getKey() instanceof Auto a && !a.on && e.getValue() >= 2) {
				// read by several y-free functions (continentalness under five splines): once per column all the same
				a.on = true;
				autosShared++;
				if (quart && quartOnly(a.inner)) {
					a.quartKey = true;
				}
			}
		}
	}

	int autos() {
		return autos.size();
	}

	/**
	 * cannot depend on y. Functions this visitor returned have their entry; the rest are ones vanilla's mapAll never
	 * shows a visitor (Mapped, Clamp, MulOrAdd rebuild themselves around their mapped input): judged by what they are
	 * made of. Tectonic's factor spline takes abs(...) coordinates - unseen, they made the whole stack "y-dependent"
	 */
	private boolean free(DensityFunction f) {
		Boolean known = yFree.get(f);
		if (known != null) {
			return known;
		}
		boolean r = structural(f);
		yFree.put(f, r);
		return r;
	}

	/** depends on x and z only through whole quart columns: made of flat caches (quart values), constants and y */
	private boolean quartOnly(DensityFunction f) {
		Boolean known = quartOnly.get(f);
		if (known != null) {
			return known;
		}
		boolean r;
		if (f instanceof ColumnCache c) {
			r = c.quart || quartOnly(c.inner);
		} else if (f instanceof Interpolated) {
			r = false; // blends by the position inside its cell
		} else {
			String name = f.getClass().getSimpleName();
			switch (name) {
				case "Constant", "BlendAlpha", "BlendOffset", "YClampedGradient" -> r = true;
				case "Clamp", "Mapped", "MulOrAdd", "BlendDensity", "Ap2", "RangeChoice", "Spline", "FindTopSurface", "PointCache", "Auto", "FastSpline", "FastTop" -> {
					java.util.List<DensityFunction> kids = children(f);
					r = !kids.isEmpty();
					for (DensityFunction k : kids) {
						r = r && quartOnly(k);
					}
				}
				default -> r = false; // noises read at the block's own position, anything unknown
			}
		}
		quartOnly.put(f, r);
		return r;
	}

	/** by its own kind and its children: cannot depend on y */
	private boolean structural(DensityFunction f) {
		String name = f.getClass().getSimpleName();
		switch (name) {
			case "Constant", "BlendAlpha", "BlendOffset", "ShiftA", "ShiftB", "EndIslandDensityFunction" -> {
				return true;
			}
			case "Noise" -> {
				return component(f, "yScale") instanceof Double ys && ys == 0.0;
			}
			case "ShiftedNoise" -> {
				if (!(component(f, "yScale") instanceof Double ys && ys == 0.0)) {
					return false;
				}
			}
			case "Clamp", "Mapped", "MulOrAdd", "BlendDensity", "Ap2", "RangeChoice", "Spline" -> {
			}
			case "FindTopSurface" -> {
				// walks y itself: only where it starts can depend on the point's y
				DensityFunction up = child(f, "upperBound");
				return up != null && free(up);
			}
			default -> {
				return false; // y gradients, 3D noises, anything unknown
			}
		}
		java.util.List<DensityFunction> kids = children(f);
		if (kids.isEmpty()) {
			return false;
		}
		for (DensityFunction k : kids) {
			if (!free(k)) {
				return false;
			}
		}
		return true;
	}

	/** the functions a function reads (the ones this class knows) */
	private static java.util.List<DensityFunction> children(DensityFunction f) {
		if (f instanceof PointCache w) {
			return java.util.List.of(w.inner);
		}
		if (f instanceof Interpolated w) {
			return java.util.List.of(w.inner);
		}
		if (f instanceof Auto w) {
			return java.util.List.of(w.inner);
		}
		if (f instanceof ColumnCache w) {
			return java.util.List.of(w.inner);
		}
		if (f instanceof FastTop w) {
			return java.util.List.of(w.upperBound, w.density);
		}
		if (f instanceof FastSpline w) {
			return w.coords;
		}
		if (f instanceof FShifted w) {
			return java.util.List.of(w.shiftX, w.shiftY, w.shiftZ);
		}
		java.util.ArrayList<DensityFunction> kids = new java.util.ArrayList<>(4);
		String[] names = switch (f.getClass().getSimpleName()) {
			case "Clamp", "Mapped", "MulOrAdd", "BlendDensity", "WeirdScaledSampler" -> new String[] {"input"};
			case "Ap2" -> new String[] {"argument1", "argument2"};
			case "RangeChoice" -> new String[] {"input", "whenInRange", "whenOutOfRange"};
			case "ShiftedNoise" -> new String[] {"shiftX", "shiftY", "shiftZ"};
			case "FindTopSurface" -> new String[] {"upperBound", "density"};
			default -> new String[0];
		};
		for (String n : names) {
			DensityFunction c = child(f, n);
			if (c == null) {
				return java.util.List.of(); // not the record expected: nothing known about it
			}
			kids.add(c);
		}
		if (f instanceof DensityFunctions.Spline sp) {
			sp.spline().mapAll(c -> {
				kids.add(c.function().value());
				return c;
			});
		}
		return kids;
	}

	/** a y-dependent function reads this one: its column cache is needed (or, under a function never shown to this visitor, the caches below it) */
	private void need(DensityFunction child) {
		if (child instanceof Auto a) {
			a.needed = true;
		} else if (!visited.contains(child)) {
			for (DensityFunction k : children(child)) {
				need(k);
			}
		}
	}

	private DensityFunction wrap(DensityFunction f) {
		// children are mapped already (mapAll goes bottom up): each has its entry in yFree
		DensityFunction out;
		boolean free;
		boolean plain = false; // nothing to cache (a constant)
		if (f instanceof DensityFunctions.HolderHolder h) {
			DensityFunction inner = h.function().value();
			free = free(inner);
			if (free && auto) {
				return inner instanceof Auto || inner instanceof ColumnCache ? inner : auto(inner);
			}
			out = new PointCache(inner);
		} else if (f instanceof DensityFunctions.MarkerOrMarked marker) {
			String type = markerType(marker);
			DensityFunction inner = marker.wrapped();
			switch (type) {
				case "flat_cache" -> {
					out = new ColumnCache(inner, true, blend, quart);
					yFree.put(out, true);
					return out;
				}
				case "cache_2d" -> {
					out = new ColumnCache(inner, false, blend, false);
					yFree.put(out, true);
					return out;
				}
				case "cache_once" -> {
					free = free(inner);
					if (free && auto) {
						return inner instanceof Auto || inner instanceof ColumnCache ? inner : auto(inner);
					}
					out = new PointCache(inner);
				}
				case "interpolated" -> {
					free = free(inner);
					out = cellWidth > 0 && cellHeight > 0 ? new Interpolated(inner, cellWidth, cellHeight, blend) : inner;
					if (out == inner) {
						return inner;
					}
					if (!free) {
						need(inner);
					}
				}
				default -> {
					return inner; // cache_all_in_cell
				}
			}
		} else if (f instanceof DensityFunctions.BeardifierOrMarker) {
			out = DensityFunctions.zero();
			yFree.put(out, true);
			return out;
		} else {
			out = f;
			String name = f.getClass().getSimpleName();
			plain = name.equals("Constant") || name.equals("BlendAlpha") || name.equals("BlendOffset");
			free = structural(f);
			if (!free || name.equals("FindTopSurface")) {
				// read at every y probe (a find_top_surface walks y itself): what is y-free below stays cached
				for (DensityFunction c : children(f)) {
					need(c);
				}
			}
			if (auto) {
				// the same arithmetic without a new context object per call (Spline.Point per spline, SinglePointContext per
				// step of a find_top_surface walk: 54 GB of garbage a minute from the LOD threads while an area loaded)
				if (f instanceof DensityFunctions.Spline sp) {
					out = new FastSpline(sp, children(f));
				} else if (fastNoise && (name.equals("Noise") || name.equals("ShiftedNoise") || name.equals("ShiftA") || name.equals("ShiftB") || name.equals("Shift"))) {
					out = noiseNode(f, name);
				} else if (name.equals("BlendedNoise") && fastNoise && fastBlendedOn && f instanceof net.minecraft.world.level.levelgen.synth.BlendedNoise bn) {
					FastNoise.Blended fb = FastNoise.Blended.of(bn);
					if (fb != null) {
						out = new FBlended(f, fb);
					}
				} else if (name.equals("EndIslandDensityFunction") && fastEndOn) {
					var n = FastEndIslands.noiseOf(f);
					if (n != null) {
						out = new FastEndIslands(f, n);
					}
				} else if (name.equals("FindTopSurface")) {
					DensityFunction up = child(f, "upperBound"), d = child(f, "density");
					if (up != null && d != null && component(f, "lowerBound") instanceof Integer lb && component(f, "cellHeight") instanceof Integer ch) {
						out = new FastTop(f, d, up, lb, ch);
					}
				}
			}
		}
		if (free && auto && !plain && !(out instanceof Auto) && !(out instanceof ColumnCache)) {
			return auto(out);
		}
		yFree.put(out, free);
		return out;
	}

	/** harness A/B (night 2): one NoiseMemo per noise for a sampler's trees (read when a sampler is made) */
	public static volatile boolean noiseMemoOn = true;
	/** the noises of this sampler's trees by the game's noise object (night 2) */
	private final java.util.IdentityHashMap<Object, NoiseMemo> memos = new java.util.IdentityHashMap<>();

	/** harness (night 2): entries of each NoiseMemo (a power of two; read when a sampler is made) */
	public static volatile int noiseMemoSize = 256;
	/** harness A/B (night 2): memos that answer under 1 in 32 samples pause */
	public static volatile boolean noiseMemoAdaptive = true;

	/**
	 * Night 2: a noise with its recent answers at y = 0 (its 2D samples), by the exact bits of x and z: getValue is a
	 * pure function, and at y = 0 (either zero) it never reads y - FastNoise's flat path - so (x, z) is the whole point.
	 * One per noise per sampler: its trees are one thread's, like every cache in them. What repeats: neighbouring
	 * columns' cellular functions sample the same points (5-point stencils round cell centres), and every tree (terrain,
	 * preliminary surface, climate) has caches of its own. Samples at other y go straight through (they rarely repeat)
	 */
	static final class NoiseMemo {
		private final FastNoise noise;
		private final boolean on;
		private final int mask;
		private long[] keys;
		private double[] values;
		/** 2D samples and hits in this window; samples left to pass straight through (a memo that found nothing) */
		private int calls, hits, skip;

		NoiseMemo(FastNoise noise) {
			this(noise, true);
		}

		NoiseMemo(FastNoise noise, boolean on) {
			this.noise = noise;
			this.on = on;
			this.mask = noiseMemoSize - 1;
		}

		double getValue(double x, double y, double z) {
			if (!on || y != 0.0) {
				return noise.getValue(x, y, z);
			}
			if (skip > 0) {
				skip--;
				return noise.getValue(x, y, z);
			}
			if (++calls == 4096) {
				// under 1 in 32 answered: the next 64k samples straight through (far columns share no points)
				if (hits < 128 && noiseMemoAdaptive) {
					skip = 65536;
				}
				calls = hits = 0;
			}
			long xb = Double.doubleToRawLongBits(x), zb = Double.doubleToRawLongBits(z);
			int i = (int) ((xb * 0x9E3779B97F4A7C15L + zb * 0xC2B2AE3D27D4EB4FL) >>> 40) & mask;
			int k = 2 * i;
			long[] ks = keys;
			if (ks == null) {
				// (made at the first 2D sample: noises only ever read in 3D carry none. An empty entry: x's key a NaN
				// pattern no arithmetic result has - a signalling NaN)
				ks = keys = new long[2 * (mask + 1)];
				values = new double[mask + 1];
				for (int j = 0; j <= mask; j++) {
					ks[2 * j] = 0x7FF0DEADBEEF0001L;
				}
			} else if (ks[k] == xb && ks[k + 1] == zb) {
				hits++;
				return values[i];
			}
			double v = noise.getValue(x, y, z);
			ks[k] = xb;
			ks[k + 1] = zb;
			values[i] = v;
			return v;
		}
	}

	/**
	 * Night 2: a lean terrain root of the shape ADD(MIN(s, t), n) - the overworld's (vanilla and the packs built on it):
	 * s the terrain, t and n what is cut out of and added to it. tMin is the MIN's own shortcut bound (LMin.bMin)
	 */
	record SignRoot(DensityFunction s, DensityFunction t, double tMin, DensityFunction n) {
	}

	static SignRoot signRoot(DensityFunction root) {
		DensityFunction r = root instanceof PointCache pc ? pc.inner : root;
		if (r instanceof LAdd la) {
			DensityFunction m = la.a instanceof PointCache p2 ? p2.inner : la.a;
			if (m instanceof LMin lm) {
				return new SignRoot(lm.a, lm.b, lm.bMin, la.b);
			}
		}
		return null;
	}

	/** harness (signstat): the same parts as an array */
	static DensityFunction[] signParts(DensityFunction root) {
		SignRoot sr = signRoot(root);
		return sr == null ? null : new DensityFunction[] {sr.s(), sr.t(), sr.n()};
	}

	/** vanilla functions with no function inputs (their bounds are the game's: a noise's amplitude sum, constants) */
	private static final java.util.Set<String> BOUND_LEAVES = java.util.Set.of("Constant", "Noise", "ShiftA", "ShiftB", "Shift", "YClampedGradient",
		"EndIslandDensityFunction", "BlendedNoise", "BlendAlpha", "BlendOffset");
	/** vanilla functions whose inputs children() lists */
	private static final java.util.Set<String> BOUND_NODES = java.util.Set.of("Clamp", "Mapped", "MulOrAdd", "BlendDensity", "WeirdScaledSampler", "Ap2",
		"RangeChoice", "ShiftedNoise", "Spline");

	/**
	 * Night 2: null when every function under f is the game's own (or this mod's port of one, with the game's function
	 * behind it) - functions whose minValue/maxValue the game itself relies on (its MIN / MAX shortcuts); else the
	 * first other class found (another mod's function: its bounds are not to be trusted for skipping work)
	 */
	static String untrustedBounds(DensityFunction f, java.util.Set<DensityFunction> seen) {
		if (!seen.add(f)) {
			return null;
		}
		if (f instanceof PointCache || f instanceof Auto || f instanceof ColumnCache || f instanceof Interpolated || f instanceof FastSpline || f instanceof FShifted) {
			for (DensityFunction k : children(f)) {
				String u = untrustedBounds(k, seen);
				if (u != null) {
					return u;
				}
			}
			if (f instanceof FShifted fs) {
				return vanillaClass(fs.original);
			}
			if (f instanceof FastSpline sp) {
				return vanillaClass(sp.spline);
			}
			return null;
		}
		if (f instanceof Stand st) {
			// a lean node or a port: the function it stands for (the wrap-phase tree, the game's class over wrapped inputs)
			return st.original == f ? f.getClass().getName() : untrustedBounds(st.original, seen);
		}
		String u = vanillaClass(f);
		if (u != null) {
			return u;
		}
		String n = f.getClass().getSimpleName();
		if (BOUND_LEAVES.contains(n)) {
			return null;
		}
		if (!BOUND_NODES.contains(n)) {
			return f.getClass().getName();
		}
		for (DensityFunction k : children(f)) {
			String v = untrustedBounds(k, seen);
			if (v != null) {
				return v;
			}
		}
		return null;
	}

	private static String vanillaClass(DensityFunction f) {
		String c = f.getClass().getName();
		return c.startsWith("net.minecraft.") ? null : c;
	}

	/** harness: the class chain under a root, two levels (signstat when the pattern is not there) */
	static String rootShape(DensityFunction root) {
		DensityFunction r = root instanceof PointCache pc ? pc.inner : root;
		StringBuilder sb = new StringBuilder(r.getClass().getSimpleName());
		for (DensityFunction k : children(r)) {
			sb.append(" [").append(k.getClass().getSimpleName());
			for (DensityFunction g : children(k instanceof PointCache p ? p.inner : k)) {
				sb.append(' ').append(g.getClass().getSimpleName());
			}
			sb.append(']');
		}
		return sb.toString();
	}

	/** harness A/B: the game's noise through FastNoise (read when a sampler is made) */
	static volatile boolean fastNoiseOn = true;
	/** harness A/B (night 2): the End's island function through FastEndIslands (read when a sampler is made) */
	public static volatile boolean fastEndOn = true;
	/** harness A/B (night 2): BlendedNoise through FastNoise.Blended (read when a sampler is made) */
	public static volatile boolean fastBlendedOn = true;

	/** night 2: BlendedNoise over FastNoise.Blended (the same bits: harness blendcheck) */
	static final class FBlended extends Stand {
		private final FastNoise.Blended noise;

		FBlended(DensityFunction original, FastNoise.Blended noise) {
			super(original);
			this.noise = noise;
		}

		@Override
		public double compute(FunctionContext c) {
			return noise.compute(c.blockX(), c.blockY(), c.blockZ());
		}
	}

	/** harness: FastNoise.Blended against the game's BlendedNoise (the given one) at random points */
	public static String blendCheck(DensityFunction vanilla, int samples) {
		if (!(vanilla instanceof net.minecraft.world.level.levelgen.synth.BlendedNoise bn)) {
			return "blendcheck: no blended noise";
		}
		FastNoise.Blended fb = FastNoise.Blended.of(bn);
		if (fb == null) {
			return "blendcheck: cannot be taken over";
		}
		java.util.Random r = new java.util.Random(777);
		Ctx c = new Ctx();
		long tVan = 0, tFast = 0, diff = 0;
		// (the game's own compute, not the one BlendedNoiseFastMixin gives it)
		boolean vanillaFast = FastNoise.vanillaBlendedOn;
		FastNoise.vanillaBlendedOn = false;
		String first = "";
		try {
		for (int i = 0; i < samples; i++) {
			int range = i % 3 == 0 ? 5000 : i % 3 == 1 ? 1_000_000 : 29_999_000;
			c.set(r.nextInt(2 * range) - range, r.nextInt(4064) - 2032, r.nextInt(2 * range) - range);
			long t0 = System.nanoTime();
			double a = vanilla.compute(c);
			long t1 = System.nanoTime();
			double b = fb.compute(c.x, c.y, c.z);
			long t2 = System.nanoTime();
			tVan += t1 - t0;
			tFast += t2 - t1;
			if (Double.doubleToRawLongBits(a) != Double.doubleToRawLongBits(b) && diff++ == 0) {
				first = " first at " + c.x + " " + c.y + " " + c.z + ": " + a + " vs " + b;
			}
		}
		} finally {
			FastNoise.vanillaBlendedOn = vanillaFast;
		}
		return String.format(java.util.Locale.ROOT, "blendcheck: %d points, %s, vanilla %.0f ns, fast %.0f ns a point%s", samples,
			diff == 0 ? "ALL THE SAME" : diff + " DIFFERENT", tVan / (double) samples, tFast / (double) samples, first);
	}

	/** the first BlendedNoise in a tree (harness) */
	static DensityFunction findBlended(DensityFunction root) {
		DensityFunction[] found = {null};
		root.mapAll(g -> {
			if (found[0] == null && g instanceof net.minecraft.world.level.levelgen.synth.BlendedNoise) {
				found[0] = g;
			}
			return g;
		});
		return found[0];
	}
	private final boolean fastNoise = fastNoiseOn;
	/** harness: every noise replaced, with the game's own (noisecheck) */
	final java.util.ArrayList<Object[]> fastNoises = new java.util.ArrayList<>();

	/** the same noise function over FastNoise, or f itself where its noise cannot be taken over */
	private DensityFunction noiseNode(DensityFunction f, String name) {
		Object holder = component(f, name.equals("Noise") || name.equals("ShiftedNoise") ? "noise" : "offsetNoise");
		if (!(holder instanceof DensityFunction.NoiseHolder nh)) {
			return f;
		}
		FastNoise fn = FastNoise.of(nh);
		if (fn == null) {
			return f;
		}
		fastNoises.add(new Object[] {nh, fn});
		// night 2: every reference to the same noise in this sampler's trees (terrain, preliminary surface, climate) reads
		// it through one memo: their caches are their own, so a column computed each noise once per tree
		NoiseMemo fast = noiseMemoOn ? memos.computeIfAbsent(nh.noise() != null ? nh.noise() : nh, k -> new NoiseMemo(fn)) : new NoiseMemo(fn, false);
		switch (name) {
			case "Noise" -> {
				if (component(f, "xzScale") instanceof Double xz && component(f, "yScale") instanceof Double ys) {
					return new FNoise(f, fast, xz, ys);
				}
			}
			case "ShiftedNoise" -> {
				DensityFunction sx = child(f, "shiftX"), sy = child(f, "shiftY"), sz = child(f, "shiftZ");
				if (sx != null && sy != null && sz != null && component(f, "xzScale") instanceof Double xz && component(f, "yScale") instanceof Double ys) {
					return new FShifted(f, fast, sx, sy, sz, xz, ys);
				}
			}
			case "ShiftA" -> {
				return new FShift(f, fast, 0);
			}
			case "ShiftB" -> {
				return new FShift(f, fast, 1);
			}
			case "Shift" -> {
				return new FShift(f, fast, 2);
			}
			default -> {
			}
		}
		return f;
	}

	private Auto auto(DensityFunction inner) {
		Auto a = new Auto(inner, blend);
		autos.add(a);
		yFree.put(a, true);
		return a;
	}

	private static DensityFunction child(DensityFunction f, String name) {
		return component(f, name) instanceof DensityFunction d ? d : null;
	}

	/** harness: what a column cache wraps */
	static DensityFunction unwrap(DensityFunction f) {
		return f instanceof Auto a ? a.inner : f instanceof ColumnCache c ? c.inner : f;
	}

	/** harness: the y-dependent skeleton of a wrapped tree (column caches are leaves "2D") */
	static void describe(DensityFunction f, int depth, int maxDepth, StringBuilder sb, java.util.IdentityHashMap<DensityFunction, Integer> seen) {
		sb.append("  ".repeat(depth));
		Integer id = seen.get(f);
		if (id != null) {
			sb.append("^").append(id).append(' ').append(f.getClass().getSimpleName()).append(System.lineSeparator());
			return;
		}
		if (f instanceof Auto a) {
			sb.append(a.on ? a.quartKey ? "2D (cached per quart)" : "2D (cached)" : "2D").append(System.lineSeparator());
			return;
		}
		if (f instanceof ColumnCache cc) {
			sb.append(cc.flat ? cc.quart ? "2D (flat_cache, per quart)" : "2D (flat_cache)" : "2D (cache_2d)").append(System.lineSeparator());
			return;
		}
		String name = f.getClass().getSimpleName();
		seen.put(f, seen.size());
		sb.append('#').append(seen.size() - 1).append(' ').append(name);
		java.util.ArrayList<DensityFunction> kids = new java.util.ArrayList<>();
		switch (name) {
			case "PointCache" -> {
				if (((PointCache) f).single) {
					sb.append(" (single)");
				}
				kids.add(((PointCache) f).inner);
			}
			case "FastSpline", "FastTop" -> kids.addAll(children(f));
			case "Interpolated" -> kids.add(((Interpolated) f).inner);
			case "Constant" -> sb.append(' ').append(component(f, "value"));
			case "YClampedGradient" -> sb.append(' ').append(component(f, "fromY")).append("..").append(component(f, "toY")).append(": ").append(component(f, "fromValue")).append("..")
				.append(component(f, "toValue"));
			case "Noise" -> sb.append(" xz ").append(component(f, "xzScale")).append(" y ").append(component(f, "yScale"));
			case "ShiftedNoise" -> {
				sb.append(" xz ").append(component(f, "xzScale")).append(" y ").append(component(f, "yScale"));
				for (String c : new String[] {"shiftX", "shiftY", "shiftZ"}) {
					if (child(f, c) != null) {
						kids.add(child(f, c));
					}
				}
			}
			case "Clamp" -> {
				sb.append(' ').append(component(f, "minValue")).append("..").append(component(f, "maxValue"));
				kids.add(child(f, "input"));
			}
			case "Mapped" -> {
				sb.append(' ').append(component(f, "type"));
				kids.add(child(f, "input"));
			}
			case "MulOrAdd" -> {
				sb.append(' ').append(component(f, "specificType")).append(' ').append(component(f, "argument"));
				kids.add(child(f, "input"));
			}
			case "BlendDensity", "WeirdScaledSampler" -> kids.add(child(f, "input"));
			case "Ap2" -> {
				sb.append(' ').append(component(f, "type"));
				kids.add(child(f, "argument1"));
				kids.add(child(f, "argument2"));
			}
			case "RangeChoice" -> {
				sb.append(' ').append(component(f, "minInclusive")).append("..").append(component(f, "maxExclusive"));
				kids.add(child(f, "input"));
				kids.add(child(f, "whenInRange"));
				kids.add(child(f, "whenOutOfRange"));
			}
			case "FindTopSurface" -> {
				sb.append(" lower ").append(component(f, "lowerBound")).append(" cell ").append(component(f, "cellHeight"));
				kids.add(child(f, "upperBound"));
				kids.add(child(f, "density"));
			}
			case "Spline" -> {
				if (f instanceof DensityFunctions.Spline sp) {
					sp.spline().mapAll(c -> {
						kids.add(c.function().value());
						return c;
					});
				}
			}
			default -> {
				// (night 2) the lean nodes: their function fields (not the original they stand for) and their numbers
				if (f instanceof Stand && f.getClass().getEnclosingClass() == DensityWrap.class) {
					for (java.lang.reflect.Field fl : f.getClass().getDeclaredFields()) {
						try {
							fl.setAccessible(true);
							Object v = fl.get(f);
							if (v instanceof DensityFunction df) {
								kids.add(df);
							} else if (v instanceof Double || v instanceof Integer) {
								sb.append(' ').append(fl.getName()).append('=').append(v);
							}
						} catch (ReflectiveOperationException e) {
							// left out
						}
					}
					sb.append(" [").append(f.minValue()).append(", ").append(f.maxValue()).append(']');
				}
			}
		}
		sb.append(System.lineSeparator());
		if (depth >= maxDepth) {
			if (!kids.isEmpty()) {
				sb.append("  ".repeat(depth + 1)).append("...").append(System.lineSeparator());
			}
			return;
		}
		for (DensityFunction k : kids) {
			if (k != null) {
				describe(k, depth + 1, maxDepth, sb, seen);
			}
		}
	}

	static String markerType(DensityFunctions.MarkerOrMarked marker) {
		try {
			if (markerType == null) {
				Method m = DensityFunctions.MarkerOrMarked.class.getMethod("type");
				m.setAccessible(true);
				markerType = m;
			}
			Object t = markerType.invoke(marker);
			return ((net.minecraft.util.StringRepresentable) t).getSerializedName();
		} catch (ReflectiveOperationException e) {
			return "interpolated";
		}
	}

	/** reads a record component of one of DensityFunctions' private records (setup time only) */
	static Object component(Object record, String name) {
		try {
			Method m = record.getClass().getDeclaredMethod(name);
			m.setAccessible(true);
			return m.invoke(record);
		} catch (ReflectiveOperationException e) {
			return null;
		}
	}

	/**
	 * caches values per (x, z) (a small direct-mapped table: the corners of neighbouring noise cells and nearby columns
	 * stay cached); flat caches are evaluated at y = 0 like vanilla's
	 */
	static class ColumnCache implements DensityFunction {
		private static final int SIZE = 256;
		private final DensityFunction inner;
		private final boolean flat;
		private final long[] keys = new long[SIZE];
		private final double[] values = new double[SIZE];
		private final Ctx flatCtx = new Ctx();
		private final Blend blend;
		private int epoch;
		/** a flat cache read per quart column, at the quart's corner (the game's NoiseChunk.FlatCache) */
		final boolean quart;

		ColumnCache(DensityFunction inner, boolean flat, Blend blend, boolean quart) {
			this.inner = inner;
			this.flat = flat;
			this.blend = blend;
			this.quart = flat && quart;
			java.util.Arrays.fill(keys, Long.MIN_VALUE);
		}

		@Override
		public double compute(FunctionContext c) {
			if (epoch != blend.epoch) {
				// blending switched: a value kept from the other mode is another function's
				java.util.Arrays.fill(keys, Long.MIN_VALUE);
				epoch = blend.epoch;
			}
			int x = c.blockX(), z = c.blockZ();
			if (quart) {
				x &= ~3;
				z &= ~3;
			}
			long key = ((long) x << 32) | (z & 0xFFFFFFFFL);
			int i = (int) ((x * 0x9E3779B1L + z * 0x85EBCA77L) >>> 7) & (SIZE - 1);
			if (keys[i] != key) {
				double v;
				if (flat) {
					flatCtx.set(x, 0, z);
					v = inner.compute(flatCtx);
				} else {
					v = inner.compute(c);
				}
				keys[i] = key;
				values[i] = v;
			}
			return values[i];
		}

		@Override
		public void fillArray(double[] out, ContextProvider p) {
			p.fillAllDirectly(out, this);
		}

		@Override
		public DensityFunction mapAll(Visitor v) {
			return v.apply(new ColumnCache(inner.mapAll(v), flat, blend, quart));
		}

		@Override
		public double minValue() {
			return inner.minValue();
		}

		@Override
		public double maxValue() {
			return inner.maxValue();
		}

		@Override
		public KeyDispatchDataCodec<? extends DensityFunction> codec() {
			return inner.codec();
		}
	}

	/**
	 * a function that cannot depend on y, cached per column for the y-dependent function reading it: a few columns
	 * (the four corners of a noise cell while blending, the column being searched otherwise). Off where only y-free
	 * functions read it - their own cache holds the result.
	 */
	static class Auto implements DensityFunction {
		/**
		 * R152: slots per Auto (a power of 2; harness autoslots). 8 held the four corners of a cell only by luck of the
		 * hash - at blended levels each probe reads all four, and a collision computed a y-free subtree again. 32: level 3
		 * nodes 70 -> 58 ms, level 2 -6%, the same surfaces (r152_autoslots)
		 */
		static volatile int SLOTS = 32;
		private final DensityFunction inner;
		private final Blend blend;
		boolean needed;
		boolean on = true;
		/** its value is the same for a whole quart column: keyed by the quart */
		boolean quartKey;
		private int lastX = Integer.MIN_VALUE, lastZ;
		private double lastValue;
		private long[] keys;
		private double[] values;
		private int epoch;

		Auto(DensityFunction inner, Blend blend) {
			this.inner = inner;
			this.blend = blend;
		}

		@Override
		public double compute(FunctionContext c) {
			if (!on) {
				return inner.compute(c);
			}
			long[] k = keys;
			int slots = SLOTS;
			if (k == null || epoch != blend.epoch || k.length != slots) {
				if (k == null || k.length != slots) {
					k = keys = new long[slots];
					values = new double[slots];
				}
				java.util.Arrays.fill(k, Long.MIN_VALUE);
				epoch = blend.epoch;
				lastX = Integer.MIN_VALUE;
			}
			int x = c.blockX(), z = c.blockZ();
			if (quartKey) {
				x &= ~3;
				z &= ~3;
			}
			if (x == lastX && z == lastZ) {
				return lastValue; // the column of the call before (a surface search probes one column many times)
			}
			long key = ((long) x << 32) | (z & 0xFFFFFFFFL);
			int i = (int) ((x * 0x9E3779B1L + z * 0x85EBCA77L) >>> 7) & (k.length - 1);
			if (k[i] != key) {
				values[i] = inner.compute(c);
				k[i] = key;
			}
			lastX = x;
			lastZ = z;
			return lastValue = values[i];
		}

		@Override
		public void fillArray(double[] out, ContextProvider p) {
			p.fillAllDirectly(out, this);
		}

		@Override
		public DensityFunction mapAll(Visitor v) {
			return v.apply(new Auto(inner.mapAll(v), blend));
		}

		@Override
		public double minValue() {
			return inner.minValue();
		}

		@Override
		public double maxValue() {
			return inner.maxValue();
		}

		@Override
		public KeyDispatchDataCodec<? extends DensityFunction> codec() {
			return inner.codec();
		}
	}

	/**
	 * Vanilla's cell interpolation: the inner function is evaluated at the corners of the cell (cached) and blended
	 * trilinearly by the position inside it, as vanilla's NoiseChunk does for the same marker. Cells are aligned to
	 * multiples of the cell size in world coordinates, like vanilla's.
	 */
	static class Interpolated implements DensityFunction {
		private static final int SIZE = 1 << 14;
		private final DensityFunction inner;
		private final int w, h;
		private final Blend blend;
		private final long[] keys = new long[SIZE];
		private final double[] values = new double[SIZE];
		private final Ctx corner = new Ctx();

		Interpolated(DensityFunction inner, int w, int h, Blend blend) {
			this.inner = inner;
			this.w = w;
			this.h = h;
			this.blend = blend;
			java.util.Arrays.fill(keys, Long.MIN_VALUE);
		}

		private double corner(int x, int y, int z) {
			// keyed by cell index (24 + 24 + 16 bits: every reachable cell is distinct)
			long key = ((long) (Math.floorDiv(x, w) & 0xFFFFFF) << 40) | ((long) (Math.floorDiv(z, w) & 0xFFFFFF) << 16)
				| (Math.floorDiv(y, h) & 0xFFFF);
			int i = (int) ((x * 0x9E3779B1L + y * 0xC2B2AE3DL + z * 0x85EBCA77L) >>> 9) & (SIZE - 1);
			if (keys[i] != key) {
				values[i] = inner.compute(corner.set(x, y, z));
				keys[i] = key;
			}
			return values[i];
		}

		@Override
		public double compute(FunctionContext c) {
			if (!blend.on) {
				return inner.compute(c);
			}
			int x = c.blockX(), y = c.blockY(), z = c.blockZ();
			int x0 = Math.floorDiv(x, w) * w, y0 = Math.floorDiv(y, h) * h, z0 = Math.floorDiv(z, w) * w;
			double fx = (double) (x - x0) / w, fy = (double) (y - y0) / h, fz = (double) (z - z0) / w;
			double c000 = corner(x0, y0, z0);
			double c010 = fy > 0 ? corner(x0, y0 + h, z0) : c000;
			double c100 = fx > 0 ? corner(x0 + w, y0, z0) : c000;
			double c110 = fx > 0 && fy > 0 ? corner(x0 + w, y0 + h, z0) : (fx > 0 ? c100 : c010);
			double c001 = fz > 0 ? corner(x0, y0, z0 + w) : c000;
			double c011 = fz > 0 ? (fy > 0 ? corner(x0, y0 + h, z0 + w) : c001) : c010;
			double c101 = fz > 0 ? (fx > 0 ? corner(x0 + w, y0, z0 + w) : c001) : c100;
			double c111 = fz > 0 ? (fx > 0 && fy > 0 ? corner(x0 + w, y0 + h, z0 + w) : (fx > 0 ? c101 : c011)) : c110;
			return net.minecraft.util.Mth.lerp3(fx, fy, fz, c000, c100, c010, c110, c001, c101, c011, c111);
		}

		@Override
		public void fillArray(double[] out, ContextProvider p) {
			p.fillAllDirectly(out, this);
		}

		@Override
		public DensityFunction mapAll(Visitor v) {
			return v.apply(new Interpolated(inner.mapAll(v), w, h, blend));
		}

		@Override
		public double minValue() {
			return inner.minValue();
		}

		@Override
		public double maxValue() {
			return inner.maxValue();
		}

		@Override
		public KeyDispatchDataCodec<? extends DensityFunction> codec() {
			return inner.codec();
		}
	}

	/** caches the value for the last (x, y, z) */
	static class PointCache implements DensityFunction {
		private final DensityFunction inner;
		/** one reader: nothing to share */
		boolean single;
		private int lastX = Integer.MIN_VALUE;
		private int lastY;
		private int lastZ;
		private double value;

		PointCache(DensityFunction inner) {
			this.inner = inner;
		}

		@Override
		public double compute(FunctionContext c) {
			if (single) {
				return inner.compute(c);
			}
			int x = c.blockX(), y = c.blockY(), z = c.blockZ();
			if (x != lastX || y != lastY || z != lastZ) {
				value = inner.compute(c);
				lastX = x;
				lastY = y;
				lastZ = z;
			}
			return value;
		}

		@Override
		public void fillArray(double[] out, ContextProvider p) {
			p.fillAllDirectly(out, this);
		}

		@Override
		public DensityFunction mapAll(Visitor v) {
			return v.apply(new PointCache(inner.mapAll(v)));
		}

		@Override
		public double minValue() {
			return inner.minValue();
		}

		@Override
		public double maxValue() {
			return inner.maxValue();
		}

		@Override
		public KeyDispatchDataCodec<? extends DensityFunction> codec() {
			return inner.codec();
		}
	}

	/** harness A/B: the trees rebuilt from lean functions (read when a sampler is made) */
	static volatile boolean leanOn = true;
	private final boolean leanNodes = leanOn;
	private final java.util.IdentityHashMap<DensityFunction, DensityFunction> leaned = new java.util.IdentityHashMap<>();
	int leanMade, leanSkipped;

	/**
	 * the tree under f again, out of functions that do the game's arithmetic and nothing else. The game's own: an
	 * interface default method, a record accessor and an enum switch around every abs, clamp or sum (three calls where
	 * one will do); between them here: a point cache per registry reference (most read by one function only) and
	 * column caches switched off. A surface probe walked ~250 such objects; almost half of a far node's time. After
	 * {@link #finish()} (it knows which caches are read once). Functions it does not know stay as they are.
	 */
	DensityFunction lean(DensityFunction f) {
		if (!leanNodes || !auto) {
			return f;
		}
		DensityFunction r = leaned.get(f);
		if (r == null) {
			r = lean0(f);
			leaned.put(f, r);
		}
		return r;
	}

	private DensityFunction lean0(DensityFunction f) {
		if (f instanceof PointCache w) {
			if (w.single) {
				leanSkipped++;
				return lean(w.inner);
			}
			return new PointCache(lean(w.inner));
		}
		if (f instanceof Auto w) {
			if (!w.on) {
				leanSkipped++;
				return lean(w.inner);
			}
			Auto a = new Auto(lean(w.inner), blend);
			a.needed = true;
			a.quartKey = w.quartKey;
			return a;
		}
		if (f instanceof ColumnCache w) {
			return new ColumnCache(lean(w.inner), w.flat, blend, w.quart);
		}
		if (f instanceof Interpolated w) {
			return new Interpolated(lean(w.inner), w.w, w.h, blend);
		}
		if (f instanceof FastTop w) {
			return new FastTop(w.original, lean(w.density), lean(w.upperBound), w.lowerBound, w.cellHeight);
		}
		if (f instanceof FastSpline w) {
			java.util.ArrayList<DensityFunction> coords = new java.util.ArrayList<>();
			var cubic = w.spline.spline().mapAll(c -> {
				DensityFunction lc = lean(c.function().value());
				coords.add(lc);
				return new DensityFunctions.Spline.Coordinate(net.minecraft.core.Holder.direct(lc));
			});
			return new FastSpline(w.spline, cubic, coords);
		}
		if (f instanceof FShifted w) {
			return new FShifted(w.original, w.noise, lean(w.shiftX), lean(w.shiftY), lean(w.shiftZ), w.xzScale, w.yScale);
		}
		String name = f.getClass().getSimpleName();
		DensityFunction out = null;
		switch (name) {
			case "Ap2" -> {
				DensityFunction a = child(f, "argument1"), b = child(f, "argument2");
				Object type = component(f, "type");
				if (a != null && b != null && type != null) {
					DensityFunction la = lean(a), lb = lean(b);
					out = switch (type.toString()) {
						case "ADD" -> new LAdd(f, la, lb);
						case "MUL" -> new LMul(f, la, lb);
						case "MIN" -> new LMin(f, la, lb, b.minValue());
						case "MAX" -> new LMax(f, la, lb, b.maxValue());
						default -> null;
					};
				}
			}
			case "Mapped" -> {
				DensityFunction in = child(f, "input");
				Object type = component(f, "type");
				if (in != null && type != null) {
					DensityFunction li = lean(in);
					out = switch (type.toString()) {
						case "ABS" -> new LAbs(f, li);
						case "SQUARE" -> new LSquare(f, li);
						case "CUBE" -> new LCube(f, li);
						case "HALF_NEGATIVE" -> new LNegative(f, li, 0.5);
						case "QUARTER_NEGATIVE" -> new LNegative(f, li, 0.25);
						case "INVERT" -> new LInvert(f, li);
						case "SQUEEZE" -> new LSqueeze(f, li);
						default -> null;
					};
				}
			}
			case "Clamp" -> {
				DensityFunction in = child(f, "input");
				if (in != null && component(f, "minValue") instanceof Double lo && component(f, "maxValue") instanceof Double hi) {
					out = new LClamp(f, lean(in), lo, hi);
				}
			}
			case "MulOrAdd" -> {
				DensityFunction in = child(f, "input");
				Object type = component(f, "specificType");
				if (in != null && type != null && component(f, "argument") instanceof Double arg) {
					out = switch (type.toString()) {
						case "MUL" -> new LTimes(f, lean(in), arg);
						case "ADD" -> new LPlus(f, lean(in), arg);
						default -> null;
					};
				}
			}
			case "RangeChoice" -> {
				DensityFunction in = child(f, "input"), a = child(f, "whenInRange"), b = child(f, "whenOutOfRange");
				if (in != null && a != null && b != null && component(f, "minInclusive") instanceof Double lo && component(f, "maxExclusive") instanceof Double hi) {
					out = new LRange(f, lean(in), lo, hi, lean(a), lean(b));
				}
			}
			case "YClampedGradient" -> {
				if (component(f, "fromY") instanceof Integer y0 && component(f, "toY") instanceof Integer y1 && component(f, "fromValue") instanceof Double v0
					&& component(f, "toValue") instanceof Double v1) {
					out = new LGradient(f, y0, y1, v0, v1);
				}
			}
			case "BlendDensity" -> {
				// (the points sampled here carry no blender: Blender.empty().blendDensity returns its input)
				DensityFunction in = child(f, "input");
				if (in != null) {
					leanSkipped++;
					return lean(in);
				}
			}
			default -> {
			}
		}
		if (out == null) {
			return f;
		}
		leanMade++;
		return out;
	}

	/** argument1 + argument2 */
	static class LAdd extends Stand {
		private final DensityFunction a, b;

		LAdd(DensityFunction original, DensityFunction a, DensityFunction b) {
			super(original);
			this.a = a;
			this.b = b;
		}

		@Override
		public double compute(FunctionContext c) {
			return a.compute(c) + b.compute(c);
		}
	}

	/** argument1 * argument2, the second left alone when the first is 0 */
	static class LMul extends Stand {
		private final DensityFunction a, b;

		LMul(DensityFunction original, DensityFunction a, DensityFunction b) {
			super(original);
			this.a = a;
			this.b = b;
		}

		@Override
		public double compute(FunctionContext c) {
			double d = a.compute(c);
			return d == 0.0 ? 0.0 : d * b.compute(c);
		}
	}

	/** min, the second left alone when the first is under everything it can be */
	static class LMin extends Stand {
		private final DensityFunction a, b;
		private final double bMin;

		LMin(DensityFunction original, DensityFunction a, DensityFunction b, double bMin) {
			super(original);
			this.a = a;
			this.b = b;
			this.bMin = bMin;
		}

		@Override
		public double compute(FunctionContext c) {
			double d = a.compute(c);
			return d < bMin ? d : Math.min(d, b.compute(c));
		}
	}

	static class LMax extends Stand {
		private final DensityFunction a, b;
		private final double bMax;

		LMax(DensityFunction original, DensityFunction a, DensityFunction b, double bMax) {
			super(original);
			this.a = a;
			this.b = b;
			this.bMax = bMax;
		}

		@Override
		public double compute(FunctionContext c) {
			double d = a.compute(c);
			return d > bMax ? d : Math.max(d, b.compute(c));
		}
	}

	static class LAbs extends Stand {
		private final DensityFunction in;

		LAbs(DensityFunction original, DensityFunction in) {
			super(original);
			this.in = in;
		}

		@Override
		public double compute(FunctionContext c) {
			return Math.abs(in.compute(c));
		}
	}

	static class LSquare extends Stand {
		private final DensityFunction in;

		LSquare(DensityFunction original, DensityFunction in) {
			super(original);
			this.in = in;
		}

		@Override
		public double compute(FunctionContext c) {
			double d = in.compute(c);
			return d * d;
		}
	}

	static class LCube extends Stand {
		private final DensityFunction in;

		LCube(DensityFunction original, DensityFunction in) {
			super(original);
			this.in = in;
		}

		@Override
		public double compute(FunctionContext c) {
			double d = in.compute(c);
			return d * d * d;
		}
	}

	/** half_negative / quarter_negative */
	static class LNegative extends Stand {
		private final DensityFunction in;
		private final double factor;

		LNegative(DensityFunction original, DensityFunction in, double factor) {
			super(original);
			this.in = in;
			this.factor = factor;
		}

		@Override
		public double compute(FunctionContext c) {
			double d = in.compute(c);
			return d > 0.0 ? d : d * factor;
		}
	}

	static class LInvert extends Stand {
		private final DensityFunction in;

		LInvert(DensityFunction original, DensityFunction in) {
			super(original);
			this.in = in;
		}

		@Override
		public double compute(FunctionContext c) {
			return 1.0 / in.compute(c);
		}
	}

	static class LSqueeze extends Stand {
		private final DensityFunction in;

		LSqueeze(DensityFunction original, DensityFunction in) {
			super(original);
			this.in = in;
		}

		@Override
		public double compute(FunctionContext c) {
			double d = in.compute(c);
			double e = d < -1.0 ? -1.0 : Math.min(d, 1.0);
			return e / 2.0 - e * e * e / 24.0;
		}
	}

	static class LClamp extends Stand {
		private final DensityFunction in;
		private final double lo, hi;

		LClamp(DensityFunction original, DensityFunction in, double lo, double hi) {
			super(original);
			this.in = in;
			this.lo = lo;
			this.hi = hi;
		}

		@Override
		public double compute(FunctionContext c) {
			double d = in.compute(c);
			return d < lo ? lo : Math.min(d, hi);
		}
	}

	static class LTimes extends Stand {
		private final DensityFunction in;
		private final double argument;

		LTimes(DensityFunction original, DensityFunction in, double argument) {
			super(original);
			this.in = in;
			this.argument = argument;
		}

		@Override
		public double compute(FunctionContext c) {
			return in.compute(c) * argument;
		}
	}

	static class LPlus extends Stand {
		private final DensityFunction in;
		private final double argument;

		LPlus(DensityFunction original, DensityFunction in, double argument) {
			super(original);
			this.in = in;
			this.argument = argument;
		}

		@Override
		public double compute(FunctionContext c) {
			return in.compute(c) + argument;
		}
	}

	static class LRange extends Stand {
		private final DensityFunction in, inRange, outOfRange;
		private final double lo, hi;

		LRange(DensityFunction original, DensityFunction in, double lo, double hi, DensityFunction inRange, DensityFunction outOfRange) {
			super(original);
			this.in = in;
			this.lo = lo;
			this.hi = hi;
			this.inRange = inRange;
			this.outOfRange = outOfRange;
		}

		@Override
		public double compute(FunctionContext c) {
			double d = in.compute(c);
			return d >= lo && d < hi ? inRange.compute(c) : outOfRange.compute(c);
		}
	}

	/** y_clamped_gradient: Mth.clampedMap(y, fromY, toY, fromValue, toValue) */
	static final class LGradient extends Stand {
		private final double fromY, toY, fromValue, toValue;

		LGradient(DensityFunction original, int fromY, int toY, double fromValue, double toValue) {
			super(original);
			this.fromY = fromY;
			this.toY = toY;
			this.fromValue = fromValue;
			this.toValue = toValue;
		}

		@Override
		public double compute(FunctionContext c) {
			double t = ((double) c.blockY() - fromY) / (toY - fromY);
			return t < 0.0 ? fromValue : t > 1.0 ? toValue : fromValue + t * (toValue - fromValue);
		}
	}

	/** what the fast noise functions share: everything but compute goes to the function they stand for */
	abstract static class Stand implements DensityFunction {
		final DensityFunction original;
		private final double min, max;

		Stand(DensityFunction original) {
			this.original = original;
			this.min = original.minValue();
			this.max = original.maxValue();
		}

		@Override
		public void fillArray(double[] out, ContextProvider p) {
			p.fillAllDirectly(out, this);
		}

		@Override
		public DensityFunction mapAll(Visitor v) {
			return original.mapAll(v);
		}

		@Override
		public double minValue() {
			return min;
		}

		@Override
		public double maxValue() {
			return max;
		}

		@Override
		public KeyDispatchDataCodec<? extends DensityFunction> codec() {
			return original.codec();
		}
	}

	/** DensityFunctions.Noise */
	static final class FNoise extends Stand {
		private final NoiseMemo noise;
		private final double xzScale, yScale;

		FNoise(DensityFunction original, NoiseMemo noise, double xzScale, double yScale) {
			super(original);
			this.noise = noise;
			this.xzScale = xzScale;
			this.yScale = yScale;
		}

		@Override
		public double compute(FunctionContext c) {
			return noise.getValue((double) c.blockX() * xzScale, (double) c.blockY() * yScale, (double) c.blockZ() * xzScale);
		}
	}

	/** DensityFunctions.ShiftedNoise */
	static class FShifted extends Stand {
		private final NoiseMemo noise;
		final DensityFunction shiftX, shiftY, shiftZ;
		private final double xzScale, yScale;

		FShifted(DensityFunction original, NoiseMemo noise, DensityFunction shiftX, DensityFunction shiftY, DensityFunction shiftZ, double xzScale, double yScale) {
			super(original);
			this.noise = noise;
			this.shiftX = shiftX;
			this.shiftY = shiftY;
			this.shiftZ = shiftZ;
			this.xzScale = xzScale;
			this.yScale = yScale;
		}

		@Override
		public double compute(FunctionContext c) {
			double d = (double) c.blockX() * xzScale + shiftX.compute(c);
			double e = (double) c.blockY() * yScale + shiftY.compute(c);
			double f = (double) c.blockZ() * xzScale + shiftZ.compute(c);
			return noise.getValue(d, e, f);
		}
	}

	/** DensityFunctions.ShiftA (0), ShiftB (1), Shift (2): offsetNoise(x / 4, y / 4, z / 4) * 4 at their own points */
	static final class FShift extends Stand {
		private final NoiseMemo noise;
		private final int kind;

		FShift(DensityFunction original, NoiseMemo noise, int kind) {
			super(original);
			this.noise = noise;
			this.kind = kind;
		}

		@Override
		public double compute(FunctionContext c) {
			double x, y, z;
			if (kind == 0) {
				x = c.blockX();
				y = 0.0;
				z = c.blockZ();
			} else if (kind == 1) {
				x = c.blockZ();
				y = c.blockX();
				z = 0.0;
			} else {
				x = c.blockX();
				y = c.blockY();
				z = c.blockZ();
			}
			return noise.getValue(x * 0.25, y * 0.25, z * 0.25) * 4.0;
		}
	}

	/**
	 * Night 2: DensityFunctions.EndIslandDensityFunction, the same numbers faster. Vanilla scans 25 x 25 chunk cells per
	 * call and samples the simplex noise in each (is an island centred there?) - 56% of the End's seed sampling: far End
	 * nodes sample four points a column. Here (1) whether a cell holds an island is kept per cell (neighbouring samples'
	 * windows share most of their cells), and (2) cells too far away to lift the value above its -100 floor are not looked
	 * at (an island there gives 100 - dist * size with size >= 9 and dist >= sqrt(500): under -100, clamped to -100, and
	 * max(doffs, -100) is doffs - which is clamped to -100 or more, or NaN). Everything else: vanilla's arithmetic in
	 * vanilla's order (ints, floats, Mth), so the same bits (harness endcheck)
	 */
	static final class FastEndIslands extends Stand {
		private final net.minecraft.world.level.levelgen.synth.SimplexNoise noise;
		/** cell (x << 32 | z) and 0 empty / 1 no island / 2 island, direct mapped (one sampler per thread: no sharing) */
		private final long[] cellKeys = new long[1 << 16];
		private final byte[] cellVals = new byte[1 << 16];
		private static final boolean[] NEAR = new boolean[25 * 25];

		static {
			for (int xo = -12; xo <= 12; xo++) {
				for (int zo = -12; zo <= 12; zo++) {
					long ax = Math.max(0, 2 * Math.abs(xo) - 1), az = Math.max(0, 2 * Math.abs(zo) - 1);
					NEAR[(xo + 12) * 25 + zo + 12] = ax * ax + az * az < 500;
				}
			}
		}

		FastEndIslands(DensityFunction original, net.minecraft.world.level.levelgen.synth.SimplexNoise noise) {
			super(original);
			this.noise = noise;
		}

		static net.minecraft.world.level.levelgen.synth.SimplexNoise noiseOf(DensityFunction f) {
			try {
				java.lang.reflect.Field fl = f.getClass().getDeclaredField("islandNoise");
				fl.setAccessible(true);
				return (net.minecraft.world.level.levelgen.synth.SimplexNoise) fl.get(f);
			} catch (ReflectiveOperationException | RuntimeException e) {
				return null;
			}
		}

		/** vanilla: islandNoise.getValue(x, z) < -0.9F, kept per cell */
		private boolean island(long x, long z) {
			long key = (x << 32) | (z & 0xFFFFFFFFL); // (x, z) are ints widened: every cell its own key
			int i = (int) ((key * 0x9E3779B97F4A7C15L) >>> 48);
			byte e = cellVals[i];
			if (e != 0 && cellKeys[i] == key) {
				return e == 2;
			}
			boolean v = noise.getValue((double) x, (double) z) < (double) -0.9F;
			cellKeys[i] = key;
			cellVals[i] = (byte) (v ? 2 : 1);
			return v;
		}

		/** vanilla's getHeightValue (the same operations in the same order), with the two shortcuts above */
		float heightValue(int sectionX, int sectionZ) {
			int chunkX = sectionX / 2;
			int chunkZ = sectionZ / 2;
			int subSectionX = sectionX % 2;
			int subSectionZ = sectionZ % 2;
			float doffs = 100.0F - net.minecraft.util.Mth.sqrt(sectionX * sectionX + sectionZ * sectionZ) * 8.0F;
			doffs = net.minecraft.util.Mth.clamp(doffs, -100.0F, 80.0F);
			for (int xo = -12; xo <= 12; xo++) {
				for (int zo = -12; zo <= 12; zo++) {
					if (!NEAR[(xo + 12) * 25 + zo + 12]) {
						continue;
					}
					long totalChunkX = chunkX + xo;
					long totalChunkZ = chunkZ + zo;
					if (totalChunkX * totalChunkX + totalChunkZ * totalChunkZ > 4096L && island(totalChunkX, totalChunkZ)) {
						float islandSize = (net.minecraft.util.Mth.abs((float) totalChunkX) * 3439.0F + net.minecraft.util.Mth.abs((float) totalChunkZ) * 147.0F) % 13.0F + 9.0F;
						float xd = subSectionX - xo * 2;
						float zd = subSectionZ - zo * 2;
						float newDoffs = 100.0F - net.minecraft.util.Mth.sqrt(xd * xd + zd * zd) * islandSize;
						newDoffs = net.minecraft.util.Mth.clamp(newDoffs, -100.0F, 80.0F);
						doffs = Math.max(doffs, newDoffs);
					}
				}
			}
			return doffs;
		}

		@Override
		public double compute(FunctionContext c) {
			return (heightValue(c.blockX() / 8, c.blockZ() / 8) - 8.0) / 128.0;
		}
	}

	/** harness: FastEndIslands against the game's function at random points; "ALL THE SAME" or the first difference */
	public static String endCheck(DensityFunction vanilla, int samples) {
		net.minecraft.world.level.levelgen.synth.SimplexNoise n = FastEndIslands.noiseOf(vanilla);
		if (n == null) {
			return "endcheck: no end islands function";
		}
		FastEndIslands fast = new FastEndIslands(vanilla, n);
		java.util.Random r = new java.util.Random(4242);
		Ctx c = new Ctx();
		long tVan = 0, tFast = 0, diff = 0;
		String first = "";
		// (the game's own compute, not the one EndIslandsFastMixin gives it)
		boolean vanillaFast = FastNoise.vanillaEndOn;
		FastNoise.vanillaEndOn = false;
		try {
		for (int i = 0; i < samples; i++) {
			// near the middle, the rings, and far out (int overflow bands past 370,720 blocks), in walks of neighbours
			int range = i % 3 == 0 ? 4000 : i % 3 == 1 ? 400_000 : 29_000_000;
			int x0 = r.nextInt(2 * range) - range, z0 = r.nextInt(2 * range) - range, step = 1 << r.nextInt(12);
			for (int k = 0; k < 8; k++) {
				c.set(x0 + k * step, 64, z0 + (k * step) / 2);
				long t0 = System.nanoTime();
				double a = vanilla.compute(c);
				long t1 = System.nanoTime();
				double b = fast.compute(c);
				long t2 = System.nanoTime();
				tVan += t1 - t0;
				tFast += t2 - t1;
				if (Double.doubleToRawLongBits(a) != Double.doubleToRawLongBits(b)) {
					if (diff++ == 0) {
						first = " first at " + c.x + " " + c.z + ": " + a + " vs " + b;
					}
				}
			}
		}
		} finally {
			FastNoise.vanillaEndOn = vanillaFast;
		}
		return String.format(java.util.Locale.ROOT, "endcheck: %d points, %s, vanilla %.0f ns, fast %.0f ns a point%s", samples * 8L,
			diff == 0 ? "ALL THE SAME" : diff + " DIFFERENT", tVan / (samples * 8.0), tFast / (samples * 8.0), first);
	}

	/** vanilla's spline function with one reused point object (DensityFunctions.Spline makes a Point per call) */
	static class FastSpline implements DensityFunction {
		final DensityFunctions.Spline spline;
		private final net.minecraft.util.CubicSpline<DensityFunctions.Spline.Point, DensityFunctions.Spline.Coordinate> cubic;
		final java.util.List<DensityFunction> coords;
		private final Ctx ctx = new Ctx();
		private final DensityFunctions.Spline.Point point = new DensityFunctions.Spline.Point(ctx);
		/** night 2: the spline as SplineNode / SplineConst (their own call sites for the Specializer), null = the game's */
		private final DensityFunction root;

		FastSpline(DensityFunctions.Spline spline, java.util.List<DensityFunction> coords) {
			this(spline, spline.spline(), coords);
		}

		/** the spline's values with other coordinate functions (the same ones, rebuilt lean) */
		FastSpline(DensityFunctions.Spline spline, net.minecraft.util.CubicSpline<DensityFunctions.Spline.Point, DensityFunctions.Spline.Coordinate> cubic,
			java.util.List<DensityFunction> coords) {
			this.spline = spline;
			this.cubic = cubic;
			this.coords = coords;
			this.root = splinePortOn ? portSpline(cubic) : null;
		}

		@Override
		public double compute(FunctionContext c) {
			ctx.set(c.blockX(), c.blockY(), c.blockZ());
			if (root != null) {
				return root.compute(ctx); // (the float, widened: as Spline.compute's f2d)
			}
			return cubic.apply(point);
		}

		@Override
		public void fillArray(double[] out, ContextProvider p) {
			p.fillAllDirectly(out, this);
		}

		@Override
		public DensityFunction mapAll(Visitor v) {
			return spline.mapAll(v);
		}

		@Override
		public double minValue() {
			return spline.minValue();
		}

		@Override
		public double maxValue() {
			return spline.maxValue();
		}

		@Override
		public KeyDispatchDataCodec<? extends DensityFunction> codec() {
			return spline.codec();
		}
	}

	/** harness A/B (night 2): splines through SplineNode (read when a sampler is made) */
	static volatile boolean splinePortOn = true;

	/** a spline as SplineNode / SplineConst, or null where it holds something else (the game's then) */
	static DensityFunction portSpline(net.minecraft.util.CubicSpline<DensityFunctions.Spline.Point, DensityFunctions.Spline.Coordinate> s) {
		if (s instanceof net.minecraft.util.CubicSpline.Constant<DensityFunctions.Spline.Point, DensityFunctions.Spline.Coordinate> k) {
			return new SplineConst(k.value());
		}
		if (s instanceof net.minecraft.util.CubicSpline.Multipoint<DensityFunctions.Spline.Point, DensityFunctions.Spline.Coordinate> m
			&& m.coordinate() instanceof DensityFunctions.Spline.Coordinate co) {
			java.util.List<net.minecraft.util.CubicSpline<DensityFunctions.Spline.Point, DensityFunctions.Spline.Coordinate>> vs = m.values();
			DensityFunction[] vals = new DensityFunction[vs.size()];
			for (int i = 0; i < vals.length; i++) {
				vals[i] = portSpline(vs.get(i));
				if (vals[i] == null) {
					return null;
				}
			}
			if (m.locations().length != vals.length || m.derivatives().length != vals.length || vals.length == 0) {
				return null;
			}
			return new SplineNode(co.function().value(), m.locations(), m.derivatives(), vals);
		}
		return null;
	}

	/** CubicSpline.Constant: its value (widened, as every spline result is read) */
	static final class SplineConst implements DensityFunction {
		final float value;

		SplineConst(float value) {
			this.value = value;
		}

		@Override
		public double compute(FunctionContext c) {
			return value;
		}

		@Override
		public void fillArray(double[] out, ContextProvider p) {
			p.fillAllDirectly(out, this);
		}

		@Override
		public DensityFunction mapAll(Visitor v) {
			return v.apply(this);
		}

		@Override
		public double minValue() {
			return value;
		}

		@Override
		public double maxValue() {
			return value;
		}

		@Override
		public KeyDispatchDataCodec<? extends DensityFunction> codec() {
			return DensityFunctions.constant(value).codec();
		}
	}

	/**
	 * Night 2: CubicSpline.Multipoint.apply written out from the game's bytecode - its float arithmetic in its order
	 * (Mth.binarySearch, linearExtend, Mth.lerp inlined as they are), the coordinate a Spline.Coordinate's
	 * (float) function.compute(context). compute returns the float widened; a parent narrows it back (exact both ways).
	 * Its own class per position (Specializer): its coordinate call no longer goes through the game's shared code
	 */
	static class SplineNode implements DensityFunction {
		final DensityFunction coord;
		private final float[] loc, der;
		final DensityFunction[] vals;

		SplineNode(DensityFunction coord, float[] loc, float[] der, DensityFunction[] vals) {
			this.coord = coord;
			this.loc = loc;
			this.der = der;
			this.vals = vals;
		}

		@Override
		public double compute(FunctionContext c) {
			float f = (float) coord.compute(c);
			float[] l = loc;
			// Mth.binarySearch(0, length, i -> f < l[i]) - 1
			int from = 0, len = l.length;
			while (len > 0) {
				int half = len / 2;
				int mid = from + half;
				if (f < l[mid]) {
					len = half;
				} else {
					from = mid + 1;
					len -= half + 1;
				}
			}
			int i = from - 1;
			int j = l.length - 1;
			if (i < 0) {
				float v = (float) vals[0].compute(c);
				float d = der[0];
				return d == 0.0F ? v : v + d * (f - l[0]);
			}
			if (i == j) {
				float v = (float) vals[j].compute(c);
				float d = der[j];
				return d == 0.0F ? v : v + d * (f - l[j]);
			}
			float g = l[i];
			float h = l[i + 1];
			float k = (f - g) / (h - g);
			float dl = der[i];
			float dm = der[i + 1];
			float n = (float) vals[i].compute(c);
			float o = (float) vals[i + 1].compute(c);
			float p = dl * (h - g) - (o - n);
			float q = -dm * (h - g) + (o - n);
			// Mth.lerp(k, n, o) + k * (1 - k) * Mth.lerp(k, p, q); lerp(d, a, b) = a + d * (b - a)
			float lo = n + k * (o - n);
			float lq = p + k * (q - p);
			return lo + k * (1.0F - k) * lq;
		}

		@Override
		public void fillArray(double[] out, ContextProvider p) {
			p.fillAllDirectly(out, this);
		}

		@Override
		public DensityFunction mapAll(Visitor v) {
			return v.apply(this);
		}

		@Override
		public double minValue() {
			return Double.NEGATIVE_INFINITY;
		}

		@Override
		public double maxValue() {
			return Double.POSITIVE_INFINITY;
		}

		@Override
		public KeyDispatchDataCodec<? extends DensityFunction> codec() {
			throw new UnsupportedOperationException("internal");
		}
	}

	/** vanilla's find_top_surface walk with one reused context (DensityFunctions.FindTopSurface makes one per step) */
	static class FastTop implements DensityFunction {
		private final DensityFunction original;
		final DensityFunction density, upperBound;
		private final int lowerBound, cellHeight;
		private final Ctx ctx = new Ctx();

		FastTop(DensityFunction original, DensityFunction density, DensityFunction upperBound, int lowerBound, int cellHeight) {
			this.original = original;
			this.density = density;
			this.upperBound = upperBound;
			this.lowerBound = lowerBound;
			this.cellHeight = cellHeight;
		}

		@Override
		public double compute(FunctionContext c) {
			int top = net.minecraft.util.Mth.floor(upperBound.compute(c) / (double) cellHeight) * cellHeight;
			if (top <= lowerBound) {
				return lowerBound;
			}
			int x = c.blockX(), z = c.blockZ();
			for (int y = top; y >= lowerBound; y -= cellHeight) {
				if (density.compute(ctx.set(x, y, z)) > 0.0) {
					return y;
				}
			}
			return lowerBound;
		}

		@Override
		public void fillArray(double[] out, ContextProvider p) {
			p.fillAllDirectly(out, this);
		}

		@Override
		public DensityFunction mapAll(Visitor v) {
			return original.mapAll(v);
		}

		@Override
		public double minValue() {
			return original.minValue();
		}

		@Override
		public double maxValue() {
			return original.maxValue();
		}

		@Override
		public KeyDispatchDataCodec<? extends DensityFunction> codec() {
			return original.codec();
		}
	}

	/** mutable evaluation point (one per thread) */
	static final class Ctx implements DensityFunction.FunctionContext {
		int x, y, z;

		Ctx set(int x, int y, int z) {
			this.x = x;
			this.y = y;
			this.z = z;
			return this;
		}

		@Override
		public int blockX() {
			return x;
		}

		@Override
		public int blockY() {
			return y;
		}

		@Override
		public int blockZ() {
			return z;
		}
	}
}
