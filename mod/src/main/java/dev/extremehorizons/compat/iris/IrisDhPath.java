package dev.extremehorizons.compat.iris;

import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.pipeline.RenderTarget;
import dev.extremehorizons.ExtremeHorizons;
import dev.extremehorizons.core.EhConfig;
import dev.extremehorizons.core.LodHooks;
import dev.extremehorizons.harness.Harness;
import dev.extremehorizons.render.LodRenderer;
import dev.extremehorizons.render.VanillaCoverage;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import net.fabricmc.loader.api.FabricLoader;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.gl.framebuffer.GlFramebuffer;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.pipeline.WorldRenderingPipeline;
import net.irisshaders.iris.shaderpack.programs.ProgramSource;
import net.irisshaders.iris.uniforms.CapturedRenderingState;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL43;
import org.lwjgl.opengl.GL45;
import org.lwjgl.system.MemoryStack;

/**
 * Shaderpack path: Extreme Horizons drives the pack's Distant Horizons programs (dh_terrain, dh_water), so LODs are
 * lit, fogged and composited by the pack exactly like DH terrain would be (packs move their border fog to the LOD
 * distance and blend LOD depth with the scene). Opaque LODs are drawn right after Sodium's opaque terrain (before
 * the pack's deferred passes), water right before translucent terrain. Packs without DH programs fall back to the
 * overlay path in {@link LodRenderer#renderAfterShaderpack}.
 */
public final class IrisDhPath {
	/** harness A/B: LOD water without the real-scene depth test */
	public static void debugNoSceneTest(boolean off) {
		DhProgram.debugNoSceneTest = off;
	}

	/** harness A/B: keep the pack's near LOD water fade (next shaderpack load) */
	public static void debugKeepWaterFade(boolean keep) {
		DhProgram.debugKeepWaterFade = keep;
	}
	private static final boolean DH_INSTALLED = FabricLoader.getInstance().isModLoaded("distanthorizons");
	private static final float NEAR = 8f;

	private static WorldRenderingPipeline builtFor;
	private static DhProgram terrain, water, terrainDepth;
	/** terrain without the coverage mask (null if the pack discards): sections no real chunk overlaps, drawn once */
	private static DhProgram terrainOpen;
	/**
	 * night 2: the depth pre-pass of the open sections when there is no open colour program (DhProgram.createDepthOnlyOpen:
	 * no discard, early z) - null in the split path or when not built
	 */
	private static DhProgram terrainDepthOpen;
	/** harness A/B: the open sections' pre-pass through the masked depth program as before */
	public static volatile boolean debugNoOpenDepth;
	/** plants (null: the pack's program cannot take the real block textures, no cut-out without them) */
	private static DhProgram plant;
	/** plants in two passes (depth with the cut-out, then colour at that depth): null if the pack's programs cannot */
	private static DhProgram plantDepth, plantColor;
	/** depth-only water (null: the pack's water program cannot take one): lets the water colour pass use early depth tests */
	private static DhProgram waterDepth;
	private static GlFramebuffer terrainFb, waterFb;
	/** LODs in the pack's shadow map (null: the pack has no dh_shadow program or it cannot take the prologue) */
	private static DhProgram shadow;
	private static GlFramebuffer shadowFb;
	private static boolean failed;
	private static int depthTex, depthOpaqueTex, texW, texH;
	private static boolean preparedThisFrame;
	private static final Matrix4f projection = new Matrix4f();

	private IrisDhPath() {
	}

	/**
	 * true when Extreme Horizons answers Iris' DH questions: Iris installed, real DH not installed, LODs enabled.
	 * Read while a pack is being compiled (the DISTANT_HORIZONS define), so it must not depend on the world.
	 */
	public static boolean claimed() {
		EhConfig c = EhConfig.get();
		return !DH_INSTALLED && c.enabled;
	}

	public static float nearPlane() {
		return NEAR;
	}

	public static float farPlane() {
		return (float) ((EhConfig.get().distanceChunks() * 16 + 512) * Math.sqrt(2.0));
	}

	public static int renderDistanceBlocks() {
		return EhConfig.get().distanceChunks() * 16;
	}

	public static Matrix4f projection() {
		Matrix4fc p = CapturedRenderingState.INSTANCE.getGbufferProjection();
		return projection.setPerspective(p.perspectiveFov(), p.m11() / p.m00(), NEAR, farPlane());
	}

	public static int depthTexture() {
		return depthTex;
	}

	public static int depthWidth() {
		return texW;
	}

	public static int depthHeight() {
		return texH;
	}

	public static int depthTextureOpaque() {
		return depthOpaqueTex;
	}

	/** is the pack-driven path usable for the current pipeline (programs built)? */
	public static boolean available() {
		if (!claimed() || !EhConfig.get().shaderIntegration) {
			return false;
		}
		WorldRenderingPipeline p = Iris.getPipelineManager().getPipelineNullable();
		if (!(p instanceof IrisRenderingPipeline irp)) {
			return false;
		}
		if (p != builtFor) {
			build(irp);
		}
		return terrain != null && !failed;
	}

