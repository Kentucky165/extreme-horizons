package dev.extremehorizons.compat.bigglobe;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

/**
 * harness: what Big Globe's nether decoration and forest put over an area, by floor kind (the surface block a floor
 * has: crimson / warped nylium, pale / ashen netherrack, soul sand, blackstone, bare filler) - the numbers the coarse
 * levels' model (NetherModel) is calibrated on: floor columns, trees grown per floor column, their height and crown
 * reach above the spot, their blocks by kind, glowstone / vines / lava per ceiling or floor column.
 */
final class NetherCalib {
	private NetherCalib() {
	}

	private static String kind(BlockState b) {
		return BuiltInRegistries.BLOCK.getKey(b.getBlock()).getPath();
	}

	static String run(BigGlobeSource src, NetherDecor decor, NetherForest forest, int cx0, int cz0, int n, int minY) {
		Map<String, long[]> floors = new HashMap<>(); // floor columns by surface kind
		long ceilings = 0;
		Map<String, Long> decoBlocks = new HashMap<>();
		// floors and ceilings in the raw terrain
		for (int cz = cz0; cz < cz0 + n; cz++) {
			for (int cx = cx0; cx < cx0 + n; cx++) {
				int[][] raw = src.rawChunk(cx, cz);
				if (raw == null) {
					return "calib: raw chunk " + cx + " " + cz + " not ready (structures)";
				}
				for (int[] runs : raw) {
					for (int i = 0; i + 1 < runs.length; i++) {
						BlockState a = Block.stateById(runs[i] & 0xFFFFF), b = Block.stateById(runs[i + 1] & 0xFFFFF);
						if (!a.isAir() && a.getFluidState().isEmpty() && b.isAir()) {
							floors.computeIfAbsent(kind(a), k -> new long[1])[0]++;
						}
						if (a.isAir() && b.is(BlockTags.BASE_STONE_NETHER)) {
							ceilings++;
						}
					}
				}
				NetherDecor.Result d;
				try {
					d = decor.await(cx, cz);
				} catch (NetherDecor.NotYet e) {
					return "calib: decoration " + cx + " " + cz + " not ready";
				}
				for (int i = 0; i < d.pos().length; i++) {
					int x = BlockPos.getX(d.pos()[i]), z = BlockPos.getZ(d.pos()[i]);
					if ((x >> 4) == cx && (z >> 4) == cz) {
						decoBlocks.merge(kind(Block.stateById(d.state()[i])), 1L, Long::sum);
					}
				}
			}
		}
		// trees: every region whose spots are in the area
		Map<String, List<int[]>> trees = new HashMap<>(); // surface kind -> {height, reach, blocks, wart, stem, shroom}
		Map<String, long[]> spots = new HashMap<>();
		int x0 = cx0 << 4, z0 = cz0 << 4, x1 = (cx0 + n) << 4, z1 = (cz0 + n) << 4;
		for (int rz = z0 >> NetherForest.SHIFT; rz <= (z1 - 1) >> NetherForest.SHIFT; rz++) {
			for (int rx = x0 >> NetherForest.SHIFT; rx <= (x1 - 1) >> NetherForest.SHIFT; rx++) {
				NetherForest.Result r = forest.result(rx, rz);
				int[][] per = new int[r.trees.length][6];
				for (int[] p : per) {
					p[0] = Integer.MIN_VALUE;
				}
				for (int i = 0; i < r.size(); i++) {
					int t = r.owner[i];
					var sp = r.trees[t];
					int[] p = per[t];
					p[0] = Math.max(p[0], r.y(i) - sp.y());
					p[1] = Math.max(p[1], Math.max(Math.abs(r.x(i) - sp.x()), Math.abs(r.z(i) - sp.z())));
					p[2]++;
					BlockState st = r.state(i);
					if (st.is(BlockTags.WART_BLOCKS) || st.is(BlockTags.LEAVES)) {
						p[3]++;
					} else if (st.is(BlockTags.LOGS)) {
						p[4]++;
					} else if (st.getLightEmission() > 0) {
						p[5]++;
					}
				}
				for (int t = 0; t < r.trees.length; t++) {
					var sp = r.trees[t];
					if (sp.x() < x0 || sp.x() >= x1 || sp.z() < z0 || sp.z() >= z1) {
						continue;
					}
					int[][] raw = src.rawChunk(sp.x() >> 4, sp.z() >> 4);
					String k = "?";
					if (raw != null) {
						int[] runs = raw[(sp.z() & 15) << 4 | (sp.x() & 15)];
						int rel = sp.y() - 1 - minY;
						for (int run : runs) {
							if ((run >>> 20) >= rel) {
								k = kind(Block.stateById(run & 0xFFFFF));
								break;
							}
						}
					}
					String fk = BuiltInRegistries.FEATURE.getKey(sp.feature().feature()) + "";
					spots.computeIfAbsent(k + " " + fk, q -> new long[2])[0]++;
					if (per[t][2] > 0) {
						spots.get(k + " " + fk)[1]++;
						trees.computeIfAbsent(k, q -> new ArrayList<>()).add(per[t]);
					}
				}
			}
		}
		StringBuilder sb = new StringBuilder(String.format(Locale.ROOT, "calib %d x %d chunks at %d %d: ceilings %d", n, n, cx0, cz0, ceilings));
		sb.append(" | floors:");
		floors.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue()[0], a.getValue()[0])).limit(10)
			.forEach(e -> sb.append(' ').append(e.getKey()).append('=').append(e.getValue()[0]));
		sb.append(" | tree spots (grown/all):");
		spots.forEach((k, v) -> sb.append(' ').append(k).append('=').append(v[1]).append('/').append(v[0]));
		for (var e : trees.entrySet()) {
			List<int[]> l = e.getValue();
			long fl = floors.getOrDefault(e.getKey(), new long[1])[0];
			sb.append(String.format(Locale.ROOT, " | trees on %s: %d (%.2f per 1000 floor columns)", e.getKey(), l.size(), 1000.0 * l.size() / Math.max(1, fl)));
			for (int f = 0; f < 6; f++) {
				final int ff = f;
				int[] vals = l.stream().mapToInt(p -> p[ff]).sorted().toArray();
				sb.append(String.format(Locale.ROOT, " %s p10/50/90 %d/%d/%d", new String[] {"height", "reach", "blocks", "leafy", "logs", "glow"}[f],
					vals[vals.length / 10], vals[vals.length / 2], vals[vals.length * 9 / 10]));
			}
		}
		sb.append(" | decoration blocks:");
		decoBlocks.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue(), a.getValue())).limit(16)
			.forEach(e -> sb.append(' ').append(e.getKey()).append('=').append(e.getValue()));
		return sb.toString();
	}
}
