package dev.extremehorizons.core;

import java.util.Locale;
import java.util.concurrent.atomic.LongAdder;

/** where LOD node build time goes (harness nodebench and stats): nanoseconds per phase, summed over all threads */
public final class BuildPhases {
	public static final int STRUCTURES = 0, COLUMNS = 1, BIOME_TINT = 2, VOXELS = 3, TREES = 4, FOLIAGE = 5, SECTIONS = 6, OVERLAY = 7,
		MESH = 8, OVERRIDE = 9, BAND = 10, COUNT = 11;
	private static final String[] NAMES = {"structures", "bg columns", "biome+tint", "voxels", "trees", "foliage", "sections+snow", "real overlay",
		"mesh", "lake override", "band heights"};
	private static final LongAdder[] NANOS = new LongAdder[COUNT];

	static {
		for (int i = 0; i < COUNT; i++) {
			NANOS[i] = new LongAdder();
		}
	}

	private BuildPhases() {
	}

	/** adds the time since t0 to the phase; returns now (the next phase's t0) */
	public static long add(int phase, long t0) {
		long now = System.nanoTime();
		NANOS[phase].add(now - t0);
		return now;
	}

	public static void addNanos(int phase, long nanos) {
		NANOS[phase].add(nanos);
	}

	public static void reset() {
		for (LongAdder a : NANOS) {
			a.reset();
		}
	}

	/** per phase: ms per node over `nodes` nodes, and its share */
	public static String report(long nodes) {
		long total = 0;
		for (LongAdder a : NANOS) {
			total += a.sum();
		}
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < COUNT; i++) {
			long v = NANOS[i].sum();
			if (v > 0) {
				sb.append(String.format(Locale.ROOT, " %s %.2f ms (%.0f%%),", NAMES[i], v / 1e6 / Math.max(1, nodes), 100.0 * v / Math.max(1, total)));
			}
		}
		return sb.toString();
	}
}
