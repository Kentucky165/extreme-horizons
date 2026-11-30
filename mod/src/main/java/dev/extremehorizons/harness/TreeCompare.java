package dev.extremehorizons.harness;

import dev.extremehorizons.data.MaterialRegistry;
import dev.extremehorizons.gen.structure.TreeLayer;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.Locale;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.HugeMushroomBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * R152 harness treecmp: the world's trees and plants around the player against TreeLayer's, block by block. Real: the
 * server's chunks (a copy of a save only - they are generated). Reports per kind (trunk feet, logs, leaves, plants) how
 * many the world has, how many the LOD has, how many sit on the same block, and of those how many are the same block
 * type - position and look.
 */
final class TreeCompare {
	private TreeCompare() {
	}

	/** server thread: the real blocks; the predicted ones after, on the calling thread (TreeLayer may make chunks) */
	static final class Real {
		final Long2IntOpenHashMap ground = new Long2IntOpenHashMap(), groundType = new Long2IntOpenHashMap();
		/** position -> block id (Block.getId of the default state: the block type) */
		final Long2IntOpenHashMap logs = new Long2IntOpenHashMap(), leaves = new Long2IntOpenHashMap(), plants = new Long2IntOpenHashMap(),
			feet = new Long2IntOpenHashMap();
		String biome = "?";
	}

	static long key(int x, int y, int z) {
		return ((long) x & 0x3FFFFFFL) << 38 | ((long) z & 0x3FFFFFFL) << 12 | (y & 0xFFFL);
	}

	static long col(int x, int z) {
		return (long) x << 32 | (z & 0xFFFFFFFFL);
	}

	static boolean treeBlock(BlockState st) {
		return st.is(BlockTags.LOGS) || st.is(BlockTags.LEAVES) || st.is(Blocks.MUSHROOM_STEM) || st.getBlock() instanceof HugeMushroomBlock;
	}

	static int type(BlockState st) {
		return Block.getId(st.getBlock().defaultBlockState());
	}

