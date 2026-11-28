// R128 per-quad cull, shared by qcull.comp / qcull2.comp (after hiz.glsl and the uPlanes uniform)

// harness: 1 no frustum test, 2 no facing test, 4 no pyramid test
uniform int uQDebug;

bool eh_inFrustum(vec3 mn, vec3 mx) {
	if ((uQDebug & 1) != 0) {
		return true;
	}
	for (int p = 0; p < 6; p++) {
		vec4 pl = uPlanes[p];
		vec3 v = vec3(pl.x >= 0.0 ? mx.x : mn.x, pl.y >= 0.0 ? mx.y : mn.y, pl.z >= 0.0 ? mx.z : mn.z);
		if (dot(pl.xyz, v) + pl.w < 0.0) {
			return false;
		}
	}
	return true;
}

// one corner (in the pyramid view's clip space) into the screen box (w > 0.05: in front of its camera, else the test
// gives up)
void eh_acc(vec4 cp, inout vec2 lo, inout vec2 hi, inout bool behind) {
	if (cp.w <= 0.05) {
		behind = true;
	} else {
		vec2 ndc = cp.xy / cp.w;
		lo = min(lo, ndc);
		hi = max(hi, ndc);
	}
}

// the pyramid test (hiz.glsl's occluded) for a screen box, the nearest distance of what it holds
// pixels the screen box is widened by each way: a shaderpack jitters its projection by up to a pixel every frame (TAA),
// the pyramid was drawn with last frame's jitter and the quad is drawn with this frame's
uniform float uDilate;

// R128: this frame's sample positions. The pixel grid of the LOD draw (uScreen) and its jitter: worked out once a
// frame by qargs.comp (jitter.glsl) into the probe buffer's first vec4 - xy the jitter in NDC, z 1 when known
layout(std430, binding = 36) readonly buffer EhProbe { vec4 eh_probeOut[]; };
// the materials (lod.vsh's layout): which faces the vertex stage moves
struct EhQMaterial { vec4 top; vec4 side; vec4 bottom; vec4 overlay; uvec4 info; uvec4 avg; };
layout(std430, binding = 25) readonly buffer EhMaterials { EhQMaterial materials[]; };
uniform mat4 uCurProjView;
uniform vec2 uScreen;
// harness switches: bit 1 no small-quad test, bit 2 no exact second pass
uniform int uJitterOff;
// the small-quad test from this many times a quad's narrower side away (256: under ~2.5 pixels)
uniform float uSmallFactor;

// the jitter in NDC, x > 1e8: not known
vec2 eh_jitter() {
	vec4 j = eh_probeOut[0];
	return j.z == 1.0 ? j.xy : vec2(1e9);
}

// true: the quad's corners on this frame's screen (jitter j) enclose no pixel centre - it draws nothing
bool eh_noSample(vec3 c0, vec3 d1, vec3 d2, int ax1, int ax2, vec2 j) {
	vec4 q0 = uCurProjView * vec4(c0, 1.0);
	vec4 q1 = uCurProjView[ax1] * d1[ax1], q2 = uCurProjView[ax2] * d2[ax2];
	vec4 q3 = q0 + q1 + q2;
	q1 += q0;
	q2 += q0;
	if (min(min(q0.w, q1.w), min(q2.w, q3.w)) <= 1e-3) {
		return false;
	}
	vec2 a = q0.xy / q0.w, b = q1.xy / q1.w, c = q2.xy / q2.w, d = q3.xy / q3.w;
	vec2 lo = ((min(min(a, b), min(c, d)) + j) * 0.5 + 0.5) * uScreen - 1.0 / 64.0;
	vec2 hi = ((max(max(a, b), max(c, d)) + j) * 0.5 + 0.5) * uScreen + 1.0 / 64.0;
	// pixel centres k + 0.5 between lo and hi, on both axes?
	bvec2 none = greaterThan(ceil(lo - 0.5), floor(hi - 0.5));
	return none.x || none.y;
}
// night 2: the same test for a box (8 corners): the screen box of all of them encloses no pixel centre
bool eh_noSampleBox(vec3 mn, vec3 mx, vec2 j) {
	vec4 b0 = uCurProjView * vec4(mn, 1.0);
	vec3 e = mx - mn;
	vec4 bx = uCurProjView[0] * e.x, by = uCurProjView[1] * e.y, bz = uCurProjView[2] * e.z;
	vec4 p[8] = vec4[](b0, b0 + bx, b0 + by, b0 + bx + by, b0 + bz, b0 + bx + bz, b0 + by + bz, b0 + bx + by + bz);
	vec2 lo = vec2(1e30), hi = vec2(-1e30);
	for (int i = 0; i < 8; i++) {
		if (p[i].w <= 1e-3) {
			return false;
		}
		vec2 n = p[i].xy / p[i].w;
		lo = min(lo, n);
		hi = max(hi, n);
	}
	lo = ((lo + j) * 0.5 + 0.5) * uScreen - 1.0 / 64.0;
	hi = ((hi + j) * 0.5 + 0.5) * uScreen + 1.0 / 64.0;
	bvec2 none = greaterThan(ceil(lo - 0.5), floor(hi - 0.5));
	return none.x || none.y;
}
// the sea's surface (world y): water top faces with surface code 8 are drawn there (lod.vsh, DhProgram PULL)
uniform float uSeaSurface;
// harness A/B: 0 = water tops left out of the test (as before)
uniform int uWaterSample;
// how much farther than the farthest surface in its footprint a quad must be to be hidden: x relative, y voxels, z blocks
uniform vec3 uBias;

