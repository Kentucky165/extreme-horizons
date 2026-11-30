#version 460 core
// LOD faces: block texture repeated per block (mipmapped to the sprite's average colour when a block is smaller
// than a pixel), biome tint, vanilla lightmap (same day/night/gamma as the chunks next to it), vanilla face
// shading and vanilla fog maths with the LOD distances.

struct Material {
	vec4 top;       // sprite rect u0 v0 u1 v1
	vec4 side;
	vec4 bottom;
	vec4 overlay;   // second layer over the side faces (grass block's tinted fringe); zero = none
	uvec4 info;     // x = flags (bit0 leaves, bit1 water, bit2 plant without shade) | tint top << 4 | tint side << 8 | tint bottom << 12 | tint overlay << 16 (plants: geometry bits, plant.glsl); y = fixed tint rgb; z = emission; w = DH material
	uvec4 avg;      // average colours (RGBA8) of top, side, bottom, overlay
};

layout(std430, binding = 25) readonly buffer EhMaterials { Material materials[]; };
layout(std430, binding = 26) readonly buffer EhBiomes { uvec4 biomes[]; }; // grass, foliage, water, dry foliage

layout(binding = 12) uniform sampler2D uAtlas;
layout(binding = 13) uniform sampler2D uLightmap;
layout(binding = 14) uniform usamplerBuffer uMask; // 128 x 128 chunk columns
// per column uCoverWords ints: bit (section y - uCoverMinSY) = that real 16-block section stands in for the LOD (drawn
// this frame, or air above the column's top); uCoverWords 0 = none (the column decides)
layout(binding = 11) uniform usamplerBuffer uCover;
uniform int uCoverWords;
uniform int uCoverMinSY;

uniform vec4 uFogColor;
uniform vec4 uFog;          // environmental start, end, render-distance start, end
uniform int uTextures;
uniform int uDebugLevels;
uniform float uAlphaWater;
uniform float uSeaSurface;
uniform ivec3 uCamBlock;
uniform vec3 uCamFrac;
uniform ivec2 uMaskOrigin;  // chunk coords of mask texel (0, 0)
uniform int uMaskSize;

in vec2 vTex;
in float vSphere;
in float vCyl;
in vec3 vWorldXZ;
flat in uvec4 vData;
flat in uint vXFade;
in vec2 vAo;
uniform uint uXFadeNow;   // ms & 0x3FFFFFFF

// level cross-fade: a coarser node and the finer ones replacing it share the pixels by a 4x4 ordered dither, the
// finer ones taking more of them over the fade (instead of trees and detail popping in all at once)
bool xfadeKeep(uint f) {
	uint mode = f & 3u;
	if (mode == 0u) {
		return true;
	}
	float t = clamp(float((uXFadeNow - (f >> 2u)) & 0x3FFFFFFFu) / 600.0, 0.0, 1.0);
	ivec2 p = ivec2(gl_FragCoord.xy) & 3;
	const float B[16] = float[](0.0, 8.0, 2.0, 10.0, 12.0, 4.0, 14.0, 6.0, 3.0, 11.0, 1.0, 9.0, 15.0, 7.0, 13.0, 5.0);
	float th = (B[p.y * 4 + p.x] + 0.5) / 16.0;
	return mode == 1u ? th < t : th >= t;
}

out vec4 fragColor;

// the dimension's face shading (-X +X -Y +Y -Z +Z), the level's CardinalLighting: 0.6 0.6 0.5 1.0 0.8 0.8, in the
// nether 0.9 up and down. Fixed to the overworld's, the nether's LOD floors and lava were 11% brighter than the real
// ones beside them and its ceilings nearly half as bright (R89)
uniform float uShade[6];

vec3 rgb(uint c) {
	return vec3(float((c >> 16) & 255u), float((c >> 8) & 255u), float(c & 255u)) / 255.0;
}

vec3 rgba8(uint c) {
	return vec3(float(c & 255u), float((c >> 8) & 255u), float((c >> 16) & 255u)) / 255.0;
}

