package dev.extremehorizons.compat.iris;

import com.google.common.primitives.Ints;
import dev.extremehorizons.ExtremeHorizons;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.irisshaders.iris.gl.blending.BlendModeOverride;
import net.irisshaders.iris.gl.blending.BufferBlendOverride;
import net.irisshaders.iris.gl.program.ProgramImages;
import net.irisshaders.iris.gl.program.ProgramSamplers;
import net.irisshaders.iris.gl.program.ProgramUniforms;
import net.irisshaders.iris.gl.shader.GlShader;
import net.irisshaders.iris.gl.shader.ShaderType;
import net.irisshaders.iris.gl.state.FogMode;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.pipeline.transform.PatchShaderType;
import net.irisshaders.iris.pipeline.transform.TransformPatcher;
import net.irisshaders.iris.shaderpack.programs.ProgramSource;
import net.irisshaders.iris.uniforms.CommonUniforms;
import net.irisshaders.iris.uniforms.builtin.BuiltinReplacementUniforms;
import net.irisshaders.iris.uniforms.custom.CustomUniforms;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.opengl.GL20;
import org.lwjgl.system.MemoryStack;

/**
 * A shaderpack's dh_terrain / dh_water program, built the way Iris builds it for Distant Horizons, except that the
 * vertex inputs DH would stream (vPosition, iris_color, irisExtra) are computed from Extreme Horizons' compact quads
 * by a small prologue pulled from texture buffers. The pack's own lighting, fog and materials then apply to LODs.
 */
final class DhProgram {
	static final int UNIT_COVER = 23, UNIT_SCENE = 24, UNIT_ATLAS = 25, UNIT_QUADS = 26, UNIT_SECTIONS = 27, UNIT_RECTS = 28, UNIT_INFO = 29, UNIT_BIOMES = 30,
		UNIT_MASK = 31, UNIT_QLIST = 22, UNIT_TOP = 21;
	/** Iris' own reserved units plus ours, so the pack's samplers are never put on a unit the LOD path binds */
	private static final java.util.Set<Integer> RESERVED_UNITS = java.util.Set.of(0, 1, 2, UNIT_COVER, UNIT_SCENE, UNIT_ATLAS, UNIT_QUADS, UNIT_SECTIONS,
		UNIT_RECTS, UNIT_INFO, UNIT_BIOMES, UNIT_MASK, UNIT_QLIST, UNIT_TOP);

	final int id;
	final String name;
	private final ProgramUniforms uniforms;
	private final ProgramSamplers samplers;
	private final ProgramImages images;
	private final CustomUniforms customUniforms;
	private final BlendModeOverride blend;
	private final BufferBlendOverride[] bufferBlends;
	private final int uModelView, uModelViewInv, uProjection, uProjectionInv, uNormal, uModelOffset, uMicro, uClip;
	private final int uYTop;
	private final int uCamBlock, uCamFrac, uMaskOrigin, uMaskSize, uSea, uViewZ, uSceneAB, uCoverWords, uCoverMinSY, uXFadeNow, uXFadeFrame, uDebug;
	/** R128 jitter probe: this program's slot in the probe buffer (0: none - no probe stage, or it would not build) */
	int probeSlot;
	private int uProbe = -1, uProbePos = -1;
	final boolean masked;
	/** no test against the real scene's depth (the shadow pass) */
	boolean noSceneTest;
	/** gl_Position is declared invariant: a depth-only twin of this program rasterizes to bit-identical depth */
	final boolean invariant;
	/** LOD faces carry the real block textures (the pack's vertex colour input is swapped for the sampled texel) */
	final boolean textured;

	private DhProgram(String name, int id, IrisRenderingPipeline pipeline, CustomUniforms custom, boolean translucent,
		BlendModeOverride blend, BufferBlendOverride[] bufferBlends, boolean masked, boolean invariant, boolean textured, boolean shadow) {
		this.name = name;
		this.textured = textured;
		this.id = id;
		this.blend = blend;
		this.bufferBlends = bufferBlends;
		this.masked = masked;
		this.invariant = invariant;
		GL20.glUseProgram(id);
		ProgramUniforms.Builder ub = ProgramUniforms.builder(name, id);
		ProgramSamplers.Builder sb = ProgramSamplers.builder(id, RESERVED_UNITS);
		CommonUniforms.addDynamicUniforms(ub, FogMode.PER_VERTEX);
		custom.assignTo(ub);
		BuiltinReplacementUniforms.addBuiltinReplacementUniforms(ub);
		ProgramImages.Builder ib = ProgramImages.builder(id);
		// the shadow pass: no shadow map samplers (it is the target), the buffers as they are before the shadow pass
		pipeline.addGbufferOrShadowSamplers(sb, ib, () -> shadow ? pipeline.getFlippedBeforeShadow()
			: translucent ? pipeline.getFlippedAfterTranslucent() : pipeline.getFlippedAfterPrepare(), shadow, false, true, false);
		custom.mapholderToPass(ub, this);
		this.uniforms = ub.buildUniforms();
		this.samplers = sb.build();
		this.images = ib.build();
		this.customUniforms = custom;
		uModelView = GL20.glGetUniformLocation(id, "iris_ModelViewMatrix");
		uModelViewInv = GL20.glGetUniformLocation(id, "iris_ModelViewMatrixInverse");
		uProjection = GL20.glGetUniformLocation(id, "iris_ProjectionMatrix");
		uProjectionInv = GL20.glGetUniformLocation(id, "iris_ProjectionMatrixInverse");
		uNormal = GL20.glGetUniformLocation(id, "iris_NormalMatrix");
		uModelOffset = GL20.glGetUniformLocation(id, "modelOffset");
		uMicro = GL20.glGetUniformLocation(id, "mircoOffset");
		uClip = GL20.glGetUniformLocation(id, "clipDistance");
		uCamBlock = GL20.glGetUniformLocation(id, "eh_camBlock");
		uCamFrac = GL20.glGetUniformLocation(id, "eh_camFrac");
		uMaskOrigin = GL20.glGetUniformLocation(id, "eh_maskOrigin");
		uMaskSize = GL20.glGetUniformLocation(id, "eh_maskSize");
		uSea = GL20.glGetUniformLocation(id, "eh_seaSurface");
		uYTop = GL20.glGetUniformLocation(id, "eh_yTop");
		uViewZ = GL20.glGetUniformLocation(id, "eh_viewZ");
		uSceneAB = GL20.glGetUniformLocation(id, "eh_sceneDepthAB");
		uCoverWords = GL20.glGetUniformLocation(id, "eh_coverWords");
		uCoverMinSY = GL20.glGetUniformLocation(id, "eh_coverMinSY");
		uXFadeNow = GL20.glGetUniformLocation(id, "eh_xfadeNow");
		uXFadeFrame = GL20.glGetUniformLocation(id, "eh_xfadeFrame");
		uDebug = GL20.glGetUniformLocation(id, "eh_debug");
		uProbe = GL20.glGetUniformLocation(id, "eh_probe");
		uProbePos = GL20.glGetUniformLocation(id, "eh_probePos");
		setSampler("eh_quads", UNIT_QUADS);
		setSampler("eh_qlist", UNIT_QLIST);
		setSampler("eh_sections", UNIT_SECTIONS);
		setSampler("eh_matRects", UNIT_RECTS);
		setSampler("eh_matInfo", UNIT_INFO);
		setSampler("eh_biomes", UNIT_BIOMES);
		setSampler("eh_mask", UNIT_MASK);
		setSampler("eh_cover", UNIT_COVER);
		setSampler("eh_top", UNIT_TOP);
		setSampler("eh_atlas", UNIT_ATLAS);
		setSampler("eh_sceneDepth", UNIT_SCENE);
	}

	private void setSampler(String n, int unit) {
		int loc = GL20.glGetUniformLocation(id, n);
		if (loc >= 0) {
			GL20.glUniform1i(loc, unit);
		}
	}

	/** null (with a log line) when the pack's program cannot take the vertex-pull prologue */
	static DhProgram create(String name, ProgramSource source, IrisRenderingPipeline pipeline, boolean translucent, StringBuilder dump) {
		DhProgram p = create(name, source, pipeline, translucent, dump, false, true);
		return p != null ? p : create(name, source, pipeline, translucent, dump, false, false);
	}

	/**
	 * The depth-only twin of a masked, invariant terrain program: the pack's own vertex stage (so depth matches the
	 * colour pass bit for bit, TAA jitter included) and a fragment stage that only applies the coverage mask. Drawn
	 * first, it lets the colour pass run with depth writes off: packs discard in their fragment stage, which with depth
	 * writes on forces late depth testing, so every hidden LOD surface paid for the pack's full lighting (measured 10x
	 * the fragment invocations of the same draws with our own shader).
	 */
	static DhProgram createDepthOnly(String name, ProgramSource source, IrisRenderingPipeline pipeline, StringBuilder dump) {
		return create(name, source, pipeline, false, dump, true, true, false);
	}

	/**
	 * Night 2: the depth pre-pass for the open sections (no real chunk in them, not fading: the mask test keeps every
	 * fragment there) - the same vertex stage, a fragment stage that does nothing. Without a discard in the program the
	 * driver tests depth before shading (early z); the masked depth program's discard made it test after, for every LOD
	 * fragment of the pre-pass (packs whose own discard rules out the open colour program: Solas)
	 */
	static DhProgram createDepthOnlyOpen(String name, ProgramSource source, IrisRenderingPipeline pipeline, StringBuilder dump) {
		return create(name, source, pipeline, false, dump, true, true, true);
	}

	/**
	 * The depth-only twin of the water program: the pack's water vertex stage and the water coverage mask (behind the
	 * real scene, under real chunks: discarded). Drawn first, the expensive water colour pass (Bliss: waves, cloud
	 * shadows, screen-space reflections) then runs with depth writes off, so water hidden behind LOD terrain fails the
	 * early depth test instead of being shaded in full and thrown away after.
	 */
	static DhProgram createWaterDepthOnly(String name, ProgramSource source, IrisRenderingPipeline pipeline, StringBuilder dump) {
		return create(name, source, pipeline, true, dump, true, true, false);
	}

	/**
	 * Plants (grass, flowers, vines...: LodRenderer.PLANT_REGION) with the pack's terrain program: textured and masked,
	 * cut out where the sprite is see-through. Null when the pack's program cannot take the real block textures.
	 */
	static DhProgram createPlant(String name, ProgramSource source, IrisRenderingPipeline pipeline, StringBuilder dump) {
		return create(name, source, pipeline, false, dump, false, false, false, true);
	}

	/**
	 * Plants in two passes: this one writes the depth of their cut-out sprites (cheap, the discard is here), then
	 * {@link #createPlantColor} lights them with the pack's program at exactly that depth (GL_EQUAL) and without any
	 * discard - so the early depth test works and only the plant pixels that are seen pay for the pack's lighting (one
	 * pass with the discard ran it for every plant pixel, hidden ones included: 0.8 ms with Bliss)
	 */
	static DhProgram createPlantDepth(String name, ProgramSource source, IrisRenderingPipeline pipeline, StringBuilder dump) {
		return create(name, source, pipeline, false, dump, true, true, false, true);
	}

