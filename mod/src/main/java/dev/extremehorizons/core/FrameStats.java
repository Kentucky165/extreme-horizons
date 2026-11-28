package dev.extremehorizons.core;

/** Per-frame timings, written by the render thread, read by the harness and the F3 overlay. */
public final class FrameStats {
	private static final int CAP = 1 << 16;
	private static final float[] frameMs = new float[CAP];
	private static final float[] lodGpuMs = new float[CAP];
	private static final float[] lodCpuMs = new float[CAP];
	private static int count;
	private static long lastNanos;
	private static boolean recording;

	/** gpu time of the LOD passes of the frame that just finished (filled in late from timer queries). */
	public static volatile float lastLodGpuMs;
	/** quads the LOD drew (3 frames late, read back without stalling) */
	public static volatile int lastQuads;
	/** sections skipped by occlusion culling (3 frames late) */
	public static volatile int lastOccluded;
	private static final int[] occluded = new int[CAP];
	private static final int[] quads = new int[CAP];

	/** vertex / fragment shader invocations of the opaque LOD draws (harness runs, GL 4.6) */
	public static volatile long lastVsInvocations, lastFsInvocations;
	private static final long[] vsInv = new long[CAP];
	private static final long[] fsInv = new long[CAP];

	/** render-thread LOD phases of the current frame (nanoseconds), for spike attribution in harness runs */
	public static final String[] PHASES = {"desired", "real", "upload", "drawSet", "coverage", "flush", "materials", "rest", "timers", "averages", "cull",
		"draw", "finish", "rings", "zoom", "ingest"};
	public static final long[] phaseNanos = new long[PHASES.length];
	private static final long[][] phases = new long[CAP][];
	private static long gcMillisAtFrameStart = -1;
	private static final long[] gcMillis = new long[CAP];
	private static long phaseMark;

	/** start timing phases (render thread, start of the LOD work of a frame) */
	public static void phaseStart() {
		java.util.Arrays.fill(phaseNanos, 0);
		phaseMark = System.nanoTime();
	}

	/** the time since the last mark belongs to phase i */
	public static void phase(int i) {
		long now = System.nanoTime();
		phaseNanos[i] += now - phaseMark;
		phaseMark = now;
	}

	private static long gcTotalMillis() {
		long t = 0;
		for (var gc : java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()) {
			t += Math.max(0, gc.getCollectionTime());
		}
		return t;
	}

	/** render-thread cpu time spent in LOD code this frame. */
	public static volatile float lastLodCpuMs;

	private FrameStats() {
	}

	// whole-frame GPU time (harness): timestamps at the start and end of GameRenderer.render, read 8 frames later
	private static final int GQ = 8;
	private static int[] gpuQueries;
	private static long gpuSeq;
	private static final int[] gpuIndex = new int[GQ];
	private static final float[] gpuFrameMs = new float[CAP];
	/** GPU clock at the end of each frame's commands: the gaps between them are the GPU's frame-to-frame pace */
	private static final long[] gpuEndNs = new long[CAP];
	private static final long[] endEpochMs = new long[CAP];

	public static long[] endEpochMs() {
		return java.util.Arrays.copyOf(endEpochMs, count);
	}

	// where a frame's wall time went: pacing wait, tick + before render (packets, chunk data, input), render, after
	// render (swap, sound, ...): the run tick start, the end of the pacing wait, the render start, the last render end
	public static volatile long runTickNanos;
	public static long afterWaitNanos, renderStartNanos, lastRenderEndNanos;
	private static final float[] waitMs = new float[CAP], tickMs = new float[CAP], renderMs = new float[CAP], postMs = new float[CAP];

	private static final long[] presentNs = new long[CAP], contentMs = new long[CAP];

	/** the frame that just ended (onFrameEnd) is handed to the swap now; its game clock was contentMillis */
	public static void onPresent(long nanos, long contentMillis) {
		if (recording && count > 0) {
			presentNs[count - 1] = nanos;
			contentMs[count - 1] = contentMillis;
		}
	}

