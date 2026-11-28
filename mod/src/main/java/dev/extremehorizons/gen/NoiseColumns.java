package dev.extremehorizons.gen;

import java.lang.ref.WeakReference;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseRouter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Per-column caches inside the game's own NoiseChunk, for the parts of a noise router that cannot depend on y.
 *
 * <p>The game computes a chunk's terrain per block for everything outside an {@code interpolated} marker (98 304
 * positions in an overworld chunk), per cell corner inside one (1 225), and per probed y in a surface search. A
 * function made of 2D noises, flat caches, splines over them and arithmetic gives the same value at every y of a
 * column, yet unless the data pack wrapped it in a 2D cache itself it is computed again each time. Tectonic wraps
 * none of its spline stacks: a third of the game's chunk generation time went into splines whose result was already
 * known (results/1110-033938-U_cold6, Worker-Main: Spline.compute 37 %).
 *
 * <p>{@link #marked} returns the router with a {@link Mark} around each such function that a y-dependent function
 * reads; NoiseChunk's wrap pass turns a mark into a {@link Column} of its own (mixin), which keeps the value of the
 * columns of the noise cell in work. Same inputs, same arithmetic, same order within the function: the same bits
 * (harness colcheck compares every block, biome and preliminary surface level with the caches off and on).
 *
 * <p>What counts as y-free is decided conservatively, from the game's own function classes only. Anything unknown,
 * anything that keeps a history ({@code cache_once}, an interpolator, a cell cache), a y gradient, a 3D noise, the
 * beardifier and blend_density make a function and everything above it y-dependent: it is left exactly as it was.
 */
public final class NoiseColumns {
	private static final Logger LOG = LoggerFactory.getLogger("ExtremeHorizons");
	private static final String VANILLA = "net.minecraft.world.level.levelgen.DensityFunctions$";
	/** a function cheaper than this is not worth a lookup (two flat caches and an add) */
	private static final int MIN_COST = 4;

	/** config fastVanillaColumns */
	public static volatile boolean on = true;
	/** harness: this thread gets routers as they are (its A/B half without the caches) */
	public static volatile Thread offThread;
	/** harness: the report names what keeps splines y-dependent */
	public static volatile boolean explain;
	/** harness: columns made since the game started */
	public static final AtomicInteger COLUMNS = new AtomicInteger();
	/** what the last router marked came to (log / harness) */
	public static volatile String lastReport = "none marked yet";

	private static final AtomicInteger IDS = new AtomicInteger();
	private static final Object LOCK = new Object();
	private static volatile Entry[] entries = new Entry[0];

	private record Entry(WeakReference<NoiseRouter> key, NoiseRouter marked) {
	}

	private NoiseColumns() {
	}

	/** the router with its y-free functions marked (the same router where there is nothing to mark, or while off) */
	public static NoiseRouter marked(NoiseRouter router) {
		if (!on || router == null || Thread.currentThread() == offThread) {
			return router;
		}
		for (Entry e : entries) {
			if (e.key.get() == router) {
				return e.marked;
			}
		}
		synchronized (LOCK) {
			Entry[] old = entries;
			for (Entry e : old) {
				if (e.key.get() == router) {
					return e.marked;
				}
			}
			NoiseRouter m = router;
			try {
				m = new Marker().mark(router);
			} catch (Throwable t) {
				LOG.warn("[EH] column caches for the game's noise: left off for a router ({})", t.toString());
			}
			ArrayList<Entry> keep = new ArrayList<>(old.length + 2);
			for (Entry e : old) {
				if (e.key.get() != null) {
					keep.add(e);
				}
			}
			keep.add(new Entry(new WeakReference<>(router), m));
			if (m != router) {
				keep.add(new Entry(new WeakReference<>(m), m)); // handed back in: it is marked already
			}
			entries = keep.toArray(new Entry[0]);
			return m;
		}
	}

	/** harness: forget the marked routers (the next NoiseChunk marks again) */
	public static void reset() {
		synchronized (LOCK) {
			entries = new Entry[0];
		}
	}

	/** the name of one of the game's own density function classes ("Ap2", "Spline"), or null for any other class */
	private static String vanillaName(DensityFunction f) {
		String n = f.getClass().getName();
		return n.startsWith(VANILLA) ? n.substring(VANILLA.length()) : null;
	}

	/** "flat_cache", "cache_2d", ... for one of the game's markers; null for anything else */
	private static String marker(DensityFunction f) {
		return f instanceof DensityFunctions.MarkerOrMarked m && "Marker".equals(vanillaName(f)) ? DensityWrap.markerType(m) : null;
	}

	/** the functions a function reads; empty for a leaf and for a class not known here */
	private static List<DensityFunction> kids(DensityFunction f) {
		if (f instanceof Mark m) {
			return List.of(m.inner);
		}
		if (f instanceof DensityFunctions.HolderHolder h) {
			return List.of(h.function().value());
		}
		String name = vanillaName(f);
		if (name == null) {
			return List.of();
		}
		if (name.equals("Marker")) {
			return f instanceof DensityFunctions.MarkerOrMarked m ? List.of(m.wrapped()) : List.of();
		}
		String[] names = switch (name) {
			case "Clamp", "Mapped", "MulOrAdd", "BlendDensity", "WeirdScaledSampler" -> new String[] {"input"};
			case "Ap2" -> new String[] {"argument1", "argument2"};
			case "RangeChoice" -> new String[] {"input", "whenInRange", "whenOutOfRange"};
			case "ShiftedNoise" -> new String[] {"shiftX", "shiftY", "shiftZ"};
			case "FindTopSurface" -> new String[] {"density", "upperBound"};
			default -> new String[0];
		};
		ArrayList<DensityFunction> kids = new ArrayList<>(4);
		for (String n : names) {
			if (!(DensityWrap.component(f, n) instanceof DensityFunction c)) {
				return List.of(); // not the record expected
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

	/** one pass over a router: marks every y-free function, then switches on the ones a y-dependent function reads */
	private static final class Marker implements DensityFunction.Visitor {
		private final HashMap<DensityFunction, DensityFunction> memo = new HashMap<>();
		private final IdentityHashMap<DensityFunction, Boolean> free = new IdentityHashMap<>();
		private final IdentityHashMap<DensityFunction, int[]> cost = new IdentityHashMap<>();
		private final IdentityHashMap<DensityFunction, Boolean> plainDensity = new IdentityHashMap<>();
		private final IdentityHashMap<DensityFunction, Integer> state = new IdentityHashMap<>();
		private final ArrayList<Mark> marks = new ArrayList<>();

		NoiseRouter mark(NoiseRouter router) throws ReflectiveOperationException {
			long t0 = System.nanoTime();
			NoiseRouter out = router.mapAll(this);
			int roots = 0;
			for (RecordComponent rc : NoiseRouter.class.getRecordComponents()) {
				if (rc.getType() == DensityFunction.class) {
					// read at any y by whoever holds the router
					walk((DensityFunction) rc.getAccessor().invoke(out), true);
					roots++;
				}
			}
			int kept = 0;
			for (Mark m : marks) {
				kept += m.on ? 1 : 0;
			}
			String report = kept + " of " + marks.size() + " y-free functions cached per column (" + roots + " roots, " + state.size() + " functions, "
				+ (System.nanoTime() - t0) / 1_000_000 + " ms)";
			if (explain) {
				// what makes the splines that stay y-dependent so: the lowest y-dependent function under each
				java.util.TreeMap<String, Integer> causes = new java.util.TreeMap<>();
				for (DensityFunction f : state.keySet()) {
					if ("Spline".equals(vanillaName(f)) && !free(f)) {
						java.util.Set<String> seen = new java.util.TreeSet<>();
						causes(f, seen, 0);
						causes.merge(String.join("+", seen), 1, Integer::sum);
					}
				}
				report += " | y-dependent splines by cause: " + causes;
			}
			lastReport = report;
			LOG.info("[EH] column caches for the game's noise: {}", report);
			return kept == 0 ? router : out;
		}

		@Override
		public DensityFunction apply(DensityFunction f) {
			// equal functions (a reference used in several places) get one mark, so one column cache
			DensityFunction m = memo.get(f);
			if (m == null) {
				m = wrap(f);
				memo.put(f, m);
			}
			return m;
		}

		private DensityFunction wrap(DensityFunction f) {
			if (f instanceof Mark || f instanceof DensityFunctions.HolderHolder || "flat_cache".equals(marker(f))) {
				return f; // a reference: what it points at had its turn; a flat cache is a table already
			}
			if (free(f)) {
				int[] c = cost(f);
				if (c[0] >= MIN_COST && c[1] > 0) {
					Mark m = new Mark(IDS.incrementAndGet(), f, false);
					marks.add(m);
					free.put(m, Boolean.TRUE);
					return m;
				}
			}
			return f;
		}

		private void causes(DensityFunction f, java.util.Set<String> out, int depth) {
			boolean leaf = true;
			for (DensityFunction k : kids(f)) {
				if (!free(k)) {
					leaf = false;
					if (depth < 400) {
						causes(k, out, depth + 1);
					}
				}
			}
			if (leaf) {
				String name = vanillaName(f);
				out.add(name == null ? f.getClass().getName() : name.equals("Marker") ? String.valueOf(marker(f)) : name);
			}
		}

		/** cannot depend on y, and returns the same value however often and in whatever order it is asked */
		private boolean free(DensityFunction f) {
			Boolean known = free.get(f);
			if (known != null) {
				return known;
			}
			boolean r = computeFree(f);
			free.put(f, r);
			return r;
		}

		private boolean computeFree(DensityFunction f) {
			if (f instanceof Mark) {
				return true;
			}
			if (f instanceof DensityFunctions.HolderHolder h) {
				return free(h.function().value());
			}
			String name = vanillaName(f);
			if (name == null) {
				return false;
			}
			switch (name) {
				case "Constant", "BlendAlpha", "BlendOffset", "ShiftA", "ShiftB", "EndIslandDensityFunction" -> {
					return true;
				}
				case "Noise" -> {
					// y * 0.0 is a zero of either sign, and both give the same sample (FastNoise: the octave adds its own offset)
					return DensityWrap.component(f, "yScale") instanceof Double ys && ys == 0.0;
				}
				case "Marker" -> {
					// a flat cache is a table of its function at y = 0 inside the chunk and the function itself outside: 2D only
					// if the function is. cache_once, interpolated and cache_all_in_cell answer from what they were asked before
					String type = marker(f);
					if (!"flat_cache".equals(type) && !"cache_2d".equals(type)) {
						return false;
					}
				}
				case "ShiftedNoise" -> {
					if (!(DensityWrap.component(f, "yScale") instanceof Double ys && ys == 0.0)) {
						return false;
					}
				}
				case "Clamp", "Mapped", "MulOrAdd", "Ap2", "RangeChoice", "Spline" -> {
				}
				case "FindTopSurface" -> {
					// walks y itself, from where its upper bound says, asking the density at single points
					return DensityWrap.component(f, "upperBound") instanceof DensityFunction up && free(up)
						&& DensityWrap.component(f, "density") instanceof DensityFunction d && plainDensity(d);
				}
				default -> {
					return false; // y gradients, 3D noises, blend_density, the beardifier, anything else
				}
			}
			List<DensityFunction> kids = kids(f);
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

		/**
		 * a density a surface search may be cached over: every function in it is the game's own and none is a 2D cache
		 * around something y-dependent (that one answers with whichever y it was asked first: how often the search runs
		 * would show)
		 */
		private boolean plainDensity(DensityFunction f) {
			Boolean known = plainDensity.get(f);
			if (known != null) {
				return known;
			}
			boolean r;
			if (f instanceof Mark) {
				r = true;
			} else if (f instanceof DensityFunctions.HolderHolder h) {
				r = plainDensity(h.function().value());
			} else {
				String name = vanillaName(f);
				if (name == null) {
					r = false;
				} else if (name.equals("Marker") && "cache_2d".equals(marker(f)) && !free(f)) {
					r = false;
				} else if (name.equals("FindTopSurface") && !free(f)) {
					r = false;
				} else {
					r = true;
					for (DensityFunction k : kids(f)) {
						r = r && plainDensity(k);
					}
				}
			}
			plainDensity.put(f, r);
			return r;
		}

		/** {rough cost of one evaluation, noises / splines / tables / searches in it} */
		private int[] cost(DensityFunction f) {
			int[] known = cost.get(f);
			if (known != null) {
				return known;
			}
			int c = 0, real = 0;
			String name = vanillaName(f);
			if (name != null) {
				switch (name) {
					case "Constant", "BlendAlpha", "BlendOffset" -> {
					}
					case "Noise", "ShiftedNoise", "ShiftA", "ShiftB", "Shift", "EndIslandDensityFunction", "BlendedNoise", "WeirdScaledSampler" -> {
						c = 16;
						real = 1;
					}
					case "Spline" -> {
						c = 4;
						real = 1;
					}
					case "FindTopSurface" -> {
						c = 32;
						real = 1;
					}
					case "Marker" -> {
						if ("flat_cache".equals(marker(f))) {
							int[] r = {2, 1};
							cost.put(f, r);
							return r; // a table read, whatever fills the table
						}
						c = 1;
					}
					default -> c = 1;
				}
			}
			for (DensityFunction k : kids(f)) {
				int[] kc = cost(k);
				c = Math.min(100_000, c + kc[0]);
				real = Math.min(100_000, real + kc[1]);
			}
			int[] r = {c, real};
			cost.put(f, r);
			return r;
		}

		/**
		 * hot = read once per y (by a y-dependent function, a surface search's density, or whoever holds the router). A
		 * hot mark is switched on; below it everything is read once per column. A y-free function without a mark of its
		 * own (a reference, a flat cache, the ones mapAll never shows a visitor) passes "hot" on to what it reads
		 */
		private void walk(DensityFunction n, boolean hot) {
			int want = hot ? 3 : 1;
			Integer st = state.get(n);
			if (st != null && (st & want) == want) {
				return;
			}
			state.put(n, (st == null ? 0 : st) | want);
			if (n instanceof Mark m) {
				if (hot) {
					m.on = true;
				}
				if (st == null) {
					walk(m.inner, false);
				}
				return;
			}
			boolean fr = free(n);
			DensityFunction density = "FindTopSurface".equals(vanillaName(n)) && DensityWrap.component(n, "density") instanceof DensityFunction d ? d : null;
			for (DensityFunction k : kids(n)) {
				walk(k, !fr || hot || k == density);
			}
		}
	}

	/**
	 * A y-free function of a router, numbered. Outside a NoiseChunk it is the function itself. NoiseChunk's wrap pass
	 * (the visitor of mapAll below) gets the mark with its mapped function and answers with a {@link Column}; marks
	 * are equal by number, so the pass hands back the same column wherever the function is read again. A mark that is
	 * off (nothing y-dependent reads it) maps to its function alone: no trace of it in the chunk's tree
	 */
	public static final class Mark implements DensityFunction {
		final int id;
		final DensityFunction inner;
		boolean on;

		Mark(int id, DensityFunction inner, boolean on) {
			this.id = id;
			this.inner = inner;
			this.on = on;
		}

		public DensityFunction column() {
			COLUMNS.incrementAndGet();
			return new Column(id, inner);
		}

		@Override
		public double compute(FunctionContext c) {
			return inner.compute(c);
		}

		@Override
		public void fillArray(double[] out, ContextProvider p) {
			inner.fillArray(out, p);
		}

		@Override
		public DensityFunction mapAll(Visitor v) {
			return on ? v.apply(new Mark(id, inner.mapAll(v), true)) : inner.mapAll(v);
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

		@Override
		public boolean equals(Object o) {
			return o instanceof Mark m && m.id == id;
		}

		@Override
		public int hashCode() {
			return id * 0x9E3779B1 + 0x5EED;
		}
	}

	/**
	 * A mark inside one NoiseChunk: the function's value for the columns in work. Sixteen entries, one per column of a
	 * noise cell - the cell fill walks the same sixteen columns for every y of the cell and every cell of the stack
	 * above and below; a slice fill and a surface search stay in one column. Used by the thread that owns the chunk
	 */
	public static final class Column implements DensityFunction {
		private final int id;
		private final DensityFunction inner;
		private long[] keys;
		private double[] values;

		Column(int id, DensityFunction inner) {
			this.id = id;
			this.inner = inner;
		}

		@Override
		public double compute(FunctionContext c) {
			int x = c.blockX(), z = c.blockZ();
			long key = ((long) x << 32) | (z & 0xFFFFFFFFL);
			int i = (x & 3) | (z & 3) << 2;
			long[] k = keys;
			if (k == null) {
				k = keys = new long[16];
				java.util.Arrays.fill(k, Long.MIN_VALUE); // x = Integer.MIN_VALUE: no column of a world
				values = new double[16];
			} else if (k[i] == key) {
				return values[i];
			}
			double v = inner.compute(c);
			k[i] = key;
			values[i] = v;
			return v;
		}

		@Override
		public void fillArray(double[] out, ContextProvider p) {
			// every index through compute(), as the game's own simple functions do: the provider moves the chunk's position
			// (and counts the moves) exactly as it would have for the function itself
			p.fillAllDirectly(out, this);
		}

		@Override
		public DensityFunction mapAll(Visitor v) {
			// like the game's markers: the pass finds this column again under its mark
			return v.apply(new Mark(id, inner.mapAll(v), true));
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
}
