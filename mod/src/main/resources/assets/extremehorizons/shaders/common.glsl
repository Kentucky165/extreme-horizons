// shared declarations (included after #version)

struct Section {
	ivec4 origin;     // xyz = world block coords of the section's min corner, w = level | flags << 8
	uvec4 counts;     // x = quad base, y = faces 0|1, z = faces 2|3, w = faces 4|5 (16 bit each)
	uvec4 extra;      // x = water quads, y = kind (bits 0-1: 0 always, 1 cave camera only, 2 outside camera only) | the box
	                  // the quads lie in << 2 (SectionMesh.bounds), z = plant quads,
	                  // w = level cross-fade: mode (bits 0-1: 1 fading in, 2 fading out) | start ms (& 0x3FFFFFFF) << 2
};

#define SECTION_FLAG_COVERED 1u
#define SECTION_FLAG_PARTIAL 2u

layout(std430, binding = 20) readonly buffer EhSections { Section sections[]; };
