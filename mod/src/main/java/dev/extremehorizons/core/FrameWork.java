package dev.extremehorizons.core;

/**
 * One time budget per frame for the client's deferred work: queued packets, chunk light tasks, light updates. Each
 * has its own budget too, but in a flood of block changes (Big Globe places its trees after the chunks were sent) all
 * three ran at their maximum in the same frame, 10+ ms on top of rendering. They take from this shared budget in the
 * order the frame runs them (packets, then light tasks, then light updates); each still does at least one unit of work
 * a frame so nothing stalls, the rest waits a frame, in order.
 */
public final class FrameWork {
	private static long spent;

	private FrameWork() {
	}

	/** render thread, start of a frame (FramePacer.beforeFrame) */
	public static void reset() {
		spent = 0;
	}

	/** nanoseconds this consumer may use now: its own budget, at most what is left of the frame's */
	public static long allowance(long ownNanos) {
		float total = EhConfig.get().frameWorkBudgetMs;
		if (total <= 0) {
			return ownNanos;
		}
		return Math.max(0, Math.min(ownNanos, (long) (total * 1e6) - spent));
	}

	public static void spend(long nanos) {
		spent += nanos;
	}
}
