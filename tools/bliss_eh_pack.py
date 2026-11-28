"""Builds "Bliss Extreme Horizons Support.zip" from a Bliss zip: real water (and glass) reflections also trace the
LOD world. Bliss' real-water screen-space reflections trace only the vanilla depth (colortex4.a), so near real water
showed sky where the far shore is LOD, while its DH water (beyond the render distance) traced the DH depth
(colortex12.a) and mirrored the shore: a staircase seam along the render distance on every lake.
Now a ray that misses the vanilla depth is traced again through the DH depth, as Bliss' own DH water does.
The End's storm clouds are off by default (END_STORM_DENSTIY 0.0, still a slider in the pack's fog settings): they are
built around the main island and leave a clear bubble of 100 blocks around the camera - with LODs there is a view of
kilometres to hide, and out among the outer islands all of it was one wall of smoke (R89).
Cut-out terrain is tested at alpha 0.5 like the game's own shader (R97): Bliss cuts at 0.1 (all_solid.fsh, its own
test - the alphaTest line in shaders.properties only looks at the material value it stores in that channel, leave it),
right for the unmipped cutout layer of older versions - 26.1 mipmaps every cut-out texture and scales each level's
alpha so that the part ABOVE 0.5 stays the same size. Cut at 0.1 the small levels pass whole: a young crop seen along
its planes (where the GPU reads the small levels) became a full-height sheet of green, thin lines standing over every
row. Entities, block entities and the hand keep 0.1 (the game's own value for them).
The cut looks at the TEXTURE's alpha: Bliss' Albedo.a is texture * vertex colour, and the vertex alpha carries the
ambient occlusion (separateAo: 0.3 - 1.0) - cut at 0.5 with that in it, the darkest corners of a room (occlusion under
0.5) were cut out of their walls: see-through triangles in every deep corner (R99, an hour after R97).
The player seen in third person keeps its place (R98): 26.1 draws the player's model (a translucent render type)
after Iris has copied the depth for depthtex1, and Bliss lights its opaque buffers by depthtex1 - the player was lit
as if it lay where the world BEHIND it is: plain sky where that is sky (a pale silhouette against the sky and the far
sea), the haze of the far shore where that is an LOD. composite1 takes depthtex0 where something was drawn nearer
since and no translucent surface (colortex2) covers it.
Screen-space contact shadows keep clear of the depth buffer's own steps (R101): the ray is marched a fixed 48 pixels
towards the sun and anything nearer than it inside the depth it crossed counts as a blocker. Zoomed in on a wall 150
blocks out those 48 pixels are half a block of world, the ray runs a few hundredths of a block off the wall it started
on - and the depth buffer there is 0.03 blocks coarse (near plane 0.05): the wall itself "blocked" its own light,
along every line of pixels towards the sun. Thin dark lines fanning down every sunlit wall seen through a zoom
(Bliss alone does it too, with or without LODs). A blocker must be nearer than the ray by more than a few depth
steps now - for the shadow AND for the blocker count the subsurface light is made from (that one is what lights
walls facing away from the sun out there; guarding the shadow alone left most of the lines).
usage: python tools/bliss_eh_pack.py <source Bliss zip> <output zip>"""
import sys
import zipfile

