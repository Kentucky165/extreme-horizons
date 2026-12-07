package dev.extremehorizons.ingest;

import dev.extremehorizons.data.BiomeRegistry;
import dev.extremehorizons.data.MaterialRegistry;
import dev.extremehorizons.data.Voxel;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.IdentityHashMap;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.lighting.LevelLightEngine;

/**
 * Real chunk -> {@link RealChunk}. The snapshot (section copies + light copies) is taken on the client thread where
 * the chunk is consistent; the conversion runs on a worker.
 */
public final class ChunkIngestor {
	/**
	 * the cave line (RealChunk.cut) lies this far below the lowest nearby surface or open air: above it everything is
	 * drawn from outside too (cliff faces, shallow caves), below it only from inside a cave
	 */
	private static final int KEEP_BELOW = 16;
	/** harness A/B: the old cut (below the surface only, open air under rock filled) */
	public static volatile boolean debugSurfaceCut;
	/** harness A/B (R113): the cave line counted from the water's surface, as before */
	public static volatile boolean debugSeaSurfaceCut;
	/** harness A/B: stop at the cave line (version 1: everything below it stone, no caves) */
	public static volatile boolean debugNoCaves;

	/** colours by position instead of by biome (Big Globe): a biome-table index for (x, y, z), or -1 */
	public interface TintHook {
		int tint(int x, int y, int z);
	}

	/** set for the current LOD world (null: voxels carry their biome) */
	public static volatile @org.jspecify.annotations.Nullable TintHook tints;

	private ChunkIngestor() {
	}

	public record Snapshot(int cx, int cz, int minSectionY, LevelChunkSection[] sections, DataLayer[] sky, DataLayer[] block, int minY) {
	}

	/** the thread that owns the level (client: render thread; server: server thread) */
	public static Snapshot capture(net.minecraft.world.level.Level level, LevelChunk chunk) {
		LevelChunkSection[] src = chunk.getSections();
		int n = src.length;
		LevelChunkSection[] sections = new LevelChunkSection[n];
		DataLayer[] sky = new DataLayer[n];
		DataLayer[] block = new DataLayer[n];
		int minSectionY = level.getMinSectionY();
		LevelLightEngine light = level.getLightEngine();
		int cx = chunk.getPos().x(), cz = chunk.getPos().z();
		for (int i = 0; i < n; i++) {
			LevelChunkSection s = src[i];
			if (s != null && !s.hasOnlyAir()) {
				sections[i] = s.copy();
			}
			SectionPos pos = SectionPos.of(cx, minSectionY + i, cz);
			DataLayer sl = light.getLayerListener(LightLayer.SKY).getDataLayerData(pos);
			DataLayer bl = light.getLayerListener(LightLayer.BLOCK).getDataLayerData(pos);
			sky[i] = sl == null ? null : sl.copy();
			block[i] = bl == null ? null : bl.copy();
		}
		return new Snapshot(cx, cz, minSectionY, sections, sky, block, level.getMinY());
	}

	/**
	 * A chunk made by exact LOD generation: no light engine ever ran on it, so sky light is estimated. Straight down
	 * through the column it stays 15 in air and drops by each block's dampening (leaves, water: 1 per block; opaque:
	 * all), then a few sideways passes let it spread under overhangs and tree canopies, as the real engine would.
	 */
	public static RealChunk convertGenerated(ChunkAccess chunk) {
		return convertGenerated(chunk, false);
	}

	/** harness A/B (exactreal): whole-height tiles stored as before R89, their tops only */
	public static volatile boolean debugPartialTiles;

