package dev.extremehorizons.gen;

import dev.extremehorizons.data.BiomeRegistry;
import dev.extremehorizons.data.Levels;
import dev.extremehorizons.data.MaterialRegistry;
import dev.extremehorizons.data.NodeVolume;
import dev.extremehorizons.data.Voxel;
import java.util.List;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import org.jspecify.annotations.Nullable;

/**
 * Far terrain of a superflat world (R106): every column is the preset's layers, so a node is one voxel column per
 * level, worked out once and copied into all of its columns. Without it a flat world had no generated LODs at all
 * (it has no noise router for {@link SeedContext}): the horizon filled in only as fast as whole tiles of real chunks
 * could be generated, eight chunks at a time. Structures (a preset's villages) still come from those tiles.
 */
public final class FlatSource implements NodeSource {
	private final int minY, maxY;
	/** per block row from minY: material id (0 air) */
	private final int[] rows;
	private final int biome;
	/** per level: the voxel column (padded rows), made on first use */
	private final int[][] columns = new int[Levels.MAX_LEVELS][];
	private final int[] tops = new int[Levels.MAX_LEVELS];

	private FlatSource(ServerLevel level, FlatLevelSource gen) {
		this.minY = level.getMinY();
		this.maxY = level.getMaxY() + 1;
		MaterialRegistry mats = MaterialRegistry.get();
		List<BlockState> layers = gen.settings().getLayers();
		rows = new int[maxY - minY];
		for (int i = 0; i < layers.size() && i < rows.length; i++) {
			BlockState st = layers.get(i);
			rows[i] = st == null || st.isAir() ? 0 : mats.idOf(st);
		}
		biome = BiomeRegistry.get().indexOf(gen.settings().getBiome());
	}

	public static @Nullable FlatSource create(ServerLevel level) {
		return level.getChunkSource().getGenerator() instanceof FlatLevelSource flat ? new FlatSource(level, flat) : null;
	}

	@Override
	public String name() {
		return "flat world layers";
	}

	private int[] column(int level, int sectionMin, int heightVoxels) {
		int[] col = columns[level];
		if (col != null && col.length == heightVoxels) {
			return col;
		}
		synchronized (columns) {
			MaterialRegistry mats = MaterialRegistry.get();
			int s = 1 << level;
			col = new int[heightVoxels];
			java.util.Arrays.fill(col, Voxel.SKY_AIR);
			int base = sectionMin * Levels.SECTION - 1; // world voxel row of padded row 0
			int top = Integer.MIN_VALUE;
			for (int py = 0; py < heightVoxels; py++) {
				int y0 = (base + py) * s;
				int solid = 0, water = 0, topSolid = 0, topWater = 0, any = 0;
				for (int y = y0; y < y0 + s; y++) {
					int m = y >= minY && y < maxY ? rows[y - minY] : 0;
					if (m == 0) {
						continue;
					}
					byte c = mats.classOf(m);
					if (c == MaterialRegistry.CLASS_OPAQUE) {
						solid++;
						topSolid = m;
					} else if (c == MaterialRegistry.CLASS_WATER) {
						water++;
						topWater = m;
					} else if (s == 1) {
						any = m; // level 0: a plant layer as it is
					}
				}
				// the rule the real chunks are reduced by: solid when half its blocks are, the look of its highest block
				if (solid * 2 >= s && solid > 0) {
					col[py] = mats.voxel(topSolid, biome, 0);
					top = Math.max(top, y0 + s - 1);
				} else if ((solid + water) * 2 >= s && water > 0) {
					col[py] = mats.voxel(topWater, biome, 15);
				} else if (any != 0) {
					col[py] = mats.voxel(any, biome, 15);
				}
			}
			tops[level] = top;
			columns[level] = col;
			return col;
		}
	}

	@Override
	public void generate(int level, int nx, int nz, NodeVolume vol) {
		int sectionMin = Levels.minSectionY(level, minY);
		vol.reset(level, nx, nz, sectionMin, Levels.maxSectionY(level, maxY) - sectionMin);
		int[] col = column(level, sectionMin, vol.heightVoxels);
		int[] data = vol.data;
		final int plane = NodeVolume.PLANE;
		for (int py = 0; py < col.length; py++) {
			int v = col[py];
			if (v != Voxel.SKY_AIR) {
				java.util.Arrays.fill(data, py * plane, (py + 1) * plane, v);
			}
		}
		if (tops[level] != Integer.MIN_VALUE) {
			vol.groundMin = tops[level];
			vol.groundMax = tops[level];
		}
		vol.exactTrees = true; // (nothing grows in the prediction: nothing to wait for)
		vol.computeSectionStates(MaterialRegistry.get().classes());
	}
}