	public static long[] presents() {
		return java.util.Arrays.copyOf(presentNs, count);
	}

	public static long[] contents() {
		return java.util.Arrays.copyOf(contentMs, count);
	}

	public static float[][] segments() {
		return new float[][] {java.util.Arrays.copyOf(waitMs, count), java.util.Arrays.copyOf(tickMs, count),
			java.util.Arrays.copyOf(renderMs, count), java.util.Arrays.copyOf(postMs, count)};
	}

	public static void onFrameStart() {
		renderStartNanos = System.nanoTime();
		GpuMarks.mark(GpuMarks.START);
		FramePacer.flushPoint(16);
		if (!recording || !gpuTimers) {
			return;
		}
		if (gpuQueries == null) {
			gpuQueries = new int[GQ * 2];
			org.lwjgl.opengl.GL15.glGenQueries(gpuQueries);
		}
		int s = (int) (gpuSeq % GQ);
		org.lwjgl.opengl.GL33.glQueryCounter(gpuQueries[s * 2], org.lwjgl.opengl.GL33.GL_TIMESTAMP);
		gpuIndex[s] = count;
	}

	private static void gpuFrameEnd() {
		if (gpuQueries == null || !recording || !gpuTimers) {
			return;
		}
		int s = (int) (gpuSeq % GQ);
		org.lwjgl.opengl.GL33.glQueryCounter(gpuQueries[s * 2 + 1], org.lwjgl.opengl.GL33.GL_TIMESTAMP);
		gpuSeq++;
		if (gpuSeq >= GQ) {
			int o = (int) (gpuSeq % GQ); // the oldest pair, GQ - 1 frames ago
			if (org.lwjgl.opengl.GL15.glGetQueryObjecti(gpuQueries[o * 2 + 1], org.lwjgl.opengl.GL15.GL_QUERY_RESULT_AVAILABLE) != 0) {
				long a = org.lwjgl.opengl.GL33.glGetQueryObjecti64(gpuQueries[o * 2], org.lwjgl.opengl.GL15.GL_QUERY_RESULT);
				long b = org.lwjgl.opengl.GL33.glGetQueryObjecti64(gpuQueries[o * 2 + 1], org.lwjgl.opengl.GL15.GL_QUERY_RESULT);
				int idx = gpuIndex[o];
				if (idx >= 0 && idx < CAP) {
					gpuFrameMs[idx] = (b - a) / 1e6f;
					gpuEndNs[idx] = b;
				}
			}
		}
	}

	public static float[] gpuFrame() {
		return java.util.Arrays.copyOf(gpuFrameMs, count);
	}

	public static long[] gpuEnd() {
		return java.util.Arrays.copyOf(gpuEndNs, count);
	}

	// hitch sampler (harness): while a frame runs longer than HITCH_MS, the render thread's stack every millisecond
	/** sample once the frame (from its run tick start) is this old; settable by the harness */
	public static volatile long hitchNs = 20_000_000L;
	private static volatile Thread renderThread;
	private static volatile long frameStartNanos;
	private static volatile boolean hitchOn;
	private static final java.util.concurrent.ConcurrentHashMap<String, Integer> hitchStacks = new java.util.concurrent.ConcurrentHashMap<>();
	private static final java.util.concurrent.ConcurrentHashMap<String, Integer> hitchTops = new java.util.concurrent.ConcurrentHashMap<>();

	// frame profiler (harness "hitch start <ms> all"): every sample of the render thread outside the pacing wait, tagged
	// with the frame it belongs to (the index the frame gets in the perf csv) and the time since the previous sample
	public static volatile boolean profileAll;
	private static final java.util.concurrent.ConcurrentHashMap<String, Integer> profStackIds = new java.util.concurrent.ConcurrentHashMap<>();
	private static final StringBuilder profSamples = new StringBuilder();