	static DhProgram createPlantColor(String name, ProgramSource source, IrisRenderingPipeline pipeline, StringBuilder dump) {
		return create(name, source, pipeline, false, dump, false, true, true, true);
	}

	/**
	 * The terrain program without the coverage mask, for sections no real chunk overlaps: when the pack's fragment
	 * stage has no discard of its own, this program never discards, so it can write depth and still keep early depth
	 * testing - those sections (nearly all of them) need no depth pre-pass, their geometry is drawn once instead of
	 * twice. Null when the pack discards (then everything keeps the pre-pass).
	 */
	static DhProgram createOpen(String name, ProgramSource source, IrisRenderingPipeline pipeline, boolean invariant, StringBuilder dump) {
		return create(name, source, pipeline, false, dump, false, invariant, true);
	}

	private static DhProgram create(String name, ProgramSource source, IrisRenderingPipeline pipeline, boolean translucent, StringBuilder dump,
		boolean depthOnly, boolean invariant) {
		return create(name, source, pipeline, translucent, dump, depthOnly, invariant, false);
	}

	private static int count(String s, String what) {
		int n = 0;
		for (int i = s.indexOf(what); i >= 0; i = s.indexOf(what, i + what.length())) {
			n++;
		}
		return n;
	}

	private static DhProgram create(String name, ProgramSource source, IrisRenderingPipeline pipeline, boolean translucent, StringBuilder dump,
		boolean depthOnly, boolean invariant, boolean open) {
		return create(name, source, pipeline, translucent, dump, depthOnly, invariant, open, false);
	}

	/**
	 * The pack's dh_shadow program for LODs (IrisDhPath.renderShadow): masked like the terrain (no shadows of LODs
	 * where real chunks are, those cast their own), the pack's "no LOD shadows inside the render distance" cut gone
	 */
	static DhProgram createShadow(String name, ProgramSource source, IrisRenderingPipeline pipeline, StringBuilder dump) {
		DhProgram p = create(name, source, pipeline, false, dump, false, false, false, false, true);
		if (p != null) {
			p.noSceneTest = true; // drawn from the sun: the camera's scene depth means nothing there
		}
		return p;
	}

	private static DhProgram create(String name, ProgramSource source, IrisRenderingPipeline pipeline, boolean translucent, StringBuilder dump,
		boolean depthOnly, boolean invariant, boolean open, boolean plant) {
		return create(name, source, pipeline, translucent, dump, depthOnly, invariant, open, plant, false);
	}

	private static DhProgram create(String name, ProgramSource source, IrisRenderingPipeline pipeline, boolean translucent, StringBuilder dump,
		boolean depthOnly, boolean invariant, boolean open, boolean plant, boolean shadow) {
		Map<PatchShaderType, String> t = TransformPatcher.patchDHTerrain(name,
			source.getVertexSource().orElseThrow(), source.getTessControlSource().orElse(null), source.getTessEvalSource().orElse(null),
			source.getGeometrySource().orElse(null), source.getFragmentSource().orElseThrow(), pipeline.getTextureMap());
		String vs = dhTextureApi(t.get(PatchShaderType.VERTEX));
		String fs = dhTextureApi(t.get(PatchShaderType.FRAGMENT));
		boolean extraStages = t.get(PatchShaderType.GEOMETRY) != null || t.get(PatchShaderType.TESS_CONTROL) != null || t.get(PatchShaderType.TESS_EVAL) != null;
		// real block textures on opaque LODs: needs the varying that carries the vertex colour to the fragment stage
		String colorVar = !translucent && !depthOnly && !extraStages ? colorVarying(vs, fs) : null;
		if (!translucent && !depthOnly && colorVar == null) {
			ExtremeHorizons.LOG.info("shaderpack program {}: vertex colour varying not found, LODs use average colours", name);
		}
		if (plant && (extraStages || colorVar == null && !depthOnly)) {
			return null;
		}
		// the plants' depth pass cuts them out by their sprite: it needs where on the block and which sprite
		String pvs = patchVertex(vs, !extraStages, invariant, colorVar != null || plant && depthOnly, plant);
		if (pvs == null && invariant) {
			return null;
		}
		if (pvs == null) {
			ExtremeHorizons.LOG.warn("shaderpack program {}: unexpected DH vertex layout, LODs use the overlay path", name);
			if (dump != null) {
				dump.append("=== ").append(name).append(" (unpatchable) vertex\n").append(vs).append('\n');
			}
			return null;
		}
		boolean masked = !extraStages;
		boolean colorPure = colorVar != null && colorCopiedOnly(vs, colorVar);
		String pfs = plant && depthOnly ? "" : masked ? patchFragment(fs, colorVar, translucent, open, plant, colorPure) : fs;
		if (plant && pfs == null) {
			return null;
		}
		if (open && !(depthOnly && !plant) && (pfs == null || count(pfs, "discard") > count(MASK, "discard"))) {
			return null; // the pack discards itself: no early depth test with depth writes anyway
		}
		if (pfs == null) {
			if (depthOnly || invariant) {
				return null;
			}
			masked = false;
			colorVar = null;
			pfs = fs;
			pvs = patchVertex(vs, false, false, false);
		}
		if (depthOnly) {
			if (!masked) {
				return null;
			}
			pfs = plant ? plantDepthFragment(fs) : open ? openDepthFragment(fs) : depthOnlyFragment(fs, translucent);
			if (pfs == null) {
				return null;
			}
			int base = explicitOutBase(pvs);
			if (base >= 0) {
				pvs = locateVaryings(pvs, base);
				pfs = locateVaryings(pfs, base);
			}
		}
		pfs = pfs.replace("EH_SHADOW_KEEP", shadow ? "false" : "true");
		// R128: the opaque terrain programs also report where the pack puts three known points (its TAA jitter)
		// (the open depth program: no probe of its own - its vertex stage is the masked depth program's, probed as slot 2)
		int slot = !translucent && !plant && !shadow && !extraStages && !(depthOnly && open) ? (depthOnly ? 2 : open ? 3 : 1) : 0;
		String probed = slot > 0 ? addProbe(pvs, slot) : null;
		int probedId = probed != null ? link(name, probed, pfs, t, true) : 0;
		if (dump != null) {
			dump.append("=== ").append(name).append(" vertex\n").append(probedId != 0 ? probed : pvs).append("\n=== ").append(name).append(" fragment\n").append(pfs).append('\n');
		}
		if (probedId != 0) {
			DhProgram dp = finish(name, probedId, source, pipeline, translucent, depthOnly, invariant, masked, colorVar != null, shadow);
			dp.probeSlot = slot;
			return dp;
		}
		int id = link(name, pvs, pfs, t, false);
		if (id == 0) {
			return null;
		}
		return finish(name, id, source, pipeline, translucent, depthOnly, invariant, masked, colorVar != null, shadow);
	}

	/** compiles and links one program (0: failed; quiet = a probe variant, the plain one is tried next) */
	private static int link(String name, String pvs, String pfs, Map<PatchShaderType, String> t, boolean quiet) {
		int id = GL20.glCreateProgram();
		GL20.glBindAttribLocation(id, 0, "eh_slot");
		List<GlShader> shaders = new ArrayList<>();
		try {
			shaders.add(new GlShader(ShaderType.VERTEX, name + ".vsh", pvs));
			if (t.get(PatchShaderType.TESS_CONTROL) != null) {
				shaders.add(new GlShader(ShaderType.TESSELATION_CONTROL, name + ".tcs", t.get(PatchShaderType.TESS_CONTROL)));
			}
			if (t.get(PatchShaderType.TESS_EVAL) != null) {
				shaders.add(new GlShader(ShaderType.TESSELATION_EVAL, name + ".tes", t.get(PatchShaderType.TESS_EVAL)));
			}
			if (t.get(PatchShaderType.GEOMETRY) != null) {
				shaders.add(new GlShader(ShaderType.GEOMETRY, name + ".gsh", t.get(PatchShaderType.GEOMETRY)));
			}
			shaders.add(new GlShader(ShaderType.FRAGMENT, name + ".fsh", pfs));
			for (GlShader s : shaders) {
				GL20.glAttachShader(id, s.getHandle());
			}
			GL20.glLinkProgram(id);
			if (GL20.glGetProgrami(id, GL20.GL_LINK_STATUS) == 0) {
				if (quiet) {
					ExtremeHorizons.LOG.info("shaderpack program {}: no jitter probe ({})", name, GL20.glGetProgramInfoLog(id).trim());
				} else {
					ExtremeHorizons.LOG.warn("shaderpack program {} failed to link with the LOD prologue: {}", name, GL20.glGetProgramInfoLog(id));
				}
				GL20.glDeleteProgram(id);
				return 0;
			}
		} catch (RuntimeException e) {
			if (quiet) {
				ExtremeHorizons.LOG.info("shaderpack program {}: no jitter probe ({})", name, e.getMessage());
			} else {
				ExtremeHorizons.LOG.warn("shaderpack program {} failed to compile with the LOD prologue", name, e);
			}
			GL20.glDeleteProgram(id);
			return 0;
		} finally {
			for (GlShader s : shaders) {
				s.destroy();
			}
		}
		return id;
	}

	private static DhProgram finish(String name, int id, ProgramSource source, IrisRenderingPipeline pipeline, boolean translucent,
		boolean depthOnly, boolean invariant, boolean masked, boolean colored, boolean shadow) {
		List<BufferBlendOverride> bb = new ArrayList<>();
		source.getDirectives().getBufferBlendOverrides().forEach(info -> {
			int index = Ints.indexOf(source.getDirectives().getDrawBuffers(), info.index());
			if (index > -1) {
				bb.add(new BufferBlendOverride(index, info.blendMode()));
			}
		});
		if (depthOnly) {
			return new DhProgram(name, id, pipeline, pipeline.getCustomUniforms(), false, null, new BufferBlendOverride[0], true, true, false, false);
		}
		return new DhProgram(name, id, pipeline, pipeline.getCustomUniforms(), translucent,
			source.getDirectives().getBlendModeOverride().orElse(null), bb.toArray(BufferBlendOverride[]::new), masked, invariant, colored, shadow);
	}

	/**
	 * R128: the pack's vertex main renamed and wrapped: in probe mode (eh_probe = slot) the position it computed -
	 * after its own jitter - goes to the probe buffer (binding 36, four vec4 a slot). Null if the source has no single
	 * plain main
	 */
	static String addProbe(String vs, int slot) {
		Matcher m = MAIN.matcher(vs);
		if (!m.find()) {
			return null;
		}
		String s = vs.substring(0, m.start()) + "void eh_packMain() {" + vs.substring(m.end());
		if (MAIN.matcher(s).find()) {
			return null;
		}
		Matcher v = PROBE_VERSION.matcher(s);
		if (!v.find()) {
			return null;
		}
		int version = Integer.parseInt(v.group(1));
		String ext = version >= 430 ? "" : "#extension GL_ARB_shader_storage_buffer_object : require\n";
		s = s.substring(0, v.end()) + ext + s.substring(v.end());
		return s + "\nlayout(std430, binding = 36) buffer EhProbeOut { vec4 eh_probeOut[]; };\n"
			+ "void main() {\n\teh_packMain();\n\tif (eh_probe != 0) {\n\t\teh_probeOut[" + slot + " * 4 + min(gl_VertexID, 2)] = gl_Position;\n\t}\n}\n";
	}