	static Real real(ServerLevel sl, int pcx, int pcz, int r, double px, double py, double pz) {
		Real out = new Real();
		MaterialRegistry mats = MaterialRegistry.get();
		BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
		out.biome = sl.getBiome(p.set(px, py, pz)).unwrapKey().map(k -> k.identifier().toString()).orElse("?");
		for (int cz = pcz - r; cz <= pcz + r; cz++) {
			for (int cx = pcx - r; cx <= pcx + r; cx++) {
				ChunkAccess ch = sl.getChunk(cx, cz);
				for (int z = 0; z < 16; z++) {
					for (int x = 0; x < 16; x++) {
						int wx = (cx << 4) + x, wz = (cz << 4) + z;
						int top = ch.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) + 1; // (not MOTION_BLOCKING: a vine hanging beside a canopy is not under it)
						int g = Integer.MIN_VALUE;
						for (int y = top; y > top - 80; y--) {
							BlockState st = ch.getBlockState(p.set(wx, y, wz));
							if (st.isAir()) {
								continue;
							}
							if (treeBlock(st)) {
								(st.is(BlockTags.LEAVES) ? out.leaves : out.logs).put(key(wx, y, wz), type(st));
								continue;
							}
							int id = mats.idOf(st);
							if (id != 0 && mats.classOf(id) == MaterialRegistry.CLASS_PLANT) {
								out.plants.put(key(wx, y, wz), type(st));
								continue;
							}
							if (st.is(Blocks.SNOW)) {
								continue; // a snow layer (the last decoration step) on the ground
							}
							if (!st.getFluidState().isEmpty() && !st.blocksMotion()) {
								continue; // water over the ground: looked through
							}
							g = y;
							break;
						}
						if (g == Integer.MIN_VALUE) {
							continue;
						}
						out.ground.put(col(wx, wz), g);
						out.groundType.put(col(wx, wz), type(ch.getBlockState(p.set(wx, g, wz))));
						BlockState foot = ch.getBlockState(p.set(wx, g + 1, wz));
						if (foot.is(BlockTags.LOGS) || foot.is(Blocks.MUSHROOM_STEM)) {
							out.feet.put(col(wx, wz), type(foot));
						}
					}
				}
			}
		}
		return out;
	}

	static String compare(Real real, TreeLayer tl, int pcx, int pcz, int r) {
		return compare(real, tl, pcx, pcz, r, false);
	}

	static String name(int type) {
		return net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(Block.stateById(type).getBlock()).getPath();
	}

	static String compare(Real real, TreeLayer tl, int pcx, int pcz, int r, boolean verbose) {
		MaterialRegistry mats = MaterialRegistry.get();
		tl.prepare(pcx - r - 1, pcz - r - 1, pcx + r + 1, pcz + r + 1);
		int x0 = (pcx - r) << 4, x1 = ((pcx + r) << 4) + 15, z0 = (pcz - r) << 4, z1 = ((pcz + r) << 4) + 15;
		Long2IntOpenHashMap logs = new Long2IntOpenHashMap(), leaves = new Long2IntOpenHashMap(), plants = new Long2IntOpenHashMap(),
			feet = new Long2IntOpenHashMap();
		// R152: a foot as the world's - a log right on the ground - on the LOD's own ground (any log within 1 of the
		// world's ground counted a low branch of a lavender tree beside its trunk as a trunk too: 201 "trunks" of 170)
		int gw = x1 - x0 + 1, gd = z1 - z0 + 1;
		long[] lodGround = tl.groundArea(x0, z0, gw, gd);
		for (int cz = pcz - r - 1; cz <= pcz + r + 1; cz++) {
			for (int cx = pcx - r - 1; cx <= pcx + r + 1; cx++) {
				int[] b = tl.blocksOf(cx, cz);
				for (int k = 0; k < b.length; k += 4) {
					int wx = b[k], wy = b[k + 1], wz = b[k + 2];
					if (wx < x0 || wx > x1 || wz < z0 || wz > z1) {
						continue;
					}
					BlockState st = mats.stateOf(b[k + 3]);
					if (st == null || st.isAir()) {
						continue;
					}
					if (treeBlock(st)) {
						(st.is(BlockTags.LEAVES) ? leaves : logs).put(key(wx, wy, wz), type(st));
						// (or on the world's ground: a swamp oak's foot under water, where the LOD's ground is the water's)
						if ((st.is(BlockTags.LOGS) || st.is(Blocks.MUSHROOM_STEM)) && real.ground.containsKey(col(wx, wz))
							&& (wy == (int) (lodGround[(wz - z0) * gw + (wx - x0)] >> 32) + 1 || wy == real.ground.get(col(wx, wz)) + 1)) {
							feet.merge(col(wx, wz), type(st), (o, n) -> o);
						}
					} else if (mats.classOf(b[k + 3]) == MaterialRegistry.CLASS_PLANT) {
						plants.put(key(wx, wy, wz), type(st));
					}
				}
			}
		}
		StringBuilder sb = new StringBuilder(String.format(Locale.ROOT, "treecmp %s %d chunks:", real.biome, (2 * r + 1) * (2 * r + 1)));
		sb.append(part("trunks", real.feet, feet, true));
		sb.append(part("logs", real.logs, logs, false));
		sb.append(part("leaves", real.leaves, leaves, false));
		sb.append(part("plants", real.plants, plants, false));
		// the plants by type: in the world and not the LOD at that block, and the other way round
		{
			java.util.Map<String, Integer> miss = new java.util.HashMap<>(), extra = new java.util.HashMap<>();
			for (var e : real.plants.long2IntEntrySet()) {
				if (!plants.containsKey(e.getLongKey())) {
					miss.merge(name(e.getIntValue()), 1, Integer::sum);
				}
			}
			for (var e : plants.long2IntEntrySet()) {
				if (!real.plants.containsKey(e.getLongKey())) {
					extra.merge(name(e.getIntValue()), 1, Integer::sum);
				}
			}
			StringBuilder m = new StringBuilder(), x = new StringBuilder();
			miss.entrySet().stream().sorted((p, q) -> q.getValue() - p.getValue()).limit(5).forEach(e -> m.append(' ').append(e.getKey()).append(' ').append(e.getValue()));
			extra.entrySet().stream().sorted((p, q) -> q.getValue() - p.getValue()).limit(5).forEach(e -> x.append(' ').append(e.getKey()).append(' ').append(e.getValue()));
			sb.append(" | plants world only:").append(m).append(", lod only:").append(x);
		}
		// the ground: height and top block per column, world against the trees' predicted ground
		{
			int w = x1 - x0 + 1, d = z1 - z0 + 1;
			long[] ga = tl.groundArea(x0, z0, w, d);
			int cols = 0, sameH = 0, nearH = 0, sameT = 0;
			java.util.Map<String, Integer> miss = new java.util.HashMap<>();
			for (int z = 0; z < d; z++) {
				for (int x = 0; x < w; x++) {
					long k = col(x0 + x, z0 + z);
					if (!real.ground.containsKey(k)) {
						continue;
					}
					cols++;
					int rg = real.ground.get(k), pg = (int) (ga[z * w + x] >> 32);
					if (rg == pg) {
						sameH++;
						int pt = type(Block.stateById((int) ga[z * w + x]));
						if (pt == real.groundType.get(k)) {
							sameT++;
						} else {
							miss.merge(name(real.groundType.get(k)) + ">" + name(pt), 1, Integer::sum);
						}
					} else if (Math.abs(rg - pg) <= 1) {
						nearH++;
					}
				}
			}
			StringBuilder top = new StringBuilder();
			miss.entrySet().stream().sorted((p, q) -> q.getValue() - p.getValue()).limit(6)
				.forEach(e -> top.append(' ').append(e.getKey()).append(' ').append(e.getValue()));
			sb.append(String.format(Locale.ROOT, " | ground %d columns: height same %.0f%% (+%.0f%% within 1), top block same %.0f%% of those (world>lod:%s)", cols,
				100.0 * sameH / Math.max(1, cols), 100.0 * nearH / Math.max(1, cols), 100.0 * sameT / Math.max(1, sameH), top));
		}
		if (verbose) {
			// missed trunks: the real ground under them against the LOD's
			int n = 0;
			for (var e : real.feet.long2IntEntrySet()) {
				long k = e.getLongKey();
				if (feet.containsKey(k) || n >= 6) {
					continue;
				}
				n++;
				int x = (int) (k >> 32), z = (int) k;
				sb.append(String.format(Locale.ROOT, "\n  missed %s at %d %d: real ground %d %s, lod ground %s", name(e.getIntValue()), x, z, real.ground.get(k),
					name(real.groundType.get(k)), tl.debugGround(x, z)));
			}
			// extra trunks: where the LOD put one and the world did not
			n = 0;
			for (var e : feet.long2IntEntrySet()) {
				long k = e.getLongKey();
				if (real.feet.containsKey(k) || n >= 4) {
					continue;
				}
				n++;
				int x = (int) (k >> 32), z = (int) k;
				sb.append(String.format(Locale.ROOT, "\n  extra %s at %d %d: real ground %d %s, lod ground %s", name(e.getIntValue()), x, z,
					real.ground.getOrDefault(k, Integer.MIN_VALUE), real.groundType.containsKey(k) ? name(real.groundType.get(k)) : "?", tl.debugGround(x, z)));
			}
			// matched trunks: the leaves around them, world against LOD (offsets from the foot)
			n = 0;
			for (var e : real.feet.long2IntEntrySet()) {
				long k = e.getLongKey();
				if (!feet.containsKey(k) || n >= 2) {
					continue;
				}
				n++;
				int x = (int) (k >> 32), z = (int) k, fy = real.ground.get(k) + 1;
				StringBuilder rw = new StringBuilder(), lw = new StringBuilder();
				int rc = 0, lc = 0, both = 0;
				for (int dy = -2; dy <= 16; dy++) {
					for (int dz = -4; dz <= 4; dz++) {
						for (int dx = -4; dx <= 4; dx++) {
							long kk = key(x + dx, fy + dy, z + dz);
							boolean a = real.leaves.containsKey(kk), b = leaves.containsKey(kk);
							rc += a ? 1 : 0;
							lc += b ? 1 : 0;
							both += a && b ? 1 : 0;
							if (a && !b && rw.length() < 200) {
								rw.append(' ').append(dx).append(',').append(dy).append(',').append(dz);
							}
							if (b && !a && lw.length() < 200) {
								lw.append(' ').append(dx).append(',').append(dy).append(',').append(dz);
							}
						}
					}
				}
				sb.append(String.format(Locale.ROOT, "\n  trunk %s at %d %d %d: leaves world %d lod %d both %d | world only:%s | lod only:%s", name(e.getIntValue()), x, fy, z,
					rc, lc, both, rw, lw));
			}
		}
		return sb.toString();
	}

	/** world n, LOD n, same position (and within 2 for trunks), same type among those */
	private static String part(String name, Long2IntOpenHashMap real, Long2IntOpenHashMap pred, boolean columns) {
		int both = 0, same = 0, near = 0;
		for (var e : real.long2IntEntrySet()) {
			long k = e.getLongKey();
			if (pred.containsKey(k)) {
				both++;
				if (pred.get(k) == e.getIntValue()) {
					same++;
				}
			} else if (columns) {
				int x = (int) (k >> 32), z = (int) k;
				boolean n = false;
				for (int dz = -2; dz <= 2 && !n; dz++) {
					for (int dx = -2; dx <= 2 && !n; dx++) {
						n = pred.containsKey(col(x + dx, z + dz));
					}
				}
				if (n) {
					near++;
				}
			}
		}
		return String.format(Locale.ROOT, " | %s world %d lod %d same %d (%.0f%% / %.0f%% of lod) type %.0f%%%s", name, real.size(), pred.size(), both,
			100.0 * both / Math.max(1, real.size()), 100.0 * both / Math.max(1, pred.size()), 100.0 * same / Math.max(1, both),
			columns ? String.format(Locale.ROOT, ", within 2: %d more", near) : "");
	}
}