bool eh_hiddenBox(vec2 lo, vec2 hi, float nearD, float vox, float dilate) {
	vec2 grow = vec2(2.0 * dilate) / vec2(uHiZSrc);
	lo -= grow;
	hi += grow;
	if (lo.x < -1.0 || lo.y < -1.0 || hi.x > 1.0 || hi.y > 1.0) {
		return false;
	}
	ivec2 t0 = clamp(ivec2(floor((lo * 0.5 + 0.5) * vec2(uHiZSrc))) >> 1, ivec2(0), uHiZSize - 1);
	ivec2 t1 = clamp(ivec2(floor((hi * 0.5 + 0.5) * vec2(uHiZSrc))) >> 1, ivec2(0), uHiZSize - 1);
	int l = eh_hizLevel(t0, t1);
	float occ = max(max(hizAt(t0, l), hizAt(ivec2(t1.x, t0.y), l)), max(hizAt(ivec2(t0.x, t1.y), l), hizAt(t1, l)));
	return nearD > occ * (1.0 + uBias.x) + vox * uBias.y + uBias.z;
}

/**
 * whether the quad is drawn: in the frustum and not hidden in the pyramid. Opaque faces are tested as they are (4 corners; a lava top that ends 1/9 block lower only
 * gets smaller); water faces as a box a voxel higher and lower (the sea's surface sits anywhere in its voxel).
 * 1 drawn, 0 hidden (the first pass leaves it to the second), 2 draws nothing at all this frame (no pixel centre: jit
 * known). exact: the pyramid is this frame's, drawn with jitter jit - the box moves with it, no margin needed
 */
/**
 * night 2: is the whole section (its box, under the islands' ceiling, a voxel bigger every way: water and lava boxes reach
 * that far) inside the frustum? Then no quad of it needs the frustum test (the same answer for every one)
 */
bool eh_sectionInside(vec3 org, float vox, float yTopRel) {
	vec3 mn = org - vec3(vox), mx = org + vec3(33.0 * vox);
	mn.y = min(mn.y, yTopRel - 1.0);
	mx.y = min(mx.y, yTopRel + 1.0);
	for (int p = 0; p < 6; p++) {
		vec4 pl = uPlanes[p];
		// the corner farthest against the plane's normal
		vec3 v = vec3(pl.x >= 0.0 ? mn.x : mx.x, pl.y >= 0.0 ? mn.y : mx.y, pl.z >= 0.0 ? mn.z : mx.z);
		if (dot(pl.xyz, v) + pl.w < 0.0) {
			return false;
		}
	}
	return true;
}

