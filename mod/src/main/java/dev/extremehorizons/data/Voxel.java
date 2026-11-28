package dev.extremehorizons.data;

/**
 * A voxel is one int: material(16) | biome(8) | skylight(4) | blocklight(4).
 * Material 0 is air whatever the other bits say (air voxels carry the light that lights neighbouring faces).
 */
public final class Voxel {
	public static final int MATERIAL_MASK = 0xFFFF;
	public static final int BIOME_SHIFT = 16;
	public static final int SKY_SHIFT = 24;
	public static final int BLOCK_SHIFT = 28;
	public static final int LIGHT_MASK = 0xFF000000;
	public static final int SURFACE_MASK = 0x00FFFFFF;

	/** air with full sky light: the default for everything above the terrain */
	public static final int SKY_AIR = 15 << SKY_SHIFT;
	/**
	 * water surface code (the top water voxel's block-light nibble) for "this surface is the sea": the top face is drawn
	 * at exactly the sea's surface (sea level - 1/9) at every level. Other codes are a signed offset in 16ths of a voxel,
	 * which cannot land on the same height at every level (voxels of 16+ blocks move in whole blocks) and left slits
	 * between the water of neighbouring levels.
	 */
	public static final int WATER_AT_SEA = 8;

	private Voxel() {
	}

	public static int of(int material, int biome, int sky, int block) {
		return material | (biome << BIOME_SHIFT) | (sky << SKY_SHIFT) | (block << BLOCK_SHIFT);
	}

	public static int material(int v) {
		return v & MATERIAL_MASK;
	}

	public static int biome(int v) {
		return (v >>> BIOME_SHIFT) & 0xFF;
	}

	public static int sky(int v) {
		return (v >>> SKY_SHIFT) & 0xF;
	}

	public static int block(int v) {
		return (v >>> BLOCK_SHIFT) & 0xF;
	}
}
