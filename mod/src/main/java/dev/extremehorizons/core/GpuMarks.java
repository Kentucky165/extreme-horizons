package dev.extremehorizons.core;

import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL33;

/**
 * Harness diagnostics: GPU timestamps at fixed points of a frame, read back a few frames later, so a GPU-heavy frame
 * can be pinned to its part (before the LODs, LOD pass, opaque terrain, ..., GUI). Off unless recording.
 */
public final class GpuMarks {
	// in the order they happen in a frame (a segment is the time from the previous written point): the vanilla path's
	// LOD pass runs before the terrain, the shaderpack path's (dh*) after the opaque terrain
	public static final String[] POINTS = {"runTick", "packets", "tasks", "textures", "ticked", "preUpdate", "extracted", "start", "levelStart", "shadowStart", "shadowTerrain", "shadowLods", "shadowDone", "mainStart", "lodStart", "lodCull", "lodPrepared", "lodOpaque", "lodWater", "lodClip", "lodComposite", "lodEnd", "opaqueDone", "dhCull", "dhPrepared", "dhPrefill", "dhPrepass", "dhColor", "hizBuilt", "qcull2", "occlusionDone", "translucentStart", "dhWater", "translucentDone", "compositeStart", "levelDone", "frameUploads", "dsCover", "dsArrays", "dsWalls", "dsList", "frameDrawSet", "end"};
	public static final int RUN_TICK = 0;
	public static final int PACKETS = 1;
	public static final int TASKS = 2;
	public static final int TEXTURES = 3;
	public static final int TICKED = 4;
	public static final int PRE_UPDATE = 5;
	public static final int EXTRACTED = 6;
	public static final int START = 7;
	public static final int LEVEL_START = 8;
	public static final int SHADOW_START = 9;
	public static final int SHADOW_TERRAIN = 10;
	public static final int SHADOW_LODS = 11;
	public static final int SHADOW_DONE = 12;
	public static final int MAIN_START = 13;
	public static final int LOD_START = 14;
	public static final int LOD_CULL = 15;
	public static final int LOD_PREPARED = 16;
	public static final int LOD_OPAQUE = 17;
	public static final int LOD_WATER = 18;
	public static final int LOD_CLIP = 19;
	public static final int LOD_COMPOSITE = 20;
	public static final int LOD_END = 21;
	public static final int OPAQUE_DONE = 22;
	public static final int DH_CULL = 23;
	public static final int DH_PREPARED = 24;
	public static final int DH_PREFILL = 25;
	public static final int DH_PREPASS = 26;
	public static final int DH_COLOR = 27;
	public static final int HIZ_BUILT = 28;
	public static final int QCULL2 = 29;
	public static final int OCCLUSION_DONE = 30;
	public static final int TRANSLUCENT_START = 31;
	public static final int DH_WATER = 32;
	public static final int TRANSLUCENT_DONE = 33;
	public static final int COMPOSITE_START = 34;
	public static final int LEVEL_DONE = 35;
	// R152: the LOD's work at the frame's end (LodManager.drawSetAtFrameEnd): the uploads taken in, then the draw set
	public static final int FRAME_UPLOADS = 36;
	/** inside the draw set (LodManager.computeDrawSet): roots covered, drawn nodes' slot arrays, edge walls, draw list sent */
	public static final int DS_COVER = 37;
	public static final int DS_ARRAYS = 38;
	public static final int DS_WALLS = 39;
	public static final int DS_LIST = 40;
	public static final int FRAME_DRAW_SET = 41;
	public static final int END = 42;
	private static final int N = POINTS.length;
	private static final int RING = 8;
	private static final int CAP = 1 << 16;
	private static int[] queries;
	private static final boolean[][] written = new boolean[RING][N];
	private static final int[] frameIndex = new int[RING];
	private static long seq;
	private static volatile boolean on;
	private static int frame;
	/** per recorded frame: ms between consecutive points (index p = from point p-1 to the next written point) */
	private static final float[][] seg = new float[CAP][];
	/** the same on the render thread's clock (when each mark was issued): a GPU segment no longer than its CPU one
	 * may be the GPU waiting for commands */
	private static final float[][] segCpu = new float[CAP][];
	private static final long[][] cpuAt = new long[RING][N];
	/** stop(): the CPU segments of the frames it returned */
	public static float[][] lastCpu = new float[0][];
	/**
	 * harness: shader invocations between two marks (pipeline statistics, from statsFrom to statsTo), summed over the
	 * frames read back since statsReset
	 */
	public static volatile int statsFrom = -1, statsTo = -1;
	private static int[] statQ;
	private static final boolean[] statOpen = new boolean[RING], statDone = new boolean[RING];
	public static long statFrames, statFs, statVs, statPrims;

	private GpuMarks() {
	}

	public static void start() {
		java.util.Arrays.fill(seg, null);
		java.util.Arrays.fill(segCpu, null);
		frame = 0;
		on = true;
	}