int eh_quadTest(uvec2 q, vec3 org, float vox, bool water, vec2 jit, bool exact, bool inside) {
	uint w0 = q.x;
	vec3 p0 = vec3(float(w0 & 31u), float((w0 >> 5) & 31u), float((w0 >> 10) & 31u));
	float du = float(((w0 >> 15) & 31u) + 1u), dv = float(((w0 >> 20) & 31u) + 1u);
	uint face = (w0 >> 25) & 7u;
	float pos = (face & 1u) == 1u ? 1.0 : 0.0;
	vec3 a, e1, e2;
	int ax1, ax2; // the axes of e1 and e2
	if (face < 2u) {
		a = vec3(p0.x + pos, p0.y, p0.z); e1 = vec3(0.0, dv, 0.0); e2 = vec3(0.0, 0.0, du); ax1 = 1; ax2 = 2;
	} else if (face < 4u) {
		a = vec3(p0.x, p0.y + pos, p0.z); e1 = vec3(du, 0.0, 0.0); e2 = vec3(0.0, 0.0, dv); ax1 = 0; ax2 = 2;
	} else {
		a = vec3(p0.x, p0.y, p0.z + pos); e1 = vec3(du, 0.0, 0.0); e2 = vec3(0.0, dv, 0.0); ax1 = 0; ax2 = 1;
	}
	vec3 c0 = org + a * vox, d1 = e1 * vox, d2 = e2 * vox;
	// R135: the face where the vertex stage puts it - floating islands flattened to uYTopRel (its corners are projected
	// below: the clamped box alone was not enough)
	float yTopRel = vox >= 128.0 ? uYTopRel : 1e30;
	if (c0.y + d1.y + d2.y > yTopRel) {
		float lo = min(c0.y, yTopRel), hi = min(c0.y + d1.y + d2.y, yTopRel);
		c0.y = lo;
		if (ax1 == 1) {
			d1.y = hi - lo;
		}
		if (ax2 == 1) {
			d2.y = hi - lo;
		}
	}
	vec3 mn = c0, mx = c0 + d1 + d2;
	// lava (and fluids drawn like it, biome mark 255): lod.vsh ends its faces 1/9 block under the voxel's top - tested
	// as the box down to there
	bool lava = !water && ((q.y >> 16) & 255u) == 255u;
	if (water) {
		mn.y -= vox;
		mx.y += vox;
	} else if (lava) {
		mn.y -= 0.125;
	}
	mn.y = min(mn.y, yTopRel);
	mx.y = min(mx.y, yTopRel);
	// (night 2: the second pass - exact - only gets quads the first pass found in the frustum and with a pixel centre, with
	// this frame's matrix and jitter both times: the same answers, not asked again)
	if (!inside && !exact && !eh_inFrustum(mn, mx)) {
		return 2;
	}
	// (no facing test: faces turned away are drawn today where a mesh is open - a node's edge against the sky showed one
	// pixel of one from y 2000; leaving them out was not the same picture)
	bool known = jit.x < 1e8;
	float nearD = length(clamp(vec3(0.0), mn - uPrevCamDelta, mx - uPrevCamDelta));
	// (only far away - a narrower side under ~2.5 pixels: nearer the test is skipped, it would rarely find anything)
	if (!exact && known && !water && !lava && (uJitterOff & 1) == 0 && nearD > uSmallFactor * min(length(d1), length(d2))) {
		// (not the faces the vertex stage moves - water's surface codes, lava tops 1/9 block lower: neither gets here. Water
		// faces are only in the water regions (GreedyMesher: water material only in its water list), lava is biome mark 255.
		// Night 2: the material lookup that asked again is gone - a scattered load for every far quad)
		if (eh_noSample(c0, d1, d2, ax1, ax2, jit)) {
			return 2;
		}
#ifndef EH_OPAQUE_ONLY
	} else if (!exact && known && water && face == 3u && uWaterSample != 0 && (uJitterOff & 1) == 0 && nearD > uSmallFactor * min(length(d1), length(d2))) {
		// night 2: far water tops (the whole-world sea: ~0.9 ms of sub-pixel quads at y 230 under Bliss). Where the vertex
		// stage puts them - the sea's surface (code 8) or the top plus a signed offset in 16ths of a voxel, under the
		// islands' ceiling - as a box two blocks bigger every way (a pack that nudges water vertices)
		int off = int(w0 >> 28);
		float y = off == 8 ? uSeaSurface - float(uCamBlock.y) - uCamFrac.y : org.y + (p0.y + 1.0 + float(off > 8 ? off - 16 : off) / 16.0) * vox;
		y = min(y, yTopRel);
		vec3 wmn = vec3(c0.x, y, c0.z) - vec3(2.0), wmx = vec3(c0.x + d1.x + d2.x, y, c0.z + d1.z + d2.z) + vec3(2.0);
		if (eh_noSampleBox(wmn, wmx, jit)) {
			return 2;
		}
#endif
	}
#ifdef EH_OPAQUE_ONLY
	if (lava) {
		return 1; // (lava tops lie 1/9 block lower: drawn, the depth test decides - the full variant tests their box)
	}
#endif
	if (uHiZ == 0 || (uQDebug & 4) != 0) {
		return 1;
	}
	if (nearD < 48.0) {
		return 1;
	}
	vec2 lo = vec2(1e9), hi = vec2(-1e9);
	bool behind = false;
	// one corner through the matrix, the others along its columns (the edges run along the axes)
#ifdef EH_OPAQUE_ONLY
	if (false) {
#else
	if (water || lava) {
#endif
		vec4 b0 = uPrevProjView * vec4(mn - uPrevCamDelta, 1.0);
		vec3 ext = mx - mn;
		vec4 bx = uPrevProjView[0] * ext.x, by = uPrevProjView[1] * ext.y, bz = uPrevProjView[2] * ext.z;
		eh_acc(b0, lo, hi, behind);
		eh_acc(b0 + bx, lo, hi, behind);
		eh_acc(b0 + by, lo, hi, behind);
		eh_acc(b0 + bx + by, lo, hi, behind);
		eh_acc(b0 + bz, lo, hi, behind);
		eh_acc(b0 + bx + bz, lo, hi, behind);
		eh_acc(b0 + by + bz, lo, hi, behind);
		eh_acc(b0 + bx + by + bz, lo, hi, behind);
	} else {
		vec4 q0 = uPrevProjView * vec4(c0 - uPrevCamDelta, 1.0);
		vec4 q1 = uPrevProjView[ax1] * (d1[ax1]), q2 = uPrevProjView[ax2] * (d2[ax2]);
		eh_acc(q0, lo, hi, behind);
		eh_acc(q0 + q1, lo, hi, behind);
		eh_acc(q0 + q2, lo, hi, behind);
		eh_acc(q0 + q1 + q2, lo, hi, behind);
	}
	if (behind) {
		return 1;
	}
	bool ex = exact && known && !water && (uJitterOff & 2) == 0;
	if (ex) {
		lo += jit;
		hi += jit;
	}
	// (0.02: the rasterizer snaps corners to 1/256 pixel)
	return eh_hiddenBox(lo, hi, nearD, vox, ex ? 0.02 : uDilate) ? 0 : 1;
}