	private static final Pattern PROBE_VERSION = Pattern.compile("#version\\s+(\\d+)[^\\n]*\\n");

	/** R128: bound program: its jitter probe drawn (three points, nothing rasterized) */
	void probe(float[] pos9) {
		if (probeSlot == 0 || uProbe < 0 || uProbePos < 0) {
			return;
		}
		GL20.glUniform1i(uProbe, probeSlot);
		GL20.glUniform3fv(uProbePos, pos9);
		org.lwjgl.opengl.GL11.glEnable(org.lwjgl.opengl.GL30.GL_RASTERIZER_DISCARD);
		org.lwjgl.opengl.GL11.glDrawArrays(org.lwjgl.opengl.GL11.GL_POINTS, 0, 3);
		org.lwjgl.opengl.GL11.glDisable(org.lwjgl.opengl.GL30.GL_RASTERIZER_DISCARD);
		GL20.glUniform1i(uProbe, 0);
	}

	// ---------------------------------------------------------------- source patching

	private static final Pattern IN_DECL = Pattern.compile("(?m)^[ \\t]*(?:layout\\s*\\([^)]*\\)\\s*)?in\\s+(uvec4|vec4)\\s+(vPosition|iris_color|irisExtra)\\s*;");
	private static final Pattern GET_POS = Pattern.compile("vec4\\s+getVertexPosition\\s*\\(\\s*\\)\\s*\\{\\s*return\\s+vec4\\s*\\(\\s*modelOffset\\s*\\+\\s*_vert_position\\s*,\\s*1\\.0[fF]?\\s*\\)\\s*;\\s*\\}");
	private static final Pattern MAIN = Pattern.compile("void\\s+main\\s*\\(\\s*(?:void)?\\s*\\)\\s*\\{");
	/** a redeclared output block "out gl_PerVertex { vec4 gl_Position; ... };" - group 1: its gl_Position member */
	private static final Pattern PER_VERTEX = Pattern.compile("out\\s+gl_PerVertex\\s*\\{[^}]*?(?<!invariant)\\s(vec4\\s+gl_Position\\s*;)");

	static final String PULL = """
		// ---- Extreme Horizons: vertex pulling from the LOD quad buffers ----
		uniform usamplerBuffer eh_quads;
		// R128: commands rewritten by the per-quad cull draw from this list (slot attribute = slot + 262144, LodRenderer.MAX_SLOTS)
		uniform usamplerBuffer eh_qlist;
		uint eh_sl;
		uniform isamplerBuffer eh_sections;
		uniform samplerBuffer eh_matRects;
		uniform usamplerBuffer eh_matInfo;
		uniform usamplerBuffer eh_biomes;
		uniform ivec3 eh_camBlock;
		uniform vec3 eh_camFrac;
		uniform float eh_seaSurface;
		uniform float eh_yTop;
		uniform int eh_debug;
		in uint eh_slot;
		vec3 eh_pos;
		// R128 jitter probe (IrisDhPath.probeJitter): three known positions through the pack's own vertex stage
		uniform int eh_probe;
		uniform vec3 eh_probePos[3];
		// corner (x, y) of each face's quad: 2 bits a corner, 8 a face. A constant table here, indexed differently by
		// every vertex of a warp, serializes on NVIDIA (and Iris' irisNormals[] the same: eh_normalOf)
		vec2 eh_corner(uint face, uint corner) {
			uint bits = (face < 4u ? 0x78B4E1B4u >> (face * 8u) : 0xB4E1u >> ((face - 4u) * 8u)) >> (corner * 2u);
			return vec2(float(bits & 1u), float((bits >> 1u) & 1u));
		}
		// Iris' irisNormals[n]: -y +y -z +z -x +x
		vec3 eh_normalOf(uint n) {
			float s = (n & 1u) != 0u ? 1.0 : -1.0;
			return n < 2u ? vec3(0.0, s, 0.0) : (n < 4u ? vec3(0.0, 0.0, s) : vec3(s, 0.0, 0.0));
		}
		vec3 eh_rgba8(uint c) { return vec3(float(c & 255u), float((c >> 8u) & 255u), float((c >> 16u) & 255u)) / 255.0; }
		vec3 eh_rgb24(uint c) { return vec3(float((c >> 16u) & 255u), float((c >> 8u) & 255u), float(c & 255u)) / 255.0; }
		vec3 eh_tint(uint mode, uvec4 b, uint fixedTint) {
			if (mode == 1u) return eh_rgb24(b.x);
			if (mode == 2u) return eh_rgb24(b.y);
			if (mode == 3u) return eh_rgb24(b.z);
			if (mode == 4u) return eh_rgb24(fixedTint);
			if (mode == 5u) return eh_rgb24(b.w);
			return vec3(1.0);
		}
		// the same tint as its rgb24 code (white for none: 255 / 255 is exactly 1)
		uint eh_tintCode(uint mode, uvec4 b, uint fixedTint) {
			if (mode == 1u) return b.x;
			if (mode == 2u) return b.y;
			if (mode == 3u) return b.z;
			if (mode == 4u) return fixedTint;
			if (mode == 5u) return b.w;
			return 0xFFFFFFu;
		}
		EH_PLANT_FN
		void eh_pull() {
			if (eh_probe != 0) {
				eh_sl = 0u;
				eh_pos = eh_probePos[min(gl_VertexID, 2)];
				return;
			}
			eh_sl = eh_slot;
			uint quadIndex;
			if (eh_sl >= 262144u) {
				eh_sl -= 262144u;
				quadIndex = texelFetch(eh_qlist, int(uint(gl_VertexID) >> 2u)).x;
			} else {
				quadIndex = uint(gl_VertexID) >> 2u;
			}
			uint corner = uint(gl_VertexID) & 3u;
			ivec4 o = texelFetch(eh_sections, int(eh_sl) * 3);
			uvec4 q = texelFetch(eh_quads, int(quadIndex));
			uint w0 = q.x;
			vec3 p0 = vec3(float(w0 & 31u), float((w0 >> 5u) & 31u), float((w0 >> 10u) & 31u));
			float du = float(((w0 >> 15u) & 31u) + 1u);
			float dv = float(((w0 >> 20u) & 31u) + 1u);
			uint face = (w0 >> 25u) & 7u;
			uint level = uint(o.w) & 15u;
			float scale = float(1u << level);
			EH_GEOM
		EH_MASK_OUT
			uint value = q.y;
			uint mat = value & 0xFFFFu;
			uint biome = (value >> 16u) & 255u;
			uint sky = (value >> 24u) & 15u;
			uint blockLight = value >> 28u;
			uvec4 info = texelFetch(eh_matInfo, int(mat) * EH_TEXELS + EH_TEXELS - 2);
		EH_MASK_ICE
			if (!eh_plant && biome == 255u && (info.x & (1u << 22u)) != 0u && (face == 3u || (face != 2u && eh_corner(face, corner).y > 0.5))) {
				// lava: the faces the mesher marked end at the fluid's surface, 1/9 block under the voxel's top (lod.vsh)
				local.y -= (1.0 / 9.0) / scale;
				eh_pos = vec3(o.xyz - eh_camBlock) - eh_camFrac + local * scale;
			}
			if (!eh_plant && (face < 2u || face == 4u || face == 5u) && (info.x & 2u) != 0u) {
				// water side faces: the top water voxel's end at its surface (w0's high nibble); water steps
				// (GreedyMesher.waterStep) start at the lower surface beside them (w1's high nibble: offset + 8)
				int topCode = int(w0 >> 28u);
				int lowCode = int(blockLight);
				blockLight = 0u;
				if (eh_corner(face, corner).y > 0.5) {
					if (topCode == 8) {
						local.y = (eh_seaSurface - float(o.y)) / scale;
					} else {
						local.y += float(topCode > 8 ? topCode - 16 : topCode) / 16.0;
					}
				} else if (lowCode != 0) {
					local.y = p0.y + 1.0 + float(lowCode - 8) / 16.0;
				}
				eh_pos = vec3(o.xyz - eh_camBlock) - eh_camFrac + local * scale;
			}
			if ((face < 2u || face == 4u || face == 5u) && (info.x & 2u) != 0u) {
				// sea water side faces end at the sea's surface, like the top face
				float bottomY = float(o.y) + p0.y * scale;
				if (bottomY < eh_seaSurface && float(o.y) + local.y * scale > eh_seaSurface) {
					local.y = (eh_seaSurface - float(o.y)) / scale;
					eh_pos = vec3(o.xyz - eh_camBlock) - eh_camFrac + local * scale;
				}
			}
			uvec4 avg = texelFetch(eh_matInfo, int(mat) * EH_TEXELS + EH_TEXELS - 1);
			// pillars lying along x / z: end texture on the faces along the axis, the side texture turned elsewhere
			uint axis = eh_plant ? 0u : (info.x >> 20u) & 3u;
			bool endFace = eh_plant ? eh_prect != 1u : (axis == 1u ? face < 2u : (axis == 2u ? face >= 4u : face == 3u || face == 2u));
			bool swapUV = (axis == 1u && !endFace) || (axis == 2u && face < 2u);
			uint col = endFace ? (face == 2u ? avg.z : avg.x) : avg.y;
			uint tintMode = (info.x >> (endFace ? (face == 2u ? 12u : 4u) : 8u)) & 15u;
			if (eh_plant) {
				// plants: the rect their plane shows (top, side, bottom, overlay), its average colour and tint
				col = eh_prect == 0u ? avg.x : (eh_prect == 1u ? avg.y : (eh_prect == 2u ? avg.z : avg.w));
				tintMode = (info.x >> (4u + 4u * eh_prect)) & 15u;
			}
			uvec4 b = texelFetch(eh_biomes, int(biome));
			vec3 tint = eh_tint(tintMode, b, info.y);
			bool side = !endFace && axis == 0u && !eh_plant;
			vec3 tint1 = eh_tint((info.x >> 16u) & 15u, b, info.y);
			vec3 base = eh_rgba8(col) * tint;
			if ((info.x & (1u << 30u)) != 0u) {
				// ice (R148): over dark water (0.15 x the biome's) by half its average alpha (see eh_texColor)
				base = mix(vec3(0.15) * eh_tint(3u, b, info.y), base, 0.5 + 0.5 * float(col >> 24u) / 255.0);
			}
			if (side && avg.w != 0u) {
				base = mix(base, eh_rgba8(avg.w) * tint1, float(avg.w >> 24u) / 255.0);
			}
			bool water = (info.x & 2u) != 0u;
			if ((eh_debug & 64) != 0 && water) {
				base = vec3(1.0, 0.0, 1.0); // harness: LOD water magenta (with 2: LOD water over real water stands out)
			}
			iris_color = vec4(base, water ? 0.7 : 1.0);
		EH_TEX_OUT
			uint bl = max(blockLight, info.z & 15u);
			if (info.z >= 16u) {
				bl = 15u; // emissive rendering (magma): full-bright, like vanilla
				sky = 15u;
			}
			vPosition = uvec4(0u, 0u, 0u, (bl << 4u) | sky);
			if ((eh_debug & 1) != 0) {
				vPosition.w = 0u; // harness: no light
			}
			// face 0..5 is -x +x -y +y -z +z, Iris' normal index -y +y -z +z -x +x
			// (R130: every water face is the pack's water, 12 - also over seagrass and kelp, water to the LODs but leaves
			// to dhMaterial: Bliss shaded those seas as foliage, no water fog, no reflection - the sea floor and its
			// seagrass in plain sight along every shallow shore)
			irisExtra = uvec4((eh_debug & 2) != 0 ? 2u : (water && !eh_plant ? 12u : info.w), eh_plant ? 1u : (face < 2u ? face + 4u : face - 2u), 0u, 0u);
		}
		// ---- end Extreme Horizons ----
		""";

