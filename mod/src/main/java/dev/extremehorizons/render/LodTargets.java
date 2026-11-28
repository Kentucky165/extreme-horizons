package dev.extremehorizons.render;

import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.textures.GpuTexture;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL45;

/**
 * The LOD's own framebuffer (RGBA8 + 32-bit float depth for reversed-Z) and cached framebuffers over vanilla's main
 * target. The cached ones are keyed by the GpuTexture objects, not GL names: a resize (fullscreen) deletes vanilla's
 * textures and the driver hands the same names to the new ones, so a name-keyed framebuffer kept pointing at the
 * deleted textures and the LODs were drawn into nothing.
 */
final class LodTargets {
	int fbo, color, depth;
	private int width, height;
	private int mainFbo;
	private GpuTexture mainColor, mainDepth;
	private int colorFbo;
	private GpuTexture colorFboTex;

	void ensure(int w, int h) {
		if (w == width && h == height && fbo != 0) {
			return;
		}
		if (fbo != 0) {
			GL30.glDeleteFramebuffers(fbo);
			GL11.glDeleteTextures(color);
			GL11.glDeleteTextures(depth);
		}
		width = w;
		height = h;
		color = GL45.glCreateTextures(GL11.GL_TEXTURE_2D);
		GL45.glTextureStorage2D(color, 1, GL11.GL_RGBA8, w, h);
		depth = GL45.glCreateTextures(GL11.GL_TEXTURE_2D);
		GL45.glTextureStorage2D(depth, 1, GL30.GL_DEPTH_COMPONENT32F, w, h);
		fbo = GL45.glCreateFramebuffers();
		GL45.glNamedFramebufferTexture(fbo, GL30.GL_COLOR_ATTACHMENT0, color, 0);
		GL45.glNamedFramebufferTexture(fbo, GL30.GL_DEPTH_ATTACHMENT, depth, 0);
		check(fbo, "lod");
	}

	int mainFbo(GpuTexture colorTex, GpuTexture depthTex) {
		if (mainFbo == 0 || colorTex != mainColor || depthTex != mainDepth) {
			if (mainFbo != 0) {
				GL30.glDeleteFramebuffers(mainFbo);
			}
			mainFbo = GL45.glCreateFramebuffers();
			GL45.glNamedFramebufferTexture(mainFbo, GL30.GL_COLOR_ATTACHMENT0, ((GlTexture) colorTex).glId(), 0);
			GL45.glNamedFramebufferTexture(mainFbo, GL30.GL_DEPTH_ATTACHMENT, ((GlTexture) depthTex).glId(), 0);
			check(mainFbo, "main");
			mainColor = colorTex;
			mainDepth = depthTex;
		}
		return mainFbo;
	}

	int colorOnlyFbo(GpuTexture colorTex) {
		if (colorFbo == 0 || colorTex != colorFboTex) {
			if (colorFbo != 0) {
				GL30.glDeleteFramebuffers(colorFbo);
			}
			colorFbo = GL45.glCreateFramebuffers();
			GL45.glNamedFramebufferTexture(colorFbo, GL30.GL_COLOR_ATTACHMENT0, ((GlTexture) colorTex).glId(), 0);
			check(colorFbo, "main colour");
			colorFboTex = colorTex;
		}
		return colorFbo;
	}

	private static void check(int fbo, String name) {
		int s = GL45.glCheckNamedFramebufferStatus(fbo, GL30.GL_FRAMEBUFFER);
		if (s != GL30.GL_FRAMEBUFFER_COMPLETE) {
			throw new IllegalStateException("LOD framebuffer " + name + " incomplete: 0x" + Integer.toHexString(s));
		}
	}
}
