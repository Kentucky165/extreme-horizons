package dev.extremehorizons.core;

import com.mojang.blaze3d.opengl.GlTexture;
import dev.extremehorizons.ExtremeHorizons;
import dev.extremehorizons.compat.IrisCompat;
import dev.extremehorizons.render.LodRenderer;
import dev.extremehorizons.world.LodManager;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

/** Glue between the vanilla hooks (mixins) and the LOD renderer. Render thread only. */
public final class LodHooks {
	/** sections meshed for a shaderpack's shadow map only (SodiumShadowBuildMixin) */
	public static final java.util.concurrent.atomic.AtomicLong SHADOW_BUILDS = new java.util.concurrent.atomic.AtomicLong();
	/** harness: -1 automatic, 0 / 1 / 2 force the camera outside / in a cave / deep underground (which LOD meshes are drawn) */
	public static volatile int debugCaveMode = -1;
	/** sky light at the eye at or below which the camera counts as in a cave */
	private static final int CAVE_SKY_LIGHT = 13;
	/** blocks under the ground (its column's highest solid or fluid block, leaves not counted) from which, without any sky light, the camera is deep underground */
	private static final int DEEP_BELOW = 24;

	/** harness: field of view divided by this (spyglass-like zoom on distant LODs) */
	public static volatile float debugZoom = 1f;

	private static final Matrix4f projFinal = new Matrix4f();
	private static final LodRenderer.Frame frame = new LodRenderer.Frame();
	private static boolean errorLogged;

	private LodHooks() {
	}

	public static void captureProjection(Matrix4f p) {
		projFinal.set(p);
	}

	public static void captureCamera(CameraRenderState cam, Matrix4fc view) {
		LodRenderer.Frame f = frame;
		f.camX = cam.pos.x;
		f.camY = cam.pos.y;
		f.camZ = cam.pos.z;
		f.view.set(view);
		f.projBase.set(cam.projectionMatrix);
		f.projFinal.set(projFinal);
		f.fogColor.set(cam.fogData.color);
		f.envStart = cam.fogData.environmentalStart;
		f.envEnd = cam.fogData.environmentalEnd;
		f.rdStart = cam.fogData.renderDistanceStart;
		f.rdEnd = cam.fogData.renderDistanceEnd;
		double yaw = Math.toRadians(cam.yRot);
		f.lookX = (float) -Math.sin(yaw);
		f.lookZ = (float) Math.cos(yaw);
		Minecraft mc = Minecraft.getInstance();
		f.caveMode = caveMode(mc, cam);
		frameCaveMode = f.caveMode;
		f.main = mc.getMainRenderTarget();
		f.lightmapTexture = ((GlTexture) mc.gameRenderer.lightmap().texture()).glId();
	}