	static final String GEOM_FACES = """
		vec2 c = eh_corner(face, corner);
		float pos = (face & 1u) == 1u ? 1.0 : 0.0;
		vec3 local;
		// w0's high nibble: water faces their surface code, opaque faces the edges a block stands along (ambient
		// occlusion, lod.vsh has the details)
		bool eh_waterQuad = (texelFetch(eh_matInfo, int(q.y & 0xFFFFu) * EH_TEXELS + EH_TEXELS - 2).x & 2u) != 0u;
		uint eh_aoBits = eh_waterQuad ? 0u : w0 >> 28u;
		vec2 eh_aoV = vec2(((eh_aoBits & 1u) != 0u && c.x < 0.5) || ((eh_aoBits & 2u) != 0u && c.x > 0.5) ? 1.0 : 0.0,
			((eh_aoBits & 4u) != 0u && c.y < 0.5) || ((eh_aoBits & 8u) != 0u && c.y > 0.5) ? 1.0 : 0.0);
		if (face < 2u) {
			local = vec3(p0.x + pos, p0.y + c.y * dv, p0.z + c.x * du);
		} else if (face < 4u) {
			local = vec3(p0.x + c.x * du, p0.y + pos, p0.z + c.y * dv);
			if (face == 3u && eh_waterQuad) {
				int off = int(w0 >> 28u);
				if (off == 8) {
					local.y = (eh_seaSurface - float(o.y)) / scale;
				} else {
					local.y += float(off > 8 ? off - 16 : off) / 16.0;
				}
			}
		} else {
			local = vec3(p0.x + c.x * du, p0.y + c.y * dv, p0.z + pos);
		}
		if (scale >= 128.0) { // R135: floating islands no taller than they are (finer voxels keep cities their height)
			local.y = min(local.y, (eh_yTop - float(o.y)) / scale);
		}
		eh_pos = vec3(o.xyz - eh_camBlock) - eh_camFrac + local * scale;
		// position on the face plane in blocks: the texture repeats once per block at every level
		vec2 eh_tc = face < 2u ? vec2(local.z, -local.y) : (face < 4u ? vec2(local.x, local.z) : vec2(local.x, -local.y));
		const bool eh_plant = false;
		const uint eh_prect = 0u;
		""";

	/**
	 * Plants (level 0, LodRenderer.PLANT_REGION): one quad per plane, laid out by plant.glsl - the same file lod.vsh
	 * includes, so both paths draw every plant alike (its header has the quad format). Crosses keep their vertical
	 * offset in the face bits: face is 6 for every plant from here on (coverage-mask flags, normals).
	 */
	static final String GEOM_PLANT = """
			const bool eh_plant = true;
			const vec2 eh_aoV = vec2(0.0);
			uvec4 eh_pinfo = texelFetch(eh_matInfo, int(q.y & 0xFFFFu) * EH_TEXELS + EH_TEXELS - 2);
			vec3 eh_l;
			vec2 eh_tc;
			uint eh_prect;
			eh_plantVertex(w0, corner, eh_pinfo.x, vec3(o.xyz - eh_camBlock) - eh_camFrac + p0, eh_l, eh_tc, eh_prect);
			vec3 local = p0 + eh_l;
			eh_pos = vec3(o.xyz - eh_camBlock) - eh_camFrac + local * scale;
			face = 6u;
		""";

	/** plant.glsl (the plant geometry shared with lod.vsh), read once */
	private static volatile String plantGlsl;

	static String plantGlsl() {
		String s = plantGlsl;
		if (s == null) {
			try (java.io.InputStream in = DhProgram.class.getResourceAsStream("/assets/extremehorizons/shaders/plant.glsl")) {
				if (in == null) {
					throw new IllegalStateException("missing shader plant.glsl");
				}
				s = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
			} catch (java.io.IOException e) {
				throw new IllegalStateException("cannot read plant.glsl", e);
			}
			plantGlsl = s;
		}
		return s;
	}

	/**
	 * vertex outputs of the textured variant: where on the block, and one flat uvec4 for which sprites and tints - x =
	 * material | rect << 16 | overlay << 19 | leaves << 20 | water << 21, y / z = the tints (rgb24), w = the average
	 * colour (rgba8).
	 * The fragment stage looks the rects up itself and works out the face's colour (eh_baseColor). These used to be
	 * seven flat vectors (21 floats a vertex), and with 3 million quads of a pixel or two each the colour pass spent a
	 * third of its time (1.6 ms at 1440p) moving them.
	 */
	static final String TEX_OUT_DECL = """
		out vec2 eh_uv;
		flat out uvec4 eh_tex;
		out vec2 eh_ao;
		""";

	static final String TEX_OUT = """
			eh_uv = (swapUV ? eh_tc.yx : eh_tc) * scale;
			eh_ao = eh_aoV;
			uint eh_rectSel = eh_plant ? eh_prect : (endFace ? (face == 2u && axis == 0u ? 2u : 0u) : 1u);
			bool eh_ice = (info.x & (1u << 30u)) != 0u;
			// (ice: its overlay slot - it has none - carries the biome's water colour)
			eh_tex = uvec4(mat | (eh_rectSel << 16u) | (side ? 1u << 19u : 0u) | ((info.x & 1u) != 0u ? 1u << 20u : 0u) | (water ? 1u << 21u : 0u)
				| (eh_ice ? 1u << 22u : 0u), eh_tintCode(tintMode, b, info.y), eh_tintCode(eh_ice ? 3u : (info.x >> 16u) & 15u, b, info.y), col);
		""";

	static String patchVertex(String vs, boolean withMaskVaryings, boolean invariant, boolean textured) {
		return patchVertex(vs, withMaskVaryings, invariant, textured, false);
	}

	static String patchVertex(String vs, boolean withMaskVaryings, boolean invariant, boolean textured, boolean plant) {
		Matcher m = IN_DECL.matcher(vs);
		StringBuilder out = new StringBuilder();
		int found = 0;
		while (m.find()) {
			m.appendReplacement(out, m.group(1) + " " + m.group(2) + ";");
			found++;
		}
		m.appendTail(out);
		if (found != 3) {
			return null;
		}
		String s = out.toString();
		Matcher g = GET_POS.matcher(s);
		if (!g.find()) {
			return null;
		}
		s = g.replaceFirst("vec4 getVertexPosition() { return vec4(eh_pos, 1.0); }");
		int vi = s.indexOf("void _vert_init()");
		if (vi < 0 || !s.contains("_vert_init();")) {
			return null;
		}
		String pull = PULL.replace("EH_PLANT_FN", plant ? plantGlsl() : "")
			.replace("EH_GEOM", plant ? GEOM_PLANT : GEOM_FACES)
			.replace("EH_MASK_OUT", withMaskVaryings ? "eh_rel = eh_pos; eh_flags = (uint(o.w) >> 8u & 255u) | (face << 8u);"
				+ " eh_xfade = uint(texelFetch(eh_sections, int(eh_sl) * 3 + 2).w);" : "")
			// (R149: ice faces never kept under real water - bit 11)
			.replace("EH_MASK_ICE", withMaskVaryings ? "eh_flags |= (info.x & (1u << 30u)) != 0u ? 1u << 11u : 0u;" : "")
			.replace("EH_TEX_OUT", textured ? TEX_OUT : "")
			.replace("EH_TEXELS", Integer.toString(dev.extremehorizons.render.MaterialTable.MATERIAL_TEXELS));
		if (debugFsVariant == 3 && !plant) {
			// harness (measurement only, not the picture): everything after the position - material, colour, tint, light,
			// texture outputs - replaced by constants: what the vertex stage's colour work costs
			int a = pull.indexOf("uint value = q.y;"), b = pull.indexOf("// ---- end Extreme Horizons");
			if (a > 0 && b > a) {
				pull = pull.substring(0, a) + "iris_color = vec4(0.5, 0.5, 0.5, 1.0); vPosition = uvec4(0u, 0u, 0u, 255u); irisExtra = uvec4(1u, face < 2u ? face + 4u : face - 2u, 0u, 0u);"
					+ (textured ? " eh_uv = vec2(0.0); eh_ao = vec2(0.0); eh_tex = uvec4(0u);" : "") + "\n}\n" + pull.substring(b);
			}
		}
		if (withMaskVaryings) {
			pull = "out vec3 eh_rel;\nflat out uint eh_flags;\nflat out uint eh_xfade;\n" + pull;
		}
		if (textured) {
			pull = TEX_OUT_DECL + pull;
		}
		if (invariant) {
			Matcher pv = PER_VERTEX.matcher(s);
			if (pv.find()) {
				// the pack redeclares the gl_PerVertex block (RenderPearl): the qualifier goes on its member - a separate
				// "invariant gl_Position;" before it conflicts with the redeclaration (no depth pre-pass at all)
				s = s.substring(0, pv.start(1)) + "invariant " + s.substring(pv.start(1));
				vi = s.indexOf("void _vert_init()");
			} else {
				// must come before any use of gl_Position
				if (s.substring(0, vi).contains("gl_Position")) {
					return null;
				}
				pull = "invariant gl_Position;\n" + pull;
			}
		}
		s = s.substring(0, vi) + pull + s.substring(vi);
		s = s.replaceFirst("_vert_init\\(\\);", "eh_pull(); _vert_init();");
		s = s.replace("_vert_normal = irisNormals[irisExtra.y];", "_vert_normal = eh_normalOf(irisExtra.y);");
		return s;
	}

