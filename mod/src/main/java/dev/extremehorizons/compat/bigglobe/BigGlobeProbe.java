package dev.extremehorizons.compat.bigglobe;

import builderb0y.bigglobe.chunkgen.BigGlobeScriptedChunkGenerator;
import builderb0y.bigglobe.columns.scripted.ScriptedColumn;
import java.lang.invoke.MethodHandle;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import net.minecraft.server.level.ServerLevel;

/** harness: Big Globe column values over an area (where the rivers are, how high their water is) */
public final class BigGlobeProbe {
	private BigGlobeProbe() {
	}

	/**
	 * columns within r of (x, z), every step blocks, where Big Globe's column value id is above min, nearest first (at
	 * most max), each with its river water y and surface y
	 */
	public static String find(ServerLevel level, String id, int x, int z, int r, int step, double min, int max) {
		if (!(level.getChunkSource().getGenerator() instanceof BigGlobeScriptedChunkGenerator gen)) {
			return "bgfind: not Big Globe";
		}
		MethodHandle value = null, water = null, surface = null;
		for (ScriptedColumn.ColumnValueInfo info : ScriptedColumn.getColumnValues(gen.columnEntryRegistry).values()) {
			if (info == null) {
				continue;
			}
			String n = info.id().toString();
			if (n.equals(id)) {
				value = info.getter();
			}
			if (n.equals("bigglobe:overworld/river_water_y")) {
				water = info.getter();
			}
			if (n.equals("bigglobe:overworld/exact_surface_y")) {
				surface = info.getter();
			}
		}
		if (value == null) {
			return "bgfind: no column value " + id;
		}
		ScriptedColumn col = gen.columnEntryRegistry.columnFactory.create(new ScriptedColumn.Params(gen, 0, 0,
			new ScriptedColumn.Hints(false, ScriptedColumn.UndergroundMode.FILL, 0, ScriptedColumn.ColumnUsage.RAW_GENERATION)));
		List<double[]> hits = new ArrayList<>();
		int tested = 0;
		try {
			for (int pz = z - r; pz <= z + r; pz += step) {
				for (int px = x - r; px <= x + r; px += step) {
					col.setParamsUnchecked(col.params.at(px, pz));
					double v = number(value.invoke(col, 0));
					tested++;
					if (v > min) {
						double w = water == null ? Double.NaN : number(water.invoke(col, 0));
						double s = surface == null ? Double.NaN : number(surface.invoke(col, 0));
						hits.add(new double[] { px, pz, v, w, s, Math.hypot(px - x, pz - z) });
					}
				}
			}
		} catch (Throwable t) {
			return "bgfind failed: " + t;
		}
		hits.sort(Comparator.comparingDouble(h -> h[5]));
		StringBuilder sb = new StringBuilder(String.format(Locale.ROOT, "bgfind %s > %s: %d of %d columns", id, min, hits.size(), tested));
		for (int i = 0; i < Math.min(max, hits.size()); i++) {
			double[] h = hits.get(i);
			sb.append(String.format(Locale.ROOT, "%n  %d %d value %.2f riverWaterY %.1f surfaceY %.1f dist %.0f", (int) h[0], (int) h[1], h[2], h[3], h[4], h[5]));
		}
		return sb.toString();
	}

	private static double number(Object o) {
		if (o instanceof Number n) {
			return n.doubleValue();
		}
		return Boolean.TRUE.equals(o) ? 1 : 0;
	}
}
