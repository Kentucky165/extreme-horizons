package dev.extremehorizons.core;

import org.lwjgl.opengl.GL32;

/**
 * Keeps the CPU at most {@code framePacing} frames ahead of the GPU: a fence after each frame's rendering, and before a
 * frame starts (before the game takes its time for interpolation) a wait for the frame {@code framePacing + 1} back.
 * Without it a GPU-bound game (shaderpacks) is throttled by the driver wherever its command queue happens to fill,
 * often two frames at once: uneven frame starts = the world moving unevenly on an evenly refreshed screen.
 */
public final class FramePacer {
	private static final int RING = 8;
	private static final long[] fences = new long[RING];
	private static long frame;
	/** nanoseconds the last frame waited for the GPU (stats) */
	public static long lastWaitNanos;
	/**
	 * the newest frame the GPU is known to have finished (-1 = none yet, or pacing off): its readbacks can be used
	 * without a fence poll of their own (a poll is a driver round trip that can wait on the driver thread)
	 */
	public static volatile long completedFrame = -1;

	/** glFlush if the point is one of EhConfig.flushPoints (render thread) */
	public static void flushPoint(int bit) {
		EhConfig cfg = EhConfig.get();
		if ((cfg.flushPoints & bit) != 0) {
			// (flushGapUs: not again within that many microseconds of the last one)
			long now = cfg.flushGapUs > 0 ? System.nanoTime() : 0;
			if (now == 0 || now - lastFlushNanos >= cfg.flushGapUs * 1000L) {
				org.lwjgl.opengl.GL11.glFlush();
				lastFlushNanos = now;
			}
		}
	}

	private static long lastFlushNanos;

	/** the frame being rendered now */
	public static long frame() {
		return frame;
	}

	private FramePacer() {
	}

	private static boolean renderPrioritySet;
	/** R128: client ticks the current frame runs (Minecraft.runTick's ticksToDo; MinecraftPacingMixin) */
	public static volatile int ticksThisFrame;
	private static int nvidia = -1;
	private static boolean syncSubmission;

	/**
	 * NVIDIA: GL_DEBUG_OUTPUT_SYNCHRONOUS makes the driver drop its threaded command submission (the GL calls run on
	 * the render thread itself instead of being queued for a driver thread). Sodium asks for this on this driver
	 * (NVIDIA_THREADED_OPTIMIZATIONS_BROKEN) but its hook does not run on 26.1. With the driver thread on, the render
	 * thread waited in draw calls whenever that thread fell behind (busy CPU): 10-40 ms frames.
	 */
	private static void driverSubmission() {
		if (nvidia < 0) {
			String v = org.lwjgl.opengl.GL11.glGetString(org.lwjgl.opengl.GL11.GL_VENDOR);
			nvidia = v != null && v.toUpperCase(java.util.Locale.ROOT).contains("NVIDIA") ? 1 : 0;
		}
		boolean want = nvidia == 1 && EhConfig.get().nvidiaSyncSubmission;
		if (want != syncSubmission) {
			if (want) {
				org.lwjgl.opengl.GL11.glEnable(org.lwjgl.opengl.GL43.GL_DEBUG_OUTPUT_SYNCHRONOUS);
			} else {
				org.lwjgl.opengl.GL11.glDisable(org.lwjgl.opengl.GL43.GL_DEBUG_OUTPUT_SYNCHRONOUS);
			}
			syncSubmission = want;
		}
	}

	/** render thread, before the frame's tick / time (Minecraft.runTick head) */
	public static void beforeFrame() {
		// the light thread finishes before packets and the tick may change blocks again
		dev.extremehorizons.light.ClientLightWorker.join();
		driverSubmission();
		int prio = EhConfig.get().renderPriority;
		if (prio != 0 && Thread.currentThread().getPriority() != prio) {
			Thread.currentThread().setPriority(prio);
		} else if (prio == 0 && Thread.currentThread().getPriority() != Thread.NORM_PRIORITY && renderPrioritySet) {
			Thread.currentThread().setPriority(Thread.NORM_PRIORITY);
		}
		renderPrioritySet |= prio != 0;
		FrameWork.reset();
		int depth = EhConfig.get().framePacing;
		lastWaitNanos = 0;
		FrameStats.runTickNanos = System.nanoTime();
		FrameStats.afterWaitNanos = FrameStats.runTickNanos;
		if (depth <= 0) {
			completedFrame = -1;
			return;
		}
		// frames frame-1 .. frame-depth may still be in flight; frame-depth-1 must be done
		long target = frame - depth - 1;
		if (target < 0) {
			return;
		}
		int i = (int) (target % RING);
		long f = fences[i];
		if (f == 0) {
			return;
		}
		long t0 = System.nanoTime();
		int st = GL32.glClientWaitSync(f, GL32.GL_SYNC_FLUSH_COMMANDS_BIT, 100_000_000L);
		lastWaitNanos = System.nanoTime() - t0;
		if (st == GL32.GL_ALREADY_SIGNALED || st == GL32.GL_CONDITION_SATISFIED) {
			completedFrame = target;
		}
		FrameStats.afterWaitNanos = System.nanoTime();
		GL32.glDeleteSync(f);
		fences[i] = 0;
	}

	/** render thread, after the frame's rendering was issued (GameRenderer.render tail) */
	public static void afterFrame() {
		int i = (int) (frame % RING);
		if (fences[i] != 0) {
			GL32.glDeleteSync(fences[i]);
		}
		fences[i] = EhConfig.get().framePacing > 0 ? GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE, 0) : 0;
		frame++;
	}
}