	private static void build(IrisRenderingPipeline p) {
		long t0 = System.nanoTime();
		free();
		builtFor = p;
		failed = false;
		try {
			StringBuilder dump = Harness.active() ? new StringBuilder() : null;
			ProgramSource t = p.getDHTerrainShader().orElse(null);
			if (t == null) {
				ExtremeHorizons.LOG.info("shaderpack has no dh_terrain program: LODs use the overlay path");
				return;
			}
			DhProgram.overdrawCutRemoved = false;
			DhProgram.nearCutsKept = 0;
			DhProgram.shadowDistanceCut = false;
			DhProgram.noLodShadowMap = EhConfig.get().lodShadowFallback && p.getDHShadowShader().isEmpty();
			dev.extremehorizons.render.VanillaCoverage.packWaterStacks = false;
			terrain = DhProgram.create("eh_" + t.getName(), t, p, false, dump);
			if (terrain == null) {
				ExtremeHorizons.LOG.info("shaderpack dh_terrain cannot take the LOD prologue: LODs use the overlay path");
				return;
			}
			terrainFb = p.createDHFramebuffer(t, false);
			terrainDepth = terrain.invariant && terrain.masked ? DhProgram.createDepthOnly("eh_" + t.getName() + "_depth", t, p, dump) : null;
			terrainOpen = terrain.masked ? DhProgram.createOpen("eh_" + t.getName() + "_open", t, p, terrain.invariant, dump) : null;
			terrainDepthOpen = terrainDepth != null && terrainOpen == null ? DhProgram.createDepthOnlyOpen("eh_" + t.getName() + "_depth_open", t, p, dump) : null;
			plant = terrain.textured && terrain.masked ? DhProgram.createPlant("eh_" + t.getName() + "_plant", t, p, dump) : null;
			if (plant != null && terrain.invariant) {
				plantDepth = DhProgram.createPlantDepth("eh_" + t.getName() + "_plant_depth", t, p, dump);
				plantColor = plantDepth != null ? DhProgram.createPlantColor("eh_" + t.getName() + "_plant_color", t, p, dump) : null;
				if (plantColor == null && plantDepth != null) {
					plantDepth.free();
					plantDepth = null;
				}
			}
			ProgramSource w = p.getDHWaterShader().orElse(null);
			if (w != null) {
				water = DhProgram.create("eh_" + w.getName(), w, p, true, dump);
				waterFb = p.createDHFramebuffer(w, true);
				if (water != null && water.invariant && water.masked) {
					waterDepth = DhProgram.createWaterDepthOnly("eh_" + w.getName() + "_depth", w, p, dump);
				}
			}
			if (water == null) {
				water = terrain;
				waterFb = terrainFb;
			}
			ProgramSource sh = p.getDHShadowShader().orElse(null);
			if (sh != null) {
				shadow = DhProgram.createShadow("eh_" + sh.getName(), sh, p, dump);
				if (shadow != null && !shadow.masked) {
					shadow.free(); // without the coverage mask LODs would shadow over the real chunks' own shadows
					shadow = null;
				}
				shadowFb = shadow != null ? p.createDHFramebufferShadow(sh) : null;
				if (shadow != null && shadowFb == null) {
					// a DH shadow program but no shadow map to draw into (shadows switched off in the pack: Solas)
					shadow.free();
					shadow = null;
				}
			}
			if (dump != null && Harness.active()) {
				try {
					Files.writeString(Harness.outDirOrNull().resolve("dh-programs.glsl"), dump, StandardCharsets.UTF_8);
				} catch (Exception ignored) {
				}
			}
			dev.extremehorizons.render.VanillaCoverage.packWaterStacks = DhProgram.overdrawCutRemoved;
			ExtremeHorizons.LOG.info("shaderpack LOD programs ready ({} / {}, mask {}, depth pre-pass {}, single pass {}, shadows {}{}) in {} ms", terrain.name,
				water != null ? water.name : "-", terrain.masked, terrainDepth != null, terrainOpen != null, shadow != null,
				(DhProgram.overdrawCutRemoved ? ", pack's near-LOD cut disabled" : "") + (DhProgram.shadowDistanceCut ? ", LODs lit as past the shadow distance" : "")
					+ (DhProgram.nearCutsKept > 0 ? ", " + DhProgram.nearCutsKept + " near-LOD cuts kept to real chunks" : ""),
				(System.nanoTime() - t0) / 1_000_000);
		} catch (Throwable e) {
			failed = true;
			ExtremeHorizons.LOG.error("shaderpack LOD programs failed; LODs use the overlay path", e);
		}
	}

	private static void free() {
		if (terrain != null) {
			terrain.free();
		}
		if (water != null && water != terrain) {
			water.free();
		}
		if (terrainDepth != null) {
			terrainDepth.free();
		}
		if (terrainOpen != null) {
			terrainOpen.free();
		}
		if (terrainDepthOpen != null) {
			terrainDepthOpen.free();
		}
		if (waterDepth != null) {
			waterDepth.free();
		}
		if (plant != null) {
			plant.free();
		}
		if (plantDepth != null) {
			plantDepth.free();
		}
		if (plantColor != null) {
			plantColor.free();
		}
		if (shadow != null) {
			shadow.free();
		}
		shadow = null;
		shadowFb = null;
		plant = null;
		plantDepth = null;
		plantColor = null;
		waterDepth = null;
		terrainOpen = null;
		terrainDepthOpen = null;
		terrainDepth = null;
		terrain = null;
		water = null;
		terrainFb = null;
		waterFb = null;
		builtFor = null;
	}

