package dev.extremehorizons.harness;

import dev.extremehorizons.gen.structure.StampWorld;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;

/**
 * R152 harness (featrec): every top-level feature placement of the real server's decoration and of the LOD trees'
 * (TreeLayer's StampWorld), per decorated chunk - the placed feature, the position its placement modifiers gave and
 * whether it placed anything. Compared per chunk and feature it shows where the prediction parts from the world: other
 * positions (its random numbers went elsewhere: an earlier filter or count differed), the same position at another
 * height (the ground or a heightmap), or the same position with another outcome (what stood there).
 */
public final class FeatureRecord {
	private FeatureRecord() {
	}

	public static volatile boolean on;

	/** chunk -> attempts in order: feature id, x, y, z, placed (1/0) */
	static final ConcurrentHashMap<Long, List<int[]>> REAL = new ConcurrentHashMap<>(), LOD = new ConcurrentHashMap<>(), EXACT = new ConcurrentHashMap<>();
	private static final Map<PlacedFeature, Integer> IDS = new IdentityHashMap<>();
	private static final List<PlacedFeature> BY_ID = new ArrayList<>();

	private static final class Top {
		PlacedFeature feature;
		int depth;
	}

	private static final ThreadLocal<Top> TOP = ThreadLocal.withInitial(Top::new);

	private static synchronized int id(PlacedFeature f) {
		Integer i = IDS.get(f);
		if (i == null) {
			i = BY_ID.size();
			IDS.put(f, i);
			BY_ID.add(f);
		}
		return i;
	}

	static synchronized PlacedFeature feature(int id) {
		return BY_ID.get(id);
	}

	/** PlacedFeature.placeWithBiomeCheck (a decoration step's feature): the top feature from here */
	public static void top(PlacedFeature f) {
		Top t = TOP.get();
		t.feature = f;
		t.depth = 0;
	}

	public static void enter() {
		TOP.get().depth++;
	}

	/** ConfiguredFeature.place returned: recorded when it was the top feature's own (not a selector's inner one) */
	public static void exit(WorldGenLevel level, BlockPos pos, boolean placed) {
		Top t = TOP.get();
		if (--t.depth != 0 || t.feature == null) {
			if (t.depth < 0) {
				t.depth = 0;
			}
			return;
		}
		Map<Long, List<int[]>> to;
		if (level instanceof StampWorld.Region) {
			to = LOD;
		} else if (level.getClass() == WorldGenRegion.class) {
			to = REAL;
		} else if (level instanceof dev.extremehorizons.gen.exact.LodGenRegion) {
			to = EXACT;
		} else {
			return; // (exact generation's private regions)
		}
		long c = ((WorldGenRegion) level).getCenter().pack();
		to.computeIfAbsent(c, k -> java.util.Collections.synchronizedList(new ArrayList<>()))
			.add(new int[] {id(t.feature), pos.getX(), pos.getY(), pos.getZ(), placed ? 1 : 0});
	}

	// ---- R152 featdebug: one placement traced (every configured feature it ran, nested, with the outcome)
	private static final ThreadLocal<StringBuilder> TRACE = new ThreadLocal<>();
	private static final ThreadLocal<int[]> TRACE_DEPTH = ThreadLocal.withInitial(() -> new int[1]);
	private static volatile boolean anyTrace;

	public static boolean tracing() {
		return anyTrace && TRACE.get() != null;
	}

	public static void traceEnter() {
		TRACE_DEPTH.get()[0]++;
	}

	public static void trace(net.minecraft.world.level.levelgen.feature.ConfiguredFeature<?, ?> cf, BlockPos pos, boolean placed) {
		int d = --TRACE_DEPTH.get()[0];
		TRACE.get().append(" ").append("<".repeat(Math.max(0, d))).append(cf.feature().getClass().getSimpleName()).append('@').append(pos.toShortString())
			.append(placed ? "=ok" : "=FAIL");
	}

	/** traces what runs on this thread until traceStop */
	public static void traceStart() {
		TRACE.set(new StringBuilder());
		TRACE_DEPTH.get()[0] = 0;
		anyTrace = true;
	}

	public static String traceStop() {
		StringBuilder sb = TRACE.get();
		TRACE.remove();
		anyTrace = false;
		return sb == null ? "" : sb.toString();
	}

	public static void clear() {
		REAL.clear();
		LOD.clear();
		EXACT.clear();
	}