src, dst = sys.argv[1], sys.argv[2]
TARGET = 'shaders/dimensions/all_translucent.fsh'
SETTINGS = 'shaders/lib/settings.glsl'
STORM_ON, STORM_OFF = '#define END_STORM_DENSTIY 1.0 //', '#define END_STORM_DENSTIY 0.0 //'
COMPOSITE1 = 'shaders/dimensions/composite1.fsh'
LATE_OLD = '''		float z0 = texture2D(depthtex0,texcoord).x;
		float z = texture2D(depthtex1,texcoord).x;
		float swappedDepth = z;
'''
LATE_NEW = '''		float z0 = texture2D(depthtex0,texcoord).x;
		float z = texture2D(depthtex1,texcoord).x;
		// Bliss Extreme Horizons Support: something opaque drawn after depthtex1 was taken (26.1: the player's model) is
		// lit where it is, not where the world behind it is
		if (z0 < z && texture2D(colortex2, texcoord).a <= 0.0) z = z0;
		float swappedDepth = z;
'''
SSRT_OLD = '''			if (calcthreshold < 0.035) Shadow = 0.0;
'''.rstrip() + chr(10) + chr(9) * 3 + chr(10) + '''			SSS += 1.0/steps;
'''
SSRT_NEW = '''			// Bliss Extreme Horizons Support: not the depth buffer's own steps (z * z / (near * 2^24) of view distance; four of them)
			if (linearZ.x - linearZ.y > linearZ.x * linearZ.x * _far / (_near * 16777216.0) * 4.0) {
				if (calcthreshold < 0.035) Shadow = 0.0;

				SSS += 1.0/steps;
			}
'''
SOLID = 'shaders/dimensions/all_solid.fsh'
ALPHA_OLD = '''	#ifdef WORLD
		if (Albedo.a > 0.1) Albedo.a = normalMat.a;
		else Albedo.a = 0.0;
	#endif
'''
ALPHA_NEW = '''	#ifdef WORLD
		// Bliss Extreme Horizons Support: terrain cut out at 0.5 of the texture's own alpha (what the game's mipmaps are
		// made for; Albedo.a also holds the ambient occlusion - dark corners must not be cut), the rest as it was
		#if defined ENTITIES || defined BLOCKENTITIES || defined HAND
		if (Albedo.a > 0.1) Albedo.a = normalMat.a;
		#else
		if (EH_texAlpha > 0.5) Albedo.a = normalMat.a;
		#endif
		else Albedo.a = 0.0;
	#endif
'''
TEX_OLD = '''	vec4 Albedo = texture2D_POMSwitch(texture, adjustedTexCoord.xy, vec4(dcdx,dcdy), ifPOM, textureLOD) * color;
'''
TEX_NEW = '''	vec4 Albedo = texture2D_POMSwitch(texture, adjustedTexCoord.xy, vec4(dcdx,dcdy), ifPOM, textureLOD);
	float EH_texAlpha = Albedo.a;
	Albedo *= color;
'''

HELPERS = '''
uniform float dhFarPlane;

#include "/lib/DistantHorizons_projections.glsl"

// ---- Bliss Extreme Horizons Support: reflections of the LOD world in real water ----
#ifdef DISTANT_HORIZONS
uniform float dhNearPlane;
float EH_DH_ld(float dist) {
	return (2.0 * dhNearPlane) / (dhFarPlane + dhNearPlane - dist * (dhFarPlane - dhNearPlane));
}
float EH_DH_invLinZ(float lindepth) {
	return -((2.0 * dhNearPlane / lindepth) - dhFarPlane - dhNearPlane) / (dhFarPlane - dhNearPlane);
}
vec3 EH_DH_toClipSpace3(vec3 viewSpacePosition) {
	return projMAD(dhProjection, viewSpacePosition) / -viewSpacePosition.z * 0.5 + 0.5;
}
vec3 EH_DH_toScreenSpace(vec3 p) {
	vec4 iProjDiag = vec4(dhProjectionInverse[0].x, dhProjectionInverse[1].y, dhProjectionInverse[2].zw);
	vec3 feetPlayerPos = p * 2. - 1.;
	vec4 viewPos = iProjDiag * feetPlayerPos.xyzz + dhProjectionInverse[3];
	return viewPos.xyz / viewPos.w;
}
// the DH water's ray trace (DH_translucent.fsh doScreenSpaceReflectiom), through the quarter-res DH depth
vec3 EH_rayTraceDH(vec3 dir, vec3 position, float dither, float quality) {
	float biasAmount = 0.001;
	vec3 clipPosition = EH_DH_toClipSpace3(position);
	float rayLength = ((position.z + dir.z * dhFarPlane * sqrt(3.)) > -dhNearPlane) ? (-dhNearPlane - position.z) / dir.z : dhFarPlane * sqrt(3.);
	vec3 direction = EH_DH_toClipSpace3(position + dir * rayLength) - clipPosition;
	vec3 maxLengths = (step(0.0, direction) - clipPosition) / direction;
	float mult = min(min(maxLengths.x, maxLengths.y), maxLengths.z);
	vec3 stepv = direction * mult / quality;
	clipPosition.xy *= RENDER_SCALE;
	stepv.xy *= RENDER_SCALE;
	vec3 spos = clipPosition + stepv * dither;
	spos.xy += texelSize * 0.5;
	float minZ = spos.z - 0.00025 / EH_DH_ld(spos.z);
	float maxZ = spos.z;
	vec3 EH_prev = spos;
	for (int i = 0; i <= int(quality); i++) {
		if (spos.x < 0 || spos.x > 1 || spos.y < 0 || spos.y > 1) return vec3(1.1);
		float sampleDepth = sqrt(texelFetch2D(colortex12, ivec2(spos.xy / texelSize / 4), 0).a / 65000.0);
		float sp = EH_DH_invLinZ(sampleDepth);
		// only what the first trace cannot see: pixels without real terrain (the LOD world). The quarter-res depth holds
		// the real world too, and at this trace's tolerance (made for kilometres) every ray passing behind a near tree
		// "hit" it: the leaves over a shore smeared down across the water under them (R103)
		// (R114) and only a surface the ray really runs into, see DH_translucent below
		if (sp < max(minZ, maxZ) && sp > min(minZ, maxZ) && sampleDepth > EH_DH_ld(EH_prev.z) * 0.97
			&& texelFetch2D(depthtex1, ivec2(spos.xy / texelSize), 0).x >= 1.0) {
			vec3 EH_a = EH_prev, EH_b = spos;
			float EH_db = sampleDepth;
			for (int j = 0; j < 5; j++) {
				vec3 EH_m = (EH_a + EH_b) * 0.5;
				float EH_dm = sqrt(texelFetch2D(colortex12, ivec2(EH_m.xy / texelSize / 4), 0).a / 65000.0);
				if (EH_dm < EH_DH_ld(EH_m.z)) { EH_b = EH_m; EH_db = EH_dm; } else { EH_a = EH_m; }
			}
			if (EH_db > EH_DH_ld(EH_a.z) * 0.97) return vec3(EH_b.xy / RENDER_SCALE, EH_DH_invLinZ(EH_db));
		}
		minZ = maxZ - biasAmount / EH_DH_ld(spos.z);
		maxZ += stepv.z;
		EH_prev = spos;
		spos += stepv;
	}
	return vec3(1.1);
}
#endif
'''