	static final String MASK = """
		// ---- Extreme Horizons: drop LOD fragments where real chunks are drawn ----
		in vec3 eh_rel;
		flat in uint eh_flags;
		flat in uint eh_xfade;
		uniform uint eh_xfadeNow;
		uniform int eh_xfadeFrame;
		// level cross-fade (LodManager): the coarser node and the finer ones replacing it share the pixels by an
		// ordered dither, the finer taking more of them over 0.6 s. The dither moves every frame (eh_xfadeFrame): the
		// packs blend frames (TAA), so the two levels mix smoothly - a fixed 4x4 dot grid on the screen for the 0.6 s,
		// hundreds of nodes at a time while flying, was the far terrain's "pixel effect"
		bool eh_xfadeKeep() {
			uint mode = eh_xfade & 3u;
			if (mode == 0u) {
				return true;
			}
			float t = clamp(float((eh_xfadeNow - (eh_xfade >> 2u)) & 0x3FFFFFFFu) / 600.0, 0.0, 1.0);
			ivec2 p = (ivec2(gl_FragCoord.xy) + ivec2(eh_xfadeFrame & 3, (eh_xfadeFrame >> 2) & 3)) & 3;
			const float B[16] = float[](0.0, 8.0, 2.0, 10.0, 12.0, 4.0, 14.0, 6.0, 3.0, 11.0, 1.0, 9.0, 15.0, 7.0, 13.0, 5.0);
			float th = (B[p.y * 4 + p.x] + 0.5) / 16.0;
			return mode == 1u ? th < t : th >= t;
		}
		uniform usamplerBuffer eh_mask;
		uniform ivec3 eh_camBlock;
		uniform vec3 eh_camFrac;
		uniform ivec2 eh_maskOrigin;
		uniform int eh_maskSize;
		uniform float eh_seaSurface;
		uniform float eh_yTop;
		uniform sampler2D eh_sceneDepth;
		uniform vec4 eh_viewZ;
		uniform vec2 eh_sceneDepthAB;
		uniform usamplerBuffer eh_cover;
		uniform int eh_coverWords;
		uniform usamplerBuffer eh_top;
		uniform int eh_coverMinSY;
		// the real scene (terrain, entities so far) has something on this pixel: a real chunk is drawn in this direction
		// (sceneOnlyCuts). Never in the shadow pass (the camera's depth means nothing there).
		// S2: LOD water also when its own column is a drawn real chunk. Through water the real floor behind the surface
		// can lie past the pack's own real-terrain cut (Mellow: far - 16) while the real water surface is still drawn;
		// the depth said "nothing here", the pack's LOD water cut was skipped and the LOD water lay under the real water
		// from ~0.7 of the render distance on - a lighter band across every sea (both versions)
		bool eh_realAt(vec2 d);
		bool eh_sceneHere() {
			if (!EH_SHADOW_KEEP) {
				return false;
			}
			if (eh_sceneDepthAB.y != 0.0 && texelFetch(eh_sceneDepth, ivec2(gl_FragCoord.xy), 0).r < 1.0) {
				return true;
			}
			return EH_KEEP_UNDERWATER == 0 && eh_maskSize > 0 && eh_realAt(vec2(0.0));
		}
		// a side face on the edge of the real chunks: its block's column or the one it faces is a drawn real chunk
		// (R148: LOD ice there is only seen through the real ice). Any section: those beside the real chunks are not
		// flagged for the mask
		bool eh_realAt(vec2 d) {
			uint f = (eh_flags >> 8u) & 7u;
			vec2 nudge = vec2(f == 0u ? 0.01 : (f == 1u ? -0.01 : 0.0), f == 4u ? 0.01 : (f == 5u ? -0.01 : 0.0));
			ivec2 chunk = (eh_camBlock.xz >> 4) + ivec2(floor((vec2(eh_camBlock.xz & 15) + eh_camFrac.xz + eh_rel.xz + nudge + d) / 16.0)) - eh_maskOrigin;
			if (chunk.x < 0 || chunk.y < 0 || chunk.x >= eh_maskSize || chunk.y >= eh_maskSize) {
				return false;
			}
			return texelFetch(eh_mask, chunk.y * eh_maskSize + chunk.x).r != 0u;
		}
		bool eh_sideFacesReal() {
			uint f = (eh_flags >> 8u) & 7u;
			if (f == 2u || f == 3u || eh_maskSize <= 0) {
				return false;
			}
			vec2 n = f == 0u ? vec2(-0.5, 0.0) : (f == 1u ? vec2(0.5, 0.0) : (f == 4u ? vec2(0.0, -0.5) : vec2(0.0, 0.5)));
			return eh_realAt(vec2(0.0)) || eh_realAt(n);
		}
		void eh_maskTest() {
			if (!eh_xfadeKeep()) {
				discard;
			}
			// LOD water (drawn after entities and real terrain, depth-tested only against the LODs): hidden behind
			// what the real scene already has in front of it at this pixel - an entity, a block. Packs do this in
			// their DH water program, but some only inside an option (Bliss: overdraw prevention, switched off)
			if (EH_KEEP_UNDERWATER == 0) {
				float scene = texelFetch(eh_sceneDepth, ivec2(gl_FragCoord.xy), 0).r;
				if (scene < 1.0) {
					float vz = dot(eh_viewZ.xyz, eh_rel) + eh_viewZ.w;
					float lodDepth = eh_sceneDepthAB.x + eh_sceneDepthAB.y / min(vz, -1e-4);
					if (scene < lodDepth - 2e-6) {
						discard;
					}
				}
			}
			// (the shadow pass tests every section: its mask is the real chunks in the shadow map, IrisDhPath.renderShadow)
			if (((eh_flags & 2u) != 0u || !EH_SHADOW_KEEP) && eh_maskSize > 0) {
				// a side face on a chunk border counts as the block it belongs to (lod.fsh: ragged holes at the real chunks' edge)
				uint eh_mf = (eh_flags >> 8u) & 7u;
				vec2 inChunk = vec2(eh_camBlock.xz & 15) + eh_camFrac.xz + eh_rel.xz
					+ vec2(eh_mf == 0u ? 0.01 : (eh_mf == 1u ? -0.01 : 0.0), eh_mf == 4u ? 0.01 : (eh_mf == 5u ? -0.01 : 0.0));
				ivec2 chunk = (eh_camBlock.xz >> 4) + ivec2(floor(inChunk / 16.0)) - eh_maskOrigin;
				if (chunk.x >= 0 && chunk.y >= 0 && chunk.x < eh_maskSize && chunk.y < eh_maskSize) {
					int col = chunk.y * eh_maskSize + chunk.x;
					uint cover = texelFetch(eh_mask, col).r;
					if (EH_SHADOW_KEEP && cover != 0u && eh_coverWords > 0) {
						// only where the real renderer has this height (a cave section not built yet keeps its LOD)
						uint f = (eh_flags >> 8u) & 7u;
						float wy = float(eh_camBlock.y) + eh_camFrac.y + eh_rel.y + (f == 3u ? -0.01 : (f == 2u ? 0.01 : 0.0));
						int sy = int(floor(wy / 16.0)) - eh_coverMinSY;
						uint bit = 0u;
						if (sy >= 0 && sy < eh_coverWords * 32) {
							bit = (texelFetch(eh_cover, col * 8 + (sy >> 5)).r >> uint(sy & 31)) & 1u;
						}
						if (bit == 0u) {
							cover = 0u;
						}
					}
					// 251 / 254: a real chunk beyond the pack's fade radius - its LOD stays behind the real terrain for
					// the pack's fade, but nothing of the LOD may stand over the real ground or trees of its block column:
					// a predicted crown where the world has air floated there until the node was rebuilt (R147)
					if (EH_SHADOW_KEEP && (cover == 251u || cover == 254u)) {
						vec2 eh_ab = vec2(eh_camBlock.xz) + eh_camFrac.xz + eh_rel.xz
							+ vec2(eh_mf == 0u ? 0.01 : (eh_mf == 1u ? -0.01 : 0.0), eh_mf == 4u ? 0.01 : (eh_mf == 5u ? -0.01 : 0.0));
						ivec2 eh_b = ivec2(floor(eh_ab));
						int eh_slot = ((eh_b.y >> 4) & (eh_maskSize - 1)) * eh_maskSize + ((eh_b.x >> 4) & (eh_maskSize - 1));
						uint eh_t = texelFetch(eh_top, eh_slot * 256 + (eh_b.y & 15) * 16 + (eh_b.x & 15)).r;
						if (eh_t != 0u) {
							uint eh_f2 = (eh_flags >> 8u) & 7u;
							float eh_wy = float(eh_camBlock.y) + eh_camFrac.y + eh_rel.y + (eh_f2 == 3u ? -0.01 : (eh_f2 == 2u ? 0.01 : 0.0));
							if (eh_wy > float(int(eh_t) + eh_coverMinSY * 16) + 0.05) {
								discard;
							}
						}
						if (cover == 251u) {
							cover = 0u;
						}
					}
					// 254: a real column with water beyond the pack's fade radius - its LOD terrain stays behind the
					// real terrain, only the LOD water goes (real water is drawn there: two surfaces stacked)
					if (cover == 254u && EH_KEEP_UNDERWATER != 0) {
						cover = 0u;
					}
					// 253: a real chunk with water - the LOD keeps its floor under the water until Sodium has built the
					// real one (EH_KEEP_UNDERWATER is 0 in the water program)
					// (not into the shadow map: the coarse LOD floor kept under the real water cast its shadows onto the
					// real floor - long dark streaks across the lake bed)
					bool keep = EH_KEEP_UNDERWATER != 0 && EH_SHADOW_KEEP && cover == 253u && (eh_flags & (1u << 11u)) == 0u && float(eh_camBlock.y) + eh_camFrac.y + eh_rel.y < floor(eh_seaSurface) + 0.02;
					if (keep && eh_sceneDepthAB.y != 0.0) {
						// only over a hole in the real floor: where the real scene has a surface on this pixel's ray
						// less than 8 blocks under the LOD fragment, the real floor is there, and the LOD floor (drawn
						// after it, a coarser one often a block higher) showed through the real water - dark streaks,
						// flat patches, a shade step where the LOD levels change
						float scene = texelFetch(eh_sceneDepth, ivec2(gl_FragCoord.xy), 0).r;
						if (scene < 1.0) {
							float vz = min(dot(eh_viewZ.xyz, eh_rel) + eh_viewZ.w, -1e-4);
							float sceneVz = eh_sceneDepthAB.y / (scene - eh_sceneDepthAB.x);
							if (eh_rel.y * (1.0 - sceneVz / vz) < 8.0) {
								keep = false;
							}
						}
					}
					if (cover != 0u && !keep) {
						discard;
					}
				}
			}
		}
		""";

	/** the fragment side of TEX_OUT_DECL: the packed sprite / tint word and its rect lookups */
	static final String TEX_IN = """
		in vec2 eh_uv;
		flat in uvec4 eh_tex;
		in vec2 eh_ao;
		uniform sampler2D eh_atlas;
		uniform samplerBuffer eh_matRects;
		vec3 eh_fRgba8(uint c) { return vec3(float(c & 255u), float((c >> 8u) & 255u), float((c >> 16u) & 255u)) / 255.0; }
		vec3 eh_fRgb24(uint c) { return vec3(float((c >> 16u) & 255u), float((c >> 8u) & 255u), float(c & 255u)) / 255.0; }
		// rect 0 top, 1 side, 2 bottom, 3 overlay (MaterialTable)
		vec4 eh_rectOf(uint sel) { return texelFetch(eh_matRects, int(eh_tex.x & 0xFFFFu) * EH_TEXELS + int(sel)); }
		""";

