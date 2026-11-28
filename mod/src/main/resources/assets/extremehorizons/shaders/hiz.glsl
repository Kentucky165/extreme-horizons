// occlusion pyramid test (the same as cull.comp), for qcull.comp / qcull2.comp
layout(binding = 15) uniform sampler2D uHiZTex;
uniform int uHiZ;
uniform mat4 uPrevProjView;
uniform vec3 uPrevCamDelta;   // previous camera - current camera
uniform ivec2 uHiZSrc;        // size of the depth the pyramid was built from (level 0 is half of it)
uniform ivec2 uHiZSize;       // level 0 size
uniform int uHiZLevels;

// Level l of the pyramid has max(1, size >> l) texels per axis and its last texel also holds the odd remainder of
// the level below, so level-0 texel t lives in level-l texel min(t >> l, size_l - 1). Integer texel math, not uv:
// with non power of two sizes a uv lookup drifts up to half a texel off the texels a value was built from.
float hizAt(ivec2 t, int l) {
	ivec2 sz = max(uHiZSize >> l, ivec2(1));
	return texelFetch(uHiZTex, min(t >> l, sz - 1), l).r;
}

// night 2: the coarsest level needed - the first where the footprint spans at most 2 x 2 texels - without a loop: per
// axis the extent's top bit, one more where the footprint straddles a texel edge there (the same level as stepping up
// one at a time: below that bit it spans 3+, one above it at most 2)
int eh_hizLevel(ivec2 t0, ivec2 t1) {
	ivec2 e = t1 - t0;
	int lx = max(findMSB(e.x), 0), ly = max(findMSB(e.y), 0);
	lx += ((t1.x >> lx) - (t0.x >> lx)) > 1 ? 1 : 0;
	ly += ((t1.y >> ly) - (t0.y >> ly)) > 1 ? 1 : 0;
	return min(max(lx, ly), uHiZLevels - 1);
}

bool occluded(vec3 mn, vec3 mx, float vox) {
	if (uHiZ == 0) {
		return false;
	}
	vec3 a = mn - uPrevCamDelta, b = mx - uPrevCamDelta;
	float nearD = length(clamp(vec3(0.0), a, b));
	if (nearD < 48.0) {
		return false;
	}
	vec2 lo = vec2(1e9), hi = vec2(-1e9);
	for (int i = 0; i < 8; i++) {
		vec3 p = vec3((i & 1) != 0 ? b.x : a.x, (i & 2) != 0 ? b.y : a.y, (i & 4) != 0 ? b.z : a.z);
		vec4 cp = uPrevProjView * vec4(p, 1.0);
		if (cp.w <= 0.05) {
			return false;
		}
		vec2 ndc = cp.xy / cp.w;
		lo = min(lo, ndc);
		hi = max(hi, ndc);
	}
	// anything not fully inside last frame's view is unknown: keep it
	if (lo.x < -1.0 || lo.y < -1.0 || hi.x > 1.0 || hi.y > 1.0) {
		return false;
	}
	// footprint in level-0 texels (one level-0 texel = 2x2 source pixels)
	ivec2 t0 = clamp(ivec2(floor((lo * 0.5 + 0.5) * vec2(uHiZSrc))) >> 1, ivec2(0), uHiZSize - 1);
	ivec2 t1 = clamp(ivec2(floor((hi * 0.5 + 0.5) * vec2(uHiZSrc))) >> 1, ivec2(0), uHiZSize - 1);
	// coarsest needed level: the footprint spans at most 2x2 texels there
	int l = eh_hizLevel(t0, t1);
	float occ = max(max(hizAt(t0, l), hizAt(ivec2(t1.x, t0.y), l)), max(hizAt(ivec2(t0.x, t1.y), l), hizAt(t1, l)));
	return nearD > occ * 1.01 + vox * 2.0;
}