# R114: the LOD water's own reflection trace (DH_translucent.fsh). A hit was "the surface under this sample lies
# anywhere nearer than the ray" (the bias, 0.001 / linear depth, is the whole depth range out there): a ray passing
# BEHIND something that floats - an island, a tree's crown over a shore - hit it all the way along: the thing smeared
# down the water under it, a column several times its height. A hit must be a surface the ray runs into: not nearer
# than the ray already was one step before (3 % of the distance), found between the two steps by halving, and still
# there at the crossing.
# R116 ("holes in caves, only visible through water"): the fog Bliss draws inside water seen from outside
# (fogBehindTranslucent_pass.fsh) is lit by the sun wherever its shadow map does not reach - beyond the shadow
# distance (128 blocks) every sample counts as sunlit. Its only guard is "caveDetection" (the game's cave mood
# climbing while the eye is in the dark) - off in a cavern lit by glow berries. Water more than 128 blocks away in a
# big cave glowed pale blue in daylight: a "hole" between the stalagmites (test world eh-user-45, 249 -13 77;
# with the stock pack and Extreme Horizons off too; sky light 0 everywhere there, gone at night). Outside the shadow
# map the samples now take the water surface's own sky light - what the water's surface shader already falls back
# to (LM_shadowMapFallback). And with LODs: "nothing real behind the water -> full sky light" only for LOD water
# (which has no light to read here), and for that only when the eye is not in the dark.
FOGT = 'shaders/dimensions/fogBehindTranslucent_pass.fsh'
FOGT_FN_OLD = 'vec4 waterVolumetrics_test('
FOGT_FN_NEW = '''// Bliss Extreme Horizons Support (R116): the sun's share where the shadow map has nothing to say
float EH_lmShadow = 1.0;
vec4 waterVolumetrics_test('''
FOGT_SH_OLD = 'vec3 sh = vec3(1.0);'
FOGT_SH_NEW = 'vec3 sh = vec3(EH_lmShadow);'
FOGT_LM_OLD = 'if(z >= 1.0) lightmap.y = 0.99;'
FOGT_LM_NEW = 'if(z >= 1.0 && z0 >= 1.0) lightmap.y = 0.99 * clamp(float(eyeBrightnessSmooth.y) / 60.0, 0.0, 1.0);'
FOGT_CALL_OLD = 'if(iswater) underwaterVlFog = waterVolumetrics_test('
FOGT_CALL_NEW = '''EH_lmShadow = min(max(lightmap.y-0.8, 0.0) * 25.0, 1.0);
		if(iswater) underwaterVlFog = waterVolumetrics_test('''
