package dev.extremehorizons.render;

import dev.extremehorizons.ExtremeHorizons;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GLCapabilities;

/** What the LOD renderer needs from the driver: GL 4.6, or 4.5 + the indirect/draw-parameter extensions. */
public final class GlCaps {
	private static Boolean ok;
	public static boolean drawParametersArb;
	public static boolean indirectCountArb;
	/** GL_*_SHADER_INVOCATIONS queries (harness statistics only) */
	public static boolean pipelineStats;
	public static String renderer = "?";
	/** R128 per-quad cull (qcull.comp): subgroup ballots in compute with 32-wide subgroups (NVIDIA) */
	public static boolean subgroupBallot32;

	private GlCaps() {
	}

	public static boolean supported() {
		if (ok != null) {
			return ok;
		}
		GLCapabilities c = GL.getCapabilities();
		renderer = GL11.glGetString(GL11.GL_RENDERER) + " / " + GL11.glGetString(GL11.GL_VERSION);
		boolean core45 = c.OpenGL45 || (c.GL_ARB_direct_state_access && c.GL_ARB_clip_control && c.OpenGL43);
		boolean drawParams = c.OpenGL46 || c.GL_ARB_shader_draw_parameters;
		boolean indirectCount = c.OpenGL46 || c.GL_ARB_indirect_parameters;
		boolean storage = c.OpenGL44 || c.GL_ARB_buffer_storage;
		drawParametersArb = !c.OpenGL46 && c.GL_ARB_shader_draw_parameters;
		indirectCountArb = !c.OpenGL46 && c.GL_ARB_indirect_parameters;
		pipelineStats = c.OpenGL46;
		if (c.GL_KHR_shader_subgroup) {
			int size = GL11.glGetInteger(0x9532); // GL_SUBGROUP_SIZE_KHR
			int stages = GL11.glGetInteger(0x9533); // GL_SUBGROUP_SUPPORTED_STAGES_KHR
			int features = GL11.glGetInteger(0x9534); // GL_SUBGROUP_SUPPORTED_FEATURES_KHR
			// compute; basic, ballot
			subgroupBallot32 = size == 32 && (stages & 0x20) != 0 && (features & 0x9) == 0x9;
		}
		ok = core45 && drawParams && indirectCount && storage && c.OpenGL43;
		ExtremeHorizons.LOG.info("GL: {} -> LOD renderer {} (4.5:{} drawParams:{} indirectCount:{} bufferStorage:{})",
			renderer, ok ? "available" : "UNAVAILABLE", core45, drawParams, indirectCount, storage);
		return ok;
	}
}
