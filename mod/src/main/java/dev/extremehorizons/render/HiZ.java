package dev.extremehorizons.render;

import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL33;
import org.lwjgl.opengl.GL42;
import org.lwjgl.opengl.GL43;
import org.lwjgl.opengl.GL45;
import org.lwjgl.system.MemoryStack;

/**
 * Occlusion pyramid built at the end of each frame from the nearest-surface distance (real terrain and LODs). The
 * next frame's cull pass projects every section with this frame's camera and skips it when the pyramid says
 * something nearer covers its whole screen footprint. Distances instead of depths keep it independent of the
 * projection conventions of vanilla, the LOD target and shaderpacks.
 */
final class HiZ {
	private int texture, width, height, levels, srcWidth, srcHeight;
	private Shader init, down;
	private int sampler;
	private boolean valid;
	final Matrix4f projView = new Matrix4f();
	double camX, camY, camZ;

	int texture() {
		return texture;
	}

	int width() {
		return width;
	}

	int height() {
		return height;
	}

	int srcWidth() {
		return srcWidth;
	}

	int srcHeight() {
		return srcHeight;
	}

	int levels() {
		return levels;
	}

	boolean valid() {
		return valid;
	}

	void invalidate() {
		valid = false;
	}

	int sampler() {
		if (sampler == 0) {
			sampler = GL33.glGenSamplers();
			GL33.glSamplerParameteri(sampler, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST_MIPMAP_NEAREST);
			GL33.glSamplerParameteri(sampler, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
			GL33.glSamplerParameteri(sampler, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
			GL33.glSamplerParameteri(sampler, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
		}
		return sampler;
	}

	private void ensure(int srcW, int srcH) {
		int w = Math.max(1, (srcW + 1) / 2), h = Math.max(1, (srcH + 1) / 2);
		srcWidth = srcW;
		srcHeight = srcH;
		if (texture != 0 && w == width && h == height) {
			return;
		}
		if (texture != 0) {
			GL11.glDeleteTextures(texture);
		}
		width = w;
		height = h;
		levels = 32 - Integer.numberOfLeadingZeros(Math.max(w, h));
		texture = GL45.glCreateTextures(GL11.GL_TEXTURE_2D);
		GL45.glTextureStorage2D(texture, levels, GL30.GL_R32F, w, h);
		valid = false;
		compile();
	}

	/** compiled up front (a lazy compile is a visible hitch) */
	void compile() {
		if (init == null) {
			init = Shader.compute("eh_hiz_init", "hiz_init.comp", "");
			down = Shader.compute("eh_hiz_down", "hiz_down.comp", "");
		}
	}

	/**
	 * @param lodMode 0 = no LOD depth, 1 = reversed-Z LOD depth, 2 = standard LOD depth
	 */
	void build(int sceneDepth, Matrix4fc sceneProj, int lodDepth, Matrix4fc lodProj, int lodMode, int srcW, int srcH,
		Matrix4fc frameProjView, double cx, double cy, double cz) {
		build(sceneDepth, sceneProj, lodDepth, lodProj, lodMode, srcW, srcH, frameProjView, cx, cy, cz, 0);
	}

	/** changeBuffer != 0: texels unlike the last build's are flagged in it (hiz_init.comp uDetect), cleared first */
	void build(int sceneDepth, Matrix4fc sceneProj, int lodDepth, Matrix4fc lodProj, int lodMode, int srcW, int srcH,
		Matrix4fc frameProjView, double cx, double cy, double cz, int changeBuffer) {
		boolean sameSize = texture != 0 && Math.max(1, (srcW + 1) / 2) == width && Math.max(1, (srcH + 1) / 2) == height;
		ensure(srcW, srcH);
		GL20.glUseProgram(init.id);
		boolean detect = changeBuffer != 0 && sameSize && valid;
		if (changeBuffer != 0) {
			try (MemoryStack st = MemoryStack.stackPush()) {
				// (no comparison possible: counts as changed)
				GL45.glClearNamedBufferData(changeBuffer, GL30.GL_R32UI, GL30.GL_RED_INTEGER, GL11.GL_UNSIGNED_INT, st.ints(detect ? 0 : 1));
			}
			GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 37, changeBuffer);
		}
		GL20.glUniform1i(init.uniform("uDetect"), detect ? 1 : 0);
		setMatrix(init.uniform("uInvSceneProj"), new Matrix4f(sceneProj).invert());
		if (lodMode != 0) {
			setMatrix(init.uniform("uInvLodProj"), new Matrix4f(lodProj).invert());
		}
		GL20.glUniform1i(init.uniform("uLodMode"), lodMode);
		GL20.glUniform2i(init.uniform("uSrcSize"), srcW, srcH);
		GL20.glUniform2i(init.uniform("uDstSize"), width, height);
		GL45.glBindTextureUnit(LodRenderer.U_ATLAS, sceneDepth);
		GL33.glBindSampler(LodRenderer.U_ATLAS, 0);
		GL45.glBindTextureUnit(LodRenderer.U_DEPTH, lodMode != 0 ? lodDepth : sceneDepth);
		GL33.glBindSampler(LodRenderer.U_DEPTH, 0);
		GL42.glBindImageTexture(0, texture, 0, false, 0, detect ? GL15Access.READ_WRITE : GL15Access.WRITE_ONLY, GL30.GL_R32F);
		GL43.glDispatchCompute((width + 7) / 8, (height + 7) / 8, 1);
		GL20.glUseProgram(down.id);
		int w = width, h = height;
		for (int l = 1; l < levels; l++) {
			int nw = Math.max(1, w / 2), nh = Math.max(1, h / 2);
			GL42.glMemoryBarrier(GL42.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT);
			GL42.glBindImageTexture(0, texture, l - 1, false, 0, GL15Access.READ_ONLY, GL30.GL_R32F);
			GL42.glBindImageTexture(1, texture, l, false, 0, GL15Access.WRITE_ONLY, GL30.GL_R32F);
			GL20.glUniform2i(down.uniform("uSrcSize"), w, h);
			GL20.glUniform2i(down.uniform("uDstSize"), nw, nh);
			GL43.glDispatchCompute((nw + 7) / 8, (nh + 7) / 8, 1);
			w = nw;
			h = nh;
		}
		GL42.glMemoryBarrier(GL42.GL_TEXTURE_FETCH_BARRIER_BIT | GL42.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT);
		GL42.glBindImageTexture(0, 0, 0, false, 0, GL15Access.READ_ONLY, GL30.GL_R32F);
		GL42.glBindImageTexture(1, 0, 0, false, 0, GL15Access.READ_ONLY, GL30.GL_R32F);
		GL45.glBindTextureUnit(LodRenderer.U_ATLAS, 0);
		GL45.glBindTextureUnit(LodRenderer.U_DEPTH, 0);
		projView.set(frameProjView);
		camX = cx;
		camY = cy;
		camZ = cz;
		valid = true;
	}

	private static void setMatrix(int loc, Matrix4fc m) {
		try (MemoryStack st = MemoryStack.stackPush()) {
			GL20.glUniformMatrix4fv(loc, false, m.get(st.mallocFloat(16)));
		}
	}

	/** GL15 access enums (READ_ONLY / WRITE_ONLY) */
	private static final class GL15Access {
		static final int READ_ONLY = org.lwjgl.opengl.GL15.GL_READ_ONLY;
		static final int WRITE_ONLY = org.lwjgl.opengl.GL15.GL_WRITE_ONLY;
		static final int READ_WRITE = org.lwjgl.opengl.GL15.GL_READ_WRITE;
	}
}