	/**
	 * {@code whole}: the tile was generated at its full height (ExactGenerator.wholeHeight: the End, the nether, worlds
	 * without a noise generator) - the chunk is complete, and it is kept down to the bottom of the world like a chunk
	 * of the world itself. Stored like the overworld's (only down to the cut, rock taken for granted below it) every End
	 * island a chunk wide or more was a block of stone down to the floor of the world, and the nether's caverns and
	 * lava seas one slab of stone under its roof, until the real chunks came (R89)
	 */
	public static RealChunk convertGenerated(ChunkAccess chunk, boolean whole) {
		LevelChunkSection[] src = chunk.getSections();
		int n = src.length;
		LevelChunkSection[] sections = new LevelChunkSection[n];
		int top = -1;
		for (int i = 0; i < n; i++) {
			if (!src[i].hasOnlyAir()) {
				sections[i] = src[i];
				top = i;
			}
		}
		DataLayer[] sky = new DataLayer[n];
		int[] light = new int[256];
		int[] next = new int[256];
		int[] damp = new int[256];
		java.util.Arrays.fill(light, 15);
		for (int i = top; i >= 0; i--) {
			LevelChunkSection sec = sections[i];
			DataLayer layer = new DataLayer();
			sky[i] = layer;
			boolean any = false;
			for (int y = 15; y >= 0; y--) {
				for (int c = 0; c < 256; c++) {
					BlockState st = sec == null ? null : sec.getBlockState(c & 15, y, c >> 4);
					int d = st == null || st.isAir() ? 0 : st.getLightDampening();
					damp[c] = d;
					next[c] = d >= 15 ? 0 : Math.max(0, light[c] - d);
				}
				// (R149: the sweeps alternate direction - all three ran +x/+z, so light went far that way under an overhang and
				// 3 blocks the other: a cave's mouth facing -x / -z was kept 3 columns deep, the rest of its hollow stone)
				for (int pass = 0; pass < 3; pass++) {
					boolean back = (pass & 1) != 0;
					for (int k = 0; k < 256; k++) {
						int c = back ? 255 - k : k;
						if (damp[c] >= 15 || next[c] >= 14) {
							continue;
						}
						int x = c & 15, z = c >> 4, m = 0;
						if (x > 0) m = Math.max(m, next[c - 1]);
						if (x < 15) m = Math.max(m, next[c + 1]);
						if (z > 0) m = Math.max(m, next[c - 16]);
						if (z < 15) m = Math.max(m, next[c + 16]);
						next[c] = Math.max(next[c], m - 1 - damp[c]);
					}
				}
				for (int c = 0; c < 256; c++) {
					light[c] = next[c];
					if (next[c] > 0) {
						layer.set(c & 15, y, c >> 4, next[c]);
						any = true;
					}
				}
			}
			if (!any) {
				// dark all the way across: everything below stays dark (DataLayer reads 0 where null is "dark")
				for (int k = i - 1; k >= 0; k--) {
					sky[k] = new DataLayer();
				}
				break;
			}
		}
		// no caves: exact generation only makes the y range near the surface (empty below it) - unless it made the whole
		// height - and has no block light
		return convert(new Snapshot(chunk.getPos().x(), chunk.getPos().z(), chunk.getMinSectionY(), sections, sky, new DataLayer[n], chunk.getMinY()),
			whole && !debugPartialTiles);
	}

	/** worker thread */
	public static RealChunk convert(Snapshot s) {
		return convert(s, true, false);
	}

	/**
	 * harness (farcheck's ground truth): every block keeps its own material, hidden rock too - the store gives hidden rock
	 * the material above it (no runs), which coarse voxels show where their top block is one no air touches
	 */
	public static RealChunk convertExact(Snapshot s) {
		return convert(s, true, true);
	}

	private static RealChunk convert(Snapshot s, boolean caves) {
		return convert(s, caves, false);
	}

