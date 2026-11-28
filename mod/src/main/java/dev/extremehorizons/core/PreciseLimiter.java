package dev.extremehorizons.core;

import net.minecraft.client.Minecraft;

/**
 * The fps cap as a presentation schedule. Vanilla takes the frame's time when the frame starts, renders, swaps as
 * soon as rendering is done and then sleeps (parkNanos, which wakes up late on Windows): how long a frame's work took
 * shifted when it reached the screen, so the world moved in uneven steps on an evenly refreshed (or VRR) display -
 * every slower frame (chunk uploads, a GC, the LOD's work) a visible hitch.
 *
 * Here each frame gets a deadline on a fixed grid (one period apart). The game's clock for that frame is the
 * deadline (where the world will be when the frame is on screen), and the swap waits for it: sleep until a margin
 * before, then spin. A frame whose work fits in the period reaches the screen exactly on time however long it took;
 * only a frame running over the period is late, and the grid restarts after it (catching up with a short frame
 * would make a second hiccup). Off with vsync (the display paces then).
 *
 * Under the cap but GPU-bound (a shaderpack at 62 fps with the cap at 70), frames reach the screen when the GPU
 * finishes them, not at their slots: the slots ran 14.3 ms apart while the frames came every 16, the grid restarting
 * every few frames - the world's clock and the screen's drifting apart and snapping back. Then the clock is where the
 * GPU will finish the frame (gpuShow): FramePacer's wait ends as the GPU finishes a frame, so those ends, steady when
 * the GPU is the bottleneck, give its pace.
 */
public final class PreciseLimiter {
	private static long deadline;
	private static long period;
	private static int lastFps;
	private static boolean active;
	/** spin this long before the deadline (ns), adapted to how late sleeps wake up */
	private static long margin = 1_500_000L;
	private static final long MIN_MARGIN = 600_000L, MAX_MARGIN = 6_000_000L;
	/** the GPU's frame period (ns, averaged over frames that waited for it), when the last wait ended, and for which frame */
	private static long gpuPeriod, lastWaitEnd, lastWaitFrame = -1;
	private static boolean prevWaited;
	/** when the GPU will have finished this frame (ns; 0 = not GPU-bound) */
	private static long gpuShow;
	/** the game clock this frame got (harness: content time per frame) */
	public static volatile long lastContentMillis;
	private static long lastContent;

	private PreciseLimiter() {
	}

	/** render thread, start of a frame (before the game takes its time) */
	public static void frameStart() {
		Minecraft mc = Minecraft.getInstance();
		int fps = mc.getFramerateLimitTracker().getFramerateLimit();
		active = EhConfig.get().preciseFrameLimiter && fps < 260 && !mc.options.enableVsync().get();
		if (!active) {
			deadline = 0;
			return;
		}
		long now = System.nanoTime();
		if (fps != lastFps || deadline == 0 || deadline - now > 2 * period || now - deadline > 0) {
			// first frame, a new limit, a stale deadline or a late start: the grid restarts one period from now
			lastFps = fps;
			period = 1_000_000_000L / Math.max(1, fps);
			deadline = now + period;
		}
		gpuPace(now);
	}

	/**
	 * After FramePacer's wait: a wait that really waited ended as the GPU finished frame (this - depth - 1); the GPU
	 * then has this frame and the depth before it to do, one period each while it stays the bottleneck.
	 */
	private static void gpuPace(long now) {
		gpuShow = 0;
		int depth = EhConfig.get().framePacing;
		if (depth <= 0 || !EhConfig.get().gpuPacedClock) {
			prevWaited = false;
			return;
		}
		long f = FramePacer.frame();
		boolean waited = FramePacer.lastWaitNanos > 300_000L;
		if (waited) {
			if (prevWaited && lastWaitFrame == f - 1) {
				long iv = now - lastWaitEnd;
				if (iv > 0 && iv < 100_000_000L) {
					gpuPeriod = gpuPeriod == 0 ? iv : gpuPeriod + (iv - gpuPeriod) / 8;
				}
			}
			lastWaitEnd = now;
			lastWaitFrame = f;
		}
		prevWaited = waited;
		// a few frames without a wait: no longer GPU-bound, the slots decide again
		if (gpuPeriod > period && lastWaitFrame >= 0 && f - lastWaitFrame < 4) {
			gpuShow = lastWaitEnd + (f - lastWaitFrame + depth + 1) * gpuPeriod;
		}
	}

	public static boolean active() {
		return active;
	}

	/** the game clock (Util.getMillis) for this frame: when it will be on screen */
	public static long contentMillis(long realMillis) {
		long c = active && deadline != 0 ? Math.max(deadline, gpuShow) / 1_000_000L : realMillis;
		if (active && c < lastContent) {
			c = lastContent; // never back in time (a stale estimate after a hitch)
		}
		lastContent = c;
		lastContentMillis = c;
		return c;
	}

	/** render thread, right before the swap: wait for the frame's slot, then set the next one */
	public static void beforeSwap() {
		long content = lastContentMillis;
		if (!active || deadline == 0) {
			FrameStats.onPresent(System.nanoTime(), content);
			return;
		}
		long remaining;
		while ((remaining = deadline - System.nanoTime()) > margin) {
			long sleepNs = remaining - margin;
			long t0 = System.nanoTime();
			try {
				Thread.sleep(sleepNs / 1_000_000L, (int) (sleepNs % 1_000_000L));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				break;
			}
			long late = System.nanoTime() - t0 - sleepNs;
			if (late > 0) {
				// rise to the worst oversleep seen, decay slowly
				margin = Math.min(MAX_MARGIN, Math.max(margin, late + 300_000L));
			}
		}
		margin = Math.max(MIN_MARGIN, margin - margin / 256);
		while (System.nanoTime() < deadline) {
			Thread.onSpinWait();
		}
		long now = System.nanoTime();
		// on time (or within 2 ms): the next slot is one period on; late: the grid restarts after this frame
		deadline = now - deadline > 2_000_000L ? now + period : deadline + period;
		FrameStats.onPresent(now, content);
	}
}
