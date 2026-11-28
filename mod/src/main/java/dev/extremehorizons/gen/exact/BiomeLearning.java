package dev.extremehorizons.gen.exact;

import dev.extremehorizons.ExtremeHorizons;
import dev.extremehorizons.data.BiomeRegistry;
import dev.extremehorizons.data.MaterialRegistry;
import dev.extremehorizons.gen.SurfacePalette;
import dev.extremehorizons.gen.Vegetation;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.jspecify.annotations.Nullable;

/**
 * What modded biomes really look like, learned from exact-generated chunks: the top block, the block under it, the
 * floor under water, the top on steep slopes, and the trees (cover, leaves, logs, height). Seed generation only has
 * name-based guesses for biomes it does not know; once a biome has been seen over enough columns its learned palette
 * replaces the guess, and the LOD nodes that used the guess are rebuilt. Vanilla biomes keep their hand-made table.
 *
 * Biomes far from the player are sampled: the first time seed generation meets an unknown biome it asks for one exact
 * tile there ({@link #takeSample}).
 */
public final class BiomeLearning {
	/** columns of a biome seen before its palette is trusted */
	private static final int ENOUGH = 768;

	private static final class Stats {
		final Int2IntOpenHashMap top = new Int2IntOpenHashMap(), filler = new Int2IntOpenHashMap(), floor = new Int2IntOpenHashMap(),
			steep = new Int2IntOpenHashMap(), leaves = new Int2IntOpenHashMap(), logs = new Int2IntOpenHashMap();
		int land, water, canopy;
		long canopyHeight;
		boolean published;
		final Holder<Biome> holder;

		Stats(Holder<Biome> holder) {
			this.holder = holder;
		}
	}

	private final ConcurrentHashMap<Identifier, Stats> stats = new ConcurrentHashMap<>();
	/** biome indices whose palette was just learned (LOD nodes that guessed them get rebuilt) */
	public final ConcurrentLinkedQueue<Integer> learned = new ConcurrentLinkedQueue<>();
	/** unknown biomes seen by seed generation: where to sample them (block x, z); removed when taken */
	private final ConcurrentHashMap<Identifier, long[]> samples = new ConcurrentHashMap<>();
	private final java.util.Set<Identifier> sampled = ConcurrentHashMap.newKeySet();
	private final @Nullable Path file;

	public BiomeLearning(@Nullable Path dir) {
		this.file = dir == null ? null : dir.resolve("biome-palettes.txt");
		load();
	}

	// ------------------------------------------------------------------ learning (exact-generation threads)