	/**
	 * 0 outside, 1 in a cave, 2 deep underground. In a cave: somewhere the open sky does not reach (a cave, a closed
	 * room, inside rock) - raw sky light at the eye, not darkened by night. Outside, the LODs show the cave region as
	 * solid stone (as seen from the surface it is); inside, they show the caves. Deep underground: no sky light at all and
	 * well under the ground of the camera's column (or there with its chunk not loaded yet, after a teleport) - nothing of
	 * the world outside can be seen from there, so the LODs show only the caves, in front of dark rock: where the real
	 * sections around were not built yet (flying fast) the surface LODs showed through the holes, the world from below.
	 */
	private static int caveMode(Minecraft mc, CameraRenderState cam) {
		int forced = debugCaveMode;
		if (forced >= 0) {
			return forced;
		}
		if (mc.level == null || !mc.level.dimensionType().hasSkyLight()) {
			return 1;
		}
		net.minecraft.core.BlockPos p = net.minecraft.core.BlockPos.containing(cam.pos.x, cam.pos.y, cam.pos.z);
		var chunk = mc.level.getChunkSource().getChunk(p.getX() >> 4, p.getZ() >> 4, false);
		int sky = chunk != null ? mc.level.getBrightness(net.minecraft.world.level.LightLayer.SKY, p) : 15;
		int ground = Integer.MIN_VALUE;
		boolean wet = false;
		if (chunk != null) {
			ground = chunk.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, p.getX() & 15, p.getZ() & 15);
			wet = !chunk.getFluidState(p).isEmpty();
		} else {
			// not here yet on the client (a teleport): the integrated server's chunk, if it has it
			var server = mc.getSingleplayerServer();
			var sl = server != null ? server.getLevel(mc.level.dimension()) : null;
			var sc = sl != null ? sl.getChunkSource().getChunkNow(p.getX() >> 4, p.getZ() >> 4) : null;
			if (sc != null) {
				ground = sc.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, p.getX() & 15, p.getZ() & 15);
			} else {
				// nothing known here yet (the frames right after a teleport): as before - a jump along a cave stays in
				// the cave (it showed the surface LODs from below, as from outside, for a frame or two)
				return lastCaveMode;
			}
		}
		// floating islands (the End): under an island is not under the ground - the islands all around are in plain sight
		// from there. It counted as deep underground (no sky light in an island's shadow, 24 blocks under its top), where
		// only cave meshes are drawn: every LOD island gone as soon as the player flew or walked under one
		LodManager manager = LodManager.get();
		boolean islands = mc.level.dimension() == net.minecraft.world.level.Level.END || manager != null && manager.floatingIslands();
		boolean under = !islands && ground != Integer.MIN_VALUE && cam.pos.y < ground - DEEP_BELOW && !wet;
		belowGround = !islands && ground != Integer.MIN_VALUE && cam.pos.y < ground - 8 && !wet;
		caveDebug = "sky " + sky + ", ground " + ground + ", under " + under + ", wet " + wet + ", chunk " + (chunk != null) + (islands ? ", islands" : "");
		if (under && chunk != null && sky >= 15) {
			// full sky light under ground: the chunk came but its light did not yet (it reads 15 until then)
			return lastCaveMode;
		}
		int mode = under && (chunk == null || sky == 0) ? 2 : sky <= CAVE_SKY_LIGHT && chunk != null ? 1 : chunk == null ? lastCaveMode : 0;
		lastCaveMode = mode;
		return mode;
	}

	private static int lastCaveMode;
	/**
	 * the camera is 8+ blocks under the ground (not in water): the LODs start carving caves already, so they are
	 * done (or close) by the time it is deep down
	 */
	public static volatile boolean belowGround;
	private static int frameCaveMode;
	private static String caveDebug = "";

	/** this frame's cave mode (0 outside, 1 cave, 2 deep) */
	public static int lastCaveMode() {
		return frameCaveMode;
	}

	/** what this frame's cave mode was decided from (bug reports) */
	public static String caveDebug() {
		return caveDebug;
	}

	public static LodRenderer.Frame frame() {
		return frame;
	}

	private static boolean lodActive() {
		return EhConfig.get().enabled && LodManager.get() != null;
	}

	public static boolean suppressChunkFade() {
		return lodActive() && EhConfig.get().disableChunkFade;
	}

	public static boolean vanillaPathActive() {
		return lodActive() && !IrisCompat.packInUse();
	}

	public static void renderVanillaPath(LodRenderer.Frame f) {
		LodRenderer r = LodRenderer.get();
		if (r == null) {
			return;
		}
		GpuMarks.mark(GpuMarks.LOD_START);
		try {
			r.renderBeforeTerrain(f);
		} catch (RuntimeException e) {
			logOnce(e);
		}
		GpuMarks.mark(GpuMarks.LOD_END);
	}

	/** main pass, after the opaque terrain: with a DH-capable shaderpack the LODs go in here */
	public static void afterOpaqueTerrain() {
		GpuMarks.mark(GpuMarks.OPAQUE_DONE);
		FramePacer.flushPoint(4);
		try {
			afterOpaqueTerrain0();
		} finally {
			GpuMarks.mark(GpuMarks.OCCLUSION_DONE);
			FramePacer.flushPoint(8);
		}
	}

	private static void afterOpaqueTerrain0() {
		if (vanillaPathActive()) {
			LodRenderer r = LodRenderer.getIfCreated();
			if (r != null && r.drawCount() > 0) {
				try {
					r.buildOcclusion(frame, ((GlTexture) frame.main.getDepthTexture()).glId(), r.lodDepthTexture(), r.lodProjection(), 1);
					// R128: what the per-quad cull left out by last frame's pyramid and this one shows
					r.renderSecondVanilla(frame);
					// after the pyramid: the hand-over pass reuses the LOD target
					r.renderHandoverFade(frame);
				} catch (RuntimeException e) {
					logOnce(e);
				}
			}
			return;
		}
		if (lodActive() && IrisCompat.LOADED && IrisCompat.packInUse() && !IrisCompat.shadowPass()) {
			try {
				dev.extremehorizons.compat.iris.IrisDhPath.renderOpaque();
			} catch (RuntimeException e) {
				logOnce(e);
			}
		}
	}

	/** main pass, before translucent terrain (after the shaderpack's deferred passes) */
	public static void beforeTranslucentTerrain() {
		GpuMarks.mark(GpuMarks.TRANSLUCENT_START);
		if (lodActive() && IrisCompat.LOADED && IrisCompat.packInUse() && !IrisCompat.shadowPass()) {
			try {
				dev.extremehorizons.compat.iris.IrisDhPath.renderWater();
			} catch (RuntimeException e) {
				logOnce(e);
			}
		}
	}

	/** after LevelRenderer.renderLevel returned: with a shaderpack, this is after its final pass */
	public static void afterLevel() {
		GpuMarks.mark(GpuMarks.LEVEL_DONE);
		if (lodActive()) {
			// R128: next frame's draw set while the GPU works through this frame's last passes
			LodManager m = LodManager.get();
			LodRenderer rr = LodRenderer.getIfCreated();
			if (m != null && rr != null) {
				try {
					m.drawSetAtFrameEnd(rr);
				} catch (RuntimeException e) {
					logOnce(e);
				}
				GpuMarks.markOnly(GpuMarks.FRAME_DRAW_SET);
			}
		}
		if (!lodActive() || !IrisCompat.packInUse()) {
			return;
		}
		if (dev.extremehorizons.compat.iris.IrisDhPath.available()) {
			return; // the pack draws the LODs itself
		}
		LodRenderer r = LodRenderer.get();
		if (r == null) {
			return;
		}
		try {
			r.renderAfterShaderpack(frame);
		} catch (RuntimeException e) {
			logOnce(e);
		}
	}

	private static void logOnce(RuntimeException e) {
		if (!errorLogged) {
			errorLogged = true;
			ExtremeHorizons.LOG.error("LOD rendering failed", e);
		}
	}
}