	private static void ensureDepth(int w, int h) {
		if (depthTex != 0 && w == texW && h == texH) {
			return;
		}
		if (depthTex != 0) {
			GL11.glDeleteTextures(depthTex);
			GL11.glDeleteTextures(depthOpaqueTex);
		}
		texW = w;
		texH = h;
		depthTex = GL45.glCreateTextures(GL11.GL_TEXTURE_2D);
		GL45.glTextureStorage2D(depthTex, 1, GL30.GL_DEPTH_COMPONENT32F, w, h);
		depthOpaqueTex = GL45.glCreateTextures(GL11.GL_TEXTURE_2D);
		GL45.glTextureStorage2D(depthOpaqueTex, 1, GL30.GL_DEPTH_COMPONENT32F, w, h);
		// new textures may get the old names: anything keyed by name must be rebuilt
		if (depthOnlyFbo != 0) {
			GL30.glDeleteFramebuffers(depthOnlyFbo);
			depthOnlyFbo = 0;
		}
		for (int t : new int[] {depthTex, depthOpaqueTex}) {
			GL45.glTextureParameteri(t, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
			GL45.glTextureParameteri(t, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
			GL45.glTextureParameteri(t, GL30.GL_TEXTURE_COMPARE_MODE, GL11.GL_NONE);
		}
	}

	private static int depthOnlyFbo, depthOnlyFor;

	private static int depthFbo() {
		if (depthOnlyFbo == 0 || depthOnlyFor != depthTex) {
			if (depthOnlyFbo != 0) {
				GL30.glDeleteFramebuffers(depthOnlyFbo);
			}
			depthOnlyFbo = GL45.glCreateFramebuffers();
			GL45.glNamedFramebufferTexture(depthOnlyFbo, GL30.GL_DEPTH_ATTACHMENT, depthTex, 0);
			GL45.glNamedFramebufferDrawBuffer(depthOnlyFbo, GL11.GL_NONE);
			GL45.glNamedFramebufferReadBuffer(depthOnlyFbo, GL11.GL_NONE);
			depthOnlyFor = depthTex;
		}
		return depthOnlyFbo;
	}

	/** main pass, right after the opaque terrain: cull + opaque LODs into the pack's DH gbuffer targets */
	/** night 2: renderOpaqueAll built this frame's pyramid after its depth pre-pass (and re-culled the kept quads) */
	private static boolean hizBuiltEarly, secondEarly, secondInColour;
	/** harness A/B (night 2): the second pass's quads drawn in a pass of their own after the colour pass (as before) */
	public static volatile boolean debugSecondAfter;

	public static void renderOpaque() {
		statOpaqueCalls++;
		preparedThisFrame = false;
		hizBuiltEarly = false;
		secondInColour = false;
		LodRenderer r = LodRenderer.get();
		if (r == null || !available()) {
			return;
		}
		LodRenderer.Frame f = LodHooks.frame();
		RenderTarget main = f.main;
		ensureDepth(main.width, main.height);
		// every frame: on a resize Iris re-attaches the scene depth to every framebuffer it owns that has a depth
		// attachment, ours included (cheap, no round trip)
		terrainFb.addDepthAttachmentBypass(depthTex);
		if (waterFb != terrainFb) {
			waterFb.addDepthAttachmentBypass(depthTex);
		}
		// R128: the culls test where the LODs are drawn: this path's DH projection and the gbuffer model-view
		r.setDrawMatrices(projection(), CapturedRenderingState.INSTANCE.getGbufferModelView());
		probeJitter(r);
		if (!r.prepare(f, false)) {
			statOpaqueUnprepared++;
			// the pack samples dhDepthTex even when nothing is drawn: "far" everywhere
			try (MemoryStack st = MemoryStack.stackPush()) {
				GL45.glClearTexImage(depthTex, 0, GL11.GL_DEPTH_COMPONENT, GL11.GL_FLOAT, st.floats(1f));
			}
			GL43.glCopyImageSubData(depthTex, GL11.GL_TEXTURE_2D, 0, 0, 0, 0, depthOpaqueTex, GL11.GL_TEXTURE_2D, 0, 0, 0, 0, texW, texH, 1);
			return;
		}
		preparedThisFrame = true;
		dev.extremehorizons.core.GpuMarks.mark(dev.extremehorizons.core.GpuMarks.DH_PREPARED);
		// LOD depth starts as the real terrain's depth: LOD fragments behind real terrain die in early-z, and the pack
		// still sees "no LOD" there because it prefers the scene wherever the scene has depth
		// - pulled a quarter block towards the camera: where the LOD is the same surface as the real one, the real one wins
		r.prefillDepth(depthFbo(), LodRenderer.glIdOf(main.getDepthTexture()), f.projFinal, projection(), main.width, main.height, scenePull);
		dev.extremehorizons.core.GpuMarks.mark(dev.extremehorizons.core.GpuMarks.DH_PREFILL);
		boolean split = terrainOpen != null && EhConfig.get().shaderSinglePass;
		if (split) {
			renderOpaqueSplit(r, main);
		} else {
			renderOpaqueAll(r, main);
		}
		// this frame's occlusion pyramid (opaque LODs + the scene: no water yet) - unless renderOpaqueAll built it already
		if (!hizBuiltEarly) {
			r.buildOcclusion(f, LodRenderer.glIdOf(main.getDepthTexture()), depthTex, projection(), 2);
		}
		dev.extremehorizons.core.GpuMarks.mark(dev.extremehorizons.core.GpuMarks.HIZ_BUILT);
		boolean second = hizBuiltEarly ? secondEarly : r.quadCullSecond();
		dev.extremehorizons.core.GpuMarks.mark(dev.extremehorizons.core.GpuMarks.QCULL2);
		if (second && !secondInColour) {
			// R128: what the per-quad cull left out by last frame's pyramid and this frame's shows
			renderOpaqueSecond(r, main, split);
		}
		// dhDepthTex1: depth without LOD water, taken before the water pass
		GL43.glCopyImageSubData(depthTex, GL11.GL_TEXTURE_2D, 0, 0, 0, 0, depthOpaqueTex, GL11.GL_TEXTURE_2D, 0, 0, 0, 0, texW, texH, 1);
		unbindViews();
		r.finish();
	}

	/**
	 * Iris' shadow pass, after its terrain (ShadowRendererMixin): LODs into the pack's shadow map where no real chunk
	 * is (coverage mask), within the shadow frustum, faces towards the sun. Flying faster than chunks load, the trees
	 * and hills around the player are LODs, and without this they cast no shadow at all.
	 */
	/** blocks the real scene's depth is pulled towards the camera before the LODs are drawn behind it (0: as before R100) */
	public static volatile float scenePull = 0.25f;
	/**
	 * harness A/B: true = LOD shadow casters also over real chunks that are in the shadow map themselves, as before R107.
	 * The mask (updateShadowMask) is on since R107: on a superflat world the LOD ground is one quad per 32 voxels, Bliss
	 * bends its shadow map per vertex, and those quads stood up to a block over the real ground they copy - lens- and
	 * wedge-shaped shadows lying on the grass around the player
	 */
	public static volatile boolean debugNoShadowMask;
	private static final byte[] shadowMask = new byte[LodRenderer.MASK_SIZE * LodRenderer.MASK_SIZE],
		shadowMaskUploaded = new byte[LodRenderer.MASK_SIZE * LodRenderer.MASK_SIZE];
	private static int shadowMaskBuffer, shadowMaskTexture;
	private static java.nio.ByteBuffer shadowMaskStaging;

	/**
	 * The shadow pass' own coverage: every real chunk whose surface is built stands in the shadow map itself, and its
	 * LOD must not stand there with it. The camera's mask does not say so: it leaves the LODs behind the real chunks
	 * beyond 40% of the render distance and knows nothing behind the camera. The LOD of a real wall - the same
	 * blocks, as quads up to 32 blocks long - went into the shadow map on top of it, and Bliss bends its shadow map
	 * at the vertices: along a long quad the LOD wall lies a texel or two beside the real one and shaded it in thin
	 * lines down the light's direction, on every sunlit wall 77 to 144 blocks out (R101)
	 */
	private static boolean updateShadowMask(int originX, int originZ, int ccx, int ccz) {
		int S = LodRenderer.MASK_SIZE;
		int radius = Math.min(Minecraft.getInstance().options.getEffectiveRenderDistance() + 1, S / 2 - 1);
		if (!dev.extremehorizons.compat.SodiumCompat.builtColumns(shadowMask, S, originX, originZ, ccx, ccz, radius)) {
			return false;
		}
		if (shadowMaskBuffer == 0) {
			shadowMaskBuffer = GL45.glCreateBuffers();
			GL45.glNamedBufferStorage(shadowMaskBuffer, (long) S * S, GL45.GL_DYNAMIC_STORAGE_BIT);
			shadowMaskTexture = GL45.glCreateTextures(org.lwjgl.opengl.GL31.GL_TEXTURE_BUFFER);
			GL45.glTextureBuffer(shadowMaskTexture, GL30.GL_R8UI, shadowMaskBuffer);
			shadowMaskStaging = org.lwjgl.system.MemoryUtil.memAlloc(S * S);
			shadowMaskUploaded[0] = 1; // (never equal to a mask: the first one is uploaded)
		}
		if (!java.util.Arrays.equals(shadowMask, shadowMaskUploaded)) {
			shadowMaskStaging.clear();
			shadowMaskStaging.put(shadowMask).flip();
			GL45.glNamedBufferSubData(shadowMaskBuffer, 0, shadowMaskStaging);
			System.arraycopy(shadowMask, 0, shadowMaskUploaded, 0, shadowMask.length);
		}
		return true;
	}

	/** harness: which LOD faces go into the shadow map above ground - 0 those towards the sun, 1 those away from it */
	public static volatile int debugShadowFaces;

	public static void renderShadow() {
		LodRenderer r = LodRenderer.getIfCreated();
		// (available() first: it rebuilds for a newly chosen pack, and one without a LOD shadow program clears these -
		// tested before it, the old pack's were used once more and shadowFb.bind() threw, R122)
		if (r == null || !available() || shadow == null || shadowFb == null || !EhConfig.get().lodShadows) {
			return;
		}
		Matrix4fc mv = net.irisshaders.iris.shadows.ShadowRenderer.MODELVIEW, pr = net.irisshaders.iris.shadows.ShadowRenderer.PROJECTION;
		if (mv == null || pr == null || LodHooks.frame() == null) {
			return;
		}
		// in a cave the LOD caves go in too, every face: the pack lights whatever its shadow map leaves unshadowed with
		// the sun (it trusts the map, not the sky light, inside the map's range) - LOD cave floors 700 blocks down shone
		// in daylight, glowing strips on the ledges. Deep down the backstop's roof blocks it over everything
		int caveMode = LodHooks.frame().caveMode;
		var cam = Minecraft.getInstance().gameRenderer.getMainCamera().position();
		int bx = (int) Math.floor(cam.x), by = (int) Math.floor(cam.y), bz = (int) Math.floor(cam.z);
		float fx = (float) (cam.x - bx), fy = (float) (cam.y - by), fz = (float) (cam.z - bz);
		// the direction to the light: the shadow view looks down its -Z
		org.joml.Vector3f toLight = new org.joml.Vector3f(mv.m02(), mv.m12(), mv.m22()).normalize();
		if (debugShadowFaces == 1 && caveMode == 0) {
			toLight.negate();
		}
		if (!r.cullShadow(new Matrix4f(pr).mul(mv), bx, by, bz, fx, fy, fz, toLight, caveMode)) {
			return;
		}
		shadowFb.bind();
		int res = net.irisshaders.iris.shadows.ShadowRenderer.RESOLUTION;
		GL11.glViewport(0, 0, res, res);
		GlStateManager._disableScissorTest();
		GlStateManager._enableDepthTest();
		GlStateManager._depthFunc(GL11.GL_LEQUAL);
		GlStateManager._depthMask(true);
		GlStateManager._disableCull();
		GlStateManager._disableBlend();
		bindViews(r);
		// above ground: not where a real chunk is in the shadow map (in a cave the camera's mask as before: the real
		// surface far above is not drawn into the map, the LOD roof over it must stay)
		int maskX = bx >> 4, maskZ = bz >> 4, half = LodRenderer.MASK_SIZE / 2;
		if (caveMode == 0 && !debugNoShadowMask && updateShadowMask(maskX - half, maskZ - half, maskX, maskZ)) {
			GL45.glBindTextureUnit(DhProgram.UNIT_MASK, shadowMaskTexture);
			shadow.bind(pr, mv, NEAR, bx, by, bz, fx, fy, fz, maskX - half, maskZ - half, LodRenderer.MASK_SIZE);
		} else {
			shadow.bind(pr, mv, NEAR, bx, by, bz, fx, fy, fz, VanillaCoverage.originX, VanillaCoverage.originZ,
				VanillaCoverage.active ? LodRenderer.MASK_SIZE : 0);
		}
		r.bindIndirect(r.slotVao());
		r.drawOpaque(false);
		r.drawOpaque(true);
		shadow.unbind();
		unbindViews();
		GL30.glBindVertexArray(0);
		dev.extremehorizons.render.GlStateReset.afterForeignGl();
	}

	private static final float[] probePos = new float[9];
	/** where the probe points lie on the screen (NDC x, y) and how far away (blocks) */
	private static final float[][] PROBE_AT = {{-0.5f, -0.4f, 40f}, {0.45f, 0.35f, 400f}, {0.05f, -0.6f, 4000f}};

	/**
	 * R128: three known points through each opaque LOD program's own vertex stage (DhProgram.probe), before the
	 * per-quad cull: what the pack does to positions this frame - Bliss' TAA jitter - read on the GPU (qbox.glsl
	 * eh_jitter), which then knows exactly which pixel centres a quad can reach. Every program that draws opaque LODs
	 * must have its probe, else the jitter counts as not known
	 */
	private static void probeJitter(LodRenderer r) {
		if (LodRenderer.debugNoProbe || !EhConfig.get().quadCulling) {
			r.setJitterProbe(0, probePos);
			return;
		}
		DhProgram[] used = {terrain, EhConfig.get().shaderDepthPrepass ? terrainDepth : null,
			terrainOpen != null && EhConfig.get().shaderSinglePass ? terrainOpen : null};
		for (DhProgram p : used) {
			if (p != null && p.probeSlot == 0) {
				r.setJitterProbe(0, probePos);
				return;
			}
		}
		Matrix4f proj = projection();
		Matrix4f inv = new Matrix4f(CapturedRenderingState.INSTANCE.getGbufferModelView()).invert();
		org.joml.Vector4f v = new org.joml.Vector4f();
		for (int k = 0; k < 3; k++) {
			float d = PROBE_AT[k][2];
			v.set(PROBE_AT[k][0] * d / proj.m00(), PROBE_AT[k][1] * d / proj.m11(), -d, 1f);
			inv.transform(v);
			probePos[k * 3] = v.x;
			probePos[k * 3 + 1] = v.y;
			probePos[k * 3 + 2] = v.z;
		}
		bindViews(r);
		GL30.glBindBufferBase(org.lwjgl.opengl.GL43.GL_SHADER_STORAGE_BUFFER, 36, r.probeBuffer());
		int slots = 0;
		for (DhProgram p : used) {
			if (p != null) {
				bindTerrain(p, r);
				p.probe(probePos);
				p.unbind();
				slots |= 1 << p.probeSlot;
			}
		}
		org.lwjgl.opengl.GL42.glMemoryBarrier(org.lwjgl.opengl.GL43.GL_SHADER_STORAGE_BARRIER_BIT);
		r.setJitterProbe(slots, probePos);
	}

	private static void bindTerrain(DhProgram p, LodRenderer r) {
		p.bind(projection(), CapturedRenderingState.INSTANCE.getGbufferModelView(), NEAR, r.camBX(), r.camBY(), r.camBZ(),
			r.camFX(), r.camFY(), r.camFZ(), VanillaCoverage.originX, VanillaCoverage.originZ, VanillaCoverage.active ? LodRenderer.MASK_SIZE : 0);
		r.bindIndirect(r.slotVao());
	}

	/**
	 * Sections next to real chunks (masked: their fragments where a real chunk is drawn are discarded) keep the depth
	 * pre-pass and are drawn first (they are the nearest); every other section is drawn once with the mask-free program,
	 * depth writes on, early depth testing against what is already there. Same picture as drawing everything with
	 * the pre-pass, about half the vertex work (the LOD pass is vertex-bound).
	 */
	private static void renderOpaqueSplit(LodRenderer r, RenderTarget main) {
		GlStateManager._disableScissorTest();
		GlStateManager._enableDepthTest();
		GlStateManager._depthFunc(GL11.GL_LEQUAL);
		GlStateManager._enableCull();
		GlStateManager._disableBlend();
		boolean pre = terrainDepth != null && EhConfig.get().shaderDepthPrepass;
		if (pre) {
			GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, depthFbo());
			GL11.glViewport(0, 0, main.width, main.height);
			GlStateManager._depthMask(true);
			bindViews(r);
			bindTerrain(terrainDepth, r);
			r.drawOpaque(true);
			terrainDepth.unbind();
		}
		plantDepthPass(r, main);
		dev.extremehorizons.core.GpuMarks.mark(dev.extremehorizons.core.GpuMarks.DH_PREPASS);
		terrainFb.bind();
		GL11.glViewport(0, 0, main.width, main.height);
		GlStateManager._disableScissorTest();
		if ((DhProgram.debugBits & 4) != 0) {
			// harness: the colour pass clipped to one pixel - what is left of its GPU time is vertices and triangle setup
			GlStateManager._enableScissorTest();
			GlStateManager._scissorBox(0, 0, 1, 1);
		}
		GlStateManager._colorMask(15);
		GlStateManager._enableDepthTest();
		GlStateManager._depthFunc(GL11.GL_LEQUAL);
		GlStateManager._enableCull();
		GlStateManager._disableBlend();
		bindViews(r);
		r.beginStats();
		if ((DhProgram.debugBits & 8) != 0 && terrainDepth != null) {
			// harness: the same sections through the depth-only program, no colour: vertices, triangles and depth only
			GlStateManager._colorMask(0);
			GlStateManager._depthMask(true);
			bindTerrain(terrainDepth, r);
			r.drawOpaque(true);
			r.drawOpaque(false);
			terrainDepth.unbind();
			GlStateManager._colorMask(15);
			r.endStats();
			GlStateManager._disableScissorTest();
			dev.extremehorizons.core.GpuMarks.mark(dev.extremehorizons.core.GpuMarks.DH_COLOR);
			return;
		}
		GlStateManager._depthMask(!pre);
		bindTerrain(terrain, r);
		r.drawOpaque(true);
		terrain.unbind();
		GlStateManager._depthMask(true);
		bindTerrain(terrainOpen, r);
		r.drawOpaque(false);
		terrainOpen.unbind();
		drawPlants(r);
		r.endStats();
		GlStateManager._disableScissorTest();
		dev.extremehorizons.core.GpuMarks.mark(dev.extremehorizons.core.GpuMarks.DH_COLOR);
	}

	/**
	 * R128 second pass: the per-quad cull's second draw (quads hidden in last frame's pyramid, in sight in this frame's)
	 * with the programs and state the first drew them with - masked ones through the depth pre-pass and the masked
	 * program, the rest through the open one (split), or everything as in renderOpaqueAll
	 */
	private static void renderOpaqueSecond(LodRenderer r, RenderTarget main, boolean split) {
		// (no depth pre-pass for these few: depth writes on with the masked program - its discarded fragments write none -
		// the same picture without a second framebuffer switch)
		GlStateManager._disableScissorTest();
		terrainFb.bind();
		GL11.glViewport(0, 0, main.width, main.height);
		GlStateManager._colorMask(15);
		GlStateManager._enableDepthTest();
		GlStateManager._depthFunc(GL11.GL_LEQUAL);
		GlStateManager._enableCull();
		GlStateManager._disableBlend();
		GlStateManager._depthMask(true);
		bindViews(r);
		bindTerrain(terrain, r);
		r.drawOpaqueSecond(true);
		if (!split) {
			r.drawOpaqueSecond(false);
		}
		terrain.unbind();
		if (split) {
			bindTerrain(terrainOpen, r);
			r.drawOpaqueSecond(false);
			terrainOpen.unbind();
		}
	}

	/** every section: depth pre-pass (when the pack's program allows one), then the colour pass with depth writes off */
	private static void renderOpaqueAll(LodRenderer r, RenderTarget main) {
		boolean pre = terrainDepth != null && EhConfig.get().shaderDepthPrepass;
		if (pre) {
			// depth-only pass with the pack's own vertex stage: the nearest LOD surface per pixel (real terrain
			// included), then the colour pass tests against it with depth writes off, so early-z works despite the
			// pack's discards and each visible pixel is lit once
			GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, depthFbo());
			GL11.glViewport(0, 0, main.width, main.height);
			GlStateManager._disableScissorTest();
			GlStateManager._enableDepthTest();
			GlStateManager._depthFunc(GL11.GL_LEQUAL);
			GlStateManager._depthMask(true);
			GlStateManager._enableCull();
			GlStateManager._disableBlend();
			bindViews(r);
			terrainDepth.bind(projection(), CapturedRenderingState.INSTANCE.getGbufferModelView(), NEAR, r.camBX(), r.camBY(), r.camBZ(),
				r.camFX(), r.camFY(), r.camFZ(), VanillaCoverage.originX, VanillaCoverage.originZ, VanillaCoverage.active ? LodRenderer.MASK_SIZE : 0);
			r.bindIndirect(r.slotVao());
			if (terrainDepthOpen != null && !debugNoOpenDepth) {
				// the open sections (mask test a no-op there) without a discard: early z
				terrainDepth.unbind();
				bindTerrain(terrainDepthOpen, r);
				r.drawOpaque(false);
				terrainDepthOpen.unbind();
				bindTerrain(terrainDepth, r);
			} else {
				r.drawOpaque(false);
			}
			r.drawOpaque(true);
			terrainDepth.unbind();
			dev.extremehorizons.core.GpuMarks.mark(dev.extremehorizons.core.GpuMarks.DH_PREPASS);
		}
		bindViews(r);
		plantDepthPass(r, main);
		if (pre && !dev.extremehorizons.render.LodRenderer.debugNoRecull) {
			// night 2: the depth is final now (the colour pass writes none; plants the same as their depth pass): this
			// frame's pyramid from it, and the second cull pass now - with the kept quads it hides taken out of the colour
			// pass (LodRenderer.quadCullSecond(true)); what it brings back is drawn after the colour pass, as before
			r.buildOcclusion(LodHooks.frame(), LodRenderer.glIdOf(main.getDepthTexture()), depthTex, projection(), 2);
			hizBuiltEarly = true;
			secondEarly = r.quadCullSecond(true);
			if (secondEarly && !debugSecondAfter) {
				// night 2: what the second pass brought back gets its depth now too (pre-pass programs) and is drawn in the
				// colour pass after the kept ones - instead of a pass of its own after it, its full vertex and fragment
				// work with depth writes. The same winner per pixel: nearer wins either way, a tie the later (these)
				GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, depthFbo());
				GL11.glViewport(0, 0, main.width, main.height);
				GlStateManager._disableScissorTest();
				GlStateManager._enableDepthTest();
				GlStateManager._depthFunc(GL11.GL_LEQUAL);
				GlStateManager._depthMask(true);
				GlStateManager._enableCull();
				GlStateManager._disableBlend();
				bindViews(r);
				if (terrainDepthOpen != null && !debugNoOpenDepth) {
					bindTerrain(terrainDepthOpen, r);
					r.drawOpaqueSecond(false);
					terrainDepthOpen.unbind();
					bindTerrain(terrainDepth, r);
				} else {
					bindTerrain(terrainDepth, r);
					r.drawOpaqueSecond(false);
				}
				r.drawOpaqueSecond(true);
				terrainDepth.unbind();
				secondInColour = true;
			}
		}
		terrainFb.bind();
		GL11.glViewport(0, 0, main.width, main.height);
		GlStateManager._disableScissorTest();
		GlStateManager._colorMask(15);
		GlStateManager._enableDepthTest();
		GlStateManager._depthFunc(GL11.GL_LEQUAL);
		GlStateManager._depthMask(!pre);
		GlStateManager._enableCull();
		GlStateManager._disableBlend();
		bindViews(r);
		terrain.bind(projection(), CapturedRenderingState.INSTANCE.getGbufferModelView(), NEAR, r.camBX(), r.camBY(), r.camBZ(),
			r.camFX(), r.camFY(), r.camFZ(), VanillaCoverage.originX, VanillaCoverage.originZ, VanillaCoverage.active ? LodRenderer.MASK_SIZE : 0);
		r.bindIndirect(r.slotVao());
		r.beginStats();
		r.drawOpaque(false);
		r.drawOpaque(true);
		if (secondInColour) {
			r.drawOpaqueSecond(false);
			r.drawOpaqueSecond(true);
		}
		terrain.unbind();
		GlStateManager._depthMask(true);
		drawPlants(r);
		r.endStats();
		dev.extremehorizons.core.GpuMarks.mark(dev.extremehorizons.core.GpuMarks.DH_COLOR);
		GlStateManager._depthMask(true);
	}

	private static boolean twoPassPlants() {
		return plantDepth != null && plantColor != null && EhConfig.get().plants;
	}

	/**
	 * Plants, first pass (before the opaque LODs' colour): the depth of their cut-out sprites. The terrain under a
	 * plant then fails the early depth test and is never lit - with Bliss that was what plants cost (0.8 ms of LOD time
	 * uncapped): every plant pixel lit twice, ground first.
	 */
	private static void plantDepthPass(LodRenderer r, RenderTarget main) {
		if (!twoPassPlants()) {
			return;
		}
		GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, depthFbo());
		GL11.glViewport(0, 0, main.width, main.height);
		GlStateManager._enableDepthTest();
		GlStateManager._depthFunc(GL11.GL_LEQUAL);
		GlStateManager._depthMask(true);
		GlStateManager._disableCull();
		bindTerrain(plantDepth, r);
		r.drawPlants();
		plantDepth.unbind();
		GlStateManager._enableCull();
	}

	/**
	 * plants after the opaque LODs (same targets), both sides: two passes - the pack's lighting at exactly the depth
	 * the first pass left (no discard, early depth test), or one with the cut-out
	 */
	private static void drawPlants(LodRenderer r) {
		if (plant == null || !EhConfig.get().plants) {
			return;
		}
		GlStateManager._disableCull();
		if (twoPassPlants()) {
			GlStateManager._depthMask(false);
			GlStateManager._depthFunc(GL11.GL_EQUAL);
			bindTerrain(plantColor, r);
			r.drawPlants();
			plantColor.unbind();
			GlStateManager._depthFunc(GL11.GL_LEQUAL);
		} else {
			GlStateManager._depthMask(true);
			bindTerrain(plant, r);
			r.drawPlants();
			plant.unbind();
		}
		GlStateManager._depthMask(true);
		GlStateManager._enableCull();
	}

	/** main pass, right before translucent terrain (after the pack's deferred passes): LOD water */
	/** harness: 1 = LOD faces without light, 2 = every LOD material "stone" to the pack */
	/** harness: compile-time variant of the opaque LOD fragment stage (DhProgram.debugFsVariant), from the next pack load */
	public static void debugFsVariant(int v) {
		DhProgram.debugFsVariant = v;
	}

	public static void debugBits(int bits) {
		DhProgram.debugBits = bits;
	}

	/** harness: LOD water not drawn (what is water in a picture) */
	public static volatile boolean debugNoWater;
	/** harness: the LOD water colour pass without its depth test */
	public static volatile boolean debugWaterAlways;

	/** harness waterstat: renderWater calls, how many drew, how many found no prepared frame */
	public static long statWaterCalls, statWaterDrawn, statWaterUnprepared, statOpaqueCalls, statOpaqueUnprepared;

	public static void renderWater() {
		statWaterCalls++;
		if (debugNoWater) {
			return;
		}
		if (!preparedThisFrame) {
			statWaterUnprepared++;
			return;
		}
		statWaterDrawn++;
		preparedThisFrame = false;
		LodRenderer r = LodRenderer.get();
		if (r == null || water == null) {
			return;
		}
		long t0 = System.nanoTime();
		int prevDraw = GlStateManager.getFrameBuffer(GL30.GL_DRAW_FRAMEBUFFER);
		int prevRead = GlStateManager.getFrameBuffer(GL30.GL_READ_FRAMEBUFFER);
		RenderTarget main = LodHooks.frame().main;
		int[] vp = {0, 0, main.width, main.height};
		boolean pre = waterDepth != null && EhConfig.get().shaderWaterPrepass;
		bindViews(r);
		// the real scene's depth so far (terrain, entities): LOD water stays behind it (DhProgram MASK)
		GL45.glBindTextureUnit(DhProgram.UNIT_SCENE, LodRenderer.glIdOf(main.getDepthTexture()));
		if (pre) {
			// nearest LOD water surface per pixel first (depth only, cheap); the colour pass below then tests against it
			// with depth writes off: early depth testing despite the mask's discard
			GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, depthFbo());
			GL11.glViewport(0, 0, main.width, main.height);
			GlStateManager._enableDepthTest();
			GlStateManager._depthFunc(GL11.GL_LEQUAL);
			GlStateManager._depthMask(true);
			GlStateManager._disableCull();
			GlStateManager._disableBlend();
			bindTerrain(waterDepth, r);
			r.drawWater();
			waterDepth.unbind();
		}
		waterFb.bind();
		GL11.glViewport(0, 0, main.width, main.height);
		// R130: colour writes on - a boat's water patch (vanilla WATER_MASK pipeline, write mask 0) is the last thing drawn
		// before this pass whenever a boat is on screen: the LOD water put down its depth but no colour, and the pack
		// showed the LOD sea floor and its seagrass through every shallow LOD sea (riding a boat in third person)
		GlStateManager._colorMask(15);
		GlStateManager._enableDepthTest();
		GlStateManager._depthFunc(debugWaterAlways ? GL11.GL_ALWAYS : GL11.GL_LEQUAL);
		GlStateManager._depthMask(!pre);
		GlStateManager._disableCull();
		GlStateManager._enableBlend();
		GlStateManager._blendFuncSeparate(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA, GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA);
		if ((DhProgram.debugBits & 256) != 0) {
			// harness: the water colour pass clipped to one pixel - what is left is its vertices and triangle setup
			GlStateManager._enableScissorTest();
			GlStateManager._scissorBox(0, 0, 1, 1);
		}
		bindTerrain(water, r);
		r.drawWater();
		water.unbind();
		GlStateManager._disableScissorTest();
		GlStateManager._depthMask(true);
		dev.extremehorizons.core.GpuMarks.mark(dev.extremehorizons.core.GpuMarks.DH_WATER);
		unbindViews();
		GL30.glBindVertexArray(0);
		GlStateManager._disableBlend();
		GlStateManager._enableCull();
		GlStateManager._glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevRead);
		GlStateManager._glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDraw);
		GL11.glViewport(vp[0], vp[1], vp[2], vp[3]);
		dev.extremehorizons.render.GlStateReset.afterForeignGl();
		r.addCpu(System.nanoTime() - t0);
	}

	private static void bindViews(LodRenderer r) {
		int[] v = r.bufferViews();
		// the real scene's depth so far (DhProgram MASK: LOD water behind it, the LOD floor kept under real water only
		// over holes in the real floor)
		GL45.glBindTextureUnit(DhProgram.UNIT_SCENE, LodRenderer.glIdOf(LodHooks.frame().main.getDepthTexture()));
		GL45.glBindTextureUnit(DhProgram.UNIT_QUADS, v[0]);
		GL45.glBindTextureUnit(DhProgram.UNIT_SECTIONS, v[1]);
		GL45.glBindTextureUnit(DhProgram.UNIT_RECTS, v[2]);
		GL45.glBindTextureUnit(DhProgram.UNIT_INFO, v[3]);
		GL45.glBindTextureUnit(DhProgram.UNIT_BIOMES, v[4]);
		GL45.glBindTextureUnit(DhProgram.UNIT_MASK, v[5]);
		GL45.glBindTextureUnit(DhProgram.UNIT_COVER, v[6]);
		GL45.glBindTextureUnit(DhProgram.UNIT_QLIST, v[7]);
		GL45.glBindTextureUnit(DhProgram.UNIT_TOP, v[8]);
		r.bindAtlas(DhProgram.UNIT_ATLAS);
	}

	private static void unbindViews() {
		for (int u = DhProgram.UNIT_COVER; u <= DhProgram.UNIT_MASK; u++) {
			GL45.glBindTextureUnit(u, 0);
		}
		GL45.glBindTextureUnit(DhProgram.UNIT_QLIST, 0);
		GL45.glBindTextureUnit(DhProgram.UNIT_TOP, 0);
		org.lwjgl.opengl.GL33.glBindSampler(DhProgram.UNIT_ATLAS, 0);
	}
}