	/** {@code caves}: keep everything below the cave line (a full chunk), else stop there (stone below) */
	private static RealChunk convert(Snapshot s, boolean caves, boolean keepHidden) {
		boolean deep = caves && !debugNoCaves;
		MaterialRegistry mats = MaterialRegistry.get();
		BiomeRegistry biomes = BiomeRegistry.get();
		IdentityHashMap<BlockState, Integer> ids = new IdentityHashMap<>();
		IdentityHashMap<Holder<Biome>, Integer> bids = new IdentityHashMap<>();
		RealChunk out = new RealChunk(s.cx, s.cz);
		int n = s.sections.length;
		int top = -1;
		for (int i = n - 1; i >= 0; i--) {
			if (s.sections[i] != null) {
				top = i;
				break;
			}
		}
		int minY = s.minY;
		if (top < 0) {
			// all air: an empty column (cut below the world)
			for (int c = 0; c < 256; c++) {
				out.columns[c] = new int[] {Voxel.SKY_AIR, minY + n * 16 - 1};
				out.cut[c] = minY - 1;
			}
			out.full = true;
			out.seal();
			return out;
		}
		int topY = minY + (top + 1) * 16 - 1;

		// pass 1: surface (first non-air from the top, plants not counted) per column
		int[] surface = new int[256];
		// (R113) the ground for the cave line: under water the sea floor, not the water's surface. Counted from the
		// surface the line lay 16 blocks under every sea: deeper water had a dark lid there instead of its floor (stored
		// whole chunks), or flat rock (exact tiles, which keep nothing below the line) - raised slabs in the oceans next
		// to the predicted sea floor around them, and no kelp on them
		int[] ground = new int[256];
		for (int z = 0; z < 16; z++) {
			for (int x = 0; x < 16; x++) {
				int sY = minY - 1, gY = minY - 1;
				boolean inWater = false;
				scan:
				for (int i = top; i >= 0; i--) {
					LevelChunkSection sec = s.sections[i];
					if (sec == null) {
						continue;
					}
					for (int y = 15; y >= 0; y--) {
						BlockState st = sec.getBlockState(x, y, z);
						if (!st.isAir()) {
							int id = id(ids, mats, st);
							if (id != 0 && !mats.isPlant(id)) {
								boolean water = mats.classOf(id) == MaterialRegistry.CLASS_WATER;
								if (!inWater) {
									sY = minY + i * 16 + y;
									if (!water || debugSeaSurfaceCut) {
										gY = sY;
										break scan;
									}
									inWater = true;
								} else if (!water) {
									gY = minY + i * 16 + y;
									break scan;
								}
							}
						}
					}
				}
				surface[RealChunk.index(x, z)] = sY;
				ground[RealChunk.index(x, z)] = gY;
			}
		}
		// open space below the surface: the lowest open air of each column. Under a floating rock, an arch, an
		// overhang or into a ravine the air is lit (seen from the side); a cave is dark. Everything above the lowest
		// open air stays real - filling below the top surface turned a small floating rock into a pillar down to the
		// sea - and the cave line lies below it: dark caves deeper than that are drawn only from inside one. Open = sky-lit,
		// or level with sky-lit air and joined to it through air: the dark middle under a wide rock is open too (you
		// see through under it), a cave's deeper levels are not
		int[] open = surface.clone();
		byte[] state = new byte[256]; // per y level: 0 unknown, 1 air (not reached yet), 2 solid or reached
		int[] queue = new int[256];
		for (int i = debugSurfaceCut ? -1 : top; i >= 0; i--) {
			DataLayer d = s.sky[i];
			if (!anyLight(d)) {
				// no sky light anywhere in the section (most of the underground): nothing open, nothing to read
				continue;
			}
			LevelChunkSection sec = s.sections[i];
			int base = minY + i * 16;
			for (int y = 15; y >= 0; y--) {
				int wy = base + y;
				int qn = 0;
				java.util.Arrays.fill(state, (byte) 0);
				for (int c = 0; c < 256; c++) {
					if (wy < surface[c] && d.get(c & 15, y, c >> 4) > 0 && (sec == null || sec.getBlockState(c & 15, y, c >> 4).isAir())) {
						state[c] = 2;
						queue[qn++] = c;
					}
				}
				for (int q = 0; q < qn; q++) {
					int c = queue[q];
					open[c] = wy;
					int x = c & 15, z = c >> 4;
					for (int k = 0; k < 4; k++) {
						int xx = x + (k == 0 ? -1 : k == 1 ? 1 : 0), zz = z + (k == 2 ? -1 : k == 3 ? 1 : 0);
						if (xx < 0 || zz < 0 || xx > 15 || zz > 15) {
							continue;
						}
						int nb = (zz << 4) | xx;
						if (state[nb] == 0) {
							state[nb] = (byte) (wy < surface[nb] && (sec == null || sec.getBlockState(xx, y, zz).isAir()) ? 1 : 2);
						}
						if (state[nb] == 1) {
							state[nb] = 2;
							queue[qn++] = nb;
						}
					}
				}
			}
		}
		// cut: below the lowest surface / open air around the column (cliffs between neighbours stay real; open air
		// in a neighbour chunk this one cannot see is still kept within 4 columns of the open air it can)
		for (int z = 0; z < 16; z++) {
			for (int x = 0; x < 16; x++) {
				int m = ground[RealChunk.index(x, z)];
				if (x > 0) m = Math.min(m, ground[RealChunk.index(x - 1, z)]);
				if (x < 15) m = Math.min(m, ground[RealChunk.index(x + 1, z)]);
				if (z > 0) m = Math.min(m, ground[RealChunk.index(x, z - 1)]);
				if (z < 15) m = Math.min(m, ground[RealChunk.index(x, z + 1)]);
				for (int dz = -4; dz <= 4; dz++) {
					for (int dx = -4; dx <= 4; dx++) {
						int xx = x + dx, zz = z + dz;
						if (xx >= 0 && zz >= 0 && xx < 16 && zz < 16) {
							m = Math.min(m, open[RealChunk.index(xx, zz)]);
						}
					}
				}
				out.cut[RealChunk.index(x, z)] = Math.max(minY - 1, m - KEEP_BELOW);
			}
		}

		// below the cut only caves can see the rock: an opacity map of it (and the row above) tells which blocks touch
		// something you can see through; the rest takes the material above it, so solid rock costs no runs
		int maxCut = minY - 1;
		for (int c = 0; c < 256; c++) {
			maxCut = Math.max(maxCut, out.cut[c]);
		}
		int rows = maxCut + 2 - minY;
		long[] opq = deep && rows > 0 ? opacity(s, rows, mats, ids) : null;

		// position tints (Big Globe): one per 4x4 columns, at the surface
		TintHook hook = tints;
		int[] tint = null;
		if (hook != null) {
			tint = new int[16];
			for (int k = 0; k < 16; k++) {
				int tx = (k & 3) * 4 + 2, tz = (k >> 2) * 4 + 2;
				tint[k] = hook.tint((s.cx << 4) + tx, surface[RealChunk.index(tx, tz)] + 1, (s.cz << 4) + tz);
			}
		}

		// pass 2: runs from the top of the highest non-empty section down to the bottom of the world
		// every column's runs into one list (the chunk keeps one array: RealChunk.runs), column c from start[c]
		IntArrayList runs = new IntArrayList(2048);
		int[] start = new int[257];
		for (int z = 0; z < 16; z++) {
			for (int x = 0; x < 16; x++) {
				int c = RealChunk.index(x, z);
				int cut = out.cut[c];
				int colTint = tint != null ? tint[(z >> 2) * 4 + (x >> 2)] : -1;
				int begin = runs.size(); // (c counts up: z outer, x inner)
				start[c] = begin;
				for (int wy = topY; wy > cut; wy--) {
					int value = valueAt(s, x, wy, z, surface[c], mats, biomes, ids, bids, colTint);
					boolean air = (value & Voxel.MATERIAL_MASK) == 0;
					if (runs.size() == begin) {
						runs.add(value);
						runs.add(wy);
					} else {
						int last = runs.getInt(runs.size() - 2);
						if (air && (last & Voxel.MATERIAL_MASK) == 0) {
							// one air run; it keeps the light of its lowest block (the one lighting the surface below)
							runs.set(runs.size() - 2, value);
						} else if (value != last) {
							runs.add(value);
							runs.add(wy);
						}
					}
				}
				// caves: an air run is split once, so its top block (lighting the ceiling) keeps its own light
				int airRuns = runs.size() != begin && (runs.getInt(runs.size() - 2) & Voxel.MATERIAL_MASK) == 0 ? 2 : 0;
				for (int wy = deep ? cut : minY - 1; wy >= minY; wy--) {
					int row = wy - minY;
					int value;
					if (!keepHidden && bit(opq, row, c) && !exposed(opq, row, x, z) && runs.size() != begin) {
						value = runs.getInt(runs.size() - 2); // hidden rock: no new run
					} else {
						value = valueAt(s, x, wy, z, surface[c], mats, biomes, ids, bids, colTint);
					}
					boolean air = (value & Voxel.MATERIAL_MASK) == 0;
					if (runs.size() == begin) {
						runs.add(value);
						runs.add(wy);
					} else {
						int last = runs.getInt(runs.size() - 2);
						if (air && (last & Voxel.MATERIAL_MASK) == 0) {
							if (airRuns == 1 && value != last) {
								runs.add(value);
								runs.add(wy);
								airRuns = 2;
							} else if (airRuns == 2) {
								runs.set(runs.size() - 2, value);
							}
						} else if (value != last) {
							runs.add(value);
							runs.add(wy);
						}
					}
					airRuns = air ? Math.max(airRuns, 1) : 0;
				}
				if (runs.size() == begin) {
					runs.add(Voxel.SKY_AIR);
					runs.add(topY);
				}
			}
		}
		start[256] = runs.size();
		out.full = deep;
		out.setRuns(runs.toIntArray(), start);
		return out;
	}

