package dev.extremehorizons.core;

import java.util.concurrent.atomic.AtomicLongArray;

/** harness stats: chunk generation steps per status (ChunkStepTimingMixin) */
public final class GenStepStats {
	private static final int N = 32;
	private static final AtomicLongArray COUNT = new AtomicLongArray(N), INLINE = new AtomicLongArray(N), TOTAL = new AtomicLongArray(N),
		DONE = new AtomicLongArray(N), MAX_INLINE = new AtomicLongArray(N);
	private static volatile String lastThread = "";

	private GenStepStats() {
	}

	public static void inline(int status, long nanos, String thread) {
		COUNT.incrementAndGet(status);
		INLINE.addAndGet(status, nanos);
		MAX_INLINE.accumulateAndGet(status, nanos, Math::max);
		lastThread = thread;
	}

	public static void done(int status, long nanos) {
		DONE.incrementAndGet(status);
		TOTAL.addAndGet(status, nanos);
	}

	public static void reset() {
		for (int i = 0; i < N; i++) {
			COUNT.set(i, 0);
			INLINE.set(i, 0);
			TOTAL.set(i, 0);
			DONE.set(i, 0);
			MAX_INLINE.set(i, 0);
		}
	}

	/** per status: steps, inline ms (avg, max, sum), ms until done (avg) */
	public static String report() {
		StringBuilder sb = new StringBuilder("gen steps:");
		var list = net.minecraft.world.level.chunk.status.ChunkStatus.getStatusList();
		for (int i = 0; i < Math.min(N, list.size()); i++) {
			long c = COUNT.get(i);
			if (c == 0) {
				continue;
			}
			sb.append(String.format(java.util.Locale.ROOT, " %s n=%d inline %.2f/%.0f/%.0f ms done %.1f ms;", list.get(i).getName().replace("minecraft:", ""), c,
				INLINE.get(i) / 1e6 / c, MAX_INLINE.get(i) / 1e6, INLINE.get(i) / 1e6, TOTAL.get(i) / 1e6 / Math.max(1, DONE.get(i))));
		}
		return sb.append(" (last thread ").append(lastThread).append(')').toString();
	}
}
