#version 460 core
// Vertex pulling: no vertex attributes. gl_VertexID = quad * 4 + corner (base vertex carries the quad offset),
// gl_BaseInstance = section slot.

#include common.glsl

layout(std430, binding = 24) readonly buffer EhQuads { uvec2 quads[]; };
// R128: commands rewritten by the per-quad cull (qcull.comp) draw from this list: base instance = slot + MAX_SLOTS
layout(std430, binding = 29) readonly buffer EhQuadList { uint qlist[]; };
const uint EH_MAX_SLOTS = 262144u;
// material flags only (x of the info word: bit 1 = water; plants: their geometry flags, plant.glsl); the full record
// is in lod.fsh
struct EhMaterialV { vec4 top; vec4 side; vec4 bottom; vec4 overlay; uvec4 info; uvec4 avg; };
layout(std430, binding = 25) readonly buffer EhMaterials { EhMaterialV materials[]; };

uniform mat4 uProjView;
uniform ivec3 uCamBlock;
uniform vec3 uCamFrac;
uniform float uSeaSurface;
// R135: floating islands (the End): no LOD geometry above the highest island (a coarse voxel is a cube thousands of
// blocks tall - a 40-block island drawn as a pillar, twice as tall a level further out: every level a shade denser)
uniform float uYTop;

out vec2 vTex;          // position on the face plane in blocks (texture repeats every block)
out float vSphere;      // fog distances
out float vCyl;
out vec3 vWorldXZ;      // camera-relative position (x, y, z) for the vanilla-coverage mask
flat out uvec4 vData;   // x = voxel value, y = face (plants: 6 | plane << 3 | rect << 7), z = level, w = section flags
flat out uint vXFade;   // the section's level cross-fade (Section.extra.w)
out vec2 vAo;           // ambient occlusion: how close to an edge with a wall along it, per face axis (0..1)
uniform float uAo;      // 1, or 0 with the occlusion switched off

// corner order per face (u, v), counter-clockwise seen from outside
const vec2 CORNERS[24] = vec2[](
	vec2(0, 0), vec2(1, 0), vec2(1, 1), vec2(0, 1),   // 0 -X (u = z, v = y)
	vec2(1, 0), vec2(0, 0), vec2(0, 1), vec2(1, 1),   // 1 +X
	vec2(0, 0), vec2(1, 0), vec2(1, 1), vec2(0, 1),   // 2 -Y (u = x, v = z)
	vec2(0, 0), vec2(0, 1), vec2(1, 1), vec2(1, 0),   // 3 +Y
	vec2(1, 0), vec2(0, 0), vec2(0, 1), vec2(1, 1),   // 4 -Z (u = x, v = y)
	vec2(0, 0), vec2(1, 0), vec2(1, 1), vec2(0, 1)    // 5 +Z
);

#ifdef PLANT
#include plant.glsl
#endif