vec3 tintOf(uint mode, uint biome, uint fixedTint) {
	if (mode == 1u) return rgb(biomes[biome].x);
	if (mode == 2u) return rgb(biomes[biome].y);
	if (mode == 3u) return rgb(biomes[biome].z);
	if (mode == 4u) return rgb(fixedTint);
	if (mode == 5u) return rgb(biomes[biome].w); // leaf litter: the biome's dry foliage
	return vec3(1.0);
}

float linearFog(float d, float start, float end) {
	if (d <= start) return 0.0;
	if (d >= end) return 1.0;
	return (d - start) / (end - start);
}

// the coverage mask at this fragment, the lookup moved by xz blocks: 0 = no real chunk, 255 = real chunk drawn, 253 =
// real chunk with water drawn (its floor may still be unbuilt: the LOD keeps what is under the water), 1..252 = real
// chunk fading in (hand-over). coverAtAny: in every program, sections that do not overlap a real chunk too (drawn
// without MASKED: their faces on its edge, R148)
uint coverAtAny(vec2 xz) {
	// a side face on a chunk border counts as the block it belongs to (0 -X, 1 +X, 4 -Z, 5 +Z: the block lies on the
	// other side of the face). Looked up at the face itself, the wall where the LOD ground stands higher than the
	// real chunk next to it fell on either side pixel by pixel: ragged holes along the edge of the real chunks,
	// the sky - in the End the black void - showing through (R89)
	uint mf = vData.y & 7u;
	vec2 inChunk = vec2(uCamBlock.xz & 15) + uCamFrac.xz + vWorldXZ.xz + xz
		+ vec2(mf == 0u ? 0.01 : (mf == 1u ? -0.01 : 0.0), mf == 4u ? 0.01 : (mf == 5u ? -0.01 : 0.0));
	ivec2 chunk = (uCamBlock.xz >> 4) + ivec2(floor(inChunk / 16.0)) - uMaskOrigin;
	if (chunk.x < 0 || chunk.y < 0 || chunk.x >= uMaskSize || chunk.y >= uMaskSize) {
		return 0u;
	}
	int col = chunk.y * uMaskSize + chunk.x;
	uint cover = texelFetch(uMask, col).r;
	if (cover != 0u && uCoverWords > 0) {
		// only where the real renderer has this height: a cave section it has not built yet (flying fast) or
		// culls keeps its LOD (one flag per column left holes there, the world seen from below). Faces on a
		// section boundary count as the block they belong to
		float wy = float(uCamBlock.y) + uCamFrac.y + vWorldXZ.y + (mf == 3u ? -0.01 : (mf == 2u ? 0.01 : 0.0));
		int sy = int(floor(wy / 16.0)) - uCoverMinSY;
		uint bit = 0u;
		if (sy >= 0 && sy < uCoverWords * 32) {
			bit = (texelFetch(uCover, col * 8 + (sy >> 5)).r >> uint(sy & 31)) & 1u;
		}
		if (bit == 0u) {
			cover = 0u;
		}
	}
	return cover;
}
#ifdef MASKED
uint coverAt(vec2 xz) {
	if ((vData.w & 2u) == 0u) {
		return 0u;
	}
	return coverAtAny(xz);
}
#endif