	static final String TEX = """
		// ---- Extreme Horizons: the real block texture on LOD faces ----
		EH_TEX_IN
		bool eh_sideFacesReal(); // (MASK, added before main)
		uniform usamplerBuffer eh_matInfo;
		uniform int eh_debug;
		vec2 eh_clampUv(vec2 u) { return clamp(vec2(u.x, u.y > 1.0 ? fract(u.y) : u.y), 0.001, 0.999); }
		// the face's colour as the vertex stage made it (iris_color): average colour times tint, grass sides with
		// their overlay's average mixed in
		vec3 eh_baseColor() {
			vec3 base = eh_fRgba8(eh_tex.w) * eh_fRgb24(eh_tex.y);
			if ((eh_tex.x & (1u << 22u)) != 0u) {
				base = mix(vec3(0.15) * eh_fRgb24(eh_tex.z), base, 0.5 + 0.5 * float(eh_tex.w >> 24u) / 255.0); // ice (R148)
			}
			if ((eh_tex.x & (1u << 19u)) != 0u) {
				uint ov = texelFetch(eh_matInfo, int(eh_tex.x & 0xFFFFu) * EH_TEXELS + EH_TEXELS - 1).w;
				if (ov != 0u) {
					base = mix(base, eh_fRgba8(ov) * eh_fRgb24(eh_tex.z), float(ov >> 24u) / 255.0);
				}
			}
			return base;
		}
		vec3 eh_texColor() {
			if ((eh_debug & 16) != 0) {
				return eh_baseColor(); // harness: no texture (what sampling it costs)
			}
			if ((eh_debug & 32) != 0) {
				return vec3(1.0, 0.0, 1.0); // harness: LOD pixels magenta (which part of a picture is LOD)
			}
			// once per block whatever the voxel size: LODs merge blocks, they never blur them; mip level from the
			// per-block footprint, like vanilla terrain
			vec2 dx = dFdx(eh_uv), dy = dFdy(eh_uv);
			vec4 rect = eh_rectOf((eh_tex.x >> 16u) & 7u);
			vec2 span = rect.zw - rect.xy;
			vec4 t = textureGrad(eh_atlas, rect.xy + EH_WRAP(eh_uv) * span, dx * span, dy * span);
			if (t.a < 0.5) {
				// LOD voxels are opaque whole blocks: see-through parts of a sprite get its average colour (the atlas
				// holds garbage there: streaks on sculk sensors and shriekers); leaves a bit darker, the leaves behind
				// a hole are in shadow
				t.rgb = eh_fRgba8(eh_tex.w) * ((eh_tex.x & (1u << 20u)) != 0u ? 0.6 : 1.0);
			}
			vec3 c = t.rgb * eh_fRgb24(eh_tex.y);
			if ((eh_tex.x & (1u << 22u)) != 0u) {
				// ice (R148): over dark water (0.15 x the biome's), half as see-through as the texture says: packs give the
				// real (translucent) ice the sky's reflection, the LOD's terrain pass does not. Bliss, frozen ocean: real
				// ice 173/200/230 on average; LOD by the texture's alpha 157/187/219, opaque 189/212/237
				c = mix(vec3(0.15) * eh_fRgb24(eh_tex.z), c, 0.5 + 0.5 * t.a);
				// a side face next to a real chunk: only seen through its translucent ice - the dark water under it
				if (eh_sideFacesReal()) {
					c = vec3(0.15) * eh_fRgb24(eh_tex.z);
				}
			}
			if ((eh_tex.x & (1u << 19u)) != 0u) {
				vec4 orect = eh_rectOf(3u);
				if (orect.z > orect.x) {
					vec2 os = orect.zw - orect.xy;
					vec4 ov = textureGrad(eh_atlas, orect.xy + fract(eh_uv) * os, dx * os, dy * os);
					c = mix(c, ov.rgb * eh_fRgb24(eh_tex.z), ov.a);
				}
			}
			// ambient occlusion: 0.8 along an edge a block stands on, 0.4 in the corner of two (vanilla's smooth lighting)
			return c * (1.0 - 0.2 * eh_ao.x - 0.2 * eh_ao.y - 0.2 * eh_ao.x * eh_ao.y);
		}
		// plants: the sprite's alpha, tested at 0.5 like vanilla and Sodium (the atlas' mips keep each sprite's alpha-test
		// coverage, MipmapGenerator scales alpha to it)
		float eh_texAlpha() {
			vec2 dx = dFdx(eh_uv), dy = dFdy(eh_uv);
			vec4 rect = eh_rectOf((eh_tex.x >> 16u) & 7u);
			vec2 span = rect.zw - rect.xy;
			return textureGrad(eh_atlas, rect.xy + EH_WRAP(eh_uv) * span, dx * span, dy * span).a;
		}
		""";

	private static String texIn() {
		return TEX_IN.replace("EH_TEXELS", Integer.toString(dev.extremehorizons.render.MaterialTable.MATERIAL_TEXELS));
	}

	private static final Pattern COLOR_ASSIGN = Pattern.compile("(?<![\\w.])(\\w+)\\s*=\\s*_vert_color(\\.rgb)?\\s*;");

	/**
	 * the varying the pack copies the vertex colour into (glColor = gl_Color), if the fragment stage declares it as a vec4
	 * input - or its rgb into a vec3 one (iterationT: color = gl_Color.rgb)
	 */
	static String colorVarying(String vs, String fs) {
		Matcher m = COLOR_ASSIGN.matcher(vs);
		String found = null;
		boolean rgb = false;
		while (m.find()) {
			String n = m.group(1);
			if (n.startsWith("_vert") || n.startsWith("iris_")) {
				continue;
			}
			if (found != null && (!found.equals(n) || rgb != (m.group(2) != null))) {
				return null;
			}
			found = n;
			rgb = m.group(2) != null;
		}
		if (found == null || !inDecl(found, rgb ? "vec3" : "vec4").matcher(fs).find()) {
			return null;
		}
		return found;
	}

	/** the colour varying's type in the fragment stage (vec4, or vec3 for a copy of the rgb) */
	static String colorType(String fs, String name) {
		return inDecl(name, "vec3").matcher(fs).find() ? "vec3" : "vec4";
	}

	/**
	 * the pack's vertex stage only declares the colour varying and copies the vertex colour into it: then it holds
	 * exactly iris_color, which the fragment stage can work out itself from eh_tex (and the varying goes)
	 */
	static boolean colorCopiedOnly(String vs, String name) {
		Matcher m = Pattern.compile("(?<![\\w.])" + Pattern.quote(name) + "(?!\\w)").matcher(vs);
		int n = 0;
		while (m.find()) {
			n++;
		}
		return n == 2 && Pattern.compile("(?m)^[ \\t]*(?:(?:flat|smooth|noperspective|centroid)\\s+)*out\\s+vec[34]\\s+" + Pattern.quote(name) + "\\s*;")
			.matcher(vs).find();
	}

	private static Pattern inDecl(String name) {
		return inDecl(name, "vec[34]");
	}

	private static Pattern inDecl(String name, String type) {
		return Pattern.compile("(?m)^[ \\t]*(?:(?:flat|smooth|noperspective|centroid)\\s+)*in\\s+" + type + "\\s+" + Pattern.quote(name) + "\\s*;[^\\n]*\\n");
	}

	/** Complementary's stand-in for block textures on DH terrain (3D value noise); the real texture replaces it */
	private static final Pattern FAKE_TEXTURE = Pattern.compile("(?m)^[ \\t]*\\w+\\.rgb\\s*\\*=\\s*pow\\s*\\(\\s*noiseTexture\\b[^;]*;");
	/**
	 * Other packs' stand-ins: per 1/16 block a random brightness from a sin() hash of the world position. Far from
	 * the world's origin (x -6000, y -700) the hash's float precision breaks down into diagonal stripes across the
	 * LOD faces; with the real texture drawn it is only noise on top of it. Bliss / Chocapic: applyNoise(colour, ...)
	 * returns the colour; iterationT: DH_noise() leaves it; Solas: the albedoNoise add goes.
	 */
	private static final Pattern FAKE_TEXTURE_FN = Pattern.compile("vec4\\s+applyNoise\\s*\\(\\s*(?:in\\s+)?vec4\\s+(\\w+)[^)]*\\)\\s*\\{");
	/** (S4: Bloop's applyNoise_full(inout vec3 colour, ...) too) */
	private static final Pattern FAKE_TEXTURE_VOID = Pattern.compile("void\\s+(?:DH_noise|applyNoise_full)\\s*\\([^)]*\\)\\s*\\{");
	private static final Pattern FAKE_TEXTURE_ADD = Pattern.compile("(?m)^[ \\t]*\\w+\\.rgb\\s*=\\s*clamp\\s*\\(\\s*\\w+\\.rgb\\s*\\+\\s*albedoNoise\\b[^;]*;");

	/**
	 * S1: the same stand-in by name in other packs - a colour in, the colour times a random shade out. Mellow:
	 * vec3 dh_noise(vec3 PlayerPos, vec3 Color), 8 cells a block (DH_NOISE_SIZE 8): 64 random light / dark specks on
	 * every LOD block face over the real texture, the dots all over far mountains. Any function of that kind of name
	 * that returns the type of one of its colour parameters gives that parameter back unchanged
	 */
	private static final Pattern FAKE_TEXTURE_NAMED = Pattern.compile(
		"\\b(vec3|vec4)\\s+((?i:dh_?noise|dh_?noise_?texture|apply_?dh_?noise|dh_?albedo_?noise|fake_?texture))\\s*\\(([^)]*)\\)\\s*\\{");
	private static final Pattern PARAM = Pattern.compile("(?:\\b(?:in|const)\\s+)*\\b(vec3|vec4|float|vec2|int|bool|mat3)\\s+(\\w+)\\s*$");

	/**
	 * S4: Distant Horizons 3's LOD texture functions. Packs made for it (Noble: DH_TEXTURES) call dh_hasTexture() and
	 * dh_sampleTexture(), which DH puts into its programs - not there, the pack's LOD program did not compile and Noble
	 * had no LODs at all (overlay path). Here the vertex colour the pack reads already is the textured colour (the
	 * colour varying's copy, patchFragment): "no extra texture", so the pack keeps it as it is
	 */
	private static final Pattern DH_TEXTURE_CALL = Pattern.compile("\\bdh_(?:hasTexture|sampleTexture)\\s*\\(");
	private static final Pattern DH_TEXTURE_DEF = Pattern.compile("\\b(?:bool|vec4)\\s+dh_(?:hasTexture|sampleTexture)\\s*\\(");
	private static final Pattern VERSION_OR_EXTENSION = Pattern.compile("(?m)^[ \\t]*#(?:version|extension)[^\\n]*\\n");

	static String dhTextureApi(String s) {
		if (s == null || !DH_TEXTURE_CALL.matcher(s).find() || DH_TEXTURE_DEF.matcher(s).find()) {
			return s;
		}
		// after the #version and the last #extension (nothing but the preprocessor may come before those)
		Matcher v = VERSION_OR_EXTENSION.matcher(s);
		int at = 0;
		while (v.find()) {
			at = v.end();
		}
		return s.substring(0, at) + "bool dh_hasTexture() { return false; }\nvec4 dh_sampleTexture() { return vec4(0.5, 0.5, 0.5, 0.0); }\n"
			+ s.substring(at);
	}

