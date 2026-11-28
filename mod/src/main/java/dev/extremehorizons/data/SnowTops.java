package dev.extremehorizons.data;

/**
 * Thin snow - a snow layer (1-7 of its 8 layers, the material Blocks.SNOW) on a block - folded into the block under it.
 * The LOD draws every opaque voxel as a full cube, so a snow layer was a whole white block on top of the ground or of
 * every leaf block of a snowy spruce: snowy forests came out white instead of green with white tops (real vs LOD in a
 * Big Globe taiga: +46 luma). Run on a finished node volume, before meshing, whatever made it (Big Globe's columns,
 * real chunks, the forest): idempotent.
 * <p>
 * Level 0 (a voxel is a block): the block under the layer becomes its snow-topped variant (MaterialRegistry.snowyOf:
 * snow's texture on top, its own sides) and the layer becomes the air it mostly is, lit like the air above it.
 * Coarser levels: the voxel the layer lies in holds the ground under it too (the layer won the voxel as its highest
 * block); it becomes that ground, snow-topped - the voxel's volume stays. Full snow blocks are not snow layers: kept.
 */
public final class SnowTops {
	private SnowTops() {
	}

	public static void apply(NodeVolume vol) {
		MaterialRegistry mats = MaterialRegistry.get();
		int[] d = vol.data;
		int h = vol.heightVoxels, plane = NodeVolume.PLANE;
		boolean blocks = vol.level == 0;
		int snowId = mats.snowLayerId(); // once: a volatile read per voxel was most of this pass
		if (snowId == 0) {
			return;
		}
		// row by row, top down: walking each column down jumped a whole plane (4.6 KB) per voxel - a cache miss each,
		// 11% of a node's build
		for (int py = h - 1; py >= Math.max(1, vol.solidFloor); py--) {
			for (int c = 0; c < plane; c++) {
				int idx = c + py * plane, v = d[idx], m = Voxel.material(v);
				if (m != snowId) {
					continue;
				}
				int below = d[idx - plane], bm = Voxel.material(below);
				if (bm == 0 || mats.classOf(bm) != MaterialRegistry.CLASS_OPAQUE) {
					continue; // nothing solid under it (a stand-in tree's snow at its edge): left as it is
				}
				int topped = (below & ~Voxel.MATERIAL_MASK) | mats.snowyOf(bm);
				if (blocks) {
					d[idx - plane] = topped;
					int above = py + 1 < h ? d[idx + plane] : Voxel.SKY_AIR;
					d[idx] = Voxel.material(above) == 0 ? above & Voxel.LIGHT_MASK : Voxel.SKY_AIR;
				} else {
					d[idx] = (topped & Voxel.SURFACE_MASK) | (v & Voxel.LIGHT_MASK);
				}
			}
		}
	}
}
