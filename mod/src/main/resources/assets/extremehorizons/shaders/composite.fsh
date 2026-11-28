#version 450 core
// Copies the LOD image into the main framebuffer.
// Default: the LOD depth (reversed, infinite far plane) is turned back into a view-space point and re-projected with
// vanilla's own projection, so vanilla terrain, entities, clouds and translucents depth-test against the LODs exactly
// as against real blocks.
// SKY_ONLY (shaderpack path, after the pack's final pass): only pixels where the scene depth is the far plane are
// touched, and the LOD's fog lives in its alpha so it blends into whatever sky the pack drew there.
// FADE (hand-over): the LOD image of columns whose real chunks just appeared, blended over them with its alpha.

layout(binding = 12) uniform sampler2D uLodColor;
layout(binding = 13) uniform sampler2D uLodDepth;
#ifdef SKY_ONLY
layout(binding = 14) uniform sampler2D uSceneDepth;
#endif

uniform mat4 uInvLodProj;   // inverse of the LOD projection (with view bobbing)
uniform mat4 uVanillaProj;  // vanilla projection (with view bobbing)
uniform float uDepthPush;   // pushes LODs back a little so real blocks win on coincident faces

in vec2 vUv;
out vec4 fragColor;

void main() {
	float d = texture(uLodDepth, vUv).r;
	if (d <= 0.0) {
		discard;
	}
	vec4 lod = texture(uLodColor, vUv);
#if defined FADE
	fragColor = lod;
#elif defined SKY_ONLY
	if (texture(uSceneDepth, vUv).r < 1.0) {
		discard;
	}
	fragColor = lod;
#else
	vec4 view = uInvLodProj * vec4(vUv * 2.0 - 1.0, d, 1.0);
	view /= view.w;
	view.xyz *= 1.0 + uDepthPush / max(length(view.xyz), 1.0);
	vec4 clip = uVanillaProj * vec4(view.xyz, 1.0);
	float z = clip.z / clip.w * 0.5 + 0.5;
	gl_FragDepth = clamp(z, 0.0, 0.99999994);
	fragColor = vec4(lod.rgb, 1.0);
#endif
}
