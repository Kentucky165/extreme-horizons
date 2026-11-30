// Plant quads (level 0, a voxel is a block): where each corner of a plant plane goes and which part of which sprite
// it shows. Shared by lod.vsh and the shaderpack path (DhProgram reads this file into the pack's vertex stage), so both
// draw every plant exactly alike - the shaderpack's depth and colour passes need bit-identical positions.
//
// Quad word w0: x(5) y(5) z(5), payload bits 15-24, face 6 in bits 25-27 (LodManager.yRange reads it from every quad;
// crosses keep their vertical offset there, xor 12 so "none" still reads 6), kind in bits 28-31:
//   0, 1   crossed planes like vanilla's cross.json, corner to corner (bamboo leaves: unrotated, EH_PF_PLUS).
//          15-18 / 20-23 the random x / z offset nibbles, 19 has an offset, 24-27 the vertical offset ^ 12
//          (round(-y / 0.2 * 15): short grass, ferns, dry grass, small dripleaf). Without an offset (19 clear)
//          20-23 = how many more blocks the planes stand tall (kelp: one pair per stalk); the sprite repeats per
//          block (tex.y runs past 1, the fragment stage wraps it)
//   2      flat on the floor (lily pads, carpets, leaf litter, flowerbeds): 15-18 height in quarter pixels, 19 one
//          quadrant only, 20-21 the blockstate's y rotation (90 degree steps), 22-23 the quadrant (x | z << 1, unrotated)
//   3..8   on a wall -X +X -Z +Z, the ceiling, the floor (vines, lichen); inset from the material (EH_PF_THIN)
//   9      crop.json's planes (wheat, carrots...): 15-16 which of x 0.25, x 0.75, z 0.25, z 0.75
//   10     the sunflower's head (sunflower_top.json), offset like the cross
//   11     a bamboo stalk: the two diagonals of vanilla's 2 / 3 pixel column, offset like the cross, 24 which diagonal
//   12..14 small dripleaf's three leaf pads, offset x / z like the cross, rotation bit 0 in 19 and bit 1 in 24
//   15     a chorus plant's stem, 8 pixels thick: 15-18 which piece (0 1 2 right through along x y z; 3 4 the half
//          towards -x +x, 5 6 -y +y, 7 8 -z +z; 9 the knob of a plant joined nowhere), 24 which of its two diagonals
//
// flags: the material's info.x (MaterialTable). rel0: the camera-relative position of the voxel's min corner.
// Out: l = the corner inside the voxel (blocks), tex = 0..1 across the sprite rect, rect = which of the material's
// rects (0 top, 1 side, 2 bottom, 3 overlay).

const uint EH_PF_NO_SHADE = 4u;          // the model's quads have shade off: no vanilla face shading
const uint EH_PF_THIN = 8u;              // glow lichen, sculk vein, resin clump: 0.1 / 16 off the wall (vines 0.8 / 16)
const uint EH_PF_PLUS = 1u << 28;        // crossed planes along x and z (bamboo leaves), not corner to corner
const uint EH_PF_THICK = 1u << 29;       // bamboo 3 pixels thick, else 2

vec2 eh_plantRotY(vec2 m, uint r) {
	// a blockstate's "y" rotation about the block's centre: 90 turns north to east
	if (r == 1u) return vec2(1.0 - m.y, m.x);
	if (r == 2u) return vec2(1.0) - m;
	if (r == 3u) return vec2(m.y, 1.0 - m.x);
	return m;
}

// R152: plants farther than this from the camera (blocks) are not drawn (0: all are) - a grass blade there covers a
// pixel or two, and tiny triangles cost the GPU most. In the plant function itself: every pass (the pack's colour,
// depth and shadow passes too) drops the same ones. 320: past the real chunks of render distance 12 (192) the LOD's
// grass carries on for 128 blocks - all of it cost 0.4-0.5 ms a frame (1.0.6 404 fps standing, with every plant 346)
#define EH_PLANT_FAR 320.0

