package dev.extremehorizons.render;

import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.textures.GpuTexture;
import dev.extremehorizons.ExtremeHorizons;
import dev.extremehorizons.core.EhConfig;
import dev.extremehorizons.harness.Harness;
import dev.extremehorizons.core.FrameStats;
import dev.extremehorizons.world.LodManager;
import it.unimi.dsi.fastutil.ints.IntArrayFIFOQueue;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL31;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GL33;
import org.lwjgl.opengl.GL40;
import org.lwjgl.opengl.GL42;
import org.lwjgl.opengl.GL43;
import org.lwjgl.opengl.GL45;
import org.lwjgl.opengl.GL46;
import org.lwjgl.opengl.ARBIndirectParameters;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

/**
 * The whole GPU side. Per frame: one compute dispatch culls every candidate section (frustum, camera-facing face
 * groups, vanilla coverage) and writes indirect draw commands; then three glMultiDrawElementsIndirectCount calls
 * (opaque, opaque-with-coverage-mask, water) draw everything into a private reversed-Z float-depth framebuffer, and a
 * full-screen pass composites it into the frame. CPU cost per frame is a handful of GL calls regardless of how many
 * sections are visible.
 */
public final class LodRenderer {
	private static LodRenderer instance;
	private static boolean failed;

	// SSBO binding points (high, out of the way of shaderpacks)
	static final int B_SECTIONS = 20, B_DRAWLIST = 21, B_COMMANDS = 22, B_COUNTERS = 23, B_QUADS = 24, B_MATERIALS = 25, B_BIOMES = 26;
	static final int U_ATLAS = 12, U_LIGHTMAP = 13, U_MASK = 14, U_DEPTH = 13, U_SCENE_DEPTH = 14, U_COVER = 11;
	/** ints of per-section cover bits per mask column (VanillaCoverage): 256 sections, a 4096-tall world */
	public static final int MASK_WORDS = 8;

	private static final int SECTION_INTS = 12;
	public static final int MAX_SLOTS = 1 << 18; // R135: 16 levels (lod.vsh, DhProgram have it too)
	/** visibility feedback: one bit per slot */
	private static final int VIS_BYTES = MAX_SLOTS / 8;
	private int visBuffer, visReadback;
	/** harness (R128): what a per-quad cull would leave out (qstat.comp), summed while on */
	public static volatile boolean debugQuadStats;
	private Shader qstat;
	private int qstatBuffer;
	/**
	 * R128 per-quad cull (qcull.comp): the quads its rewritten commands draw (one uint each), the dispatch sizes, a texture
	 * view of the list for shaderpack programs. LIST_CAP entries: room for every quad the section cull keeps (~10M at the
	 * reference view, 131072 chunks); a command that does not fit is drawn as before
	 */
	private static final int LIST_CAP = 1 << 24;
	private Shader qcull, qargs, qcull2;
	/** night 2: qcull.comp without the water code, for the opaque and masked regions (EH_OPAQUE_ONLY) */
	private Shader qcullOpaque;
	/** harness A/B: the first pass as one dispatch of the full variant over every region */
	public static volatile boolean debugOneQcull;
	private int quadListBuffer, quadArgsBuffer, quadListView, quadCountBuffer, command2Buffer;
	/**
	 * R128: the jitter probe's output (DhProgram.probe: four vec4 a program slot) and this frame's sample positions for
	 * the per-quad cull (qbox.glsl uJitterMode: 0 not known, 1 none - our own programs, 2 the probe's; IrisDhPath sets it
	 * before each prepare)
	 */
	private int probeBuffer;
	private int jitterMode = 1, nextJitterMode = 1, probeSlots;
	private final float[] probePos = new float[9];
	private float screenW = 1, screenH = 1;

	public int probeBuffer() {
		return probeBuffer;
	}

	/** shaderpack path, before prepare(): the probe slots written this frame (0: jitter not known) and its points */
	public void setJitterProbe(int slots, float[] pos9) {
		nextJitterMode = slots != 0 ? 2 : 0;
		probeSlots = slots;
		System.arraycopy(pos9, 0, probePos, 0, 9);
	}

	/** harness: the small-quad test's distance factor (qbox.glsl uSmallFactor) */
	// night 2: 0 = every quad (the test is exact for any; skipping it for near ones split warps: 0.04 ms slower)
	public static volatile float debugSmallFactor = 0f;

	/** R128: this frame's pyramid was built from the camera and matrix of the last one (no jitter): see qskip.comp */
	private boolean hizStatic;
	private int hizChangeBuffer;
	private Shader qskip;
	/** harness: the second pass runs even on an unchanged pyramid */
	public static volatile boolean debugNoStaticSkip;

	/** harness: 1 no small-quad test, 2 no exact second pass (bits) */
	public static volatile int debugJitterOff;
	/** harness: no jitter probe (the shaderpack path's jitter not known) */
	public static volatile boolean debugNoProbe;

	/** harness: the last probe, per program slot and point: the pack's position minus ours, in pixels */
	public String probeReport() {
		float[] b = new float[64];
		GL45.glGetNamedBufferSubData(probeBuffer, 0, b);
		StringBuilder sb = new StringBuilder("probe: mode " + jitterMode + ", slots " + Integer.toBinaryString(probeSlots));
		org.joml.Vector4f rc = new org.joml.Vector4f();
		for (int slot = 1; slot < 4; slot++) {
			if ((probeSlots & 1 << slot) == 0) {
				continue;
			}
			sb.append(" | slot ").append(slot).append(':');
			for (int k = 0; k < 3; k++) {
				int o = (slot * 4 + k) * 4;
				rc.set(probePos[k * 3], probePos[k * 3 + 1], probePos[k * 3 + 2], 1f);
				cullProjView.transform(rc);
				float jx = (b[o] / b[o + 3] - rc.x / rc.w) * screenW / 2, jy = (b[o + 1] / b[o + 3] - rc.y / rc.w) * screenH / 2;
				sb.append(String.format(java.util.Locale.ROOT, " (%.5f, %.5f)", jx, jy));
			}
		}
		return sb.toString();
	}