DHW = 'shaders/dimensions/DH_translucent.fsh'
# R115: Bliss lights LOD water as if all of it lay under the open sky: where its reflection trace finds nothing it
# mirrors the sky, and the sun glints on it, whatever the water's own sky light. Fine for seas; the LOD water of a
# cave (a waterfall in a cavern, drawn where it stands in for the real one) shone white and blue in the dark. The
# real water's shader (all_translucent.fsh) fades both out with the sky light ("indoors"): the same here, from the
# light the LOD carries.
DHW_SKY_OLD = 'Reflections_Final = mix(BackgroundReflection, Reflections.rgb, Reflections.a) * fresnel;'
DHW_SKY_NEW = '''// Bliss Extreme Horizons Support (R115): no sky in the water of a cave
		float EH_indoors = pow(1.0-pow(1.0-min(max(lightmapCoords.y-0.6,0.0)*3.0,1.0),0.5),2.0);
		Reflections_Final = mix(mix(FinalColor, BackgroundReflection, EH_indoors), Reflections.rgb, Reflections.a) * fresnel;'''
DHW_SUN_OLD = 'Reflections_Final += SunReflection;'
DHW_SUN_NEW = 'Reflections_Final += SunReflection * EH_indoors;'
DHW_DECL_OLD = '''	float minZ = spos.z - 0.00025 / DH_ld(spos.z);
	float maxZ = spos.z;
'''
DHW_DECL_NEW = DHW_DECL_OLD + '''	vec3 EH_prev = spos;
'''
DHW_OLD = '''		if(sp < max(minZ, maxZ) && sp > min(minZ, maxZ)) return vec3(spos.xy/RENDER_SCALE,sp);

		minZ = maxZ - biasAmount / DH_ld(spos.z);
		maxZ += stepv.z;

		spos += stepv;
'''
DHW_NEW = '''		// Bliss Extreme Horizons Support (R114): only a surface the ray really runs into
		if(sp < max(minZ, maxZ) && sp > min(minZ, maxZ) && sampleDepth > DH_ld(EH_prev.z) * 0.97) {
			vec3 EH_a = EH_prev, EH_b = spos;
			float EH_db = sampleDepth;
			for (int j = 0; j < 5; j++) {
				vec3 EH_m = (EH_a + EH_b) * 0.5;
				float EH_dm = sqrt(texelFetch2D(colortex12,ivec2(EH_m.xy/texelSize/4),0).a/65000.0);
				if (EH_dm < DH_ld(EH_m.z)) { EH_b = EH_m; EH_db = EH_dm; } else { EH_a = EH_m; }
			}
			if (EH_db > DH_ld(EH_a.z) * 0.97) return vec3(EH_b.xy/RENDER_SCALE, invLinZ(EH_db));
		}

		minZ = maxZ - biasAmount / DH_ld(spos.z);
		maxZ += stepv.z;

		EH_prev = spos;
		spos += stepv;
'''

OLD_HEADER = '''
uniform float dhFarPlane;

#include "/lib/DistantHorizons_projections.glsl"
'''

OLD_SSR = '''					if (previousPosition.x > 0.0 && previousPosition.y > 0.0 && previousPosition.x < 1.0 && previousPosition.x < 1.0) {
						Reflections.a = 1.0;
						Reflections.rgb = texture2D(colortex5, previousPosition.xy).rgb * Metals;
					}
				}
'''
# the original has a trailing space after the first assignment
OLD_SSR = OLD_SSR.replace("Reflections.a = 1.0;" + chr(10), "Reflections.a = 1.0;" + chr(32) + chr(10), 1)
NEW_SSR = OLD_SSR.rstrip('\n') + '''
				#ifdef DISTANT_HORIZONS
				else {
					// missed the real world: the LOD world (beyond the render distance) - what Bliss' DH water reflects
					vec3 rtDH = EH_rayTraceDH(reflectedVector, viewPos.xyz, interleaved_gradientNoise_temporal(), mix(5.0, float(SSR_STEPS), fresnel));
					if (rtDH.z < 1.0) {
						vec3 previousPosition = mat3(gbufferModelViewInverse) * EH_DH_toScreenSpace(rtDH) + gbufferModelViewInverse[3].xyz + cameraPosition - previousCameraPosition;
						previousPosition = mat3(gbufferPreviousModelView) * previousPosition + gbufferPreviousModelView[3].xyz;
						previousPosition.xy = projMAD(dhPreviousProjection, previousPosition).xy / -previousPosition.z * 0.5 + 0.5;
						if (previousPosition.x > 0.0 && previousPosition.y > 0.0 && previousPosition.x < 1.0 && previousPosition.y < 1.0) {
							Reflections.a = 1.0;
							Reflections.rgb = texture2D(colortex5, previousPosition.xy).rgb * Metals;
						}
					}
				}
				#endif
'''