	public static void startHitchSampler() {
		hitchStacks.clear();
		hitchTops.clear();
		profStackIds.clear();
		synchronized (profSamples) {
			profSamples.setLength(0);
		}
		hitchOn = true;
		Thread t = new Thread(() -> {
			long lastSample = System.nanoTime();
			while (hitchOn) {
				try {
					Thread.sleep(1);
				} catch (InterruptedException e) {
					return;
				}
				long now = System.nanoTime();
				long gap = now - lastSample;
				lastSample = now;
				Thread rt = renderThread;
				if (profileAll) {
					if (rt == null || !recording) {
						continue;
					}
					int frame = count;
					StackTraceElement[] st = rt.getStackTrace();
					StringBuilder sb = new StringBuilder();
					for (int i = Math.min(st.length, 60) - 1; i >= 0; i--) {
						String c = st[i].getClassName();
						sb.append(c.substring(c.lastIndexOf('.') + 1)).append('.').append(st[i].getMethodName());
						if (i > 0) {
							sb.append(';');
						}
					}
					int id = profStackIds.computeIfAbsent(sb.toString(), k -> profStackIds.size());
					synchronized (profSamples) {
						profSamples.append(frame).append('\t').append(Math.min(gap, 5_000_000L) / 1000).append('\t').append(id).append('\n');
					}
					continue;
				}
				long start = Math.max(frameStartNanos, runTickNanos);
				if (rt == null || start == 0 || System.nanoTime() - start < hitchNs) {
					continue;
				}
				StackTraceElement[] st = rt.getStackTrace();
				boolean waiting = false;
				for (StackTraceElement e : st) {
					if (e.getClassName().endsWith("PreciseLimiter") || e.getClassName().endsWith("FramePacer")) {
						waiting = true;
						break;
					}
				}
				if (waiting) {
					continue;
				}
				StringBuilder sb = new StringBuilder();
				int n = 0;
				for (StackTraceElement e : st) {
					String c = e.getClassName();
					sb.append(c.substring(c.lastIndexOf('.') + 1)).append('.').append(e.getMethodName()).append(" < ");
					if (++n >= 14) {
						break;
					}
				}
				hitchStacks.merge(sb.toString(), 1, Integer::sum);
				// the first frame outside the GL bindings / JDK says what was going on
				for (StackTraceElement e : st) {
					String c = e.getClassName();
					if (!c.startsWith("org.lwjgl") && !c.startsWith("java.") && !c.startsWith("jdk.") && !c.startsWith("sun.")) {
						hitchTops.merge(c.substring(c.lastIndexOf('.') + 1) + "." + e.getMethodName(), 1, Integer::sum);
						break;
					}
				}
			}
		}, "eh-hitch-sampler");
		t.setDaemon(true);
		t.setPriority(Thread.MAX_PRIORITY);
		t.start();
	}

	/** frame profiler output: "frame\tmicros\tstackId" lines, then "#stack\tid\troot;...;top" lines */
	public static String profileDump() {
		StringBuilder out = new StringBuilder();
		synchronized (profSamples) {
			out.append(profSamples);
			profSamples.setLength(0);
		}
		profStackIds.forEach((k, v) -> out.append("#stack\t").append(v).append('\t').append(k).append('\n'));
		return out.toString();
	}

	/** stops the sampler and returns the top stacks seen during hitches (count, stack) */
	public static String stopHitchSampler() {
		hitchOn = false;
		StringBuilder out = new StringBuilder("== where the render thread was during hitches (1 ms samples)\n");
		hitchTops.entrySet().stream().sorted((x, y) -> y.getValue() - x.getValue()).limit(25)
			.forEach(e -> out.append(String.format(java.util.Locale.ROOT, "%5d %s%n", e.getValue(), e.getKey())));
		out.append("== full stacks\n");
		hitchStacks.entrySet().stream().sorted((x, y) -> y.getValue() - x.getValue()).limit(40)
			.forEach(e -> out.append(String.format(java.util.Locale.ROOT, "%5d %s%n", e.getValue(), e.getKey())));
		return out.toString();
	}