	/**
	 * the chunks within r of (pcx, pcz) both decorated: per feature (names containing filter, all when null), attempts
	 * at the same position and height with the same outcome / another outcome, the same column at another height, only
	 * in the world, only in the LOD
	 */
	static String compare(net.minecraft.core.Registry<PlacedFeature> reg, int pcx, int pcz, int r, String filter, boolean verbose) {
		return compare(reg, pcx, pcz, r, filter, verbose, LOD);
	}

	/** against: LOD (the trees' StampWorld) or EXACT (the exact generator's private chunks) */
	static String compare(net.minecraft.core.Registry<PlacedFeature> reg, int pcx, int pcz, int r, String filter, boolean verbose,
		Map<Long, List<int[]>> against) {
		Map<Integer, int[]> per = new java.util.TreeMap<>();
		StringBuilder ex = new StringBuilder();
		int chunks = 0;
		for (int cz = pcz - r; cz <= pcz + r; cz++) {
			for (int cx = pcx - r; cx <= pcx + r; cx++) {
				long c = net.minecraft.world.level.ChunkPos.pack(cx, cz);
				List<int[]> real = REAL.get(c), lod = against.get(c);
				if (real == null || lod == null) {
					continue;
				}
				chunks++;
				List<int[]> rl, ll;
				synchronized (real) {
					rl = new ArrayList<>(real);
				}
				synchronized (lod) {
					ll = new ArrayList<>(lod);
				}
				// per feature: the LOD's attempts by column
				Map<Integer, Long2IntOpenHashMap> lodBy = new java.util.HashMap<>();
				for (int[] a : ll) {
					Long2IntOpenHashMap m = lodBy.computeIfAbsent(a[0], k -> {
						Long2IntOpenHashMap n = new Long2IntOpenHashMap();
						n.defaultReturnValue(Integer.MIN_VALUE);
						return n;
					});
					m.put((long) a[1] << 32 | (a[3] & 0xFFFFFFFFL), a[2] << 1 | a[4]);
				}
				Map<Integer, Long2IntOpenHashMap> used = new java.util.HashMap<>();
				for (int[] a : rl) {
					String n = name(reg, a[0]);
					if (filter != null && !n.contains(filter)) {
						continue;
					}
					int[] s = per.computeIfAbsent(a[0], k -> new int[6]);
					Long2IntOpenHashMap m = lodBy.get(a[0]);
					long k = (long) a[1] << 32 | (a[3] & 0xFFFFFFFFL);
					int v = m == null ? Integer.MIN_VALUE : m.get(k);
					if (v == Integer.MIN_VALUE) {
						s[3]++;
						if (verbose && a[4] == 1 && ex.length() < 8000) {
							ex.append(String.format(Locale.ROOT, "\n  world only %s at %d %d %d (chunk %d %d)%s", n, a[1], a[2], a[3], cx, cz,
								probe == null ? "" : probe.apply(new int[] {a[1], a[2], a[3]})));
						}
						continue;
					}
					used.computeIfAbsent(a[0], q -> new Long2IntOpenHashMap()).put(k, 1);
					int ly = v >> 1, lp = v & 1;
					if (ly != a[2]) {
						s[2]++;
						if (verbose && ex.length() < 8000) {
							ex.append(String.format(Locale.ROOT, "\n  other y %s at %d %d: world y %d placed %d, lod y %d placed %d", n, a[1], a[3], a[2], a[4], ly, lp));
						}
					} else if (lp == a[4]) {
						s[0]++;
					} else {
						s[1]++;
						if (verbose && ex.length() < 8000) {
							ex.append(String.format(Locale.ROOT, "\n  other outcome %s at %d %d %d: world placed %d, lod %d%s", n, a[1], a[2], a[3], a[4], lp,
								probe == null ? "" : probe.apply(new int[] {a[1], a[2], a[3]})));
						}
					}
				}
				for (int[] a : ll) {
					String n = name(reg, a[0]);
					if (filter != null && !n.contains(filter)) {
						continue;
					}
					Long2IntOpenHashMap u = used.get(a[0]);
					long k = (long) a[1] << 32 | (a[3] & 0xFFFFFFFFL);
					if (u == null || !u.containsKey(k)) {
						per.computeIfAbsent(a[0], q -> new int[6])[4]++;
					}
				}
			}
		}
		StringBuilder sb = new StringBuilder(String.format(Locale.ROOT, "featrec %s %d chunks decorated on both sides:", against == EXACT ? "exact" : "lod", chunks));
		for (var e : per.entrySet()) {
			int[] s = e.getValue();
			int all = s[0] + s[1] + s[2] + s[3];
			if (all + s[4] == 0) {
				continue;
			}
			sb.append(String.format(Locale.ROOT, "\n  %s: world %d attempts - same %d, other outcome %d, other y %d, world only %d; lod only %d", name(reg, e.getKey()), all,
				s[0], s[1], s[2], s[3], s[4]));
		}
		return sb.append(ex).toString();
	}