void eh_plantVertex(uint w0, uint corner, uint flags, vec3 rel0, out vec3 l, out vec2 tex, out uint rect) {
	if (EH_PLANT_FAR > 0.0 && dot(rel0, rel0) > EH_PLANT_FAR * EH_PLANT_FAR) {
		// (every corner on one point: no area, nothing rasterized)
		l = vec3(0.5, 0.0, 0.5);
		tex = vec2(0.0);
		rect = 1u;
		return;
	}
	vec2 c = vec2(corner == 1u || corner == 2u ? 1.0 : 0.0, corner >= 2u ? 1.0 : 0.0);
	uint kind = w0 >> 28u;
	vec3 off = vec3(0.0);
	bool hasOff = ((w0 >> 19u) & 1u) != 0u && (kind <= 1u || kind == 10u || kind == 11u);
	if (hasOff || kind >= 12u) {
		// the block's random offset, as vanilla places it (dripleaf pads always have one: bit 19 is their rotation)
		off.x = (float((w0 >> 15u) & 15u) / 15.0 - 0.5) * 0.5;
		off.z = (float((w0 >> 20u) & 15u) / 15.0 - 0.5) * 0.5;
	}
	// upright planes: the sprite upright, v = 0 at the top
	tex = vec2(c.x, 1.0 - c.y);
	rect = 1u;
	if (kind <= 1u) {
		off.y = -float(((w0 >> 24u) & 15u) ^ 12u) / 15.0 * 0.2;
		uint hp = (flags >> 24u) & 15u;
		float h = hp == 0u ? 1.0 : float(hp) / 16.0;
		if (!hasOff) {
			float tall = float((w0 >> 20u) & 15u);
			h += tall;
			tex.y *= 1.0 + tall;
		}
		// a = the end where u = 0 seen from the front (n's side); vanilla draws each plane's other side as a second
		// face with the same uvs, so from behind the sprite is not mirrored either
		vec2 a, b, n;
		if ((flags & EH_PF_PLUS) != 0u) {
			a = kind == 0u ? vec2(0.05, 0.5) : vec2(0.5, 0.05);
			b = kind == 0u ? vec2(0.95, 0.5) : vec2(0.5, 0.95);
			n = kind == 0u ? vec2(0.0, 1.0) : vec2(-1.0, 0.0);
		} else {
			a = kind == 0u ? vec2(0.05, 0.95) : vec2(0.05, 0.05);
			b = kind == 0u ? vec2(0.95, 0.05) : vec2(0.95, 0.95);
			n = kind == 0u ? vec2(1.0, 1.0) : vec2(-1.0, 1.0);
		}
		vec2 p = mix(a, b, c.x);
		l = vec3(p.x, c.y * h, p.y);
		// the camera is at 0: behind the plane when its centre lies along n
		vec3 centre = rel0 + vec3(0.5, 0.5 * h, 0.5) + off;
		if (dot(vec3(n.x, 0.0, n.y), centre) > 0.0) {
			tex.x = 1.0 - c.x;
		}
	} else if (kind == 2u) {
		float y = float((w0 >> 15u) & 15u) / 64.0;
		vec2 lo = vec2(0.0), size = vec2(1.0);
		if (((w0 >> 19u) & 1u) != 0u) {
			uint qd = (w0 >> 22u) & 3u;
			lo = vec2(float(qd & 1u), float(qd >> 1u)) * 0.5;
			size = vec2(0.5);
		}
		// the unrotated model maps the sprite u = x, v = z (top and bottom face alike); the rotation turns both
		vec2 m = lo + c * size;
		vec2 p = eh_plantRotY(m, (w0 >> 20u) & 3u);
		l = vec3(p.x, y, p.y);
		tex = m;
		rect = 0u;
	} else if (kind <= 8u) {
		float inset = (flags & EH_PF_THIN) != 0u ? 0.1 / 16.0 : 0.8 / 16.0;
		if (kind == 3u) l = vec3(inset, c.y, c.x);
		else if (kind == 4u) l = vec3(1.0 - inset, c.y, 1.0 - c.x);
		else if (kind == 5u) l = vec3(1.0 - c.x, c.y, inset);
		else if (kind == 6u) l = vec3(c.x, c.y, 1.0 - inset);
		else if (kind == 7u) l = vec3(c.x, 1.0 - inset, c.y);
		else l = vec3(c.x, inset, c.y);
		if (kind >= 7u) {
			tex = c; // as seen from above
		}
	} else if (kind == 9u) {
		// crop.json: full width, 1 pixel into the ground; each plane's two faces share one mapping (no flip)
		uint which = (w0 >> 15u) & 3u;
		float y = c.y - 1.0 / 16.0;
		if (which == 0u) l = vec3(0.25, y, c.x);
		else if (which == 1u) l = vec3(0.75, y, 1.0 - c.x);
		else if (which == 2u) l = vec3(1.0 - c.x, y, 0.25);
		else l = vec3(c.x, y, 0.75);
	} else if (kind == 10u) {
		// sunflower_top.json's head: x 9.6, y -1..15, z 1..15 (pixels), turned 22.5 degrees about z around the
		// block's centre and rescaled; the front sprite faces east and up, the back sprite the other way
		vec2 xy = mix(vec2(0.833, -0.02108), vec2(0.41878, 0.97892), c.y);
		l = vec3(xy.x, xy.y, 0.0625 + c.x * 0.875);
		vec3 centre = rel0 + vec3(0.62589, 0.47892, 0.5) + off;
		bool front = dot(vec3(0.92388, 0.38268, 0.0), centre) < 0.0;
		tex.x = front ? 1.0 - c.x : c.x;
		rect = front ? 0u : 2u;
	} else if (kind == 11u) {
		// as wide as the square column from every side, with the column's strip of the sprite (overlay rect)
		float e = (flags & EH_PF_THICK) != 0u ? 1.5 / 16.0 : 1.0 / 16.0;
		bool second = ((w0 >> 24u) & 1u) != 0u;
		vec2 a = vec2(0.5 - e, second ? 0.5 - e : 0.5 + e);
		vec2 p = a + vec2(2.0 * e, second ? 2.0 * e : -2.0 * e) * c.x;
		l = vec3(p.x, c.y, p.y);
		rect = 3u;
	} else if (kind == 15u) {
		// chorus_plant*.json: a beam from 4 to 12 pixels, the middle half of the sprite across it; as the bamboo's
		// column its two diagonals, as wide as the beam from every side
		uint seg = (w0 >> 15u) & 15u;
		bool second = ((w0 >> 24u) & 1u) != 0u;
		uint axis = 1u;
		float a0 = 0.25, a1 = 0.75;
		if (seg <= 2u) {
			axis = seg;
			a0 = 0.0;
			a1 = 1.0;
		} else if (seg <= 8u) {
			axis = (seg - 3u) >> 1u;
			bool pos = ((seg - 3u) & 1u) != 0u;
			a0 = pos ? 0.25 : 0.0;
			a1 = pos ? 1.0 : 0.75;
		}
		float t = mix(a0, a1, c.y);
		vec2 d = vec2(0.25, second ? 0.25 : 0.75) + vec2(0.5, second ? 0.5 : -0.5) * c.x;
		l = axis == 0u ? vec3(t, d.x, d.y) : (axis == 1u ? vec3(d.x, t, d.y) : vec3(d.x, d.y, t));
		tex = vec2(0.25 + 0.5 * c.x, 1.0 - t);
	} else {
		// small_dripleaf_top.json's pads (7 x 7 pixels at 3, 8.02 and 12.02 up), the top rect = the sprite's leaf quarter
		uint pad = kind - 12u;
		vec3 lo = pad == 0u ? vec3(8.0, 3.0, 8.0) : (pad == 1u ? vec3(1.0, 8.02, 1.0) : vec3(1.0, 12.02, 8.0));
		vec2 m = (lo.xz + c * 7.0) / 16.0;
		vec2 p = eh_plantRotY(m, ((w0 >> 19u) & 1u) | (((w0 >> 24u) & 1u) << 1u));
		l = vec3(p.x, lo.y / 16.0, p.y);
		tex = pad == 0u ? vec2(1.0) - c : c;
		rect = 0u;
	}
	l += off;
}
