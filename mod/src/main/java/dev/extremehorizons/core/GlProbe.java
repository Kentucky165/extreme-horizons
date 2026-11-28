package dev.extremehorizons.core;

import java.util.Locale;

/**
 * Harness diagnostics: timestamps and durations of the GL buffer calls Sodium makes (allocations, deletions, unmaps,
 * plain uploads), to line them up with frame hitches. Off unless a harness run switches it on.
 */
public final class GlProbe {
	public static volatile boolean on;
	private static final int CAP = 1 << 14;
	private static final long[] time = new long[CAP];
	private static final long[] nanos = new long[CAP];
	private static final long[] size = new long[CAP];
	private static final String[] kind = new String[CAP];
	private static int count;
	private static long callStart;

	private GlProbe() {
	}

	public static void begin() {
		if (on) {
			callStart = System.nanoTime();
		}
	}

	public static void end(String what, long bytes) {
		if (!on || count >= CAP) {
			return;
		}
		long now = System.nanoTime();
		time[count] = System.currentTimeMillis();
		nanos[count] = now - callStart;
		size[count] = bytes;
		kind[count] = what;
		count++;
	}

	public static void start() {
		count = 0;
		on = true;
	}

	public static String stop() {
		on = false;
		StringBuilder sb = new StringBuilder("epoch_ms,kind,bytes,call_ms\n");
		for (int i = 0; i < count; i++) {
			sb.append(time[i]).append(',').append(kind[i]).append(',').append(size[i]).append(',')
				.append(String.format(Locale.ROOT, "%.3f", nanos[i] / 1e6)).append('\n');
		}
		return sb.toString();
	}
}
