package dev.extremehorizons.mesh;

/**
 * Quads of one section: {@code quads} holds 2 ints per quad, opaque faces 0..5, then water, then plants.
 * {@code counts[0..5]} = opaque quads per face direction, {@code counts[6]} = water quads, {@code counts[7]} = plant
 * quads (level 0 only).
 * A section has up to three meshes, one per {@link #kind}: what is always drawn, what only a camera inside a cave can
 * see (faces of the cave region) and what stands in for the cave region when the camera is outside (its caps).
 */
public record SectionMesh(int sectionY, int[] quads, int[] counts, int kind, int bounds) {
	/** drawn always */
	public static final int KIND_MAIN = 0;
	/** drawn only when the camera is in a cave */
	public static final int KIND_CAVE = 1;
	/** drawn only when the camera is outside: the cave region seen as the solid stone it stands for */
	public static final int KIND_CAP = 2;
	/** entries of {@link #counts} */
	public static final int COUNTS = 8;

	public SectionMesh(int sectionY, int[] quads, int[] counts) {
		this(sectionY, quads, counts, KIND_MAIN);
	}

	public SectionMesh(int sectionY, int[] quads, int[] counts, int kind) {
		this(sectionY, quads, counts, kind, bounds(quads, counts));
	}

	/**
	 * R128: the voxel box the quads lie in, for the section cull (cull.comp tests it instead of the whole section: a
	 * far section's terrain is a thin layer, the 32 voxel tall box reached into the sky and was almost never hidden).
	 * Packed for the section record's kind word (bits 2-31, LodRenderer.setSection): x0, 32 - x1, y0, 32 - y1, z0,
	 * 32 - z1, 5 bits each; 0 = the whole section (no quads, plants - their planes leave the voxel grid - or anything
	 * outside 0..32). Water and lava surfaces that move within their voxel get their margin in the shader.
	 */
	public static int bounds(int[] q, int[] counts) {
		if (counts.length > 7 && counts[7] > 0) {
			return 0;
		}
		int n = q.length >> 1;
		if (n == 0) {
			return 0;
		}
		int x0 = 32, y0 = 32, z0 = 32, x1 = 0, y1 = 0, z1 = 0;
		for (int i = 0; i < n; i++) {
			int w0 = q[i * 2];
			int x = w0 & 31, y = (w0 >> 5) & 31, z = (w0 >> 10) & 31;
			int du = ((w0 >> 15) & 31) + 1, dv = ((w0 >> 20) & 31) + 1;
			int face = (w0 >> 25) & 7, pos = face & 1;
			// as lod.vsh places the corners
			int ax0, ax1, ay0, ay1, az0, az1;
			if (face < 2) {
				ax0 = ax1 = x + pos;
				ay0 = y;
				ay1 = y + dv;
				az0 = z;
				az1 = z + du;
			} else if (face < 4) {
				ax0 = x;
				ax1 = x + du;
				ay0 = ay1 = y + pos;
				az0 = z;
				az1 = z + dv;
			} else {
				ax0 = x;
				ax1 = x + du;
				ay0 = y;
				ay1 = y + dv;
				az0 = az1 = z + pos;
			}
			x0 = Math.min(x0, ax0);
			y0 = Math.min(y0, ay0);
			z0 = Math.min(z0, az0);
			x1 = Math.max(x1, ax1);
			y1 = Math.max(y1, ay1);
			z1 = Math.max(z1, az1);
		}
		if (x1 > 32 || y1 > 32 || z1 > 32) {
			return 0;
		}
		// a flat box at 0 or 32 one voxel deep (the fields hold 0..31)
		x0 = Math.min(x0, 31);
		y0 = Math.min(y0, 31);
		z0 = Math.min(z0, 31);
		x1 = Math.max(x1, 1);
		y1 = Math.max(y1, 1);
		z1 = Math.max(z1, 1);
		return x0 | (32 - x1) << 5 | y0 << 10 | (32 - y1) << 15 | z0 << 20 | (32 - z1) << 25;
	}

	public int quadCount() {
		return quads.length >> 1;
	}
}