	public void observe(ChunkAccess c) {
		MaterialRegistry mats = MaterialRegistry.get();
		LevelChunkSection[] secs = c.getSections();
		int minY = c.getMinY();
		int[] topY = new int[256], topId = new int[256];
		Stats[] colStats = new Stats[256];
		for (int z = 0; z < 16; z++) {
			for (int x = 0; x < 16; x++) {
				int col = z * 16 + x;
				topY[col] = Integer.MIN_VALUE;
				for (int i = secs.length - 1; i >= 0 && topY[col] == Integer.MIN_VALUE; i--) {
					if (secs[i].hasOnlyAir()) {
						continue;
					}
					for (int y = 15; y >= 0; y--) {
						BlockState st = secs[i].getBlockState(x, y, z);
						if (!st.isAir() && mats.idOf(st) != 0 && !mats.isPlant(mats.idOf(st))) {
							topY[col] = minY + i * 16 + y;
							topId[col] = mats.idOf(st);
							break;
						}
					}
				}
				if (topY[col] == Integer.MIN_VALUE) {
					continue;
				}
				Holder<Biome> b = c.getNoiseBiome(QuartPos.fromBlock(x), QuartPos.fromBlock(topY[col]), QuartPos.fromBlock(z));
				Identifier key = b.unwrapKey().map(k -> k.identifier()).orElse(null);
				if (key == null || key.getNamespace().equals("minecraft")) {
					continue;
				}
				colStats[col] = stats.computeIfAbsent(key, k -> new Stats(b));
			}
		}
		List<Stats> touched = new ArrayList<>();
		for (int z = 0; z < 16; z++) {
			for (int x = 0; x < 16; x++) {
				int col = z * 16 + x;
				Stats s = colStats[col];
				if (s == null || s.published) {
					continue;
				}
				int id = topId[col];
				int y = topY[col];
				int cls = mats.classOf(id);
				boolean leaves = (mats.flagsOf(id) & MaterialRegistry.FLAG_LEAVES) != 0;
				boolean log = mats.isLog(id);
				synchronized (s) {
					if (cls == MaterialRegistry.CLASS_WATER) {
						s.water++;
						int f = below(c, x, y, z, true);
						if (f != 0) {
							s.floor.addTo(f, 1);
						}
					} else if (leaves || log) {
						s.canopy++;
						s.land++;
						if (leaves) {
							s.leaves.addTo(id, 1);
						}
						// down through the tree: its log, then the ground
						int gy = y, logId = 0, groundId = 0;
						for (int yy = y - 1; yy > y - 48; yy--) {
							int m = idAt(c, x, yy, z);
							if (m == 0) {
								continue;
							}
							if (mats.isLog(m)) {
								if (logId == 0) {
									// the trunk, upright: the first log under a canopy is often a branch lying along x or z
									// (cherry trees), and a tree built from that one showed end grain on every side
									var st = mats.stateOf(m);
									logId = st.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.AXIS)
										? mats.idOf(st.setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.AXIS,
											net.minecraft.core.Direction.Axis.Y))
										: m;
								}
								continue;
							}
							if ((mats.flagsOf(m) & MaterialRegistry.FLAG_LEAVES) != 0) {
								continue;
							}
							gy = yy;
							groundId = m;
							break;
						}
						if (logId != 0) {
							s.logs.addTo(logId, 1);
						}
						if (groundId != 0) {
							s.top.addTo(groundId, 1);
							s.canopyHeight += y - gy;
						}
					} else {
						s.land++;
						s.top.addTo(id, 1);
						int f = below(c, x, y, z, false);
						if (f != 0 && f != id) {
							s.filler.addTo(f, 1);
						}
						int dy = 0;
						if (x > 0 && topY[col - 1] != Integer.MIN_VALUE) dy = Math.max(dy, Math.abs(topY[col - 1] - y));
						if (x < 15 && topY[col + 1] != Integer.MIN_VALUE) dy = Math.max(dy, Math.abs(topY[col + 1] - y));
						if (z > 0 && topY[col - 16] != Integer.MIN_VALUE) dy = Math.max(dy, Math.abs(topY[col - 16] - y));
						if (z < 15 && topY[col + 16] != Integer.MIN_VALUE) dy = Math.max(dy, Math.abs(topY[col + 16] - y));
						if (dy >= 3) {
							s.steep.addTo(id, 1);
						}
					}
				}
				if (!touched.contains(s)) {
					touched.add(s);
				}
			}
		}
		for (Stats s : touched) {
			synchronized (s) {
				if (!s.published && s.land + s.water >= ENOUGH) {
					s.published = true;
					publish(s);
				}
			}
		}
	}

	private static int idAt(ChunkAccess c, int x, int y, int z) {
		int i = c.getSectionIndex(y);
		if (i < 0 || i >= c.getSectionsCount()) {
			return 0;
		}
		BlockState st = c.getSections()[i].getBlockState(x, y & 15, z);
		if (st.isAir()) {
			return 0;
		}
		int id = MaterialRegistry.get().idOf(st);
		return MaterialRegistry.get().isPlant(id) ? 0 : id; // plants: not what a palette is made of
	}

	/** first LOD block under (x, y, z) that is not water (when skipping water) */
	private static int below(ChunkAccess c, int x, int y, int z, boolean skipWater) {
		MaterialRegistry mats = MaterialRegistry.get();
		for (int yy = y - 1; yy > y - 64; yy--) {
			int m = idAt(c, x, yy, z);
			if (m != 0 && !(skipWater && mats.classOf(m) == MaterialRegistry.CLASS_WATER)) {
				return m;
			}
		}
		return 0;
	}

	private static int mode(Int2IntOpenHashMap m, int fallback) {
		int best = fallback, n = -1;
		for (var e : m.int2IntEntrySet()) {
			if (e.getIntValue() > n) {
				n = e.getIntValue();
				best = e.getIntKey();
			}
		}
		return best;
	}

	private void publish(Stats s) {
		MaterialRegistry mats = MaterialRegistry.get();
		int grass = mats.idOf(Blocks.GRASS_BLOCK.defaultBlockState());
		int top = mode(s.top, s.water > s.land ? mats.idOf(Blocks.SAND.defaultBlockState()) : grass);
		int filler = mode(s.filler, mats.idOf(Blocks.DIRT.defaultBlockState()));
		int floor = mode(s.floor, mats.idOf(Blocks.SAND.defaultBlockState()));
		int steep = s.steep.isEmpty() ? mats.idOf(Blocks.STONE.defaultBlockState()) : mode(s.steep, top);
		int kind = Vegetation.NONE, leaves = 0, logs = 0;
		float density = 0;
		float cover = s.land == 0 ? 0 : s.canopy / (float) s.land;
		if (cover > 0.02f) {
			leaves = mode(s.leaves, mats.idOf(Blocks.OAK_LEAVES.defaultBlockState()));
			logs = mode(s.logs, mats.idOf(Blocks.OAK_LOG.defaultBlockState()));
			float height = s.canopy == 0 ? 6 : s.canopyHeight / (float) s.canopy;
			kind = kindFor(mats.stateOf(leaves), height);
			float r = Vegetation.radius(kind);
			density = Math.min(60f, cover * 256f / (float) (Math.PI * r * r));
		}
		boolean freezes = s.holder.value().getBaseTemperature() < 0.15f;
		SurfacePalette p = SurfacePalette.learned(top, filler, floor, steep, freezes, kind, density, leaves, logs);
		Identifier key = s.holder.unwrapKey().map(k -> k.identifier()).orElseThrow();
		SurfacePalette.putLearned(key, p);
		learned.add(BiomeRegistry.get().indexOf(s.holder));
		ExtremeHorizons.LOG.info("learned biome {}: top {} filler {} floor {} steep {} trees {} x{} ({} / {})", key, name(top), name(filler),
			name(floor), name(steep), kind, String.format(Locale.ROOT, "%.1f", density), name(leaves), name(logs));
		save();
	}

	/** the closest built-in tree shape for these leaves (modded leaves: by height) */
	private static int kindFor(BlockState leaves, float height) {
		Block b = leaves.getBlock();
		if (b == Blocks.SPRUCE_LEAVES) return height > 14 ? Vegetation.TALL_SPRUCE : Vegetation.SPRUCE;
		if (b == Blocks.BIRCH_LEAVES) return height > 10 ? Vegetation.TALL_BIRCH : Vegetation.BIRCH;
		if (b == Blocks.JUNGLE_LEAVES) return Vegetation.JUNGLE;
		if (b == Blocks.ACACIA_LEAVES) return Vegetation.ACACIA;
		if (b == Blocks.DARK_OAK_LEAVES) return Vegetation.DARK_OAK;
		if (b == Blocks.PALE_OAK_LEAVES) return Vegetation.PALE_OAK;
		if (b == Blocks.CHERRY_LEAVES) return Vegetation.CHERRY;
		if (b == Blocks.MANGROVE_LEAVES) return Vegetation.MANGROVE;
		if (leaves.is(BlockTags.LEAVES) && height > 16) return Vegetation.JUNGLE;
		return height > 10 ? Vegetation.TALL_BIRCH : Vegetation.OAK;
	}

	private static String name(int id) {
		return id == 0 ? "-" : BuiltInRegistries.BLOCK.getKey(MaterialRegistry.get().stateOf(id).getBlock()).toString();
	}

	private static int idOfName(String n) {
		if (n.equals("-")) {
			return 0;
		}
		Block b = BuiltInRegistries.BLOCK.getValue(Identifier.parse(n));
		return b == null || b == Blocks.AIR ? 0 : MaterialRegistry.get().idOf(b.defaultBlockState());
	}

	// ------------------------------------------------------------------ sampling far biomes

	/** seed-generation threads: an unknown biome at block (x, z) */
	public void sawGuessed(Holder<Biome> biome, int x, int z) {
		Identifier key = biome.unwrapKey().map(k -> k.identifier()).orElse(null);
		if (key == null || sampled.contains(key)) {
			return;
		}
		Stats s = stats.get(key);
		if (s != null && s.published) {
			return;
		}
		samples.putIfAbsent(key, new long[] {x, z});
	}

	/** render thread: the next biome sample to generate (block x, z), or null */
	public long @Nullable [] takeSample() {
		for (Map.Entry<Identifier, long[]> e : samples.entrySet()) {
			if (sampled.add(e.getKey())) {
				samples.remove(e.getKey());
				return e.getValue();
			}
			samples.remove(e.getKey());
		}
		return null;
	}

	public int pendingSamples() {
		return samples.size();
	}

	// ------------------------------------------------------------------ persistence

	private synchronized void save() {
		if (file == null) {
			return;
		}
		StringBuilder sb = new StringBuilder("# Extreme Horizons: palettes learned from exact generation (biome top filler floor steep freezes trees density leaves log)\n");
		for (var e : SurfacePalette.learnedEntries().entrySet()) {
			SurfacePalette p = e.getValue();
			sb.append(e.getKey()).append(' ').append(name(p.top)).append(' ').append(name(p.filler)).append(' ').append(name(p.floor))
				.append(' ').append(name(p.steep)).append(' ').append(p.freezes).append(' ').append(p.trees).append(' ')
				.append(String.format(Locale.ROOT, "%.3f", p.treeDensity)).append(' ').append(name(p.leavesOverride)).append(' ')
				.append(name(p.logOverride)).append('\n');
		}
		try {
			Files.writeString(file, sb, StandardCharsets.UTF_8);
		} catch (Exception e) {
			ExtremeHorizons.LOG.warn("cannot save {}", file, e);
		}
	}

	private void load() {
		if (file == null || !Files.isRegularFile(file)) {
			return;
		}
		try {
			for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
				if (line.isBlank() || line.startsWith("#")) {
					continue;
				}
				String[] a = line.trim().split(" ");
				if (a.length < 10) {
					continue;
				}
				Identifier key = Identifier.parse(a[0]);
				SurfacePalette p = SurfacePalette.learned(idOfName(a[1]), idOfName(a[2]), idOfName(a[3]), idOfName(a[4]), Boolean.parseBoolean(a[5]),
					Integer.parseInt(a[6]), Float.parseFloat(a[7]), idOfName(a[8]), idOfName(a[9]));
				SurfacePalette.putLearned(key, p);
				sampled.add(key);
			}
		} catch (Exception e) {
			ExtremeHorizons.LOG.warn("cannot read {}", file, e);
		}
	}
}