void main() {
	float handover = 1.0;
	// before any discard: a fragment's derivatives come from its 2 x 2 block, and where the block's other row was
	// discarded (the edge of the real chunks) they came out wrong - the row of LOD water along the real water was
	// sampled unfiltered, a dotted line of single texels on the sea (R89)
	vec2 texDx = dFdx(vTex), texDy = dFdy(vTex);
#if defined(MASKED) && defined(WATER)
	vec2 posDx = dFdx(vWorldXZ.xz), posDy = dFdy(vWorldXZ.xz);
#endif
#if defined(MASKED) && !defined(FADE)
	if (!xfadeKeep(vXFade)) {
		discard;
	}
#endif
#ifdef MASKED
	uint cover = coverAt(vec2(0.0));
#ifdef WATER
	if (cover != 0u) {
		// the real water's edge and this test do not agree to the last bit: a pixel whose centre lies on the line
		// could be nobody's (a dark dot of sea floor in the water, 2-3 a frame at the corners of the real chunks).
		// Within a hundredth of a pixel of open LOD water both draw
		const float E = 0.01;
		if (coverAt(posDx * E) == 0u || coverAt(-posDx * E) == 0u || coverAt(posDy * E) == 0u || coverAt(-posDy * E) == 0u) {
			cover = 0u;
		}
	}
#endif
#ifdef FADE
	// hand-over pass: the LOD version of a column whose real chunk just appeared, fading out over it
	if (cover == 0u || cover >= 253u) {
		discard;
	}
	handover = 1.0 - float(cover) / 255.0;
#else
#ifdef WATER
	if (cover != 0u) {
		discard;
	}
#else
	// under real water whose floor Sodium has not built yet the real chunk shows water over nothing (light holes in
	// the sea while flying): the LOD's floor stays, behind the real floor once that is drawn
	// (below the water's top block, not just below its surface: frozen water's LOD ice stood half kept under the
	// real ice, its sides a pale grid along the LOD sections - R120)
	// (not ice: R149's curtains under the ice on chunk borders would stand in the real water as a dark grid)
	bool underWater = cover == 253u && float(uCamBlock.y) + uCamFrac.y + vWorldXZ.y < floor(uSeaSurface) + 0.02
		&& (materials[vData.x & 0xFFFFu].info.x & (1u << 30u)) == 0u;
	if (cover != 0u && !underWater) {
		discard;
	}
#endif
#endif
#endif
	uint voxel = vData.x;
	uint mat = voxel & 0xFFFFu;
	uint biome = (voxel >> 16) & 255u;
	uint sky = (voxel >> 24) & 15u;
	uint blockLight = voxel >> 28;
	uint face = vData.y & 7u;
	Material m = materials[mat];
#ifdef PLANT
	// plants: the rect the vertex stage picked for the plane (plant.glsl: side on upright planes, top on flat ones,
	// a sunflower head's back in bottom, a bamboo stalk's strip in overlay) and its tint
	uint plane = (vData.y >> 3) & 15u;
	uint prect = (vData.y >> 7) & 3u;
	bool endFace = prect != 1u;
	uint axis = 0u;
	vec4 rect = prect == 0u ? m.top : (prect == 1u ? m.side : (prect == 2u ? m.bottom : m.overlay));
	uint tintMode = (m.info.x >> (4u + 4u * prect)) & 15u;
	vec2 uvb = vTex;
	// vanilla's shade: none where the model turns it off (crosses, vines, crops); glow lichen, sculk veins and resin
	// get their face's (patches on west / east walls 0.6, north / south 0.8, the ceiling's facing down 0.5)
	float shade = 1.0;
	if ((m.info.x & 4u) == 0u) {
		// (a chorus stem's planes stand for its four sides: between vanilla's 0.6 and 0.8)
		shade = plane == 3u || plane == 4u ? uShade[0] : (plane == 5u || plane == 6u ? uShade[4] : (plane == 7u ? uShade[2]
			: (plane == 15u ? 0.5 * (uShade[0] + uShade[4]) : uShade[3])));
	}
#else
	// pillars lying along x / z (info bits 20-21): end texture on the faces along the axis, side texture elsewhere,
	// its grain turned to run along the axis
	uint axis = (m.info.x >> 20) & 3u;
	bool endFace = axis == 1u ? face < 2u : (axis == 2u ? face >= 4u : face == 3u || face == 2u);
	vec4 rect = axis == 0u ? (face == 3u ? m.top : (face == 2u ? m.bottom : m.side)) : (endFace ? m.top : m.side);
	uint tintMode = (m.info.x >> (endFace ? (face == 2u ? 12u : 4u) : 8u)) & 15u;
	bool swapUV = (axis == 1u && !endFace) || (axis == 2u && face < 2u);
	vec2 uvb = swapUV ? vTex.yx : vTex;
	float shade = uShade[face];
#endif

	// the block's own texture, once per block whatever the voxel size (a level-3 voxel face shows 8 x 8 textures):
	// LODs only merge blocks, they never blur them. The mip level comes from the per-block footprint, like vanilla.
	vec2 span = rect.zw - rect.xy;
#ifdef PLANT
	vec2 dx = texDx, dy = texDy;
#else
	vec2 dx = swapUV ? texDx.yx : texDx, dy = swapUV ? texDy.yx : texDy;
#endif
	vec4 tex;
#ifdef PLANT
	// one sprite per plane (no repeat); cut out where the sprite is see-through, at 0.5 like vanilla and Sodium. The
	// atlas' mips already keep each sprite's alpha-test coverage (MipmapGenerator scales alpha to it), so far plants
	// keep their size without any help here
	// (planes several blocks tall - kelp - repeat their sprite per block: v runs past 1)
	tex = textureGrad(uAtlas, rect.xy + clamp(vec2(uvb.x, uvb.y > 1.0 ? fract(uvb.y) : uvb.y), 0.001, 0.999) * span, dx * span, dy * span);
	if (tex.a < 0.5) {
		discard;
	}
	if (uTextures == 0) {
		tex.rgb = rgba8(prect == 0u ? m.avg.x : (prect == 1u ? m.avg.y : (prect == 2u ? m.avg.z : m.avg.w)));
	}
#else
	if (uTextures != 0) {
		tex = textureGrad(uAtlas, rect.xy + fract(uvb) * span, dx * span, dy * span);
	} else {
		tex = textureLod(uAtlas, rect.xy + 0.5 * span, 8.0);
	}
#endif
	if (tex.a < 0.5) {
		// LOD voxels are drawn opaque (no discard: keeps early-z), whole blocks. Where the sprite is see-through use its
		// average colour instead of whatever the atlas holds there (garbage: streaks on sculk sensors and shriekers,
		// half-height blocks with see-through texture parts) - for leaves darker: with cut-out leaves the gaps show the
		// crown's shaded inside (Big Globe forests next to real chunks of the same blocks: 0.55 left near crowns 5-10%
		// too bright, far ones - their mipmaps have no gaps - matched; 0.35 evens the near ones)
		tex.rgb = rgba8(endFace ? (face == 2u ? m.avg.z : m.avg.x) : m.avg.y) * ((m.info.x & 1u) != 0u ? 0.35 : 1.0);
	}
	vec3 color = tex.rgb * tintOf(tintMode, biome, m.info.y);
	bool noAo = false;
	// ice (R148, MaterialTable.FLAG_ICE): the real ice is blended over what is under it by its texture's alpha (3/4);
	// the LOD voxel is opaque, so that is mixed in here. Measured over a frozen ocean: the real ice is its texture times
	// 0.745 plus an almost black quarter (deep, unlit water) - 0.15 x the biome's water colour
	if ((m.info.x & (1u << 30u)) != 0u) {
		color = mix(vec3(0.15) * tintOf(3u, biome, m.info.y), color, tex.a);
		// a side face on the edge of the real chunks (its block or the one it faces real) is only ever seen through
		// their translucent ice, where the game has the dark water under it: lit like ice it made a pale line along
		// the edge (real ice over opaque LOD ice: 129/164/230 next to 115/143/198)
		if (face != 2u && face != 3u) {
			vec2 n = face == 0u ? vec2(-0.5, 0.0) : (face == 1u ? vec2(0.5, 0.0) : (face == 4u ? vec2(0.0, -0.5) : vec2(0.0, 0.5)));
			if (coverAtAny(vec2(0.0)) != 0u || coverAtAny(n) != 0u) {
				color = vec3(0.15) * tintOf(3u, biome, m.info.y);
				// (R149: the water seen through the ice is no lit wall - unshaded like the water's top under it, no AO)
				shade = 1.0;
				noAo = true;
			}
		}
	}
#ifndef PLANT
	if (!endFace && axis == 0u && m.overlay.z > m.overlay.x) {
		// side overlay (grass block: the biome-coloured grass fringe over the dirt side), blended like vanilla's
		// second quad
		vec2 os = m.overlay.zw - m.overlay.xy;
		vec4 ov = uTextures != 0 ? textureGrad(uAtlas, m.overlay.xy + fract(uvb) * os, dx * os, dy * os)
			: textureLod(uAtlas, m.overlay.xy + 0.5 * os, 8.0);
		// vanilla's overlay quad is cut out (alpha test at one half, on mip levels that keep its coverage): all or
		// nothing per texel, a blended fringe was softer and paler from afar
		float ova = uTextures != 0 ? step(0.5, ov.a) : ov.a;
		color = mix(color, ov.rgb * tintOf((m.info.x >> 16) & 15u, biome, m.info.y), ova);
	}
#endif

	uint rawBlock = blockLight, rawSky = sky;
	uint bl = max(blockLight, m.info.z & 15u);
	if (m.info.z >= 16u) {
		bl = 15u; // emissive rendering (magma): full-bright, like vanilla
		sky = 15u;
	}
	vec3 light = texelFetch(uLightmap, ivec2(int(bl), int(sky)), 0).rgb;
	color *= light * shade;
#ifndef PLANT
	// ambient occlusion (lod.vsh): 0.8 along an edge a block stands on, 0.4 in the corner of two, like vanilla
	if (!noAo) {
		color *= 1.0 - 0.2 * vAo.x - 0.2 * vAo.y - 0.2 * vAo.x * vAo.y;
	}
#endif

	if (uDebugLevels == 3) {
		fragColor = vec4(1.0, 0.0, 1.0, 1.0);
		return;
	}
	if (uDebugLevels == 4) {
		// harness `lodfaces on`: the face's direction (-X red, +X yellow, -Y cyan, +Y green, -Z blue, +Z orange), dim
		// unless the material is ice (FLAG_ICE) or water, pale in the masked programs
		const vec3 FC[6] = vec3[](vec3(1, 0, 0), vec3(1, 1, 0), vec3(0, 1, 1), vec3(0, 1, 0), vec3(0, 0, 1), vec3(1, 0.5, 0));
		vec3 c = FC[face] * ((m.info.x & ((1u << 30u) | 2u)) != 0u ? 1.0 : 0.35);
	#ifdef MASKED
		c = mix(c, vec3(1.0), 0.45);
	#endif
		fragColor = vec4(c, 1.0);
		return;
	}
	if (uDebugLevels == 2) {
		// harness: the voxel's light (red block, green sky, blue: the material glows)
		color = vec3(float(rawBlock) / 15.0, float(rawSky) / 15.0, (m.info.z & 15u) > 0u || m.info.z >= 16u ? 1.0 : 0.0);
	} else if (uDebugLevels != 0) {
		const vec3 LV[8] = vec3[](vec3(1, 0.3, 0.3), vec3(1, 0.7, 0.2), vec3(1, 1, 0.3), vec3(0.4, 1, 0.4),
			vec3(0.3, 1, 1), vec3(0.4, 0.5, 1), vec3(0.8, 0.4, 1), vec3(1, 0.5, 0.8));
		color = mix(color, LV[vData.z & 7u] * (0.4 + 0.6 * shade), 0.6);
	}

	// distances per fragment from the interpolated position (exact; a length interpolated across a merged face
	// several hundred blocks long is not, and the fog banded along big LOD faces)
	float fog = max(linearFog(length(vWorldXZ), uFog.x, uFog.y), linearFog(max(length(vWorldXZ.xz), abs(vWorldXZ.y)), uFog.z, uFog.w));
	// water: the texture's own alpha, as the real water is blended (vanilla's is 180 / 255 everywhere; a fixed 0.78
	// left LOD water over a dark sea floor 7-9% brighter than the real water it meets: a line along the render distance)
	float alpha = (m.info.x & 2u) != 0u ? (uTextures != 0 ? tex.a : uAlphaWater) : 1.0;
#ifdef FOG_TO_ALPHA
	// shaderpack path: the composite blends this over the pack's own sky, so fog = transparency
	fragColor = vec4(color, (m.info.x & 2u) != 0u ? alpha : 1.0 - fog);
#else
	color = mix(color, uFogColor.rgb, fog * uFogColor.a);
	fragColor = vec4(color, alpha * handover);
#endif
}