	/**
	 * harness (featcmp ... s): per chunk the ordered attempts of the features matching filter, world against LOD, side
	 * by side up to where they part (x z y, + placed / - failed): an attempt at another column first means an earlier
	 * random number went elsewhere (a count, a filter, an earlier attempt drew another amount); the same attempts with
	 * one outcome other means what stood there
	 */
	static String sequences(net.minecraft.core.Registry<PlacedFeature> reg, int pcx, int pcz, int r, String filter, int maxChunks) {
		StringBuilder sb = new StringBuilder("featseq " + filter + ":");
		int shown = 0;
		int[] firstDiff = new int[16];
		int chunks = 0;
		for (int cz = pcz - r; cz <= pcz + r; cz++) {
			for (int cx = pcx - r; cx <= pcx + r; cx++) {
				long c = net.minecraft.world.level.ChunkPos.pack(cx, cz);
				List<int[]> real = REAL.get(c), lod = LOD.get(c);
				if (real == null || lod == null) {
					continue;
				}
				List<int[]> rl = new ArrayList<>(), ll = new ArrayList<>();
				synchronized (real) {
					for (int[] a : real) {
						if (name(reg, a[0]).contains(filter)) {
							rl.add(a);
						}
					}
				}
				synchronized (lod) {
					for (int[] a : lod) {
						if (name(reg, a[0]).contains(filter)) {
							ll.add(a);
						}
					}
				}
				if (rl.isEmpty() && ll.isEmpty()) {
					continue;
				}
				chunks++;
				int i = 0;
				while (i < rl.size() && i < ll.size() && java.util.Arrays.equals(rl.get(i), ll.get(i))) {
					i++;
				}
				firstDiff[Math.min(15, i)]++;
				if (shown < maxChunks) {
					shown++;
					sb.append(String.format(Locale.ROOT, "\n  chunk %d %d: world %d, lod %d attempts, same for the first %d", cx, cz, rl.size(), ll.size(), i));
					for (int k = Math.max(0, i - 1); k < Math.min(Math.max(rl.size(), ll.size()), i + 4); k++) {
						sb.append(String.format(Locale.ROOT, "\n    #%d world %s | lod %s", k, k < rl.size() ? att(reg, rl.get(k)) : "-", k < ll.size() ? att(reg, ll.get(k)) : "-"));
						if (probe != null && k < rl.size() && k >= i) {
							sb.append("\n      lod at the world's: ").append(probe.apply(new int[] {rl.get(k)[1], rl.get(k)[2], rl.get(k)[3]}));
						}
					}
				}
			}
		}
		sb.append(String.format(Locale.ROOT, "\n  %d chunks; same attempts before the first difference:", chunks));
		for (int k = 0; k < 16; k++) {
			if (firstDiff[k] > 0) {
				sb.append(' ').append(k == 15 ? "15+" : String.valueOf(k)).append('x').append(firstDiff[k]);
			}
		}
		return sb.toString();
	}

	private static String att(net.minecraft.core.Registry<PlacedFeature> reg, int[] a) {
		String n = name(reg, a[0]);
		int s = n.lastIndexOf('/');
		return String.format(Locale.ROOT, "%s %d %d %d %s", s >= 0 ? n.substring(s + 1) : n, a[1], a[3], a[2], a[4] == 1 ? "+" : "-");
	}

	private static String name(net.minecraft.core.Registry<PlacedFeature> reg, int id) {
		PlacedFeature f = feature(id);
		return reg.getResourceKey(f).map(k -> k.identifier().toString()).orElse("#" + id);
	}

	/** harness: a description of a world-only attempt's spot (the LOD's ground there, the world's blocks), or null */
	static volatile java.util.function.@org.jspecify.annotations.Nullable Function<int[], String> probe;

	public static String stats() {
		return "featrec: " + REAL.size() + " real chunks, " + LOD.size() + " lod chunks recorded";
	}
}