	/** the voxel value of one block (the conversion's own rules for air, water and solids); {@code tint} >= 0 replaces the biome */
	private static int valueAt(Snapshot s, int x, int wy, int z, int surface, MaterialRegistry mats, BiomeRegistry biomes,
		IdentityHashMap<BlockState, Integer> ids, IdentityHashMap<Holder<Biome>, Integer> bids, int tint) {
		int i = (wy - s.minY) >> 4;
		int y = (wy - s.minY) & 15;
		LevelChunkSection sec = s.sections[i];
		if (sec == null) {
			return Voxel.of(0, 0, skyAt(s, i, x, y, z, wy > surface), blockAt(s, i, x, y, z));
		}
		BlockState st = sec.getBlockState(x, y, z);
		int id = st.isAir() ? 0 : id(ids, mats, st);
		if (id == 0) {
			return Voxel.of(0, 0, skyAt(s, i, x, y, z, wy > surface), blockAt(s, i, x, y, z));
		}
		int b;
		if (tint >= 0) {
			b = tint;
		} else {
			Holder<Biome> h = sec.getBiomes().get(x >> 2, y >> 2, z >> 2);
			Integer bb = bids.get(h);
			if (bb == null) {
				bb = biomes.indexOf(h);
				bids.put(h, bb);
			}
			b = bb;
		}
		// water keeps its own sky light (it dims with depth), plants their sky and block light (they are drawn with
		// it); solid blocks are lit by their neighbours
		byte cl = mats.classOf(id);
		int light = cl == MaterialRegistry.CLASS_WATER || cl == MaterialRegistry.CLASS_PLANT ? skyAt(s, i, x, y, z, wy > surface) : 0;
		int v = mats.voxel(id, b, light);
		return cl == MaterialRegistry.CLASS_PLANT ? v | blockAt(s, i, x, y, z) << Voxel.BLOCK_SHIFT : v;
	}