void main() {
	uint slot = uint(gl_BaseInstance);
	uint quadIndex;
	if (slot >= EH_MAX_SLOTS) {
		slot -= EH_MAX_SLOTS;
		quadIndex = qlist[uint(gl_VertexID) >> 2];
	} else {
		quadIndex = uint(gl_VertexID) >> 2;
	}
	uint corner = uint(gl_VertexID) & 3u;
	Section s = sections[slot];
	vXFade = s.extra.w;
	uvec2 q = quads[quadIndex];
	uint w0 = q.x;
	vec3 p0 = vec3(float(w0 & 31u), float((w0 >> 5) & 31u), float((w0 >> 10) & 31u));
	float du = float(((w0 >> 15) & 31u) + 1u);
	float dv = float(((w0 >> 20) & 31u) + 1u);
	uint face = (w0 >> 25) & 7u;
	uint level = uint(s.origin.w) & 15u;
	float vox = float(1u << level);

	vec3 local;
	vec2 tex;
	uint faceOut = face;
#ifdef PLANT
	{
		// plants (level 0, a voxel is a block): one quad per plane, laid out by plant.glsl (vanilla's model geometry:
		// crossed planes, crop planes, flat pads, wall patches...). The fragment stage gets the plane kind and the
		// material rect it shows
		vec3 rel0 = vec3(s.origin.xyz - uCamBlock) - uCamFrac + p0;
		vec3 l;
		uint rectIndex;
		eh_plantVertex(w0, corner, materials[q.y & 0xFFFFu].info.x, rel0, l, tex, rectIndex);
		local = p0 + l;
		face = 6u; // crosses keep their vertical offset in the face bits
		faceOut = 6u | ((w0 >> 28) << 3) | (rectIndex << 7);
		vAo = vec2(0.0);
	}
#else
	vec2 c = CORNERS[face * 4u + corner];
	bool waterQuad = (materials[q.y & 0xFFFFu].info.x & 2u) != 0u;
	{
		// opaque faces: w0's high nibble = the edges a block stands along (GreedyMesher.ao: -u +u -v +v). Such a face is
		// one block wide across a marked edge, so its corners carry the whole gradient - vanilla's smooth lighting
		uint ao = waterQuad ? 0u : w0 >> 28;
		vAo = uAo * vec2(((ao & 1u) != 0u && c.x < 0.5) || ((ao & 2u) != 0u && c.x > 0.5) ? 1.0 : 0.0,
			((ao & 4u) != 0u && c.y < 0.5) || ((ao & 8u) != 0u && c.y > 0.5) ? 1.0 : 0.0);
	}
	float pos = (face & 1u) == 1u ? 1.0 : 0.0; // positive faces sit on the far side of their voxel
	if (face < 2u) {
		local = vec3(p0.x + pos, p0.y + c.y * dv, p0.z + c.x * du);
		tex = vec2(local.z, -local.y);
	} else if (face < 4u) {
		local = vec3(p0.x + c.x * du, p0.y + pos, p0.z + c.y * dv);
		if (face == 3u && waterQuad) {
			// water surfaces: the sea exactly at its real height at every level (code 8), other water a signed
			// offset in 16ths of a voxel (opaque faces: the nibble is their ambient occlusion)
			int off = int(w0 >> 28);
			if (off == 8) {
				local.y = (uSeaSurface - float(s.origin.y)) / vox;
			} else {
				local.y += float(off > 8 ? off - 16 : off) / 16.0;
			}
		}
		tex = vec2(local.x, local.z);
	} else {
		local = vec3(p0.x + c.x * du, p0.y + c.y * dv, p0.z + pos);
		tex = vec2(local.x, -local.y);
	}
#endif
	uint value = q.y;
#ifndef PLANT
	if (((q.y >> 16) & 255u) == 255u && (materials[q.y & 0xFFFFu].info.x & (1u << 22)) != 0u
		&& (face == 3u || (face != 2u && CORNERS[face * 4u + corner].y > 0.5))) {
		// lava (and fluids drawn like it): the faces the mesher marked end at the fluid's surface, 1/9 block under the
		// voxel's top at every level, as the real fluid does (GreedyMesher.FLUID_SURFACE)
		local.y -= (1.0 / 9.0) / vox;
	}
	if ((face < 2u || face == 4u || face == 5u) && (materials[q.y & 0xFFFFu].info.x & 2u) != 0u) {
		// water side faces: the top water voxel's end at its surface (w0's high nibble, like its top face); water
		// steps (GreedyMesher.waterStep) start at the lower surface beside them (w1's high nibble: offset + 8)
		int topCode = int(w0 >> 28);
		int lowCode = int(value >> 28);
		value &= 0x0FFFFFFFu;
		if (CORNERS[face * 4u + corner].y > 0.5) {
			if (topCode == 8) {
				local.y = (uSeaSurface - float(s.origin.y)) / vox;
			} else {
				local.y += float(topCode > 8 ? topCode - 16 : topCode) / 16.0;
			}
		} else if (lowCode != 0) {
			local.y = p0.y + 1.0 + float(lowCode - 8) / 16.0;
		}
	}
#endif
	if ((face < 2u || face == 4u || face == 5u) && (materials[q.y & 0xFFFFu].info.x & 2u) != 0u) {
		// sea water side faces end at the sea's surface, like the top face that is moved down to it (a coarse voxel's
		// side poked up to a block above the water next to another level and showed as a light line)
		float bottomY = float(s.origin.y) + p0.y * vox;
		if (bottomY < uSeaSurface && float(s.origin.y) + local.y * vox > uSeaSurface) {
			local.y = (uSeaSurface - float(s.origin.y)) / vox;
		}
	}
	if (vox >= 128.0) { // (finer voxels keep End cities and pillars their height)
		local.y = min(local.y, (uYTop - float(s.origin.y)) / vox);
	}
	vec3 rel = vec3(s.origin.xyz - uCamBlock) - uCamFrac + local * vox;
	gl_Position = uProjView * vec4(rel, 1.0);
	vTex = tex * vox;
	vSphere = length(rel);
	vCyl = max(length(rel.xz), abs(rel.y));
	vWorldXZ = rel;
	vData = uvec4(value, faceOut, level, uint(s.origin.w) >> 8);
}
