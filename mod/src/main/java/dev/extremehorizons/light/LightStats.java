package dev.extremehorizons.light;

import java.util.concurrent.atomic.AtomicLong;

/** harness numbers on the client light budgets (render thread writes, the harness reads at the end) */
public final class LightStats {
	public static final AtomicLong maxChecksQueued = new AtomicLong(), maxBatchNanos = new AtomicLong(), batches = new AtomicLong(),
		deferredFrames = new AtomicLong(), maxTasksQueued = new AtomicLong(), maxTaskNanos = new AtomicLong(), tasks = new AtomicLong(),
		taskNanos = new AtomicLong(), batchNanos = new AtomicLong();

	private LightStats() {
	}

	public static void checksQueued(int n) {
		maxChecksQueued.accumulateAndGet(n, Math::max);
	}

	public static void checkBatch(long nanos) {
		batches.incrementAndGet();
		batchNanos.addAndGet(nanos);
		maxBatchNanos.accumulateAndGet(nanos, Math::max);
	}

	public static void checksDeferred() {
		deferredFrames.incrementAndGet();
	}

	public static void tasksQueued(int n) {
		maxTasksQueued.accumulateAndGet(n, Math::max);
	}

	public static void task(long nanos) {
		tasks.incrementAndGet();
		taskNanos.addAndGet(nanos);
		maxTaskNanos.accumulateAndGet(nanos, Math::max);
	}

	public static String report() {
		return String.format(java.util.Locale.ROOT,
			"checks: max queued %d, batches %d avg %.3f ms max %.2f ms, frames deferred %d | tasks: max queued %d, %d avg %.3f ms max %.2f ms",
			maxChecksQueued.get(), batches.get(), batchNanos.get() / 1e6 / Math.max(1, batches.get()), maxBatchNanos.get() / 1e6, deferredFrames.get(),
			maxTasksQueued.get(), tasks.get(), taskNanos.get() / 1e6 / Math.max(1, tasks.get()), maxTaskNanos.get() / 1e6);
	}
}