	public static float[][] stop() {
		if (!on) {
			return new float[0][];
		}
		on = false;
		lastCpu = java.util.Arrays.copyOf(segCpu, frame);
		return java.util.Arrays.copyOf(seg, frame);
	}

	public static void mark(int point) {
		if (!on) {
			FramePacer.flushPoint(32);
			return;
		}
		try {
			mark0(point);
		} finally {
			// after the timestamp query: it goes to the GPU with this flush (not the next point's)
			FramePacer.flushPoint(32);
		}
	}

	/** a point that is no flush point (R152 frame-end marks): nothing at all unless recording */
	public static void markOnly(int point) {
		if (on) {
			mark0(point);
		}
	}

	private static void mark0(int point) {
		if (queries == null) {
			queries = new int[RING * N];
			GL15.glGenQueries(queries);
		}
		int s = (int) (seq % RING);
		GL33.glQueryCounter(queries[s * N + point], GL33.GL_TIMESTAMP);
		written[s][point] = true;
		cpuAt[s][point] = System.nanoTime();
		if (point == statsTo && statOpen[s]) {
			org.lwjgl.opengl.GL15.glEndQuery(org.lwjgl.opengl.GL46.GL_FRAGMENT_SHADER_INVOCATIONS);
			org.lwjgl.opengl.GL15.glEndQuery(org.lwjgl.opengl.GL46.GL_VERTEX_SHADER_INVOCATIONS);
			org.lwjgl.opengl.GL15.glEndQuery(org.lwjgl.opengl.GL46.GL_CLIPPING_OUTPUT_PRIMITIVES);
			statOpen[s] = false;
			statDone[s] = true;
		}
		if (point == statsFrom && !statOpen[s] && !statDone[s]) {
			if (statQ == null) {
				statQ = new int[RING * 3];
				GL15.glGenQueries(statQ);
			}
			org.lwjgl.opengl.GL15.glBeginQuery(org.lwjgl.opengl.GL46.GL_FRAGMENT_SHADER_INVOCATIONS, statQ[s * 3]);
			org.lwjgl.opengl.GL15.glBeginQuery(org.lwjgl.opengl.GL46.GL_VERTEX_SHADER_INVOCATIONS, statQ[s * 3 + 1]);
			org.lwjgl.opengl.GL15.glBeginQuery(org.lwjgl.opengl.GL46.GL_CLIPPING_OUTPUT_PRIMITIVES, statQ[s * 3 + 2]);
			statOpen[s] = true;
		}
	}

	/** render thread, end of each frame (after the "end" mark) */
	public static void frameEnd() {
		if (!on || queries == null) {
			return;
		}
		int s = (int) (seq % RING);
		frameIndex[s] = frame++;
		seq++;
		if (seq < RING) {
			return;
		}
		int o = (int) (seq % RING); // RING - 1 frames ago
		if (statOpen[o]) {
			// the end mark never came (no LOD water that frame...): close the queries, drop the frame
			org.lwjgl.opengl.GL15.glEndQuery(org.lwjgl.opengl.GL46.GL_FRAGMENT_SHADER_INVOCATIONS);
			org.lwjgl.opengl.GL15.glEndQuery(org.lwjgl.opengl.GL46.GL_VERTEX_SHADER_INVOCATIONS);
			org.lwjgl.opengl.GL15.glEndQuery(org.lwjgl.opengl.GL46.GL_CLIPPING_OUTPUT_PRIMITIVES);
			statOpen[o] = false;
		} else if (statDone[o]) {
			statFs += GL33.glGetQueryObjecti64(statQ[o * 3], GL15.GL_QUERY_RESULT);
			statVs += GL33.glGetQueryObjecti64(statQ[o * 3 + 1], GL15.GL_QUERY_RESULT);
			statPrims += GL33.glGetQueryObjecti64(statQ[o * 3 + 2], GL15.GL_QUERY_RESULT);
			statFrames++;
		}
		statDone[o] = false;
		int last = -1;
		for (int p = N - 1; p >= 0; p--) {
			if (written[o][p]) {
				last = p;
				break;
			}
		}
		if (last >= 0 && GL15.glGetQueryObjecti(queries[o * N + last], GL15.GL_QUERY_RESULT_AVAILABLE) != 0) {
			float[] d = new float[N], dc = new float[N];
			long prev = -1, prevCpu = -1;
			for (int p = 0; p < N; p++) {
				if (!written[o][p]) {
					continue;
				}
				long t = GL33.glGetQueryObjecti64(queries[o * N + p], GL15.GL_QUERY_RESULT);
				if (prev >= 0) {
					d[p] = (t - prev) / 1e6f;
					dc[p] = (cpuAt[o][p] - prevCpu) / 1e6f;
				}
				prev = t;
				prevCpu = cpuAt[o][p];
			}
			int idx = frameIndex[o];
			if (idx < CAP) {
				seg[idx] = d;
				segCpu[idx] = dc;
			}
		}
		java.util.Arrays.fill(written[o], false);
	}
}
