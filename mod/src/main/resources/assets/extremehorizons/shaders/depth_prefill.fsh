#version 450 core
// Shaderpack path: start the LOD depth buffer from the real terrain's depth (re-projected into the LOD projection),
// so every LOD fragment hidden behind real terrain fails early-z before the pack's expensive shading runs.
layout(binding = 13) uniform sampler2D uSceneDepth;
uniform mat4 uInvSceneProj;
uniform mat4 uLodProj;
uniform float uFarDepth;   // depth value meaning "nothing" in the target (1 standard, 0 reversed)
uniform int uZeroToOne;    // target uses glClipControl ZERO_TO_ONE
uniform float uScenePush;  // blocks to push the scene back (hand-over: the LOD wins on coincident faces)
// shaderpack path: blocks to pull the scene towards the camera (at least; 0.8% of the distance where that is more) -
// the real terrain wins against the LOD copy of the same surface. Beyond the pack's inner 40% of the render distance
// the LODs stay drawn behind the real chunks, and near the player they are the same blocks (level 0): drawn with
// "less or equal" against this very depth - the scene's own, a few hundredths of a block coarse at 150 blocks - the
// copy won along every other line of equal depth. Vertical streaks of LOD lighting down every real wall (R100)
uniform float uScenePull;
in vec2 vUv;

void main() {
	float d = texture(uSceneDepth, vUv).r;
	if (d >= 1.0) {
		gl_FragDepth = uFarDepth;
		return;
	}
	vec4 v = uInvSceneProj * vec4(vUv * 2.0 - 1.0, d * 2.0 - 1.0, 1.0);
	v /= v.w;
	float len = max(length(v.xyz), 1.0);
	v.xyz *= 1.0 + (uScenePush - (uScenePull > 0.0 ? max(uScenePull, uScenePull * len * 0.008) : 0.0)) / len;
	vec4 c = uLodProj * vec4(v.xyz, 1.0);
	float z = c.z / c.w;
	gl_FragDepth = clamp(uZeroToOne != 0 ? z : z * 0.5 + 0.5, 0.0, 1.0);
}