	static String stripFakeTexture(String s) {
		s = FAKE_TEXTURE.matcher(s).replaceAll("");
		s = FAKE_TEXTURE_FN.matcher(s).replaceAll("$0 return vec4($1.rgb, 1.0);");
		s = FAKE_TEXTURE_VOID.matcher(s).replaceAll("$0 return;");
		s = FAKE_TEXTURE_ADD.matcher(s).replaceAll("");
		Matcher m = FAKE_TEXTURE_NAMED.matcher(s);
		StringBuilder out = new StringBuilder();
		int last = 0;
		while (m.find()) {
			String type = m.group(1), colour = null, sameType = null;
			for (String p : m.group(3).split(",")) {
				Matcher pm = PARAM.matcher(p.trim());
				if (pm.find() && pm.group(1).equals(type)) {
					sameType = pm.group(2);
					if (pm.group(2).toLowerCase(java.util.Locale.ROOT).matches(".*(col|albedo).*")) {
						colour = pm.group(2);
					}
				}
			}
			String keep = colour != null ? colour : sameType;
			out.append(s, last, m.end());
			if (keep != null) {
				out.append(" return ").append(keep).append(';');
			}
			last = m.end();
		}
		return out.append(s, last, s.length()).toString();
	}

	/**
	 * Chocapic-derived packs (Bliss, ...) drop every DH fragment closer than the vanilla render distance ("overdraw
	 * prevention": real chunks are assumed to be there). These LODs also stand in for chunks that have not loaded yet
	 * (flying, after a teleport) and hide themselves where real chunks are drawn (the coverage mask), so the cut only
	 * made holes - which the depth pre-pass still marked as LOD, and the pack's TAA filled with old frames: the
	 * smearing while flying.
	 */
	/** set when a pack's near-LOD cut was found and disabled (logged with the programs) */
	public static volatile boolean overdrawCutRemoved;
	/**
	 * R122: the pack has no LOD shadow program, so no LOD is ever in its shadow map - and inside its shadow distance
	 * its LOD programs light by that map alone: LOD trees stood flat and bright from the edge of the real chunks to
	 * the shadow distance, shaded (from sky light, the pack's far fallback) beyond. With the fragment program's
	 * shadowDistance constant made tiny every LOD fragment is "past the shadow distance": the far look everywhere
	 */
	public static volatile boolean noLodShadowMap;
	public static volatile boolean shadowDistanceCut;
	private static final Pattern SHADOW_DISTANCE_DECL = Pattern.compile("const\\s+float\\s+shadowDistance\\s*=\\s*[0-9.]+f?\\s*;");
	private static final int[] FADE_ORDER = {0, 10, 2, 8, 5, 15, 7, 13, 1, 11, 3, 9, 4, 14, 6, 12};
	/** harness: 1 = LOD faces without light, 2 = every LOD material "stone" to the pack, 4 / 8 / 16 colour pass A/Bs, 32 = LOD magenta */
	public static volatile int debugBits;
	/**
	 * harness A/B (next shaderpack load), opaque terrain programs only: 1 = no texture, at compile time (its varyings
	 * go), 2 = the fragment stage returns at once (no varyings, nothing computed)
	 */
	static volatile int debugFsVariant;
	/** harness A/B: leave the pack's near LOD water fade in (takes effect on the next shaderpack load) */
	public static volatile boolean debugKeepWaterFade;
	/** harness A/B: LOD water not tested against the real scene's depth */
	public static volatile boolean debugNoSceneTest;

	/**
	 * Other packs' near-LOD cuts, from the vanilla render distance ("far"): Complementary / Fantasy fade LOD terrain and
	 * water in from 40-60% of it (colour.a *= smoothstep(far * .., far * .., ..)), iterationT drops LOD terrain closer
	 * than 70% of it, Solas everything closer than "far" (minus a dithered block). All assume real chunks are there; flying
	 * faster than chunks load they are not, and the cut left holes - over which the depth pre-pass still marked LOD, so
	 * the pack's TAA smeared old frames into them. The cut now applies only where the real scene has something on the
	 * pixel (eh_sceneHere: its depth so far below 1): where real chunks are drawn the pack hands over as it was made to.
	 * Only inside main (where the mask functions are declared).
	 */
	static int nearCutsKept;

	private static final Pattern FAR_WORD = Pattern.compile("(?<![\\w.])far(?!\\w)");
	private static final Pattern FAR_LOCAL = Pattern.compile("float\\s+(\\w+)\\s*=([^;]*);");
	private static final Pattern FAR_FADE = Pattern.compile("(?<![\\w.])\\w+\\.a\\s*\\*=\\s*smoothstep\\s*\\([^;]*;");
	private static final Pattern IF_OPEN = Pattern.compile("(?<![\\w.])if\\s*\\(");
	private static final Pattern BOOL_FN = Pattern.compile("(?m)^\\s*bool\\s+(\\w+)\\s*\\([^)]*\\)\\s*\\{");
	private static final Pattern DISCARD_BODY = Pattern.compile("\\s*(?:discard\\s*;|\\{\\s*discard\\s*;\\s*\\})");

	static String sceneOnlyCuts(String fs) {
		Matcher mm = MAIN.matcher(fs);
		if (!mm.find()) {
			return fs;
		}
		int from = mm.end();
		String body = fs.substring(from);
		// the pack's own bool functions (declared before main) that test against "far"
		java.util.Set<String> farFns = new java.util.HashSet<>();
		Matcher fd = BOOL_FN.matcher(fs).region(0, mm.start());
		while (fd.find()) {
			int depth = 1, i = fd.end();
			for (; i < mm.start() && depth > 0; i++) {
				char c = fs.charAt(i);
				depth += c == '{' ? 1 : c == '}' ? -1 : 0;
			}
			if (FAR_WORD.matcher(fs).region(fd.end(), i).find()) {
				farFns.add(fd.group(1));
			}
		}
		// locals worked out from "far" (Solas: minDist = (dither - 1.0) * 16.0 + far)
		java.util.Set<String> farLocals = new java.util.HashSet<>();
		Matcher fl = FAR_LOCAL.matcher(body);
		while (fl.find()) {
			if (FAR_WORD.matcher(fl.group(2)).find()) {
				farLocals.add(fl.group(1));
			}
		}
		StringBuilder out = new StringBuilder();
		int last = 0;
		Matcher ff = FAR_FADE.matcher(body);
		while (ff.find()) {
			if (FAR_WORD.matcher(ff.group()).find()) {
				out.append(body, last, ff.start()).append("if (eh_sceneHere()) { ").append(ff.group()).append(" }");
				last = ff.end();
				nearCutsKept++;
			}
		}
		out.append(body.substring(last));
		body = out.toString();
		out.setLength(0);
		last = 0;
		Matcher io = IF_OPEN.matcher(body);
		int searchFrom = 0;
		while (io.find(searchFrom)) {
			int open = io.end() - 1, depth = 0, close = -1;
			for (int i = open; i < body.length(); i++) {
				char c = body.charAt(i);
				if (c == '(') {
					depth++;
				} else if (c == ')' && --depth == 0) {
					close = i;
					break;
				}
			}
			if (close < 0) {
				break;
			}
			searchFrom = close + 1;
			String cond = body.substring(open + 1, close);
			// (Mellow: "if (!transition_to_dh(PlayerPos, true, Dither)) discard;" - the test against far sits in a
			// function of the pack's; unrecognised, every LOD inside the render distance was cut: a black disc around a
			// camera that outflew its chunks, R122)
			boolean viaFn = false;
			for (String fn : farFns) {
				viaFn |= Pattern.compile("(?<![\\w.])" + Pattern.quote(fn) + "\\s*\\(").matcher(cond).find();
			}
			if ((!cond.contains("<") && !viaFn) || !DISCARD_BODY.matcher(body).region(close + 1, body.length()).lookingAt()) {
				continue;
			}
			boolean far = viaFn || FAR_WORD.matcher(cond).find();
			for (String l : farLocals) {
				far |= Pattern.compile("(?<![\\w.])" + Pattern.quote(l) + "(?!\\w)").matcher(cond).find();
			}
			if (!far) {
				continue;
			}
			out.append(body, last, open + 1).append('(').append(cond).append(") && eh_sceneHere()");
			last = close;
			nearCutsKept++;
		}
		out.append(body.substring(last));
		return fs.substring(0, from) + out;
	}

	private static final Pattern OVERDRAW_CULL = Pattern.compile("if\\s*\\(\\s*overdrawCull\\s*<\\s*1(?:\\.0*)?f?\\s*\\)");
	private static final Pattern OVERDRAW_CUT = Pattern.compile("if\\s*\\(([^{};]*maxOverdrawDistance[^{};]*)\\)\\s*\\{");
	/**
	 * The same packs' LOD water: a fade value from the distance and maxOverdrawDistance, and the water made fully
	 * transparent wherever it is above 0 - inside the render distance (minus 4 chunks). Flying faster than chunks
	 * load, that left a circle with no water at all around the player, the LOD sea floor showing through.
	 */
	private static final Pattern OVERDRAW_FADE_DECL = Pattern.compile("float\\s+(\\w+)\\s*=[^;]*maxOverdrawDistance[^;]*;");

	static String patchFragment(String fs, String colorVar, boolean translucent) {
		return patchFragment(fs, colorVar, translucent, false, false, false);
	}

	static String patchFragment(String fs, String colorVar, boolean translucent, boolean open) {
		return patchFragment(fs, colorVar, translucent, open, false, false);
	}

	static String patchFragment(String fs, String colorVar, boolean translucent, boolean open, boolean plant) {
		return patchFragment(fs, colorVar, translucent, open, plant, false);
	}