with zipfile.ZipFile(src) as zin, zipfile.ZipFile(dst, 'w', zipfile.ZIP_DEFLATED) as zout:
    for item in zin.infolist():
        data = zin.read(item.filename)
        if item.filename == SETTINGS:
            s = data.decode('utf-8')
            assert s.count(STORM_ON) == 1, 'End storm setting not found'
            data = s.replace(STORM_ON, STORM_OFF).encode('utf-8')
        if item.filename == COMPOSITE1:
            s = data.decode('utf-8')
            crlf = chr(13) + chr(10) in s
            s = s.replace(chr(13) + chr(10), chr(10))
            assert s.count(LATE_OLD) == 1, 'lighting depth not found'
            assert s.count(SSRT_OLD) == 1, 'contact shadow test not found'
            s = s.replace(LATE_OLD, LATE_NEW).replace(SSRT_OLD, SSRT_NEW)
            if crlf:
                s = s.replace(chr(10), chr(13) + chr(10))
            data = s.encode('utf-8')
        if item.filename == SOLID:
            s = data.decode('utf-8')
            crlf = chr(13) + chr(10) in s
            s = s.replace(chr(13) + chr(10), chr(10))
            assert s.count(ALPHA_OLD) == 1, 'terrain alpha cut not found'
            assert s.count(TEX_OLD) == 1, 'albedo sample not found'
            s = s.replace(ALPHA_OLD, ALPHA_NEW).replace(TEX_OLD, TEX_NEW)
            if crlf:
                s = s.replace(chr(10), chr(13) + chr(10))
            data = s.encode('utf-8')
        if item.filename == FOGT:
            s = data.decode('utf-8')
            crlf = chr(13) + chr(10) in s
            s = s.replace(chr(13) + chr(10), chr(10))
            for old, new in ((FOGT_FN_OLD, FOGT_FN_NEW), (FOGT_SH_OLD, FOGT_SH_NEW), (FOGT_LM_OLD, FOGT_LM_NEW), (FOGT_CALL_OLD, FOGT_CALL_NEW)):
                assert s.count(old) == 1, 'water fog: not found: ' + old
                s = s.replace(old, new)
            if crlf:
                s = s.replace(chr(10), chr(13) + chr(10))
            data = s.encode('utf-8')
        if item.filename == DHW:
            s = data.decode('utf-8')
            crlf = chr(13) + chr(10) in s
            s = s.replace(chr(13) + chr(10), chr(10))
            assert s.count(DHW_DECL_OLD) == 1, 'LOD water trace start not found'
            assert s.count(DHW_OLD) == 1, 'LOD water trace hit test not found'
            assert s.count(DHW_SKY_OLD) == 1, 'LOD water sky reflection not found'
            assert s.count(DHW_SUN_OLD) == 1, 'LOD water sun reflection not found'
            s = s.replace(DHW_DECL_OLD, DHW_DECL_NEW).replace(DHW_OLD, DHW_NEW)
            s = s.replace(DHW_SKY_OLD, DHW_SKY_NEW).replace(DHW_SUN_OLD, DHW_SUN_NEW)
            if crlf:
                s = s.replace(chr(10), chr(13) + chr(10))
            data = s.encode('utf-8')
        if item.filename == TARGET:
            s = data.decode('utf-8')
            crlf = chr(13) + chr(10) in s
            s = s.replace(chr(13) + chr(10), chr(10))
            assert s.count(OLD_HEADER) == 1, 'header not found'
            assert s.count(OLD_SSR) == 1, 'ssr block not found'
            s = s.replace(OLD_HEADER, HELPERS).replace(OLD_SSR, NEW_SSR)
            if crlf:
                s = s.replace(chr(10), chr(13) + chr(10))
            data = s.encode('utf-8')
        zout.writestr(item, data)
print('wrote', dst)