	private void setJitterUniforms(Shader s) {
		setMatrix(s.uniform("uCurProjView"), cullProjView);
		GL20.glUniform2f(s.uniform("uScreen"), screenW, screenH);
		GL20.glUniform1i(s.uniform("uJitterOff"), debugJitterOff);
		GL20.glUniform1f(s.uniform("uSmallFactor"), debugSmallFactor);
		// night 2: water tops in the no-pixel-centre test (their height from the surface code)
		GL20.glUniform1f(s.uniform("uSeaSurface"), seaSurface());
		GL20.glUniform1i(s.uniform("uWaterSample"), debugNoWaterSample ? 0 : 1);
		GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 36, probeBuffer);
	}

	/** harness A/B: water tops left out of the per-quad cull's no-pixel-centre test (as before night 2) */
	public static volatile boolean debugNoWaterSample;
	/** second draw (qcull2.comp: left out last frame's way, in sight this frame): commands per region */
	private static final int CAP2 = 1 << 15;
	/** harness: the second pass only counts (what would pop in), draws nothing */
	public static volatile boolean debugSecondStatsOnly;
	/** harness: the second pass without its pyramid test (what the rest of it costs; counting only) */
	public static volatile boolean debugSecondNoHiz;
	/** harness: the second pass returns before its loop (its fixed cost) */
	public static volatile boolean debugSecondNoLoop;
	/** harness: no second pass at all (what the first costs alone) */
	public static volatile boolean debugNoSecond;
	/** harness: quads left out / back in sight in the second pass, summed over read-back frames */
	public long statCulled, statBack, statFrames, secondRuns, statOverflow, statListFull, staticSkips;
	/** harness (night 2): the first pass's kept quads tested again against this frame's pyramid - hidden / tested */
	public long statKeptHidden, statKept;
	public static volatile boolean debugKeptStat;
	/** the per-quad cull ran this frame (main pass) */
	private boolean quadCulled;
	private double frameCamX, frameCamY, frameCamZ;
	private ByteBuffer visMap;
	private final boolean[] visWritten = new boolean[8];
	private final int[] visibleBits = new int[MAX_SLOTS / 32];
	private long visibleSeq;
	/** set by the LOD manager while a zoom wants to know which sections the GPU actually drew */
	public boolean visOn;
	// per region. (1 << 14 and eight levels' regions until R124 / R119: the levels from 7 up shared level 7's, and seen
	// from high up - every ring in view at once - their draws ran past the cap and were dropped, another set of them
	// every frame: squares of far terrain without their ground, flickering.) A section gives up to 3 draws (runs of
	// face groups turned to the camera): 4096 nodes x 2-3 sections x 3 at detail 64 fit
	private static final int CMD_CAP = 1 << 16;
	/** level * 3 + kind (0 opaque, 1 masked, 2 water): every level its own (cull.comp has the same numbers) */
	public static final int REGIONS = dev.extremehorizons.data.Levels.MAX_LEVELS * 3;
	/** plants (level 0 only), after the level regions */
	public static final int PLANT_REGION = REGIONS;
	private static final int ALL_REGIONS = REGIONS + 1;
	/**
	 * counters (R135, 16 levels): 0-48 commands per region (48 plants), 49 quads, 50 sections occluded, 51-53 per-quad
	 * cull (list fill, left out, back in sight), 64 + region quads per region (to 112), 120 second-draw overflow,
	 * 128 + region second-draw commands (to 176). The shaders (cull.comp, qcull*.comp) have the same numbers
	 */
	private static final int COUNTER_BYTES = 1024;
	/** first of the per-region quad counters */
	public static final int REGION_QUADS = 64;
	static {
		if (REGIONS != 48) {
			throw new IllegalStateException("cull.comp's region numbers are for 16 levels");
		}
	}
	private static final int QUAD_COUNTER = ALL_REGIONS;
	private static final int OCCLUDED_COUNTER = ALL_REGIONS + 1;
	private final HiZ hiz = new HiZ();
	private final Matrix4f frameProjView = new Matrix4f();
	private static final int MAX_QUADS_PER_DRAW = 1 << 15;
	/** near plane of the LOD's reversed-Z projection */
	public static final float NEAR = 0.05f;

	private final GeometryArena arena;
	private final MaterialTable materials;
	private Shader prefill;
	private final Shader flagScatter;
	private long lastSlowFlushLogMs;
	/** many scattered section records changed: (slot, record) pairs written on the GPU (records.comp) */
	private final Shader recordScatter;
	private int[] recordWrites = new int[0];
	private int recordBuffer, recordBufferCapacity;
	/** copies the frame's staged geometry into the arena (GeometryArena.flushScatter) */
	private final Shader arenaScatter;
	/** slots whose coverage flags changed (their records are not dirty otherwise): written by flags.comp */
	private final java.util.BitSet flagDirty = new java.util.BitSet();
	private final it.unimi.dsi.fastutil.ints.IntArrayList flagSlots = new it.unimi.dsi.fastutil.ints.IntArrayList();
	private int[] flagWrites = new int[0];
	private int flagBuffer, flagBufferCapacity;
	private final Shader cull, lodOpaque, lodMasked, lodWater, lodOpaqueAlpha, lodMaskedAlpha, lodWaterAlpha, composite, compositeSky;
	private final Shader lodFade, compositeFade;
	/** plants: their own draw (cut-out textures need a discard, which would cost every opaque LOD its early depth test) */
	private final Shader lodPlant, lodPlantAlpha;
	/** this frame's vanilla-path LOD pass ran (its cull output is what the hand-over pass redraws) */
	private boolean vanillaFrameDrawn;
	private final int sectionBuffer, drawListBuffer, commandBuffer, counterBuffer, indexBuffer, vao;
	private final int[] sectionMirror = new int[MAX_SLOTS * SECTION_INTS];
	/** section slots changed since the last flush (coverage flags change every frame while moving) */
	private final java.util.BitSet dirtySlots = new java.util.BitSet();
	private final IntArrayFIFOQueue freeSlots = new IntArrayFIFOQueue();
	private int nextSlot;
	private int drawCount;
	private int drawListCapacity;
	private final int atlasSampler, linearSampler;
	private final LodTargets targets = new LodTargets();
	private final int maskTexture;
	private final int maskBuffer;
	private final int coverTexture, coverBuffer;
	/**
	 * R147: per block column of the mask's chunks (by absolute chunk position modulo MASK_SIZE, 256 per chunk), the real
	 * world's highest block + 1 - minY (0 unknown): the shaderpack path drops LOD fragments above it where a real chunk
	 * is drawn beyond the pack's fade radius (VanillaCoverage.ABOVE_ONLY)
	 */
	private final int topTexture, topBuffer;
	public static final int TOP_COLUMNS = 256;
	public static final int MASK_SIZE = 128;
	// views of our buffers for programs that cannot use SSBOs (shaderpack programs): texture buffers
	private int quadsView, sectionsView, materialRectsView, materialInfoView, biomesView;
	private int viewArenaBuffer = -1, viewMaterialBuffer = -1;
	/** VAO for foreign programs: index buffer + attribute 0 = slot id, divisor 1 (baseInstance picks the slot) */
	private final int slotVao;
	private final int slotIdBuffer;
	/** GPU timing ring: start/end timestamps (+ shader invocation counts in harness runs) of the last RING frames */
	private static final int RING = 8;
	private final int[] timestamps = new int[RING * 2];
	private final int[] statQueries = new int[RING * 2];
	private final boolean[] statWritten = new boolean[RING];
	private boolean statsOpen;
	private int readFrame, pollTick;
	/** per ring frame: start, end timestamps, fragment and vertex invocations (written by the GPU, QUERY_BUFFER) */
	private static final int QUERY_BYTES = 32;
	private final int queryBuffer;
	private final ByteBuffer queryMap;
	private final long[] queryFences = new long[RING];
	private final int readback;
	private final ByteBuffer readbackMap;
	/** opaque draws, masked draws, water draws, quads drawn — of the frame 3 frames ago */
	public final int[] lastCounters = new int[COUNTER_BYTES / 4];
	private int timerFrame;
	/**
	 * GPU timing of the LOD pass (/eh stats, harness): off in normal play. Getting a query's result, even into a buffer
	 * with NO_WAIT, makes NVIDIA's driver thread sync with the game: 10-20 ms render-thread stalls at a 60 fps cap.
	 */
	public static volatile boolean gpuTiming;
	private final boolean[] timed = new boolean[RING];
	/** FramePacer frame of each slot's last copy (copyResults): all of it is done once the pacer has waited for that frame */
	private final long[] pacerFrame = new long[RING];
	/** frames whose query results were copied into the query buffer (a fence after each), always <= timerFrame - 2 */
	private int copiedFrame;
	private boolean arenaFullReported;

	// last frame's matrices (for stats / debug)
	private final Matrix4f lodProj = new Matrix4f();
	private final Matrix4f lodProjView = new Matrix4f();
	/**
	 * R128: the matrix the LODs are really drawn with this frame (reversed-Z form, for the frustum planes and the
	 * occlusion pyramid's screen positions): lodProj on the plain path; the shaderpack path draws with its own DH
	 * projection and the gbuffer model-view - no view bobbing there, while lodProj (the game's projection) has it: a
	 * walking player's bob moved the culls' idea of the screen by up to ~10 px from where the LODs landed
	 */
	private final Matrix4f cullProjView = new Matrix4f();
	private @org.jspecify.annotations.Nullable Matrix4fc drawProj, drawView;

	/** shaderpack path, before prepare(): the projection and model-view its LOD programs draw with this frame */
	public void setDrawMatrices(Matrix4fc projection, Matrix4fc modelView) {
		drawProj = projection;
		drawView = modelView;
	}
	private final Matrix4f invLodProj = new Matrix4f();
	public long lastQuadsDrawn;

	/** the arena's first size: by the detail setting, keeping a gigabyte of the graphics card free like growing does */
	private static long initialArenaQuads() {
		long base = 40L << 20;
		int q = EhConfig.get().quality;
		long want = Math.min(96L << 20, Math.max(base, base * q * q / 1600));
		long freeBytes = -1;
		if (want > base && org.lwjgl.opengl.GL.getCapabilities().GL_NVX_gpu_memory_info) {
			freeBytes = org.lwjgl.opengl.GL11.glGetInteger(0x9049) * 1024L; // GPU_MEMORY_INFO_CURRENT_AVAILABLE_VIDMEM_NVX
			if (freeBytes > 0) {
				long fit = (freeBytes - (1L << 30)) / GeometryArena.QUAD_BYTES;
				want = Math.max(base, Math.min(want, fit));
			}
		}
		ExtremeHorizons.LOG.info("LOD geometry arena for detail {}: {} MiB ({} MiB of video memory free)", q, want * GeometryArena.QUAD_BYTES >> 20,
			freeBytes < 0 ? "?" : Long.toString(freeBytes >> 20));
		return want;
	}

	private int arenaQuality = EhConfig.get().quality;

	private LodRenderer() {
		// 40M quads (320 MiB) at detail 40 and below, more with the detail (quads grow with its square), 64 MiB staging:
		// Big Globe's caves carved into the two nearest levels are +16M quads. Growing later copies the whole arena in
		// one frame (45-93 ms at detail 64, at the first view and again in the first deep cave)
		arena = new GeometryArena(initialArenaQuads(), 64L << 20);
		materials = new MaterialTable();
		cull = Shader.compute("eh_cull", "cull.comp", "");
		qstat = Shader.compute("eh_qstat", "qstat.comp", "");
		if (GlCaps.subgroupBallot32) {
			qcull = Shader.compute("eh_qcull", "qcull.comp", "");
			qcullOpaque = Shader.compute("eh_qcull_o", "qcull.comp", "#define EH_OPAQUE_ONLY");
			qargs = Shader.compute("eh_qargs", "qargs.comp", "");
			qcull2 = Shader.compute("eh_qcull2", "qcull2.comp", "");
			quadCountBuffer = GL45.glCreateBuffers();
			GL45.glNamedBufferStorage(quadCountBuffer, (long) ALL_REGIONS * CMD_CAP * 8, 0);
			probeBuffer = GL45.glCreateBuffers();
			GL45.glNamedBufferStorage(probeBuffer, 16 * 16, 0);
			command2Buffer = GL45.glCreateBuffers();
			GL45.glNamedBufferStorage(command2Buffer, (long) REGIONS * CAP2 * 20, 0);
			quadListBuffer = GL45.glCreateBuffers();
			GL45.glNamedBufferStorage(quadListBuffer, (long) LIST_CAP * 4, 0);
			quadArgsBuffer = GL45.glCreateBuffers();
			GL45.glNamedBufferStorage(quadArgsBuffer, 1024, 0); // three argument blocks (qargs.comp: at 0, 64, 128)
			quadListView = GL45.glCreateTextures(GL31.GL_TEXTURE_BUFFER);
			GL45.glTextureBuffer(quadListView, GL30.GL_R32UI, quadListBuffer);
		}
		qstatBuffer = GL45.glCreateBuffers();
		GL45.glNamedBufferStorage(qstatBuffer, 64, GL45.GL_DYNAMIC_STORAGE_BIT);
		try (MemoryStack st = MemoryStack.stackPush()) {
			GL45.glClearNamedBufferData(qstatBuffer, GL30.GL_R32UI, GL30.GL_RED_INTEGER, GL11.GL_UNSIGNED_INT, st.callocInt(1));
		}
		flagScatter = Shader.compute("eh_flags", "flags.comp", "");
		recordScatter = Shader.compute("eh_records", "records.comp", "");
		arenaScatter = Shader.compute("eh_arena_scatter", "arena_scatter.comp", "");
		lodOpaque = Shader.graphics("eh_lod", "lod.vsh", "lod.fsh", "");
		lodMasked = Shader.graphics("eh_lod_masked", "lod.vsh", "lod.fsh", "#define MASKED");
		lodWater = Shader.graphics("eh_lod_water", "lod.vsh", "lod.fsh", "#define MASKED\n#define WATER");
		lodOpaqueAlpha = Shader.graphics("eh_lod_a", "lod.vsh", "lod.fsh", "#define FOG_TO_ALPHA");
		lodMaskedAlpha = Shader.graphics("eh_lod_masked_a", "lod.vsh", "lod.fsh", "#define MASKED\n#define FOG_TO_ALPHA");
		lodWaterAlpha = Shader.graphics("eh_lod_water_a", "lod.vsh", "lod.fsh", "#define MASKED\n#define WATER\n#define FOG_TO_ALPHA");
		composite = Shader.graphics("eh_composite", "composite.vsh", "composite.fsh", "");
		compositeSky = Shader.graphics("eh_composite_sky", "composite.vsh", "composite.fsh", "#define SKY_ONLY");
		lodFade = Shader.graphics("eh_lod_fade", "lod.vsh", "lod.fsh", "#define MASKED\n#define FADE");
		compositeFade = Shader.graphics("eh_composite_fade", "composite.vsh", "composite.fsh", "#define FADE");
		lodPlant = Shader.graphics("eh_lod_plant", "lod.vsh", "lod.fsh", "#define MASKED\n#define PLANT");
		lodPlantAlpha = Shader.graphics("eh_lod_plant_a", "lod.vsh", "lod.fsh", "#define MASKED\n#define PLANT\n#define FOG_TO_ALPHA");

		sectionBuffer = GL45.glCreateBuffers();
		GL45.glNamedBufferStorage(sectionBuffer, (long) MAX_SLOTS * SECTION_INTS * 4, GL45.GL_DYNAMIC_STORAGE_BIT);
		drawListCapacity = 1 << 16;
		drawListBuffer = GL45.glCreateBuffers();
		GL45.glNamedBufferData(drawListBuffer, (long) drawListCapacity * 4, GL15.GL_DYNAMIC_DRAW);
		commandBuffer = GL45.glCreateBuffers();
		GL45.glNamedBufferStorage(commandBuffer, (long) ALL_REGIONS * CMD_CAP * 20, 0);
		counterBuffer = GL45.glCreateBuffers();
		GL45.glNamedBufferStorage(counterBuffer, COUNTER_BYTES, GL45.GL_DYNAMIC_STORAGE_BIT);

		// static index buffer: quad q -> vertices 4q..4q+3, two counter-clockwise triangles
		indexBuffer = GL45.glCreateBuffers();
		IntBuffer idx = MemoryUtil.memAllocInt(MAX_QUADS_PER_DRAW * 6);
		for (int q = 0; q < MAX_QUADS_PER_DRAW; q++) {
			int v = q * 4;
			idx.put(v).put(v + 1).put(v + 2).put(v + 2).put(v + 3).put(v);
		}
		idx.flip();
		GL45.glNamedBufferStorage(indexBuffer, idx, 0);
		MemoryUtil.memFree(idx);
		vao = GL45.glCreateVertexArrays();
		GL45.glVertexArrayElementBuffer(vao, indexBuffer);

		atlasSampler = GL33.glGenSamplers();
		GL33.glSamplerParameteri(atlasSampler, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST_MIPMAP_LINEAR);
		GL33.glSamplerParameteri(atlasSampler, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
		GL33.glSamplerParameteri(atlasSampler, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
		GL33.glSamplerParameteri(atlasSampler, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
		linearSampler = GL33.glGenSamplers();
		GL33.glSamplerParameteri(linearSampler, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
		GL33.glSamplerParameteri(linearSampler, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
		GL33.glSamplerParameteri(linearSampler, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
		GL33.glSamplerParameteri(linearSampler, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);

		maskBuffer = GL45.glCreateBuffers();
		GL45.glNamedBufferStorage(maskBuffer, (long) MASK_SIZE * MASK_SIZE, GL45.GL_DYNAMIC_STORAGE_BIT);
		try (MemoryStack st = MemoryStack.stackPush()) {
			GL45.glClearNamedBufferData(maskBuffer, GL30.GL_R8UI, GL30.GL_RED_INTEGER, GL11.GL_UNSIGNED_BYTE, st.calloc(4));
		}
		maskTexture = GL45.glCreateTextures(GL31.GL_TEXTURE_BUFFER);
		GL45.glTextureBuffer(maskTexture, GL30.GL_R8UI, maskBuffer);
		coverBuffer = GL45.glCreateBuffers();
		GL45.glNamedBufferStorage(coverBuffer, (long) MASK_SIZE * MASK_SIZE * MASK_WORDS * 4, GL45.GL_DYNAMIC_STORAGE_BIT);
		try (MemoryStack st = MemoryStack.stackPush()) {
			GL45.glClearNamedBufferData(coverBuffer, GL30.GL_R32UI, GL30.GL_RED_INTEGER, GL11.GL_UNSIGNED_INT, st.calloc(4));
		}
		coverTexture = GL45.glCreateTextures(GL31.GL_TEXTURE_BUFFER);
		GL45.glTextureBuffer(coverTexture, GL30.GL_R32UI, coverBuffer);
		topBuffer = GL45.glCreateBuffers();
		GL45.glNamedBufferStorage(topBuffer, (long) MASK_SIZE * MASK_SIZE * TOP_COLUMNS * 2, GL45.GL_DYNAMIC_STORAGE_BIT);
		try (MemoryStack st = MemoryStack.stackPush()) {
			GL45.glClearNamedBufferData(topBuffer, GL30.GL_R16UI, GL30.GL_RED_INTEGER, GL11.GL_UNSIGNED_SHORT, st.calloc(4));
		}
		topTexture = GL45.glCreateTextures(GL31.GL_TEXTURE_BUFFER);
		GL45.glTextureBuffer(topTexture, GL30.GL_R16UI, topBuffer);

		slotIdBuffer = GL45.glCreateBuffers();
		// twice MAX_SLOTS: a command the per-quad cull rewrote names slot + MAX_SLOTS (its quads come from the list)
		IntBuffer ids = MemoryUtil.memAllocInt(MAX_SLOTS * 2);
		for (int i = 0; i < MAX_SLOTS * 2; i++) {
			ids.put(i);
		}
		ids.flip();
		GL45.glNamedBufferStorage(slotIdBuffer, ids, 0);
		MemoryUtil.memFree(ids);
		slotVao = GL45.glCreateVertexArrays();
		GL45.glVertexArrayElementBuffer(slotVao, indexBuffer);
		GL45.glEnableVertexArrayAttrib(slotVao, 0);
		GL45.glVertexArrayAttribIFormat(slotVao, 0, 1, GL11.GL_UNSIGNED_INT, 0);
		GL45.glVertexArrayAttribBinding(slotVao, 0, 0);
		GL45.glVertexArrayVertexBuffer(slotVao, 0, slotIdBuffer, 0, 4);
		GL45.glVertexArrayBindingDivisor(slotVao, 0, 1);
		GL15.glGenQueries(timestamps);
		readback = GL45.glCreateBuffers();
		int rflags = GL30.GL_MAP_READ_BIT | org.lwjgl.opengl.GL44.GL_MAP_PERSISTENT_BIT | org.lwjgl.opengl.GL44.GL_MAP_COHERENT_BIT;
		GL15.glGenQueries(statQueries);
		queryBuffer = GL45.glCreateBuffers();
		int qflags = GL30.GL_MAP_READ_BIT | org.lwjgl.opengl.GL44.GL_MAP_PERSISTENT_BIT | org.lwjgl.opengl.GL44.GL_MAP_COHERENT_BIT;
		GL45.glNamedBufferStorage(queryBuffer, (long) RING * QUERY_BYTES, qflags);
		queryMap = GL45.glMapNamedBufferRange(queryBuffer, 0, (long) RING * QUERY_BYTES, qflags).order(java.nio.ByteOrder.nativeOrder());
		GL45.glNamedBufferStorage(readback, (long) RING * COUNTER_BYTES, rflags);
		visBuffer = GL45.glCreateBuffers();
		GL45.glNamedBufferStorage(visBuffer, VIS_BYTES, GL45.GL_DYNAMIC_STORAGE_BIT);
		visReadback = GL45.glCreateBuffers();
		GL45.glNamedBufferStorage(visReadback, (long) RING * VIS_BYTES, rflags);
		visMap = GL45.glMapNamedBufferRange(visReadback, 0, (long) RING * VIS_BYTES, rflags).order(java.nio.ByteOrder.nativeOrder());
		readbackMap = GL45.glMapNamedBufferRange(readback, 0, (long) RING * COUNTER_BYTES, rflags).order(java.nio.ByteOrder.nativeOrder());
		hiz.compile();
		prefill = Shader.graphics("eh_prefill", "composite.vsh", "depth_prefill.fsh", "");
		materials.compileShaders();
		ExtremeHorizons.LOG.info("LOD renderer ready");
	}

	/** null when the GPU cannot run it (logged once) */
	public static LodRenderer get() {
		if (instance == null && !failed) {
			if (!GlCaps.supported()) {
				failed = true;
				return null;
			}
			try {
				instance = new LodRenderer();
			} catch (RuntimeException e) {
				failed = true;
				ExtremeHorizons.LOG.error("LOD renderer could not start", e);
			}
		}
		return instance;
	}

	public static LodRenderer getIfCreated() {
		return instance;
	}

	public GeometryArena arena() {
		return arena;
	}

	public MaterialTable materials() {
		return materials;
	}

	public void reportArenaFull() {
		if (!arenaFullReported) {
			arenaFullReported = true;
			ExtremeHorizons.LOG.warn("LOD geometry arena is full ({} quads); lower quality or distance", arena.capacity());
		}
	}

	// ------------------------------------------------------------------ section table

	public int allocSlot() {
		if (!freeSlots.isEmpty()) {
			return freeSlots.dequeueInt();
		}
		if (nextSlot >= MAX_SLOTS) {
			throw new IllegalStateException("out of LOD section slots");
		}
		return nextSlot++;
	}

	public void freeSlot(int slot) {
		int o = slot * SECTION_INTS;
		java.util.Arrays.fill(sectionMirror, o, o + SECTION_INTS, 0);
		markDirty(slot);
		freeSlots.enqueue(slot);
	}

	/**
	 * {@code kind}: SectionMesh.KIND_* (the cull pass draws cave meshes only for a camera in a cave, caps only outside),
	 * | SectionMesh.bounds << 2 (the box the quads lie in)
	 */
	public void setSection(int slot, int ox, int oy, int oz, int level, int flags, long quadBase, int[] counts, int kind) {
		int o = slot * SECTION_INTS;
		sectionMirror[o] = ox;
		sectionMirror[o + 1] = oy;
		sectionMirror[o + 2] = oz;
		sectionMirror[o + 3] = level | (flags << 8);
		sectionMirror[o + 4] = (int) quadBase;
		sectionMirror[o + 5] = counts[0] | (counts[1] << 16);
		sectionMirror[o + 6] = counts[2] | (counts[3] << 16);
		sectionMirror[o + 7] = counts[4] | (counts[5] << 16);
		sectionMirror[o + 8] = counts[6];
		sectionMirror[o + 9] = kind;
		sectionMirror[o + 10] = counts[7];
		markDirty(slot);
	}

	public void setSectionFlags(int slot, int flags) {
		int o = slot * SECTION_INTS + 3;
		int v = (sectionMirror[o] & 0xFF) | (flags << 8);
		if (v != sectionMirror[o]) {
			sectionMirror[o] = v;
			// a whole-record upload carries the flags too; otherwise only the flags go up (flags.comp)
			if (!dirtySlots.get(slot) && !flagDirty.get(slot)) {
				flagDirty.set(slot);
				flagSlots.add(slot);
			}
		}
	}

	/** the cross-fade clock: ms, 30 bits (Section.extra.w) */
	/** harness: LODs coloured by their light (red block, green sky, blue glowing material) */
	public static volatile boolean debugLight;
	/** harness: every LOD fragment solid magenta, unlit and unfogged (where LODs show through the real chunks) */
	public static volatile boolean debugMagenta;
	/** harness `lodfaces on` (R149): LOD fragments coloured by face direction, ice / water bright, masked programs pale */
	public static volatile boolean debugFaces;
	/** harness A/B (R111): the ambient occlusion in the meshes is not drawn (the path without a shaderpack) */
	public static volatile boolean debugNoAo;

	public static int xfadeNow() {
		return (int) (System.currentTimeMillis() & 0x3FFFFFFFL);
	}

	/** a section's level cross-fade (0 none, else mode | start << 2, LodManager) */
	public void setSectionFade(int slot, int fade) {
		int o = slot * SECTION_INTS + 11;
		if (sectionMirror[o] != fade) {
			sectionMirror[o] = fade;
			markDirty(slot);
		}
	}

	public int[] sectionMirror() {
		return sectionMirror;
	}

	/**
	 * Coverage flags that changed without the rest of the record: (slot, flags) pairs in one small upload, scattered into
	 * the section records by flags.comp. Runs before the record copies of this frame (a slot whose record is also dirty
	 * gets the full record after it).
	 */
	private void flushFlags() {
		int n = flagSlots.size();
		if (n == 0) {
			return;
		}
		if (flagWrites.length < n * 2) {
			flagWrites = new int[Math.max(n * 2, 4096)];
		}
		int k = 0;
		for (int i = 0; i < n; i++) {
			int slot = flagSlots.getInt(i);
			if (dirtySlots.get(slot)) {
				continue; // the whole record goes up anyway
			}
			flagWrites[k++] = slot;
			flagWrites[k++] = sectionMirror[slot * SECTION_INTS + 3] >>> 8;
		}
		flagSlots.clear();
		flagDirty.clear();
		int count = k / 2;
		if (count == 0) {
			return;
		}
		long bytes = (long) count * 8;
		if (flagBufferCapacity < bytes) {
			if (flagBuffer != 0) {
				GL15.glDeleteBuffers(flagBuffer);
			}
			flagBufferCapacity = (int) Math.max(bytes, 64 * 1024);
			flagBuffer = GL45.glCreateBuffers();
			GL45.glNamedBufferStorage(flagBuffer, flagBufferCapacity, GL45.GL_DYNAMIC_STORAGE_BIT);
		}
		if (!arena.uploadInts(flagBuffer, 0, flagWrites, 0, k)) {
			// no staging room: whole records for these slots instead (a slower path, never a stall)
			for (int i = 0; i < k; i += 2) {
				markDirty(flagWrites[i]);
			}
			return;
		}
		GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, B_SECTIONS, sectionBuffer);
		GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 29, flagBuffer);
		GL20.glUseProgram(flagScatter.id);
		GL30.glUniform1ui(flagScatter.uniform("uCount"), count);
		GL43.glDispatchCompute((count + 63) / 64, 1, 1);
		GL42.glMemoryBarrier(GL43.GL_SHADER_STORAGE_BARRIER_BIT | GL42.GL_TEXTURE_FETCH_BARRIER_BIT | GL42.GL_BUFFER_UPDATE_BARRIER_BIT);
		GL20.glUseProgram(0);
	}

	public int sectionBufferForHarness() {
		return sectionBuffer;
	}

	private void markDirty(int slot) {
		dirtySlots.set(slot);
	}

	/**
	 * Uploads the changed section slots as runs (gaps of a few clean slots are bridged) through the staging ring. One
	 * min..max range used to span most of the table once coverage flags moved, and a big glBufferSubData on a buffer
	 * the GPU is reading can stall the render thread for milliseconds.
	 */
	/**
	 * R128 (deferDrawSet): work at the frame's end - the LOD world's uploads and the next frame's draw set - with its
	 * GPU side sent there as well (material records, section records, the staged geometry's copy), as a staging frame of
	 * its own: the next frame's shadow pass, before its prepare(), already sees all of it
	 */
	public void frameEndWork(Runnable work) {
		arena.beginFrame();
		materials.update();
		work.run();
		flushSections();
		arena.flushScatter(arenaScatter.id, arenaScatter.uniform("uCount"));
		arena.endFrame();
		GL20.glUseProgram(0);
		GlStateReset.afterForeignGl();
	}

	private void flushSections() {
		flushFlags();
		int first = dirtySlots.nextSetBit(0);
		if (first < 0) {
			return;
		}
		// many scattered changes (coverage flags flipping while chunks load): one copy of the whole span is cheaper
		// than hundreds of small ones
		int runs = 0;
		for (int k = first; k >= 0 && runs <= 64; k = dirtySlots.nextSetBit(dirtySlots.nextClearBit(k) + 8)) {
			runs++;
		}
		if (runs > 64 && scatterRecords(first)) {
			dirtySlots.clear();
			return;
		}
		if (runs > 64) {
			int end = dirtySlots.length();
			int from = first * SECTION_INTS, count = (end - first) * SECTION_INTS;
			if (!arena.uploadInts(sectionBuffer, (long) from * 4, sectionMirror, from, count)) {
				IntBuffer b = MemoryUtil.memAllocInt(count);
				b.put(sectionMirror, from, count).flip();
				GL45.glNamedBufferSubData(sectionBuffer, (long) from * 4, b);
				MemoryUtil.memFree(b);
			}
			dirtySlots.clear();
			return;
		}
		int i = first;
		while (i >= 0) {
			int end = dirtySlots.nextClearBit(i);
			int next = dirtySlots.nextSetBit(end);
			while (next >= 0 && next - end <= 8) {
				end = dirtySlots.nextClearBit(next);
				next = dirtySlots.nextSetBit(end);
			}
			int from = i * SECTION_INTS, count = (end - i) * SECTION_INTS;
			if (!arena.uploadInts(sectionBuffer, (long) from * 4, sectionMirror, from, count)) {
				// staging ring full (a burst of new geometry): plain upload for the rest
				IntBuffer b = MemoryUtil.memAllocInt(count);
				b.put(sectionMirror, from, count).flip();
				GL45.glNamedBufferSubData(sectionBuffer, (long) from * 4, b);
				MemoryUtil.memFree(b);
			}
			i = next;
		}
		dirtySlots.clear();
	}

	/** the dirty records from slot {@code first} on, scattered on the GPU; false = no staging room (copy them instead) */
	private boolean scatterRecords(int first) {
		int count = dirtySlots.cardinality();
		int words = count * 13;
		if (recordWrites.length < words) {
			recordWrites = new int[Math.max(words + (words >> 2), 13 * 1024)];
		}
		int k = 0;
		for (int s = first; s >= 0; s = dirtySlots.nextSetBit(s + 1)) {
			recordWrites[k++] = s;
			System.arraycopy(sectionMirror, s * SECTION_INTS, recordWrites, k, SECTION_INTS);
			k += SECTION_INTS;
		}
		long bytes = (long) k * 4;
		if (recordBufferCapacity < bytes) {
			if (recordBuffer != 0) {
				GL15.glDeleteBuffers(recordBuffer);
			}
			recordBufferCapacity = (int) Math.max(bytes + (bytes >> 1), 256 * 1024);
			recordBuffer = GL45.glCreateBuffers();
			GL45.glNamedBufferStorage(recordBuffer, recordBufferCapacity, GL45.GL_DYNAMIC_STORAGE_BIT);
		}
		if (!arena.uploadInts(recordBuffer, 0, recordWrites, 0, k)) {
			return false;
		}
		GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, B_SECTIONS, sectionBuffer);
		GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 29, recordBuffer);
		GL20.glUseProgram(recordScatter.id);
		GL30.glUniform1ui(recordScatter.uniform("uCount"), k / 13);
		GL43.glDispatchCompute((k / 13 + 63) / 64, 1, 1);
		GL42.glMemoryBarrier(GL43.GL_SHADER_STORAGE_BARRIER_BIT | GL42.GL_TEXTURE_FETCH_BARRIER_BIT | GL42.GL_BUFFER_UPDATE_BARRIER_BIT);
		GL20.glUseProgram(0);
		return true;
	}

	/** harness: only levels up to this one are drawn (what each level costs on the GPU) */
	public static volatile int debugMaxLevel = 255;

	public void setDrawList(IntArrayList slots) {
		int n = slots.size();
		if (n > drawListCapacity) {
			drawListCapacity = Integer.highestOneBit(n) * 2;
			GL45.glNamedBufferData(drawListBuffer, (long) drawListCapacity * 4, GL15.GL_DYNAMIC_DRAW);
		}
		if (n > 0 && !arena.uploadInts(drawListBuffer, 0, slots.elements(), 0, n)) {
			IntBuffer b = MemoryUtil.memAllocInt(n);
			b.put(slots.elements(), 0, n).flip();
			GL45.glNamedBufferSubData(drawListBuffer, 0, b);
			MemoryUtil.memFree(b);
		}
		drawCount = n;
	}


	/**
	 * R128 second pass, after the opaque LODs are drawn and this frame's occlusion pyramid is built (buildOcclusion): the
	 * quads the first pass left out as hidden behind LAST frame's surfaces are tested against THIS frame's, and the ones in
	 * sight are written as commands of a second draw (drawOpaqueSecond, and drawWater for the water regions). Without
	 * it a quad behind a ridge the camera just moved past would be missing for a frame. False when nothing was culled.
	 */
	public boolean quadCullSecond() {
		return quadCullSecond(false);
	}

	/**
	 * Night 2: with recull (the shaderpack path with a full depth pre-pass: IrisDhPath.renderOpaqueAll runs this pass
	 * after the pre-pass, the pyramid built from its depth, before the colour pass) the first pass's kept quads are tested
	 * against this frame's pyramid too, the hidden ones taken out of the lists (qcull2.comp uRecull) - the colour pass
	 * runs the pack's whole vertex stage, and from high up ~27% of the kept quads are behind nearer LODs (the first pass
	 * tests last frame's pyramid with a margin)
	 */
	public boolean quadCullSecond(boolean recull) {
		if (!quadCulled || !hiz.valid() || debugNoSecond) {
			return false;
		}
		secondRuns++;
		bindBuffers();
		GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 29, quadListBuffer);
		GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 31, quadCountBuffer);
		GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 32, command2Buffer);
		GL20.glUseProgram(qcull2.id);
		GL30.glUniform1ui(qcull2.uniform("uCap"), CMD_CAP);
		GL30.glUniform1ui(qcull2.uniform("uCap2"), CAP2);
		GL30.glUniform1ui(qcull2.uniform("uMaxSlots"), MAX_SLOTS);
		GL20.glUniform1i(qcull2.uniform("uStatsOnly"), debugSecondNoLoop ? 2 : debugSecondStatsOnly ? 1 : 0);
		GL20.glUniform3i(qcull2.uniform("uCamBlock"), camBX, camBY, camBZ);
		GL20.glUniform3f(qcull2.uniform("uCamFrac"), camFX, camFY, camFZ);
		GL20.glUniform1f(qcull2.uniform("uYTopRel"), yTop() - camBY - camFY);
		uploadPlanes(qcull2.uniform("uPlanes"), cullProjView, NEAR);
		// this frame's pyramid, seen from this frame's camera
		GL20.glUniform1i(qcull2.uniform("uHiZ"), debugSecondNoHiz ? 0 : 1);
		setMatrix(qcull2.uniform("uPrevProjView"), hiz.projView);
		GL20.glUniform3f(qcull2.uniform("uPrevCamDelta"), (float) (hiz.camX - frameCamX), (float) (hiz.camY - frameCamY), (float) (hiz.camZ - frameCamZ));
		GL20.glUniform2i(qcull2.uniform("uHiZSrc"), hiz.srcWidth(), hiz.srcHeight());
		GL20.glUniform2i(qcull2.uniform("uHiZSize"), hiz.width(), hiz.height());
		GL20.glUniform1i(qcull2.uniform("uHiZLevels"), hiz.levels());
		GL45.glBindTextureUnit(15, hiz.texture());
		GL33.glBindSampler(15, hiz.sampler());
		GL30.glUniform1ui(qcull2.uniform("uRegions"), REGIONS);
		GL20.glUniform1i(qcull2.uniform("uQDebug"), debugQuadTests);
		GL20.glUniform1f(qcull2.uniform("uDilate"), quadDilatePx());
		GL20.glUniform1i(qcull2.uniform("uStats"), debugCullStats ? 1 : 0);
		GL20.glUniform1i(qcull2.uniform("uKeptStat"), debugKeptStat ? 1 : 0);
		GL20.glUniform1i(qcull2.uniform("uRecull"), recull ? 1 : 0);
		setJitterUniforms(qcull2);
		float[] b2 = debugQuadBias2 != null ? debugQuadBias2 : QUAD_BIAS;
		GL20.glUniform3f(qcull2.uniform("uBias"), b2[0], b2[1], b2[2]);
		GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 30, quadArgsBuffer);
		if (hizStatic && hizChangeBuffer != 0) {
			// an unchanged pyramid from an unchanged camera: zero workgroups unless a texel changed
			if (qskip == null) {
				qskip = Shader.compute("eh_qskip", "qskip.comp", "");
			}
			GL20.glUseProgram(qskip.id);
			GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 37, hizChangeBuffer);
			GL43.glDispatchCompute(1, 1, 1);
			GL42.glMemoryBarrier(GL42.GL_COMMAND_BARRIER_BIT | GL43.GL_SHADER_STORAGE_BARRIER_BIT);
			GL20.glUseProgram(qcull2.id);
			staticSkips++;
		}
		GL15.glBindBuffer(GL43.GL_DISPATCH_INDIRECT_BUFFER, quadArgsBuffer);
		GL43.glDispatchComputeIndirect(0);
		GL15.glBindBuffer(GL43.GL_DISPATCH_INDIRECT_BUFFER, 0);
		GL42.glMemoryBarrier(GL42.GL_COMMAND_BARRIER_BIT | GL43.GL_SHADER_STORAGE_BARRIER_BIT | GL42.GL_TEXTURE_FETCH_BARRIER_BIT);
		GL45.glBindTextureUnit(15, 0);
		GL33.glBindSampler(15, 0);
		GL20.glUseProgram(0);
		// this frame's counters again, with the second pass's (the copy after the first cull had none of them)
		GL45.glCopyNamedBufferSubData(counterBuffer, readback, 0, (timerFrame & (RING - 1)) * (long) COUNTER_BYTES, COUNTER_BYTES);
		return !debugSecondStatsOnly;
	}

	/** harness A/B (night 2): no re-cull of the kept quads after a full depth pre-pass */
	public static volatile boolean debugNoRecull;

	/** harness (night 2): quads the re-cull took out of the colour pass */
	public long statRecull;

	/** the second pass's opaque (or masked) commands, with the program and state the first pass drew them with */
	public void drawOpaqueSecond(boolean masked) {
		if (!quadCulled) {
			return;
		}
		GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, command2Buffer);
		for (int level = 0; level < REGIONS / 3; level++) {
			drawRegion2(level * 3 + (masked ? 1 : 0));
		}
		GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, commandBuffer);
	}

	private void drawRegion2(int region) {
		if (GlCaps.indirectCountArb) {
			ARBIndirectParameters.glMultiDrawElementsIndirectCountARB(GL11.GL_TRIANGLES, GL11.GL_UNSIGNED_INT,
				(long) region * CAP2 * 20, (long) (128 + region) * 4, CAP2, 20);
		} else {
			GL46.glMultiDrawElementsIndirectCount(GL11.GL_TRIANGLES, GL11.GL_UNSIGNED_INT,
				(long) region * CAP2 * 20, (long) (128 + region) * 4, CAP2, 20);
		}
	}

	/** the per-quad cull's depth margin (qbox.glsl uBias): relative, voxels, blocks */
	private static final float[] QUAD_BIAS = {0.01f, 2f, 0f};
	/** harness: the depth margin of the second / first pass (null: QUAD_BIAS) */
	public static volatile float @org.jspecify.annotations.Nullable [] debugQuadBias2, debugQuadBias1;

	/** harness: the first pass's margin (-1: none) */
	public static volatile float debugQuadDilate1 = -1f;
	/** harness: the per-quad cull's footprint margin in pixels (-1 = automatic: 0.5 under a shaderpack, 0.02 without) */
	public static volatile float debugQuadDilate = -1f;

	/** pixels the per-quad cull widens a quad's screen box by: a shaderpack's TAA jitter moves pictures up to a pixel */
	private static float quadDilatePx() {
		if (debugQuadDilate >= 0f) {
			return debugQuadDilate;
		}
		// (Bliss: at most 7/8 of half a pixel each way - TAA_jitter.glsl. Half a pixel in both passes: the same fps at the
		// reference spot (80), -3 fps at y 230 (60.5 vs 63.4; cull off 55.4). One pixel took most of the gain up there: far
		// quads are sub-pixel and nearly all lie within a pixel of something farther)
		// (without a pack 0.02: the rasterizer snaps corners to 1/256 pixel, a float box edge can miss a pixel centre by that)
		return dev.extremehorizons.compat.IrisCompat.LOADED && dev.extremehorizons.compat.IrisCompat.packInUse() ? 0.5f : 0.02f;
	}

	/**
	 * harness: the culls' statistics counters (quads, occluded sections, quads per region, left out, back in sight) - a
	 * same-address atomic per command, so off unless asked for (harness "cullstats on")
	 */
	public static volatile boolean debugCullStats;

	/** harness: the section cull tests whole sections' boxes, not the box their quads lie in (SectionMesh.bounds) */
	public static volatile boolean debugWholeBoxes;

	/** harness: per-quad tests switched off (1 frustum, 2 facing, 4 pyramid) */
	public static volatile int debugQuadTests;

	/** harness: the per-quad cull switched off for the frames from now on (A/B in one run) */
	public static volatile boolean debugFreezeQuads;

	/** quads the per-quad cull left out in the last read-back frame */
	public int quadsCulled() {
		return lastCounters[52];
	}

	/** harness: the per-quad cull statistics summed since the last call (quads, frustum, back, hidden, any, commands), then reset */
	public int[] takeQuadStats() {
		int[] out = new int[16];
		GL45.glGetNamedBufferSubData(qstatBuffer, 0, out);
		try (MemoryStack st = MemoryStack.stackPush()) {
			GL45.glClearNamedBufferData(qstatBuffer, GL30.GL_R32UI, GL30.GL_RED_INTEGER, GL11.GL_UNSIGNED_INT, st.callocInt(1));
		}
		return out;
	}

	public int drawCount() {
		return drawCount;
	}

	/** harness: the driver's binary of the per-quad cull programs (NVIDIA puts its assembly text in it) */
	public java.util.Map<String, byte[]> cullBinaries() {
		java.util.Map<String, byte[]> m = new java.util.LinkedHashMap<>();
		for (var e : java.util.Map.of("qcull", qcull == null ? 0 : qcull.id, "qcull2", qcull2 == null ? 0 : qcull2.id, "cull", cull.id).entrySet()) {
			if (e.getValue() == 0) {
				continue;
			}
			int len = GL20.glGetProgrami(e.getValue(), org.lwjgl.opengl.GL41.GL_PROGRAM_BINARY_LENGTH);
			if (len <= 0) {
				continue;
			}
			try (MemoryStack st = MemoryStack.stackPush()) {
				java.nio.ByteBuffer buf = org.lwjgl.system.MemoryUtil.memAlloc(len);
				java.nio.IntBuffer fmt = st.mallocInt(1), got = st.mallocInt(1);
				org.lwjgl.opengl.GL41.glGetProgramBinary(e.getValue(), got, fmt, buf);
				byte[] b = new byte[got.get(0)];
				buf.get(b);
				org.lwjgl.system.MemoryUtil.memFree(buf);
				m.put(e.getKey(), b);
			}
		}
		return m;
	}

	// ------------------------------------------------------------------ frame

	/** everything a frame needs, captured from vanilla */
	public static final class Frame {
		public double camX, camY, camZ;
		public final Matrix4f view = new Matrix4f();
		public final Matrix4f projBase = new Matrix4f();
		public final Matrix4f projFinal = new Matrix4f();
		public final Vector4f fogColor = new Vector4f();
		public float envStart, envEnd, rdStart, rdEnd;
		public RenderTarget main;
		public int lightmapTexture;
		public float lookX, lookZ;
		/**
		 * 0 outside; 1 in a cave (or anywhere without open sky): cave meshes are drawn, caps are not; 2 deep underground:
		 * cave meshes only (LodHooks.caveMode)
		 */
		public int caveMode;
	}

	/**
	 * Vanilla / Sodium path, run as a frame-graph pass right before the main pass: sky is drawn, terrain is not.
	 * LODs are drawn into their own target and composited with vanilla-projection depth.
	 */
	public void renderBeforeTerrain(Frame f) {
		renderAndComposite(f, false);
	}

	/** shaderpack path: after the pack's final pass, onto sky pixels only */
	public void renderAfterShaderpack(Frame f) {
		renderAndComposite(f, true);
	}

	// per-frame state shared by prepare() and the draw paths
	private int camBX, camBY, camBZ;
	private float camFX, camFY, camFZ;
	private long cpuStart;
	private int prevReadFbo, prevDrawFbo;
	private final int[] prevViewport = new int[4];
	private boolean timerOpen;

	/**
	 * Selection, uploads, coverage and the GPU cull pass for this frame. Returns false when there is nothing to draw
	 * (the caller then skips its draw step).
	 */
	public boolean prepare(Frame f) {
		return prepare(f, true);
	}

	/**
	 * @param coverage hide LODs where the real renderer draws. Off = shaderpack mode: only the inner 40% of the render
	 *                 distance is hidden (packs fade real terrain towards their edge and expect LODs behind it).
	 */
	public boolean prepare(Frame f, boolean coverage) {
		cpuStart = System.nanoTime();
		LodManager m = LodManager.get();
		EhConfig cfg = EhConfig.get();
		if (m == null || !cfg.enabled) {
			FrameStats.lastLodCpuMs = 0;
			return false;
		}
		FrameStats.phaseStart();
		long tb0 = System.nanoTime();
		arena.beginFrame();
		int q = EhConfig.get().quality;
		if (q != arenaQuality) {
			// detail raised: the arena sized for it now (a hitch when the setting changes, not later in flight)
			arenaQuality = q;
			arena.growTo(initialArenaQuads());
		}
		long tb1 = System.nanoTime();
		materials.update();
		long tb2 = System.nanoTime();
		if (tb2 - tb0 > 20_000_000L) {
			ExtremeHorizons.LOG.debug("slow frame start: arena.beginFrame {} ms, materials.update {} ms", (tb1 - tb0) / 1_000_000L, (tb2 - tb1) / 1_000_000L);
		}
		FrameStats.phase(6);
		m.frame(this, f);
		VanillaCoverage.update(this, m, f, coverage ? 1f : EhConfig.get().shaderCoverage);
		FrameStats.phase(4);
		long tf0 = System.nanoTime();
		int dirtyBefore = dirtySlots.cardinality(), flagsBefore = flagSlots.size();
		flushSections();
		long tf1 = System.nanoTime();
		arena.flushScatter(arenaScatter.id, arenaScatter.uniform("uCount"));
		long tf2 = System.nanoTime();
		arena.endFrame();
		long tf3 = System.nanoTime();
		if (tf3 - tf0 > 8_000_000L && System.currentTimeMillis() - lastSlowFlushLogMs > 10_000) {
			lastSlowFlushLogMs = System.currentTimeMillis();
			ExtremeHorizons.LOG.info("slow flush: sections {} ms ({} records, {} flags), scatter {} ms, endFrame {} ms", (tf1 - tf0) / 1e6, dirtyBefore, flagsBefore,
				(tf2 - tf1) / 1e6, (tf3 - tf2) / 1e6);
		}
		FrameStats.phase(5);
		if ((++pollTick & 3) == 0) {
			readTimers(); // the ring holds 8 frames: every 4th frame is enough, and each poll is a driver round trip
		}
		FrameStats.phase(8);
		AbstractTexture atlasTex = Minecraft.getInstance().getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS);
		materials.computeAverages(glId(atlasTex.getTexture()), atlasSampler);
		FrameStats.phase(9);

		RenderTarget main = f.main;
		if (drawCount == 0 || main.width <= 0 || main.height <= 0) {
			FrameStats.lastLodCpuMs = (System.nanoTime() - cpuStart) / 1e6f;
			return false;
		}

		// matrices: LOD projection = reversed-Z infinite perspective with vanilla's fov/aspect and view bobbing
		Matrix4f bob = new Matrix4f(f.projBase).invert().mul(f.projFinal);
		Matrix4f rev = new Matrix4f().set(
			f.projBase.m00(), f.projBase.m01(), 0, 0,
			f.projBase.m10(), f.projBase.m11(), 0, 0,
			f.projBase.m20(), f.projBase.m21(), 0, -1,
			0, 0, NEAR, 0);
		lodProj.set(rev).mul(bob);
		lodProjView.set(lodProj).mul(f.view);
		invLodProj.set(lodProj).invert();
		if (drawProj != null && drawView != null) {
			// the shaderpack's DH projection in the same reversed-Z form (its x, y and w rows; no bob) and its view
			Matrix4fc p = drawProj;
			cullProjView.set(p.m00(), p.m01(), 0, 0, p.m10(), p.m11(), 0, 0, p.m20(), p.m21(), 0, -1, p.m30(), p.m31(), NEAR, 0).mul(drawView);
		} else {
			cullProjView.set(lodProjView);
		}
		drawProj = null;
		drawView = null;
		jitterMode = nextJitterMode;
		nextJitterMode = 1;
		screenW = f.main.width;
		screenH = f.main.height;

		frameCamX = f.camX;
		frameCamY = f.camY;
		frameCamZ = f.camZ;
		camBX = (int) Math.floor(f.camX);
		camBY = (int) Math.floor(f.camY);
		camBZ = (int) Math.floor(f.camZ);
		camFX = (float) (f.camX - camBX);
		camFY = (float) (f.camY - camBY);
		camFZ = (float) (f.camZ - camBZ);

		// no glGet: with the driver's threaded optimization every query is a round trip that waits for its backlog.
		// Vanilla sets the viewport to the target size for every render pass, so that is what to restore.
		prevViewport[0] = 0;
		prevViewport[1] = 0;
		prevViewport[2] = main.width;
		prevViewport[3] = main.height;
		prevReadFbo = GlStateManager.getFrameBuffer(GL30.GL_READ_FRAMEBUFFER);
		prevDrawFbo = GlStateManager.getFrameBuffer(GL30.GL_DRAW_FRAMEBUFFER);

		timed[timerFrame & (RING - 1)] = gpuTiming;
		if (gpuTiming) {
			GL33.glQueryCounter(timestamps[(timerFrame & (RING - 1)) * 2], GL33.GL_TIMESTAMP);
		}
		statWritten[timerFrame & (RING - 1)] = false;
		timerOpen = true;

		// GPU cull: indirect commands for every visible face group
		try (MemoryStack st = MemoryStack.stackPush()) {
			GL45.glClearNamedBufferData(counterBuffer, GL30.GL_R32UI, GL30.GL_RED_INTEGER, GL11.GL_UNSIGNED_INT, st.callocInt(1));
		}
		bindBuffers();
		GL20.glUseProgram(cull.id);
		GL30.glUniform1ui(cull.uniform("uDrawCount"), drawCount);
		GL30.glUniform1ui(cull.uniform("uCap"), CMD_CAP);
		GL30.glUniform1ui(cull.uniform("uMaxQuadsPerDraw"), MAX_QUADS_PER_DRAW);
		GL20.glUniform3i(cull.uniform("uCamBlock"), camBX, camBY, camBZ);
		GL20.glUniform3f(cull.uniform("uCamFrac"), camFX, camFY, camFZ);
		GL20.glUniform1f(cull.uniform("uYTopRel"), yTop() - camBY - camFY);
		uploadPlanes(cull.uniform("uPlanes"), cullProjView, NEAR);
		frameProjView.set(cullProjView);
		double dx = hiz.camX - f.camX, dy = hiz.camY - f.camY, dz = hiz.camZ - f.camZ;
		boolean occlusion = cfg.occlusionCulling && hiz.valid() && dx * dx + dy * dy + dz * dz < 32 * 32 && !cfg.debugFreeze;
		GL20.glUniform1i(cull.uniform("uHiZ"), occlusion ? 1 : 0);
		GL20.glUniform1i(cull.uniform("uCaveMode"), f.caveMode);
		GL20.glUniform1i(cull.uniform("uFaceMode"), 0);
		GL30.glUniform1ui(cull.uniform("uMaxLevel"), debugMaxLevel);
		GL20.glUniform1i(cull.uniform("uTightBox"), debugWholeBoxes ? 0 : 1);
		GL20.glUniform1i(cull.uniform("uStats"), debugCullStats ? 1 : 0);
		if (occlusion) {
			setMatrix(cull.uniform("uPrevProjView"), hiz.projView);
			GL20.glUniform3f(cull.uniform("uPrevCamDelta"), (float) dx, (float) dy, (float) dz);
			GL20.glUniform2i(cull.uniform("uHiZSrc"), hiz.srcWidth(), hiz.srcHeight());
			GL20.glUniform2i(cull.uniform("uHiZSize"), hiz.width(), hiz.height());
			GL20.glUniform1i(cull.uniform("uHiZLevels"), hiz.levels());
			GL45.glBindTextureUnit(15, hiz.texture());
			GL33.glBindSampler(15, hiz.sampler());
		}
		GL20.glUniform1i(cull.uniform("uVisOn"), visOn ? 1 : 0);
		if (visOn) {
			try (MemoryStack st = MemoryStack.stackPush()) {
				GL45.glClearNamedBufferData(visBuffer, GL30.GL_R32UI, GL30.GL_RED_INTEGER, GL11.GL_UNSIGNED_INT, st.callocInt(1));
			}
		}
		GL43.glDispatchCompute((drawCount + 63) / 64, 1, 1);
		GL42.glMemoryBarrier(GL42.GL_COMMAND_BARRIER_BIT | GL43.GL_SHADER_STORAGE_BARRIER_BIT | GL42.GL_BUFFER_UPDATE_BARRIER_BIT);
		quadCulled = false;
		dev.extremehorizons.core.GpuMarks.mark(coverage ? dev.extremehorizons.core.GpuMarks.LOD_CULL : dev.extremehorizons.core.GpuMarks.DH_CULL);
		if (occlusion && qcull != null && cfg.quadCulling && !debugFreezeQuads) {
			// R128: the section cull's commands, quad by quad (qcull.comp)
			GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 29, quadListBuffer);
			GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 30, quadArgsBuffer);
			GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 31, quadCountBuffer);
			GL20.glUseProgram(qargs.id);
			GL30.glUniform1ui(qargs.uniform("uRegions"), REGIONS);
			GL30.glUniform1ui(qargs.uniform("uCap"), CMD_CAP);
			// (this frame's jitter, once: jitter.glsl)
			GL20.glUniform1i(qargs.uniform("uJitterMode"), jitterMode);
			GL20.glUniform1i(qargs.uniform("uProbeSlots"), probeSlots);
			GL20.glUniform3fv(qargs.uniform("uProbePos"), probePos);
			setMatrix(qargs.uniform("uCurProjView"), cullProjView);
			GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 36, probeBuffer);
			GL43.glDispatchCompute(1, 1, 1);
			GL42.glMemoryBarrier(GL42.GL_COMMAND_BARRIER_BIT | GL43.GL_SHADER_STORAGE_BARRIER_BIT);
			// night 2: two dispatches - the opaque and masked regions through a variant without the water code (fewer
			// registers: 0.1 ms faster), the water regions through the full one (qargs.comp: an argument block each)
			GL15.glBindBuffer(GL43.GL_DISPATCH_INDIRECT_BUFFER, quadArgsBuffer);
			boolean split = qcullOpaque != null && !debugOneQcull;
			for (int pass = 0; pass < (split ? 2 : 1); pass++) {
				Shader qc = split && pass == 0 ? qcullOpaque : qcull;
				int base = !split ? 0 : pass == 0 ? 64 : 128;
				GL20.glUseProgram(qc.id);
				GL30.glUniform1ui(qc.uniform("uArgsBase"), base);
				GL30.glUniform1ui(qc.uniform("uCap"), CMD_CAP);
				GL30.glUniform1ui(qc.uniform("uListCap"), LIST_CAP);
				GL30.glUniform1ui(qc.uniform("uMaxSlots"), MAX_SLOTS);
				GL20.glUniform3i(qc.uniform("uCamBlock"), camBX, camBY, camBZ);
				GL20.glUniform3f(qc.uniform("uCamFrac"), camFX, camFY, camFZ);
				GL20.glUniform1f(qc.uniform("uYTopRel"), yTop() - camBY - camFY);
				uploadPlanes(qc.uniform("uPlanes"), cullProjView, NEAR);
				GL20.glUniform1i(qc.uniform("uHiZ"), 1);
				setMatrix(qc.uniform("uPrevProjView"), hiz.projView);
				GL20.glUniform3f(qc.uniform("uPrevCamDelta"), (float) dx, (float) dy, (float) dz);
				GL20.glUniform2i(qc.uniform("uHiZSrc"), hiz.srcWidth(), hiz.srcHeight());
				GL20.glUniform2i(qc.uniform("uHiZSize"), hiz.width(), hiz.height());
				GL20.glUniform1i(qc.uniform("uHiZLevels"), hiz.levels());
				GL30.glUniform1ui(qc.uniform("uRegions"), REGIONS);
				GL20.glUniform1i(qc.uniform("uQDebug"), debugQuadTests);
				GL20.glUniform1f(qc.uniform("uDilate"), debugQuadDilate1 >= 0f ? debugQuadDilate1 : quadDilatePx());
				GL20.glUniform1i(qc.uniform("uStats"), debugCullStats ? 1 : 0);
				setJitterUniforms(qc);
				float[] b1 = debugQuadBias1 != null ? debugQuadBias1 : QUAD_BIAS;
				GL20.glUniform3f(qc.uniform("uBias"), b1[0], b1[1], b1[2]);
				// every region of the block in one dispatch (qargs.comp; one each was ~1 ms of dispatch overhead a pass)
				GL43.glDispatchComputeIndirect((long) base * 4);
			}
			GL15.glBindBuffer(GL43.GL_DISPATCH_INDIRECT_BUFFER, 0);
			GL42.glMemoryBarrier(GL42.GL_COMMAND_BARRIER_BIT | GL43.GL_SHADER_STORAGE_BARRIER_BIT | GL42.GL_TEXTURE_FETCH_BARRIER_BIT);
			quadCulled = true;
		}
		if (debugQuadStats) {
			GL20.glUseProgram(qstat.id);
			GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 28, qstatBuffer);
			GL30.glUniform1ui(qstat.uniform("uCap"), CMD_CAP);
			GL20.glUniform3i(qstat.uniform("uCamBlock"), camBX, camBY, camBZ);
			GL20.glUniform3f(qstat.uniform("uCamFrac"), camFX, camFY, camFZ);
			GL20.glUniform1f(qstat.uniform("uYTopRel"), yTop() - camBY - camFY);
			uploadPlanes(qstat.uniform("uPlanes"), cullProjView, NEAR);
			GL20.glUniform1i(qstat.uniform("uHiZ"), occlusion ? 1 : 0);
			if (occlusion) {
				setMatrix(qstat.uniform("uPrevProjView"), hiz.projView);
				GL20.glUniform3f(qstat.uniform("uPrevCamDelta"), (float) dx, (float) dy, (float) dz);
				GL20.glUniform2i(qstat.uniform("uHiZSrc"), hiz.srcWidth(), hiz.srcHeight());
				GL20.glUniform2i(qstat.uniform("uHiZSize"), hiz.width(), hiz.height());
				GL20.glUniform1i(qstat.uniform("uHiZLevels"), hiz.levels());
			}
			for (int region = 0; region < REGIONS; region++) {
				int groups = Math.min(CMD_CAP, lastCounters[region] + lastCounters[region] / 4 + 64);
				GL30.glUniform1ui(qstat.uniform("uRegion"), region);
				GL43.glDispatchCompute(groups, 1, 1);
			}
			GL42.glMemoryBarrier(GL43.GL_SHADER_STORAGE_BARRIER_BIT);
			GL20.glUseProgram(cull.id);
		}
		GL45.glCopyNamedBufferSubData(counterBuffer, readback, 0, (timerFrame & (RING - 1)) * (long) COUNTER_BYTES, COUNTER_BYTES);
		visWritten[timerFrame & (RING - 1)] = visOn;
		if (visOn) {
			GL45.glCopyNamedBufferSubData(visBuffer, visReadback, 0, (timerFrame & (RING - 1)) * (long) VIS_BYTES, VIS_BYTES);
		}
		FrameStats.phase(10);
		return true;
	}

	/**
	 * Shaderpack shadow pass (IrisDhPath.renderShadow): culls last frame's draw set against the shadow frustum
	 * ({@code shadowProjView}, camera-relative), keeping the faces turned towards {@code toLight}, into the indirect
	 * buffers (the main pass re-culls into them later in the frame). False when there is nothing to draw.
	 */
	public boolean cullShadow(Matrix4fc shadowProjView, int bx, int by, int bz, float fx, float fy, float fz, org.joml.Vector3fc toLight, int caveMode) {
		if (drawCount == 0) {
			return false;
		}
		try (MemoryStack st = MemoryStack.stackPush()) {
			GL45.glClearNamedBufferData(counterBuffer, GL30.GL_R32UI, GL30.GL_RED_INTEGER, GL11.GL_UNSIGNED_INT, st.callocInt(1));
		}
		bindBuffers();
		GL20.glUseProgram(cull.id);
		GL30.glUniform1ui(cull.uniform("uDrawCount"), drawCount);
		GL30.glUniform1ui(cull.uniform("uCap"), CMD_CAP);
		GL30.glUniform1ui(cull.uniform("uMaxQuadsPerDraw"), MAX_QUADS_PER_DRAW);
		GL20.glUniform3i(cull.uniform("uCamBlock"), bx, by, bz);
		GL20.glUniform3f(cull.uniform("uCamFrac"), fx, fy, fz);
		GL20.glUniform1f(cull.uniform("uYTopRel"), yTop() - by - fy);
		float[] p = new float[24];
		Vector4f v = new Vector4f();
		int[] planes = {Matrix4fc.PLANE_NX, Matrix4fc.PLANE_PX, Matrix4fc.PLANE_NY, Matrix4fc.PLANE_PY, Matrix4fc.PLANE_NZ, Matrix4fc.PLANE_PZ};
		for (int i = 0; i < 6; i++) {
			shadowProjView.frustumPlane(planes[i], v);
			p[i * 4] = v.x;
			p[i * 4 + 1] = v.y;
			p[i * 4 + 2] = v.z;
			p[i * 4 + 3] = v.w + 1.0f; // slack: a block of margin
		}
		GL20.glUniform4fv(cull.uniform("uPlanes"), p);
		GL20.glUniform1i(cull.uniform("uHiZ"), 0);
		GL20.glUniform1i(cull.uniform("uCaveMode"), caveMode);
		GL20.glUniform1i(cull.uniform("uVisOn"), 0);
		GL20.glUniform1i(cull.uniform("uFaceMode"), caveMode != 0 ? 2 : 1);
		GL30.glUniform1ui(cull.uniform("uMaxLevel"), debugMaxLevel);
		GL20.glUniform1i(cull.uniform("uTightBox"), debugWholeBoxes ? 0 : 1);
		GL20.glUniform1i(cull.uniform("uStats"), debugCullStats ? 1 : 0);
		GL20.glUniform3f(cull.uniform("uFaceDir"), toLight.x(), toLight.y(), toLight.z());
		GL43.glDispatchCompute((drawCount + 63) / 64, 1, 1);
		GL42.glMemoryBarrier(GL42.GL_COMMAND_BARRIER_BIT | GL43.GL_SHADER_STORAGE_BARRIER_BIT | GL42.GL_BUFFER_UPDATE_BARRIER_BIT);
		return true;
	}

	void bindBuffers() {
		GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, B_SECTIONS, sectionBuffer);
		GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, B_DRAWLIST, drawListBuffer);
		GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, B_COMMANDS, commandBuffer);
		GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, B_COUNTERS, counterBuffer);
		GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, B_QUADS, arena.buffer());
		GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, B_MATERIALS, materials.materialBuffer());
		GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, B_BIOMES, materials.biomeBuffer());
		GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 27, visBuffer);
		if (quadListBuffer != 0) {
			GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 29, quadListBuffer);
		}
	}

	/** binds the indirect buffers and a VAO (ours, or one with the slot attribute for foreign programs) */
	public void bindIndirect(int vertexArray) {
		GL30.glBindVertexArray(vertexArray);
		GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, commandBuffer);
		GL15.glBindBuffer(ARBIndirectParameters.GL_PARAMETER_BUFFER_ARB, counterBuffer);
	}

	/** closes the GPU timer and puts back the GL state vanilla/Sodium/Iris track */
	public void finish() {
		FrameStats.phase(11);
		if (timerOpen) {
			endStats();
			int r = timerFrame & (RING - 1);
			if (timed[r]) {
				GL33.glQueryCounter(timestamps[r * 2 + 1], GL33.GL_TIMESTAMP);
			}
			timerFrame++;
			timerOpen = false;
			// results go to a buffer on the GPU side, those of the frame before last: asking for this frame's own made
			// the driver wait for the GPU to reach them (7-30 ms GPU gaps here at a 60 fps cap). Two frames back they are
			// done (frame pacing waits for that frame); NO_WAIT anyway - an unfinished one keeps an old value, one wrong
			// timing sample at worst, never a stall
			while (copiedFrame < timerFrame - 2) {
				copyResults(copiedFrame & (RING - 1));
				copiedFrame++;
			}
		}
		GlStateManager._disableBlend();
		GlStateManager._depthFunc(GL11.GL_LEQUAL);
		GlStateManager._enableDepthTest();
		GlStateManager._depthMask(true);
		GL30.glBindVertexArray(0);
		GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, 0);
		GL15.glBindBuffer(ARBIndirectParameters.GL_PARAMETER_BUFFER_ARB, 0);
		for (int u = U_COVER; u <= 15; u++) {
			GL45.glBindTextureUnit(u, 0);
			GL33.glBindSampler(u, 0);
		}
		GL20.glUseProgram(0);
		GlStateManager._glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
		GlStateManager._glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
		GL11.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3]);
		GlStateReset.afterForeignGl();
		FrameStats.phase(12);
		FrameStats.lastLodCpuMs = (System.nanoTime() - cpuStart) / 1e6f;
	}

	private static boolean paced() {
		return dev.extremehorizons.core.EhConfig.get().framePacing > 0 && dev.extremehorizons.core.FramePacer.completedFrame >= 0;
	}

	private void copyResults(int r) {
		pacerFrame[r] = dev.extremehorizons.core.FramePacer.frame();
		if (timed[r] || statWritten[r]) {
			int noWait = org.lwjgl.opengl.GL44.GL_QUERY_RESULT_NO_WAIT;
			GL15.glBindBuffer(org.lwjgl.opengl.GL44.GL_QUERY_BUFFER, queryBuffer);
			if (timed[r]) {
				GL33.glGetQueryObjectui64v(timestamps[r * 2], noWait, (long) r * QUERY_BYTES);
				GL33.glGetQueryObjectui64v(timestamps[r * 2 + 1], noWait, (long) r * QUERY_BYTES + 8);
			}
			if (statWritten[r]) {
				GL33.glGetQueryObjectui64v(statQueries[r * 2], noWait, (long) r * QUERY_BYTES + 16);
				GL33.glGetQueryObjectui64v(statQueries[r * 2 + 1], noWait, (long) r * QUERY_BYTES + 24);
			}
			GL15.glBindBuffer(org.lwjgl.opengl.GL44.GL_QUERY_BUFFER, 0);
		}
		if (queryFences[r] != 0) {
			GL32.glDeleteSync(queryFences[r]);
			queryFences[r] = 0;
		}
		if (!paced()) {
			// also covers that frame's counter and visibility copies, issued before it
			queryFences[r] = GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
		}
	}

	/** CPU time spent so far this frame (the shaderpack path finishes in two steps) */
	public void addCpu(long nanos) {
		FrameStats.lastLodCpuMs += nanos / 1e6f;
	}

	public int camBX() {
		return camBX;
	}

	public int camBY() {
		return camBY;
	}

	public int camBZ() {
		return camBZ;
	}

	public float camFX() {
		return camFX;
	}

	public float camFY() {
		return camFY;
	}

	public float camFZ() {
		return camFZ;
	}

	private void renderAndComposite(Frame f, boolean skyOnly) {
		vanillaFrameDrawn = false;
		// under a shaderpack the pack fades real terrain near its edge itself: draw LODs everywhere, let depth decide
		if (!prepare(f, !skyOnly)) {
			return;
		}
		vanillaFrameDrawn = !skyOnly;
		dev.extremehorizons.core.GpuMarks.mark(dev.extremehorizons.core.GpuMarks.LOD_PREPARED);
		RenderTarget main = f.main;
		int w = main.width, h = main.height;
		targets.ensure(w, h);

		// ---- draw into the LOD target
		GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, targets.fbo);
		GL11.glViewport(0, 0, w, h);
		GlStateManager._disableScissorTest();
		GlStateManager._colorMask(15);
		GlStateManager._depthMask(true);
		try (MemoryStack st = MemoryStack.stackPush()) {
			GL45.glClearNamedFramebufferfv(targets.fbo, GL11.GL_COLOR, 0, st.floats(0, 0, 0, 0));
			GL45.glClearNamedFramebufferfv(targets.fbo, GL11.GL_DEPTH, 0, st.floats(0));
		}
		GL45.glClipControl(GL20.GL_LOWER_LEFT, GL45.GL_ZERO_TO_ONE);
		if (skyOnly) {
			// start from the scene's depth: LOD fragments behind real terrain are rejected before shading
			prefillDepth(targets.fbo, glId(main.getDepthTexture()), f.projFinal, lodProj, w, h, true);
			GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, targets.fbo);
		}
		GlStateManager._enableDepthTest();
		GlStateManager._depthFunc(GL11.GL_GREATER);
		GlStateManager._enableCull();
		GlStateManager._disableBlend();
		bindIndirect(vao);
		AbstractTexture atlasTex = Minecraft.getInstance().getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS);
		GL45.glBindTextureUnit(U_ATLAS, glId(atlasTex.getTexture()));
		GL33.glBindSampler(U_ATLAS, atlasSampler);
		GL45.glBindTextureUnit(U_LIGHTMAP, f.lightmapTexture);
		GL33.glBindSampler(U_LIGHTMAP, linearSampler);
		GL45.glBindTextureUnit(U_MASK, maskTexture);
		GL33.glBindSampler(U_MASK, 0);
		GL45.glBindTextureUnit(U_COVER, coverTexture);
		GL33.glBindSampler(U_COVER, 0);

		Shader opaque = skyOnly ? lodOpaqueAlpha : lodOpaque;
		Shader masked = skyOnly ? lodMaskedAlpha : lodMasked;
		Shader water = skyOnly ? lodWaterAlpha : lodWater;
		beginStats();
		if (EhConfig.get().plants) {
			// plants first: the ground under them then fails the early depth test instead of being shaded twice
			setLodUniforms(skyOnly ? lodPlantAlpha : lodPlant, f, camBX, camBY, camBZ, camFX, camFY, camFZ);
			GlStateManager._disableCull();
			drawPlants();
			GlStateManager._enableCull();
		}
		setLodUniforms(opaque, f, camBX, camBY, camBZ, camFX, camFY, camFZ);
		drawOpaque(false);
		setLodUniforms(masked, f, camBX, camBY, camBZ, camFX, camFY, camFZ);
		drawOpaque(true);
		boolean hizNow = false;
		if (skyOnly && quadCulled) {
			// R128: this frame's pyramid now (the water writes no depth: the same one as after it), then what the
			// per-quad cull left out by last frame's that is in sight in this one
			buildOcclusion(f, glId(main.getDepthTexture()), targets.depth, lodProj, 1);
			hizNow = true;
			if (quadCullSecond()) {
				GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, targets.fbo);
				GL11.glViewport(0, 0, w, h);
				GlStateManager._enableDepthTest();
				GlStateManager._depthFunc(GL11.GL_GREATER);
				GlStateManager._depthMask(true);
				GlStateManager._enableCull();
				GlStateManager._disableBlend();
				bindBuffers();
				bindIndirect(vao);
				GL45.glBindTextureUnit(U_ATLAS, glId(atlasTex.getTexture()));
				GL33.glBindSampler(U_ATLAS, atlasSampler);
				GL45.glBindTextureUnit(U_LIGHTMAP, f.lightmapTexture);
				GL33.glBindSampler(U_LIGHTMAP, linearSampler);
				GL45.glBindTextureUnit(U_MASK, maskTexture);
				GL33.glBindSampler(U_MASK, 0);
				GL45.glBindTextureUnit(U_COVER, coverTexture);
				GL33.glBindSampler(U_COVER, 0);
				setLodUniforms(opaque, f, camBX, camBY, camBZ, camFX, camFY, camFZ);
				drawOpaqueSecond(false);
				setLodUniforms(masked, f, camBX, camBY, camBZ, camFX, camFY, camFZ);
				drawOpaqueSecond(true);
			}
		}
		endStats();
		dev.extremehorizons.core.GpuMarks.mark(dev.extremehorizons.core.GpuMarks.LOD_OPAQUE);
		setLodUniforms(water, f, camBX, camBY, camBZ, camFX, camFY, camFZ);
		GlStateManager._enableBlend();
		GlStateManager._blendFuncSeparate(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA, GL11.GL_ZERO, GL11.GL_ONE);
		GlStateManager._depthMask(false);
		drawWater();
		dev.extremehorizons.core.GpuMarks.mark(dev.extremehorizons.core.GpuMarks.LOD_WATER);
		GlStateManager._depthMask(true);
		GlStateManager._disableBlend();
		GL45.glClipControl(GL20.GL_LOWER_LEFT, GL45.GL_NEGATIVE_ONE_TO_ONE);
		dev.extremehorizons.core.GpuMarks.mark(dev.extremehorizons.core.GpuMarks.LOD_CLIP);
		if (skyOnly && !hizNow) {
			// the scene is final here: occluders = real terrain + LODs
			buildOcclusion(f, glId(main.getDepthTexture()), targets.depth, lodProj, 1);
		}

		// ---- composite into the frame
		GL45.glBindTextureUnit(U_ATLAS, targets.color);
		GL33.glBindSampler(U_ATLAS, linearSampler);
		GL45.glBindTextureUnit(U_DEPTH, targets.depth);
		GL33.glBindSampler(U_DEPTH, linearSampler);
		GlStateManager._disableCull();
		if (skyOnly) {
			int sceneDepth = glId(main.getDepthTexture());
			GL45.glBindTextureUnit(U_SCENE_DEPTH, sceneDepth);
			GL33.glBindSampler(U_SCENE_DEPTH, linearSampler);
			GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, targets.colorOnlyFbo(main.getColorTexture()));
			GlStateManager._disableDepthTest();
			GlStateManager._enableBlend();
			GlStateManager._blendFuncSeparate(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA, GL11.GL_ZERO, GL11.GL_ONE);
			GL20.glUseProgram(compositeSky.id);
		} else {
			GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, targets.mainFbo(main.getColorTexture(), main.getDepthTexture()));
			GlStateManager._enableDepthTest();
			GlStateManager._depthFunc(GL11.GL_LESS);
			GlStateManager._depthMask(true);
			GL20.glUseProgram(composite.id);
			setMatrix(composite.uniform("uInvLodProj"), invLodProj);
			setMatrix(composite.uniform("uVanillaProj"), f.projFinal);
			GL20.glUniform1f(composite.uniform("uDepthPush"), 0.35f);
		}
		GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
		dev.extremehorizons.core.GpuMarks.mark(dev.extremehorizons.core.GpuMarks.LOD_COMPOSITE);
		finish();
	}

	/** opaque regions, nearest level first (masked = the coverage-masked ones) */
	public void drawOpaque(boolean masked) {
		for (int level = 0; level < REGIONS / 3; level++) {
			drawRegion(level * 3 + (masked ? 1 : 0));
		}
	}

	/** plants (level 0); cut-out, both sides: draw with face culling off */
	public void drawPlants() {
		drawRegion(PLANT_REGION);
	}

	/** harness: the LOD water is not drawn (who draws a pixel along the edge of the real water?) */
	public static volatile boolean debugNoLodWater;

	/** water regions, farthest level first (blending) */
	public void drawWater() {
		if (debugNoLodWater) {
			return;
		}
		for (int level = REGIONS / 3 - 1; level >= 0; level--) {
			drawRegion(level * 3 + 2);
			if (quadCulled) {
				// back in sight this frame (second pass), with the level's water: farthest level first as before
				GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, command2Buffer);
				drawRegion2(level * 3 + 2);
				GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, commandBuffer);
			}
		}
	}

	/**
	 * Writes the scene's depth, re-projected into {@code lodProj}, into the depth texture of {@code depthFbo}
	 * (scene depth texture sampled, not attached: no feedback loop).
	 */
	public void prefillDepth(int depthFbo, int sceneDepthTexture, Matrix4fc sceneProj, Matrix4fc lodProjection, int w, int h) {
		prefillDepth(depthFbo, sceneDepthTexture, sceneProj, lodProjection, w, h, false, 0f);
	}

	/** {@code scenePull}: blocks the scene is pulled towards the camera (depth_prefill.fsh uScenePull) */
	public void prefillDepth(int depthFbo, int sceneDepthTexture, Matrix4fc sceneProj, Matrix4fc lodProjection, int w, int h, float scenePull) {
		prefillPull = scenePull;
		try {
			prefillDepth(depthFbo, sceneDepthTexture, sceneProj, lodProjection, w, h, false, 0f);
		} finally {
			prefillPull = 0f;
		}
	}

	private float prefillPull;

	private void prefillDepth(int depthFbo, int sceneDepthTexture, Matrix4fc sceneProj, Matrix4fc lodProjection, int w, int h, boolean reversed) {
		prefillDepth(depthFbo, sceneDepthTexture, sceneProj, lodProjection, w, h, reversed, 0f);
	}

	private void prefillDepth(int depthFbo, int sceneDepthTexture, Matrix4fc sceneProj, Matrix4fc lodProjection, int w, int h, boolean reversed,
		float scenePush) {
		if (prefill == null) {
			prefill = Shader.graphics("eh_prefill", "composite.vsh", "depth_prefill.fsh", "");
		}
		GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, depthFbo);
		GL11.glViewport(0, 0, w, h);
		GlStateManager._colorMask(0);
		GlStateManager._enableDepthTest();
		GlStateManager._depthFunc(GL11.GL_ALWAYS);
		GlStateManager._depthMask(true);
		GlStateManager._disableCull();
		GlStateManager._disableBlend();
		GL20.glUseProgram(prefill.id);
		setMatrix(prefill.uniform("uInvSceneProj"), new Matrix4f(sceneProj).invert());
		setMatrix(prefill.uniform("uLodProj"), lodProjection);
		GL20.glUniform1f(prefill.uniform("uFarDepth"), reversed ? 0f : 1f);
		GL20.glUniform1i(prefill.uniform("uZeroToOne"), reversed ? 1 : 0);
		GL20.glUniform1f(prefill.uniform("uScenePush"), scenePush);
		GL20.glUniform1f(prefill.uniform("uScenePull"), prefillPull);
		GL45.glBindTextureUnit(U_DEPTH, sceneDepthTexture);
		GL33.glBindSampler(U_DEPTH, linearSampler);
		GL30.glBindVertexArray(vao);
		GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
		GlStateManager._colorMask(15);
		GlStateManager._depthFunc(GL11.GL_LEQUAL);
		GL45.glBindTextureUnit(U_DEPTH, 0);
		GL33.glBindSampler(U_DEPTH, 0);
	}

	/**
	 * Builds next frame's occlusion pyramid from the scene depth (vanilla projection) and optionally the LOD depth.
	 * @param lodMode 0 none, 1 reversed-Z LOD target, 2 standard-Z (shaderpack DH) LOD depth
	 */
	public void buildOcclusion(Frame f, int sceneDepth, int lodDepth, Matrix4fc lodProjection, int lodMode) {
		if (!EhConfig.get().occlusionCulling) {
			hiz.invalidate();
			return;
		}
		RenderTarget main = f.main;
		// (the screen positions the culls test against it: where the LODs are drawn - cullProjView)
		// R128: the same camera and matrix as the last build, no jitter: the build flags whether any texel changed
		// (quadCullSecond skips its pass on an unchanged pyramid)
		hizStatic = hiz.valid() && jitterMode == 1 && quadCulled && !debugNoStaticSkip && hiz.projView.equals(cullProjView)
			&& hiz.camX == f.camX && hiz.camY == f.camY && hiz.camZ == f.camZ;
		if (hizStatic && hizChangeBuffer == 0) {
			hizChangeBuffer = GL45.glCreateBuffers();
			GL45.glNamedBufferStorage(hizChangeBuffer, 16, org.lwjgl.opengl.GL44.GL_DYNAMIC_STORAGE_BIT);
		}
		hiz.build(sceneDepth, f.projFinal, lodDepth, lodProjection, lodMode, main.width, main.height,
			new Matrix4f(cullProjView), f.camX, f.camY, f.camZ, hizStatic ? hizChangeBuffer : 0);
		GL20.glUseProgram(0);
		GlStateReset.afterForeignGl();
	}

	/**
	 * Hand-over (vanilla path, after the opaque terrain): columns whose real chunk appeared moments ago get their LOD
	 * version drawn again, over the real terrain, with an alpha that runs from 1 to 0 - the real chunk is revealed
	 * instead of popping in. Whatever differs between the two (a tree that grew elsewhere, grass, smooth lighting)
	 * dissolves instead of jumping. The scene depth is pushed back a little so the LOD wins on faces both share.
	 */
	public void renderHandoverFade(Frame f) {
		if (!vanillaFrameDrawn || VanillaCoverage.fadingColumns == 0 || drawCount == 0) {
			return;
		}
		long t0 = System.nanoTime();
		RenderTarget main = f.main;
		int w = main.width, h = main.height;
		int prevRead = GlStateManager.getFrameBuffer(GL30.GL_READ_FRAMEBUFFER);
		int prevDraw = GlStateManager.getFrameBuffer(GL30.GL_DRAW_FRAMEBUFFER);
		GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, targets.fbo);
		GL11.glViewport(0, 0, w, h);
		GlStateManager._disableScissorTest();
		GlStateManager._colorMask(15);
		GlStateManager._depthMask(true);
		try (MemoryStack st = MemoryStack.stackPush()) {
			GL45.glClearNamedFramebufferfv(targets.fbo, GL11.GL_COLOR, 0, st.floats(0, 0, 0, 0));
		}
		GL45.glClipControl(GL20.GL_LOWER_LEFT, GL45.GL_ZERO_TO_ONE);
		prefillDepth(targets.fbo, glId(main.getDepthTexture()), f.projFinal, lodProj, w, h, true, 0.75f);
		GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, targets.fbo);
		GlStateManager._enableDepthTest();
		GlStateManager._depthFunc(GL11.GL_GREATER);
		GlStateManager._enableCull();
		GlStateManager._disableBlend();
		bindBuffers();
		bindIndirect(vao);
		AbstractTexture atlasTex = Minecraft.getInstance().getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS);
		GL45.glBindTextureUnit(U_ATLAS, glId(atlasTex.getTexture()));
		GL33.glBindSampler(U_ATLAS, atlasSampler);
		GL45.glBindTextureUnit(U_LIGHTMAP, f.lightmapTexture);
		GL33.glBindSampler(U_LIGHTMAP, linearSampler);
		GL45.glBindTextureUnit(U_MASK, maskTexture);
		GL33.glBindSampler(U_MASK, 0);
		GL45.glBindTextureUnit(U_COVER, coverTexture);
		GL33.glBindSampler(U_COVER, 0);
		setLodUniforms(lodFade, f, camBX, camBY, camBZ, camFX, camFY, camFZ);
		drawOpaque(true);
		GL45.glClipControl(GL20.GL_LOWER_LEFT, GL45.GL_NEGATIVE_ONE_TO_ONE);
		// blend the faded LOD image over the scene
		GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, targets.colorOnlyFbo(main.getColorTexture()));
		GlStateManager._disableDepthTest();
		GlStateManager._disableCull();
		GlStateManager._enableBlend();
		GlStateManager._blendFuncSeparate(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA, GL11.GL_ZERO, GL11.GL_ONE);
		GL45.glBindTextureUnit(U_ATLAS, targets.color);
		GL33.glBindSampler(U_ATLAS, linearSampler);
		GL45.glBindTextureUnit(U_DEPTH, targets.depth);
		GL33.glBindSampler(U_DEPTH, linearSampler);
		GL20.glUseProgram(compositeFade.id);
		GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
		// back to what the main pass expects
		GlStateManager._disableBlend();
		GlStateManager._enableDepthTest();
		GlStateManager._depthFunc(GL11.GL_LEQUAL);
		GlStateManager._depthMask(true);
		GlStateManager._enableCull();
		GL30.glBindVertexArray(0);
		GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, 0);
		GL15.glBindBuffer(ARBIndirectParameters.GL_PARAMETER_BUFFER_ARB, 0);
		for (int u = U_COVER; u <= 15; u++) {
			GL45.glBindTextureUnit(u, 0);
			GL33.glBindSampler(u, 0);
		}
		GL20.glUseProgram(0);
		GlStateManager._glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevRead);
		GlStateManager._glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDraw);
		GL11.glViewport(0, 0, w, h);
		GlStateReset.afterForeignGl();
		FrameStats.lastLodCpuMs += (System.nanoTime() - t0) / 1e6f;
	}

	/**
	 * R128, vanilla path (the LODs drawn before the terrain): the per-quad cull's second pass after the opaque terrain,
	 * when this frame's pyramid is there. The quads it finds in sight are drawn into the cleared LOD target, the LOD water
	 * over them (where it is in front of them: a sea floor seen through the sea), and composited like the first draw
	 * (depth against the scene: real terrain still wins where it is nearer). Pixels with no such quad keep no depth and
	 * are skipped by the composite.
	 */
	public void renderSecondVanilla(Frame f) {
		if (!vanillaFrameDrawn || !quadCulled || !quadCullSecond()) {
			return;
		}
		RenderTarget main = f.main;
		int w = main.width, h = main.height;
		int prevRead = GlStateManager.getFrameBuffer(GL30.GL_READ_FRAMEBUFFER);
		int prevDraw = GlStateManager.getFrameBuffer(GL30.GL_DRAW_FRAMEBUFFER);
		GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, targets.fbo);
		GL11.glViewport(0, 0, w, h);
		GlStateManager._disableScissorTest();
		GlStateManager._colorMask(15);
		GlStateManager._depthMask(true);
		try (MemoryStack st = MemoryStack.stackPush()) {
			GL45.glClearNamedFramebufferfv(targets.fbo, GL11.GL_COLOR, 0, st.floats(0, 0, 0, 0));
			GL45.glClearNamedFramebufferfv(targets.fbo, GL11.GL_DEPTH, 0, st.floats(0));
		}
		GL45.glClipControl(GL20.GL_LOWER_LEFT, GL45.GL_ZERO_TO_ONE);
		GlStateManager._enableDepthTest();
		GlStateManager._depthFunc(GL11.GL_GREATER);
		GlStateManager._enableCull();
		GlStateManager._disableBlend();
		bindBuffers();
		bindIndirect(vao);
		AbstractTexture atlasTex = Minecraft.getInstance().getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS);
		GL45.glBindTextureUnit(U_ATLAS, glId(atlasTex.getTexture()));
		GL33.glBindSampler(U_ATLAS, atlasSampler);
		GL45.glBindTextureUnit(U_LIGHTMAP, f.lightmapTexture);
		GL33.glBindSampler(U_LIGHTMAP, linearSampler);
		GL45.glBindTextureUnit(U_MASK, maskTexture);
		GL33.glBindSampler(U_MASK, 0);
		GL45.glBindTextureUnit(U_COVER, coverTexture);
		GL33.glBindSampler(U_COVER, 0);
		setLodUniforms(lodOpaque, f, camBX, camBY, camBZ, camFX, camFY, camFZ);
		drawOpaqueSecond(false);
		setLodUniforms(lodMasked, f, camBX, camBY, camBZ, camFX, camFY, camFZ);
		drawOpaqueSecond(true);
		setLodUniforms(lodWater, f, camBX, camBY, camBZ, camFX, camFY, camFZ);
		GlStateManager._enableBlend();
		GlStateManager._blendFuncSeparate(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA, GL11.GL_ZERO, GL11.GL_ONE);
		GlStateManager._depthMask(false);
		drawWater();
		GlStateManager._depthMask(true);
		GlStateManager._disableBlend();
		GL45.glClipControl(GL20.GL_LOWER_LEFT, GL45.GL_NEGATIVE_ONE_TO_ONE);
		// composite as the first draw did
		GL45.glBindTextureUnit(U_ATLAS, targets.color);
		GL33.glBindSampler(U_ATLAS, linearSampler);
		GL45.glBindTextureUnit(U_DEPTH, targets.depth);
		GL33.glBindSampler(U_DEPTH, linearSampler);
		GlStateManager._disableCull();
		GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, targets.mainFbo(main.getColorTexture(), main.getDepthTexture()));
		GlStateManager._enableDepthTest();
		GlStateManager._depthFunc(GL11.GL_LESS);
		GlStateManager._depthMask(true);
		GL20.glUseProgram(composite.id);
		setMatrix(composite.uniform("uInvLodProj"), invLodProj);
		setMatrix(composite.uniform("uVanillaProj"), f.projFinal);
		GL20.glUniform1f(composite.uniform("uDepthPush"), 0.35f);
		GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
		// back to what the main pass expects
		GlStateManager._enableDepthTest();
		GlStateManager._depthFunc(GL11.GL_LEQUAL);
		GlStateManager._depthMask(true);
		GlStateManager._enableCull();
		GL30.glBindVertexArray(0);
		GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, 0);
		GL15.glBindBuffer(ARBIndirectParameters.GL_PARAMETER_BUFFER_ARB, 0);
		for (int u = U_COVER; u <= 15; u++) {
			GL45.glBindTextureUnit(u, 0);
			GL33.glBindSampler(u, 0);
		}
		GL20.glUseProgram(0);
		GlStateManager._glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevRead);
		GlStateManager._glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDraw);
		GL11.glViewport(0, 0, w, h);
		GlStateReset.afterForeignGl();
	}

	/** reversed-Z LOD projection of this frame (overlay path's LOD target) */
	public Matrix4f lodProjection() {
		return lodProj;
	}

	public int lodDepthTexture() {
		return targets.depth;
	}

	public int occludedSections() {
		return lastCounters[OCCLUDED_COUNTER];
	}

	public int quadsDrawn() {
		return lastCounters[QUAD_COUNTER];
	}

	public void drawRegion(int region) {
		if (GlCaps.indirectCountArb) {
			ARBIndirectParameters.glMultiDrawElementsIndirectCountARB(GL11.GL_TRIANGLES, GL11.GL_UNSIGNED_INT,
				(long) region * CMD_CAP * 20, (long) region * 4, CMD_CAP, 20);
		} else {
			GL46.glMultiDrawElementsIndirectCount(GL11.GL_TRIANGLES, GL11.GL_UNSIGNED_INT,
				(long) region * CMD_CAP * 20, (long) region * 4, CMD_CAP, 20);
		}
	}

	private void setLodUniforms(Shader s, Frame f, int bx, int by, int bz, float fx, float fy, float fz) {
		EhConfig cfg = EhConfig.get();
		GL20.glUseProgram(s.id);
		setMatrix(s.uniform("uProjView"), lodProjView);
		GL20.glUniform3i(s.uniform("uCamBlock"), bx, by, bz);
		GL20.glUniform3f(s.uniform("uCamFrac"), fx, fy, fz);
		GL20.glUniform4f(s.uniform("uFogColor"), f.fogColor.x, f.fogColor.y, f.fogColor.z, cfg.fog ? f.fogColor.w : 0f);
		GL20.glUniform4f(s.uniform("uFog"), f.envStart, f.envEnd, f.rdStart, f.rdEnd);
		GL20.glUniform1i(s.uniform("uTextures"), cfg.textures ? 1 : 0);
		GL20.glUniform1i(s.uniform("uDebugLevels"), debugMagenta ? 3 : debugFaces ? 4 : cfg.debugLevels ? 1 : debugLight ? 2 : 0);
		GL20.glUniform1f(s.uniform("uAlphaWater"), 180f / 255f); // (textures off: vanilla's water alpha)
		GL20.glUniform1f(s.uniform("uAo"), debugNoAo ? 0f : 1f);
		var shading = Minecraft.getInstance().level != null ? Minecraft.getInstance().level.cardinalLighting() : net.minecraft.world.level.CardinalLighting.DEFAULT;
		GL20.glUniform1fv(s.uniform("uShade"), new float[] {shading.west(), shading.east(), shading.down(), shading.up(), shading.north(), shading.south()});
		GL20.glUniform1f(s.uniform("uSeaSurface"), seaSurface());
		GL20.glUniform1f(s.uniform("uYTop"), yTop());
		GL20.glUniform2i(s.uniform("uMaskOrigin"), VanillaCoverage.originX, VanillaCoverage.originZ);
		GL20.glUniform1i(s.uniform("uMaskSize"), VanillaCoverage.active ? MASK_SIZE : 0);
		GL30.glUniform1ui(s.uniform("uXFadeNow"), xfadeNow());
		GL20.glUniform1i(s.uniform("uCoverWords"), VanillaCoverage.coverWords);
		GL20.glUniform1i(s.uniform("uCoverMinSY"), VanillaCoverage.coverMinSY);
	}

	private static void setMatrix(int loc, Matrix4fc m) {
		try (MemoryStack st = MemoryStack.stackPush()) {
			GL20.glUniformMatrix4fv(loc, false, m.get(st.mallocFloat(16)));
		}
	}

	/** frustum side planes + near plane of a reversed-Z infinite projection, camera-relative */
	private static void uploadPlanes(int loc, Matrix4f m, float near) {
		float[] p = new float[24];
		Vector4f v = new Vector4f();
		int[] planes = {Matrix4fc.PLANE_NX, Matrix4fc.PLANE_PX, Matrix4fc.PLANE_NY, Matrix4fc.PLANE_PY};
		for (int i = 0; i < 4; i++) {
			m.frustumPlane(planes[i], v);
			p[i * 4] = v.x;
			p[i * 4 + 1] = v.y;
			p[i * 4 + 2] = v.z;
			p[i * 4 + 3] = v.w;
		}
		// near: clip.w - clip.z >= 0 (row 3 - row 2)
		float a = m.m03() - m.m02(), b = m.m13() - m.m12(), c = m.m23() - m.m22(), d = m.m33() - m.m32();
		float len = (float) Math.sqrt(a * a + b * b + c * c);
		p[16] = a / len;
		p[17] = b / len;
		p[18] = c / len;
		p[19] = d / len + 1.0f; // slack: sections straddling the near plane stay
		p[20] = 0;
		p[21] = 0;
		p[22] = 0;
		p[23] = 1;
		GL20.glUniform4fv(loc, p);
	}

	/**
	 * Drains every finished frame of the timing ring in order. The GPU can run several frames behind the CPU (more
	 * when GPU-bound), so a fixed "N frames ago" read would keep returning a stale value.
	 */
	private void readTimers() {
		if (readFrame < timerFrame - RING + 1) {
			readFrame = timerFrame - RING + 1; // results overwritten before they were read
		}
		int newestVis = -1;
		while (readFrame < copiedFrame) {
			int r = readFrame & (RING - 1);
			long fence = queryFences[r];
			boolean done;
			if (fence != 0) {
				// timeout 0, no flush bit: a poll (still a driver round trip)
				int status = GL32.glClientWaitSync(fence, 0, 0);
				done = status == GL32.GL_ALREADY_SIGNALED || status == GL32.GL_CONDITION_SATISFIED;
				if (done) {
					GL32.glDeleteSync(fence);
					queryFences[r] = 0;
				}
			} else {
				// frame pacing waited for that frame already: no poll needed
				done = paced() && pacerFrame[r] <= dev.extremehorizons.core.FramePacer.completedFrame;
			}
			if (!done) {
				break;
			}
			{
				int q = r * QUERY_BYTES;
				if (timed[r]) {
					FrameStats.lastLodGpuMs = (queryMap.getLong(q + 8) - queryMap.getLong(q)) / 1e6f;
				}
				// the fence follows the counter copy too
				int rb = r * COUNTER_BYTES;
				for (int i = 0; i < lastCounters.length; i++) {
					lastCounters[i] = readbackMap.getInt(rb + i * 4);
				}
				if (visWritten[r]) {
					newestVis = r;
				}
				FrameStats.lastQuads = lastCounters[QUAD_COUNTER];
				statCulled += Integer.toUnsignedLong(lastCounters[52]);
				statBack += Integer.toUnsignedLong(lastCounters[53]);
				statKeptHidden += Integer.toUnsignedLong(lastCounters[56]);
				statKept += Integer.toUnsignedLong(lastCounters[57]);
				statRecull += Integer.toUnsignedLong(lastCounters[58]);
				statOverflow += Integer.toUnsignedLong(lastCounters[120]);
				statListFull += lastCounters[51] > LIST_CAP ? 1 : 0;
				statFrames++;
				FrameStats.lastOccluded = lastCounters[OCCLUDED_COUNTER];
				if (statWritten[r]) {
					FrameStats.lastFsInvocations = queryMap.getLong(q + 16);
					FrameStats.lastVsInvocations = queryMap.getLong(q + 24);
				}
			}
			readFrame++;
		}
		if (newestVis >= 0) {
			visMap.position(newestVis * VIS_BYTES);
			visMap.asIntBuffer().get(visibleBits, 0, visibleBits.length);
			visMap.position(0);
			visibleSeq++;
		}
	}

	/** harness runs: count vertex / fragment shader invocations of the opaque LOD draws (GL 4.6 pipeline statistics) */
	/** harness: shader invocation counts per frame (pipeline statistics queries; the GPU waits on them) */
	public static boolean shaderStats;

	public void beginStats() {
		if (statsOpen || !timerOpen || !Harness.active() || !GlCaps.pipelineStats || !shaderStats) {
			return;
		}
		int r = timerFrame & (RING - 1);
		GL15.glBeginQuery(GL46.GL_FRAGMENT_SHADER_INVOCATIONS, statQueries[r * 2]);
		GL15.glBeginQuery(GL46.GL_VERTEX_SHADER_INVOCATIONS, statQueries[r * 2 + 1]);
		statsOpen = true;
	}

	public void endStats() {
		if (!statsOpen) {
			return;
		}
		GL15.glEndQuery(GL46.GL_FRAGMENT_SHADER_INVOCATIONS);
		GL15.glEndQuery(GL46.GL_VERTEX_SHADER_INVOCATIONS);
		statsOpen = false;
		statWritten[timerFrame & (RING - 1)] = true;
	}

	public static int glIdOf(GpuTexture t) {
		return glId(t);
	}

	static int glId(GpuTexture t) {
		return ((GlTexture) t).glId();
	}

	public Matrix4f lodProjView() {
		return lodProjView;
	}

	public int maskTexture() {
		return maskTexture;
	}

	public int coverBuffer() {
		return coverBuffer;
	}

	public int topBuffer() {
		return topBuffer;
	}

	public int maskBuffer() {
		return maskBuffer;
	}

	/** world y of the sea's surface: vanilla draws a full water block's top at 8/9 of the block */
	/** R135: the height LOD geometry is flattened to (floating islands: their highest rock), else none */
	public static float yTop() {
		dev.extremehorizons.world.LodManager m = dev.extremehorizons.world.LodManager.get();
		return m != null ? m.yTop() : 1e30f;
	}

	public static float seaSurface() {
		net.minecraft.client.multiplayer.ClientLevel l = Minecraft.getInstance().level;
		return (l != null ? l.getSeaLevel() : 63) - 1f / 9f;
	}

	/** the block atlas with the LOD sampler (mipmapped, nearest texels) on a texture unit, for the shaderpack programs */
	public void bindAtlas(int unit) {
		AbstractTexture atlasTex = Minecraft.getInstance().getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS);
		GL45.glBindTextureUnit(unit, glId(atlasTex.getTexture()));
		GL33.glBindSampler(unit, atlasSampler);
	}

	public int slotVao() {
		return slotVao;
	}

	/**
	 * Texture-buffer views (rebuilt when a backing buffer is replaced): quads RG32UI, sections RGBA32I (3 texels per
	 * slot), material rects RGBA32F + material info RGBA32UI (MaterialTable.MATERIAL_TEXELS per material), biomes RGBA32UI.
	 * Returns {quads, sections, materialRects, materialInfo, biomes, mask}.
	 */
	/** the latest section visibility the GPU reported (one bit per slot) and its sequence number (render thread) */
	public int[] visibleBits() {
		return visibleBits;
	}

	public long visibleSeq() {
		return visibleSeq;
	}

	public int[] bufferViews() {
		if (quadsView == 0) {
			quadsView = GL45.glCreateTextures(GL31.GL_TEXTURE_BUFFER);
			sectionsView = GL45.glCreateTextures(GL31.GL_TEXTURE_BUFFER);
			materialRectsView = GL45.glCreateTextures(GL31.GL_TEXTURE_BUFFER);
			materialInfoView = GL45.glCreateTextures(GL31.GL_TEXTURE_BUFFER);
			biomesView = GL45.glCreateTextures(GL31.GL_TEXTURE_BUFFER);
			GL45.glTextureBuffer(sectionsView, GL30.GL_RGBA32I, sectionBuffer);
			GL45.glTextureBuffer(biomesView, GL30.GL_RGBA32UI, materials.biomeBuffer());
		}
		if (viewArenaBuffer != arena.buffer()) {
			viewArenaBuffer = arena.buffer();
			GL45.glTextureBuffer(quadsView, GL30.GL_RG32UI, viewArenaBuffer);
		}
		if (viewMaterialBuffer != materials.materialBuffer()) {
			viewMaterialBuffer = materials.materialBuffer();
			GL45.glTextureBuffer(materialRectsView, GL30.GL_RGBA32F, viewMaterialBuffer);
			GL45.glTextureBuffer(materialInfoView, GL30.GL_RGBA32UI, viewMaterialBuffer);
		}
		return new int[] {quadsView, sectionsView, materialRectsView, materialInfoView, biomesView, maskTexture, coverTexture, quadListView, topTexture};
	}
}