	/**
	 * @param open no coverage mask test (the mask function stays, unused)
	 * @param plant plants: the sprite once per quad, cut out where it is see-through
	 * @param colorPure the colour varying is a plain copy of the vertex colour (colorCopiedOnly): worked out here instead
	 */
	static String patchFragment(String fs, String colorVar, boolean translucent, boolean open, boolean plant, boolean colorPure) {
		Matcher od = OVERDRAW_CUT.matcher(fs);
		if (od.find()) {
			fs = od.replaceAll("if (false) {");
			overdrawCutRemoved = true;
		}
		if (noLodShadowMap) {
			Matcher sd = SHADOW_DISTANCE_DECL.matcher(fs);
			if (sd.find()) {
				fs = sd.replaceFirst("const float shadowDistance = 0.5;");
				shadowDistanceCut = true;
			}
		}
		// the same cut in their dh_shadow ("overdrawCull" from the distance and the vanilla far plane): LODs then cast
		// no shadow anywhere real chunks could be, also where they are not loaded yet - the coverage mask decides
		Matcher oc = OVERDRAW_CULL.matcher(fs);
		if (oc.find()) {
			fs = oc.replaceAll("if (false)");
			overdrawCutRemoved = true;
		}
		Matcher fd = OVERDRAW_FADE_DECL.matcher(fs);
		while (!debugKeepWaterFade && fd.find()) {
			// "... || fade > 0.0" (either side of the ||): the distance half of the condition goes, the rest stays
			String v = Pattern.quote(fd.group(1));
			String gt0 = v + "\\s*>\\s*0(?:\\.0*)?f?";
			String cut = fs.replaceAll("\\|\\|\\s*" + gt0 + "(?![\\w.])", "").replaceAll("(?<![\\w.])" + gt0 + "\\s*\\|\\|", "");
			if (!cut.equals(fs)) {
				fs = cut;
				overdrawCutRemoved = true;
				fd = OVERDRAW_FADE_DECL.matcher(fs);
			}
		}
		fs = sceneOnlyCuts(fs);
		String prologue = open ? " " : " eh_maskTest(); ";
		if (colorVar != null) {
			// the pack reads the vertex colour from an input it cannot write: every later use reads a copy instead,
			// set to the textured colour (as a ratio, so whatever the pack's vertex stage did to the colour is kept)
			Matcher d = inDecl(colorVar).matcher(fs);
			if (!d.find()) {
				return null;
			}
			boolean rgb = colorType(fs, colorVar).equals("vec3");
			String after = fs.substring(d.end()).replaceAll("(?<![\\w.])" + Pattern.quote(colorVar) + "(?!\\w)", "eh_col");
			after = stripFakeTexture(after);
			String tex = TEX.replace("EH_TEX_IN", texIn()).replace("EH_WRAP", plant ? "eh_clampUv" : "fract")
				.replace("EH_TEXELS", Integer.toString(dev.extremehorizons.render.MaterialTable.MATERIAL_TEXELS));
			if (debugFsVariant == 1 && !plant && !translucent) {
				tex = tex.replace("vec3 eh_texColor() {", "vec3 eh_texColor() { return eh_baseColor();");
			}
			fs = stripFakeTexture(fs.substring(0, d.end())) + (rgb ? "vec3" : "vec4") + " eh_col;\n" + tex + after;
			// textures first: derivatives need the whole 2x2 pixel quad, before the mask may discard some of it
			prologue = (colorPure
				// the same numbers without the varying (4 floats less a vertex; it held exactly iris_color)
				? (rgb ? " vec3 eh_b = eh_baseColor(); eh_col = eh_b * (eh_texColor() / max(eh_b, vec3(1.0 / 255.0)));"
					: " vec3 eh_b = eh_baseColor(); eh_col = vec4(eh_b * (eh_texColor() / max(eh_b, vec3(1.0 / 255.0))), (eh_tex.x & (1u << 21u)) != 0u ? 0.7 : 1.0);")
				: " eh_col = " + colorVar + "; eh_col" + (rgb ? "" : ".rgb") + " *= eh_texColor() / max(eh_baseColor(), vec3(1.0 / 255.0));") + prologue;
			if (plant) {
				prologue = " float eh_alpha = eh_texAlpha();" + prologue.replace(" eh_maskTest();", " if (eh_alpha < 0.5) discard; eh_maskTest();");
			}
		} else if (plant) {
			return null; // no texture, no cut-out: plants are left out
		}
		if (debugFsVariant == 2 && !plant && !translucent) {
			prologue = " return;" + prologue;
		}
		Matcher m = MAIN.matcher(fs);
		if (!m.find()) {
			return null;
		}
		int start = m.start();
		return fs.substring(0, start) + MASK.replace("EH_KEEP_UNDERWATER", translucent ? "0" : "1") + fs.substring(start, m.end()) + prologue + fs.substring(m.end());
	}

	private static final Pattern VERSION = Pattern.compile("^\\s*#version[^\\n]*\\n");

	/** plants' depth pass: the pack's #version, the sprite's cut-out, the coverage mask */
	static String plantDepthFragment(String fs) {
		Matcher v = VERSION.matcher(fs);
		if (!v.find()) {
			return null;
		}
		return v.group() + MASK.replace("EH_KEEP_UNDERWATER", "1") + texIn() + """
			float eh_texAlpha() {
				vec2 dx = dFdx(eh_uv), dy = dFdy(eh_uv);
				vec4 rect = eh_rectOf((eh_tex.x >> 16u) & 7u);
				vec2 span = rect.zw - rect.xy;
				return textureGrad(eh_atlas, rect.xy + clamp(vec2(eh_uv.x, eh_uv.y > 1.0 ? fract(eh_uv.y) : eh_uv.y), 0.001, 0.999) * span, dx * span, dy * span).a;
			}
			void main() { if (eh_texAlpha() < 0.5) discard; eh_maskTest(); }
			""";
	}

	private static final Pattern EXPLICIT_LOCATION = Pattern.compile("layout\\s*\\(\\s*location\\s*=\\s*(\\d+)");
	private static final String[] EH_VARYINGS = {"eh_rel", "eh_flags", "eh_xfade", "eh_uv", "eh_tex", "eh_ao"};

	/**
	 * Depth-only twins of packs whose vertex outputs have explicit locations (RenderPearl: an interface block at
	 * location 0): our fragment stage reads none of them, and NVIDIA put our own unlocated eh_* outputs on the same
	 * locations - "multiple bindings to output semantic ATTR0", no depth pre-pass. Our varyings then get locations of
	 * their own past the pack's (-1: the pack locates nothing, or there is no room)
	 */
	static int explicitOutBase(String vs) {
		Matcher m = EXPLICIT_LOCATION.matcher(vs);
		int max = -1;
		while (m.find()) {
			max = Math.max(max, Integer.parseInt(m.group(1)));
		}
		int base = max + 4; // room for an array or matrix at the pack's last location
		return max < 0 || base + EH_VARYINGS.length > 31 ? -1 : base;
	}

	static String locateVaryings(String s, int base) {
		for (int i = 0; i < EH_VARYINGS.length; i++) {
			s = s.replaceAll("(?m)^([ \\t]*)((?:flat\\s+)?(?:in|out)\\s+\\w+\\s+" + EH_VARYINGS[i] + "\\s*;)", "$1layout(location = " + (base + i) + ") $2");
		}
		return s;
	}

	/** the depth pre-pass fragment stage: the pack's #version, the coverage mask, nothing else */
	static String depthOnlyFragment(String fs, boolean translucent) {
		Matcher v = VERSION.matcher(fs);
		if (!v.find()) {
			return null;
		}
		return v.group() + MASK.replace("EH_KEEP_UNDERWATER", translucent ? "0" : "1") + "void main() { eh_maskTest(); }\n";
	}

	/** createDepthOnlyOpen's fragment stage: nothing to do (depth only, every fragment kept) */
	static String openDepthFragment(String fs) {
		Matcher v = VERSION.matcher(fs);
		if (!v.find()) {
			return null;
		}
		return v.group() + "void main() { }\n";
	}

	// ---------------------------------------------------------------- drawing

	void bind(Matrix4fc projection, Matrix4fc modelView, float near, int camBX, int camBY, int camBZ, float fx, float fy, float fz,
		int maskOriginX, int maskOriginZ, int maskSize) {
		GL20.glUseProgram(id);
		if (blend != null) {
			blend.apply();
		}
		for (BufferBlendOverride o : bufferBlends) {
			o.apply();
		}
		setMatrix(uModelView, modelView);
		setMatrix(uModelViewInv, new Matrix4f(modelView).invert());
		setMatrix(uProjection, projection);
		setMatrix(uProjectionInv, new Matrix4f(projection).invert());
		if (uNormal >= 0) {
			Matrix3f n = new Matrix4f(modelView).invert().transpose3x3(new Matrix3f());
			try (MemoryStack st = MemoryStack.stackPush()) {
				GL20.glUniformMatrix3fv(uNormal, false, n.get(st.mallocFloat(9)));
			}
		}
		if (uModelOffset >= 0) {
			GL20.glUniform3f(uModelOffset, 0, 0, 0);
		}
		if (uMicro >= 0) {
			GL20.glUniform1f(uMicro, 0.01f);
		}
		if (uClip >= 0) {
			GL20.glUniform1f(uClip, near);
		}
		GL20.glUniform3i(uCamBlock, camBX, camBY, camBZ);
		GL20.glUniform3f(uCamFrac, fx, fy, fz);
		if (uYTop >= 0) {
			GL20.glUniform1f(uYTop, dev.extremehorizons.render.LodRenderer.yTop());
		}
		if (uSea >= 0) {
			GL20.glUniform1f(uSea, dev.extremehorizons.render.LodRenderer.seaSurface());
		}
		if (uViewZ >= 0 || uSceneAB >= 0) {
			// the real scene's depth of a LOD fragment: view z from the camera-relative position (gbuffer modelview),
			// then the gbuffer projection to window depth - depth = a + b / viewZ (GL or zero-to-one clip depth)
			Matrix4fc mv = net.irisshaders.iris.uniforms.CapturedRenderingState.INSTANCE.getGbufferModelView();
			Matrix4fc pr = net.irisshaders.iris.uniforms.CapturedRenderingState.INSTANCE.getGbufferProjection();
			GL20.glUniform4f(uViewZ, mv.m02(), mv.m12(), mv.m22(), mv.m32());
			float p22 = pr.m22(), p32 = pr.m32();
			boolean zeroToOne = -p22 - p32 / -0.05f > -0.5f; // the near plane (0.05) lands on 0, not -1
			if (debugNoSceneTest || noSceneTest) {
				GL20.glUniform2f(uSceneAB, -10f, 0f); // never behind the scene (b = 0: no underwater keep test either)
			} else if (zeroToOne) {
				GL20.glUniform2f(uSceneAB, -p22, -p32);
			} else {
				GL20.glUniform2f(uSceneAB, 0.5f - 0.5f * p22, -0.5f * p32);
			}
		}
		if (uMaskOrigin >= 0) {
			GL20.glUniform2i(uMaskOrigin, maskOriginX, maskOriginZ);
			GL20.glUniform1i(uMaskSize, maskSize);
		}
		if (uDebug >= 0) {
			GL20.glUniform1i(uDebug, debugBits);
		}
		if (uXFadeNow >= 0) {
			org.lwjgl.opengl.GL30.glUniform1ui(uXFadeNow, dev.extremehorizons.render.LodRenderer.xfadeNow());
		}
		if (uXFadeFrame >= 0) {
			// 16 offsets in an order that spreads each step over the 4x4 cell
			int f = (int) (dev.extremehorizons.core.FramePacer.frame() & 15);
			GL20.glUniform1i(uXFadeFrame, dev.extremehorizons.core.EhConfig.get().shaderFadeTemporal ? FADE_ORDER[f] : 0);
		}
		if (uCoverWords >= 0) {
			GL20.glUniform1i(uCoverWords, dev.extremehorizons.render.VanillaCoverage.coverWords);
			GL20.glUniform1i(uCoverMinSY, dev.extremehorizons.render.VanillaCoverage.coverMinSY);
		}
		samplers.update();
		uniforms.update();
		customUniforms.push(this);
		images.update();
	}

	void unbind() {
		GL20.glUseProgram(0);
		ProgramUniforms.clearActiveUniforms();
		ProgramSamplers.clearActiveSamplers();
		BlendModeOverride.restore();
	}

	void free() {
		GL20.glDeleteProgram(id);
	}

	private static void setMatrix(int loc, Matrix4fc m) {
		if (loc < 0) {
			return;
		}
		try (MemoryStack st = MemoryStack.stackPush()) {
			FloatBuffer b = st.mallocFloat(16);
			m.get(b);
			GL20.glUniformMatrix4fv(loc, false, b);
		}
	}
}
