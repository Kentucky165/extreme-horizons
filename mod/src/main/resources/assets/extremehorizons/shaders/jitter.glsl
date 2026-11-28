// R128: this frame's jitter for the per-quad cull, once a frame (qargs.comp): none (uJitterMode 1: our own programs),
// or what the shaderpack's own vertex stage did to three known points (2: IrisDhPath.probeJitter - the probe buffer,
// four vec4 a program slot from 1 on, uProbeSlots the slots written; every point of every program must agree). Written
// to the probe buffer's first vec4: xy the jitter in NDC, z 1 when known (0: the 0.5 pixel margin, no small-quad test)
uniform int uJitterMode;
uniform int uProbeSlots;
uniform vec3 uProbePos[3];
uniform mat4 uCurProjView;

vec4 eh_jitterOf() {
	if (uJitterMode == 1) {
		return vec4(0.0, 0.0, 1.0, 0.0);
	}
	if (uJitterMode != 2) {
		return vec4(0.0);
	}
	vec2 j0 = vec2(1e9);
	bool ok = true;
	for (int slot = 1; slot < 4; slot++) {
		if ((uProbeSlots & (1 << slot)) == 0) {
			continue;
		}
		for (int k = 0; k < 3; k++) {
			vec4 pc = eh_probe[slot * 4 + k];
			vec4 rc = uCurProjView * vec4(uProbePos[k], 1.0);
			if (!(pc.w > 0.0) || rc.w <= 0.0) {
				ok = false;
				continue;
			}
			vec2 j = pc.xy / pc.w - rc.xy / rc.w;
			if (j0.x > 1e8) {
				j0 = j;
			} else if (any(greaterThan(abs(j - j0), vec2(2e-5)))) {
				ok = false;
			}
		}
	}
	// (a pack that moves things otherwise - a curved world, a bob of its own - is no jitter: not known)
	return ok && j0.x < 1e8 && all(lessThan(abs(j0), vec2(0.01))) ? vec4(j0, 1.0, 0.0) : vec4(0.0);
}