	/**
	 * Opaque blocks of the lowest {@code rows} block rows, one bit per block: row r, column c at bit (r << 8) | c.
	 * A section holding nothing see-through is filled at once.
	 */
	private static long[] opacity(Snapshot s, int rows, MaterialRegistry mats, IdentityHashMap<BlockState, Integer> ids) {
		long[] bits = new long[rows * 4];
		IdentityHashMap<BlockState, Boolean> cache = new IdentityHashMap<>();
		java.util.function.Predicate<BlockState> clear = st -> !opaque(st, cache, mats, ids);
		int n = s.sections.length;
		for (int i = 0; i * 16 < rows && i < n; i++) {
			LevelChunkSection sec = s.sections[i];
			if (sec == null) {
				continue;
			}
			int r0 = i * 16, r1 = Math.min(rows, r0 + 16);
			if (!sec.maybeHas(clear)) {
				java.util.Arrays.fill(bits, r0 * 4, r1 * 4, -1L);
				continue;
			}
			for (int r = r0; r < r1; r++) {
				int y = r & 15;
				for (int c = 0; c < 256; c++) {
					if (opaque(sec.getBlockState(c & 15, y, c >> 4), cache, mats, ids)) {
						bits[(r << 2) | (c >> 6)] |= 1L << c;
					}
				}
			}
		}
		return bits;
	}

	private static boolean opaque(BlockState st, IdentityHashMap<BlockState, Boolean> cache, MaterialRegistry mats, IdentityHashMap<BlockState, Integer> ids) {
		Boolean o = cache.get(st);
		if (o == null) {
			int id = st.isAir() ? 0 : id(ids, mats, st);
			o = id != 0 && mats.classOf(id) == MaterialRegistry.CLASS_OPAQUE;
			cache.put(st, o);
		}
		return o;
	}

	private static boolean bit(long[] bits, int row, int c) {
		return bits != null && (bits[(row << 2) | (c >> 6)] & (1L << c)) != 0;
	}

	/**
	 * does the opaque block at (row, column) touch something see-through? Blocks of other chunks are unknown and
	 * count as rock; below the world is rock.
	 */
	private static boolean exposed(long[] bits, int row, int x, int z) {
		int c = RealChunk.index(x, z);
		return !bit(bits, row + 1, c) || (row > 0 && !bit(bits, row - 1, c)) || (x > 0 && !bit(bits, row, c - 1))
			|| (x < 15 && !bit(bits, row, c + 1)) || (z > 0 && !bit(bits, row, c - 16)) || (z < 15 && !bit(bits, row, c + 16));
	}

	private static int id(IdentityHashMap<BlockState, Integer> ids, MaterialRegistry mats, BlockState st) {
		Integer id = ids.get(st);
		if (id == null) {
			id = mats.idOf(st);
			ids.put(st, id);
		}
		return id;
	}

	/** some sky light in the layer (null = dark here: below the surface no layer means no light) */
	private static boolean anyLight(DataLayer d) {
		if (d == null || d.isDefinitelyFilledWith(0)) {
			return false;
		}
		if (d.isDefinitelyHomogenous()) {
			return true;
		}
		for (byte b : d.getData()) {
			if (b != 0) {
				return true;
			}
		}
		return false;
	}

	private static int skyAt(Snapshot s, int i, int x, int y, int z, boolean aboveSurface) {
		DataLayer d = s.sky[i];
		if (d == null) {
			return aboveSurface ? 15 : 0;
		}
		return d.get(x, y, z);
	}

	private static int blockAt(Snapshot s, int i, int x, int y, int z) {
		DataLayer d = s.block[i];
		return d == null ? 0 : d.get(x, y, z);
	}
}
