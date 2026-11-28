package dev.extremehorizons.compat.bigglobe;

import builderb0y.bigglobe.ClientState;
import builderb0y.bigglobe.columns.scripted.ScriptedColumn;
import dev.extremehorizons.data.BiomeRegistry;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

/**
 * Big Globe tints grass, leaves and water by position (its colour scripts read temperature, humidity and magic per
 * column), not by biome: the biome's own colours are the vanilla olive. These are Big Globe's client-side colour
 * scripts - the ones that colour the real blocks - evaluated per column into tint entries of the LOD biome table.
 * Any thread (Big Globe keeps a column per thread).
 */
public final class BigGlobeTints {
	private BigGlobeTints() {
	}

	/** biome-table index carrying Big Globe's colours at this spot, -1 when this level has no colour scripts */
	static int tint(ResourceKey<Level> dimension, int x, int y, int z) {
		return tint(dimension, x, y, z, dev.extremehorizons.core.EhConfig.get().tintStep);
	}

	/** harness (bgtint): grass and foliage colour of a column at each height, 0xRRGGBB, or null */
	public static int[][] colours(ResourceKey<Level> dimension, int x, int z, int[] ys) {
		ClientState state = ClientState.get(dimension);
		if (state == null || state.generatorParams == null || state.generatorParams.colors == null) {
			return null;
		}
		var colors = state.generatorParams.colors;
		ScriptedColumn col = state.generatorParams.getColumn(x, z);
		int[][] out = new int[ys.length][2];
		for (int i = 0; i < ys.length; i++) {
			out[i][0] = colors.grass() != null ? colors.grass().getColor(col, ys[i]) & 0xFFFFFF : -1;
			out[i][1] = colors.foliage() != null ? colors.foliage().getColor(col, ys[i]) & 0xFFFFFF : -1;
		}
		return out;
	}

	/** with its own colour cell width (coarser for far LOD levels) */
	static int tint(ResourceKey<Level> dimension, int x, int y, int z, int step) {
		ClientState state = ClientState.get(dimension);
		if (state == null) {
			return -1;
		}
		ClientState.ClientGeneratorParams params = state.generatorParams;
		if (params == null || params.colors == null) {
			return -1;
		}
		var colors = params.colors;
		ScriptedColumn col;
		try {
			col = params.getColumn(x, z);
		} catch (RuntimeException e) {
			return -1; // not compiled (yet)
		}
		int grass = colors.grass() != null ? colors.grass().getColor(col, y) : 0x91BD59;
		int foliage = colors.foliage() != null ? colors.foliage().getColor(col, y) : 0x77AB2F;
		int water = colors.water() != null ? colors.water().getColor(col, y) : 0x3F76E4;
		return BiomeRegistry.get().tint(grass & 0xFFFFFF, foliage & 0xFFFFFF, water & 0xFFFFFF, step);
	}

	/** harness: the forest pool's numbers (ForestPool is package-private) */
	public static String forestStats() {
		return ForestPool.stats() + " | " + BigGlobeExactTrees.structureCacheStats();
	}
}