	public static void onFrameEnd() {
		GpuMarks.mark(GpuMarks.END);
		GpuMarks.frameEnd();
		dev.extremehorizons.ui.BugCapture.frameEnd();
		gpuFrameEnd();
		long now = System.nanoTime();
		renderThread = Thread.currentThread();
		frameStartNanos = now;
		if (lastNanos != 0 && recording && count < CAP) {
			frameMs[count] = (now - lastNanos) / 1e6f;
			endEpochMs[count] = System.currentTimeMillis();
			lodGpuMs[count] = lastLodGpuMs;
			lodCpuMs[count] = lastLodCpuMs;
			quads[count] = lastQuads;
			occluded[count] = lastOccluded;
			vsInv[count] = lastVsInvocations;
			fsInv[count] = lastFsInvocations;
			phases[count] = phaseNanos.clone();
			waitMs[count] = (afterWaitNanos - runTickNanos) / 1e6f;
			tickMs[count] = (renderStartNanos - afterWaitNanos) / 1e6f;
			renderMs[count] = (now - renderStartNanos) / 1e6f;
			postMs[count] = lastRenderEndNanos == 0 ? 0 : (runTickNanos - lastRenderEndNanos) / 1e6f;
			long gc = gcTotalMillis();
			gcMillis[count] = gcMillisAtFrameStart < 0 ? 0 : gc - gcMillisAtFrameStart;
			gcMillisAtFrameStart = gc;
			count++;
		}
		lastNanos = now;
		lastRenderEndNanos = now;
	}

	/**
	 * harness: GPU timestamps while recording (whole frame + marks). Reading them back syncs NVIDIA's driver thread, so
	 * runs judging stutter can switch them off ("gputimers off") and measure what a player gets.
	 */
	public static volatile boolean gpuTimers = true;

	/** GPU clock minus System.nanoTime at the recording's start (both nanoseconds): GPU timestamps on the CPU clock */
	public static long gpuClockOffset;

	public static void start() {
		if (gpuTimers) {
			GpuMarks.start();
		}
		gpuClockOffset = org.lwjgl.opengl.GL32.glGetInteger64(org.lwjgl.opengl.GL33.GL_TIMESTAMP) - System.nanoTime();
		java.util.Arrays.fill(gpuFrameMs, 0f);
		java.util.Arrays.fill(gpuEndNs, 0L);
		count = 0;
		recording = true;
		gcMillisAtFrameStart = -1;
	}

	public static float[][] gpuSegments;

	public static void stop() {
		gpuSegments = GpuMarks.stop();
		recording = false;
	}

	public static int count() {
		return count;
	}

	public static float[] frames() {
		return java.util.Arrays.copyOf(frameMs, count);
	}

	public static float[] lodGpu() {
		return java.util.Arrays.copyOf(lodGpuMs, count);
	}

	public static int[] occluded() {
		return java.util.Arrays.copyOf(occluded, count);
	}

	public static int[] quads() {
		return java.util.Arrays.copyOf(quads, count);
	}

	public static long[][] phases() {
		return java.util.Arrays.copyOf(phases, count);
	}

	/** GC time (ms, as reported by the collectors) that elapsed during each frame */
	public static long[] gcMillis() {
		return java.util.Arrays.copyOf(gcMillis, count);
	}

	public static long[] vsInvocations() {
		return java.util.Arrays.copyOf(vsInv, count);
	}

	public static long[] fsInvocations() {
		return java.util.Arrays.copyOf(fsInv, count);
	}

	public static float[] lodCpu() {
		return java.util.Arrays.copyOf(lodCpuMs, count);
	}
}
