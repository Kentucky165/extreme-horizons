package dev.extremehorizons.gen.structure;

import dev.extremehorizons.ExtremeHorizons;
import dev.extremehorizons.data.Levels;
import dev.extremehorizons.data.MaterialRegistry;
import dev.extremehorizons.data.NodeVolume;
import dev.extremehorizons.data.Voxel;
import dev.extremehorizons.gen.SeedContext;
import dev.extremehorizons.mixin.access.ChunkGeneratorFeaturesAccessor;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2LongMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.FeatureSorter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.feature.AbstractHugeMushroomFeature;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.FallenTreeFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.HugeFungusFeature;
import net.minecraft.world.level.levelgen.feature.TreeFeature;
import net.minecraft.world.level.levelgen.feature.WeightedPlacedFeature;
import net.minecraft.world.level.levelgen.feature.configurations.RandomBooleanFeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.RandomFeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.SimpleRandomFeatureConfiguration;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

/**
 * The world's own trees in the nearest LOD rings (R125: trees predicted far more accurately, out to a ~64 chunk
 * render distance - the hashed scatter put its trees anywhere, and flying in, every tree
 * jumped somewhere else as the real chunks came).
 *
 * Per chunk, exactly what the game's decoration step does for trees: every tree feature of the vegetal step (TreeFeature,
 * huge mushrooms and fungi, fallen trees, and the selectors that choose among them - whatever datapacks and mods made of
 * them) with the random numbers the game seeds it with for that chunk (decoration seed of the chunk, feature seed of the
 * feature's index in the step), its placement modifiers (count, rarity, square, heightmap, water depth, biome, survival)
 * and its tree code - placed into a {@link StampWorld} over the seed sampler's ground (exact near the ground, the
 * lattice estimate over it). Every other feature is left out: each feature has its own seed, so leaving one out changes
 * no other's numbers. What differs from the real chunks: the order trees of neighbouring chunks meet in (a tree the game
 * finds blocked by another chunk's, or a canopy merged with it), what other features put there first (a boulder, a lake),
 * and wherever the predicted ground is off.
 *
 * The blocks of a chunk are kept (positions + materials, a few KiB) and laid into every node of the levels that draw
 * them; the hashed trees are left out there (SeedNodeGenerator, exactTrees).
 */
public final class TreeLayer {
	private static final int STEP = GenerationStep.Decoration.VEGETAL_DECORATION.ordinal();
	/** blocks of a chunk's trees reach this far into its neighbours (the game's feature region: one chunk) */
	private static final int REACH = 16;

	/** a chunk's tree blocks: (x + 16) | (z + 16) << 6 | (y - minY) << 12 around the chunk's corner, and their materials */
	public static final class Trees {
		static final Trees EMPTY = new Trees(new int[0], new char[0], 0, 0);
		final int[] pos;
		final char[] mat;
		final int minY, maxY;

		Trees(int[] pos, char[] mat, int minY, int maxY) {
			this.pos = pos;
			this.mat = mat;
			this.minY = minY;
			this.maxY = maxY;
		}

		long bytes() {
			return 48L + pos.length * 6L;
		}
	}

	private static final class Entry {
		volatile Trees trees;
		volatile long lastUsed;
	}

	private final ServerLevel level;
	private final SeedContext seed;
	private final FastStructureGen gen;
	private final long levelSeed;
	private final BlockState body, fluid;
	private final int[] index;
	private final PlacedFeature[] features;
	private final String[] names;
	private final ConcurrentHashMap<Long, Entry> entries = new ConcurrentHashMap<>();
	private final AtomicLong bytes = new AtomicLong();
	private final long bytesMax = Math.max(64L << 20, Runtime.getRuntime().maxMemory() / 32);
	private final Set<String> reported = ConcurrentHashMap.newKeySet();
	private final LongAdder chunksBuilt = new LongAdder(), chunkNanos = new LongAdder(), blocksKept = new LongAdder(), groundColumns = new LongAdder(),
		groundNanos = new LongAdder(), nodes = new LongAdder(), applyNanos = new LongAdder(), evicted = new LongAdder(), failures = new LongAdder();
	private volatile boolean closed;
	/**
	 * place a chunk's trees over the trees of the neighbours that come first in a fixed order (off: alone). Measured
	 * (treediff, 25 chunks each, trunk feet on the real ground): alone 68-69% of the real trunks at the same column
	 * (+15-20% within 2 blocks) with 3-25% too many in dense forests; in order 59-63% with 2-15% too many, at twice the
	 * cost (the neighbours' trees first). The game's order depends on how the chunks were loaded: a wrong guess drops a
	 * real tree, so both see about as many trees change when the chunks come - alone is the cheaper one
	 */
	public static volatile boolean neighbourOrder;

	public TreeLayer(ServerLevel level, SeedContext seed) {
		this.level = level;
		this.seed = seed;
		MaterialRegistry mats = MaterialRegistry.get();
		this.body = mats.stateOf(seed.bodyMaterial);
		this.fluid = seed.fluidMaterial == 0 ? net.minecraft.world.level.block.Blocks.AIR.defaultBlockState() : mats.stateOf(seed.fluidMaterial);
		ChunkGenerator real = level.getChunkSource().getGenerator();
		this.gen = new FastStructureGen(real, seed, body, fluid);
		this.levelSeed = level.getSeed();
		IntArrayList idx = new IntArrayList();
		List<PlacedFeature> fs = new ArrayList<>();
		List<String> ns = new ArrayList<>();
		try {
			List<FeatureSorter.StepFeatureData> steps = ((ChunkGeneratorFeaturesAccessor) real).eh$featuresPerStep().get();
			if (STEP < steps.size()) {
				List<PlacedFeature> list = steps.get(STEP).features();
				var registry = level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.PLACED_FEATURE);
				Map<Object, Boolean> memo = new IdentityHashMap<>();
				for (int i = 0; i < list.size(); i++) {
					PlacedFeature f = list.get(i);
					if (treeLike(f, memo, 0)) {
						idx.add(i);
						fs.add(f);
						ns.add(registry.getResourceKey(f).map(k -> k.identifier().toString()).orElse("#" + i));
					}
				}
			}
		} catch (RuntimeException e) {
			ExtremeHorizons.LOG.warn("LOD trees: the generator's features could not be read; the hashed trees stay", e);
		}
		this.index = idx.toIntArray();
		this.features = fs.toArray(PlacedFeature[]::new);
		this.names = ns.toArray(String[]::new);
		ExtremeHorizons.LOG.info("LOD trees for {}: {} tree features of the vegetal step ({})", level.dimension().identifier(), index.length,
			String.join(" ", ns.size() > 40 ? ns.subList(0, 40) : ns) + (ns.size() > 40 ? " ..." : ""));
	}

	/** any features to place: else the layer does nothing (and the hashed trees stay) */
	public boolean active() {
		return index.length > 0 && !closed;
	}

	public void close() {
		closed = true;
		entries.clear();
		bytes.set(0);
	}

	/** a tree, a huge mushroom or fungus, a fallen tree - or a selector that may choose one */
	private static boolean treeLike(PlacedFeature f, Map<Object, Boolean> memo, int depth) {
		return treeLike(f.feature().value(), memo, depth);
	}

	private static boolean treeLike(ConfiguredFeature<?, ?> cf, Map<Object, Boolean> memo, int depth) {
		Boolean known = memo.get(cf);
		if (known != null) {
			return known;
		}
		if (depth > 8) {
			return false;
		}
		memo.put(cf, false); // (cycles)
		Feature<?> feature = cf.feature();
		boolean tree = feature instanceof TreeFeature || feature instanceof AbstractHugeMushroomFeature || feature instanceof HugeFungusFeature
			|| feature instanceof FallenTreeFeature;
		if (!tree) {
			Object config = cf.config();
			if (config instanceof RandomFeatureConfiguration r) {
				for (WeightedPlacedFeature w : r.features) {
					tree |= treeLike(w.feature.value(), memo, depth + 1);
				}
				tree |= treeLike(r.defaultFeature.value(), memo, depth + 1);
			} else if (config instanceof SimpleRandomFeatureConfiguration r) {
				for (Holder<PlacedFeature> h : r.features) {
					tree |= treeLike(h.value(), memo, depth + 1);
				}
			} else if (config instanceof RandomBooleanFeatureConfiguration r) {
				tree |= treeLike(r.featureTrue.value(), memo, depth + 1) || treeLike(r.featureFalse.value(), memo, depth + 1);
			} else if (!feature.getClass().getName().startsWith("net.minecraft.")) {
				// a mod's own tree feature class
				String n = feature.getClass().getSimpleName().toLowerCase(Locale.ROOT);
				tree = n.contains("tree") || n.contains("mushroom") || n.contains("fungus") || n.contains("fungi");
			}
		}
		memo.put(cf, tree);
		return tree;
	}

	// ------------------------------------------------------------------ per chunk

	/** the trees the game places from chunk (cx, cz), made the first time a node asks */
	public Trees trees(int cx, int cz) {
		long key = net.minecraft.world.level.ChunkPos.pack(cx, cz);
		Entry e = entries.get(key);
		if (e == null) {
			Entry fresh = new Entry();
			e = entries.putIfAbsent(key, fresh);
			if (e == null) {
				e = fresh;
			}
		}
		Trees t = e.trees;
		if (t == null) {
			synchronized (e) {
				t = e.trees;
				if (t == null) {
					t = build(cx, cz);
					e.trees = t;
					if (bytes.addAndGet(t.bytes()) > bytesMax) {
						evict();
					}
				}
			}
		}
		e.lastUsed = System.nanoTime();
		return t;
	}

	private void evict() {
		long now = System.nanoTime();
		for (long age = 30_000_000_000L; age >= 0 && bytes.get() > bytesMax * 3 / 4; age = age == 0 ? -1 : age / 4) {
			var it = entries.entrySet().iterator();
			while (it.hasNext()) {
				Entry en = it.next().getValue();
				Trees t = en.trees;
				if (t != null && now - en.lastUsed >= age) {
					synchronized (en) {
						if (en.trees == t) {
							it.remove();
							bytes.addAndGet(-t.bytes());
							evicted.increment();
						}
					}
				}
			}
		}
	}

	private Trees build(int cx, int cz) {
		if (closed || index.length == 0) {
			return Trees.EMPTY;
		}
		long t0 = System.nanoTime();
		int x0 = cx << 4, z0 = cz << 4;
		int minY = level.getMinY();
		BoundingBox writable = new BoundingBox(x0 - REACH, minY, z0 - REACH, x0 + 15 + REACH, level.getMaxY(), z0 + 15 + REACH);
		StampWorld world = new StampWorld(level, seed, gen, body, fluid, writable, true, true);
		// the trees of the neighbours that come first (a fixed order: the chunk's colour in a 2x2 pattern, lower first).
		// The game places a chunk's trees after some of its neighbours', and their canopies take ground: the heightmap
		// lands on the leaves there and the sapling check fails - in a dark forest half of the attempts. Alone, every
		// chunk had them all (twice the trunks of the real dark forest). Which neighbour came first in the world depends
		// on how the chunks were loaded; the pattern gives each pair of neighbours one order, as the world does
		int colour = (cx & 1) + 2 * (cz & 1);
		world.piece = -1;
		MaterialRegistry mats0 = MaterialRegistry.get();
		BlockPos.MutableBlockPos fp = new BlockPos.MutableBlockPos();
		if (neighbourOrder) {
			for (int dz = -1; dz <= 1; dz++) {
				for (int dx = -1; dx <= 1; dx++) {
					int nx = cx + dx, nz = cz + dz;
					if ((dx | dz) == 0 || (nx & 1) + 2 * (nz & 1) >= colour) {
						continue;
					}
					Trees n = trees(nx, nz);
					int ox = (nx << 4) - REACH, oz = (nz << 4) - REACH;
					for (int k = 0; k < n.pos.length; k++) {
						int v = n.pos[k];
						int wx = ox + (v & 63), wz = oz + (v >> 6 & 63);
						if (wx < writable.minX() || wx > writable.maxX() || wz < writable.minZ() || wz > writable.maxZ()) {
							continue;
						}
						fp.set(wx, minY + (v >>> 12), wz);
						world.chunk(wx >> 4, wz >> 4).setBlockState(fp, mats0.stateOf(mats0.baseOf(n.mat[k])), 0);
					}
				}
			}
		}
		StampWorld.Region region = world.region(cx, cz);
		// the game's numbers for this chunk: its decoration seed, each feature's seed by its index in the step
		WorldgenRandom random = new WorldgenRandom(new XoroshiroRandomSource(0L));
		long decorationSeed = random.setDecorationSeed(levelSeed, x0, z0);
		BlockPos origin = new BlockPos(x0, minY, z0);
		StampWorld.PLACING.set(true);
		try {
			for (int k = 0; k < index.length; k++) {
				random.setFeatureSeed(decorationSeed, index[k], STEP);
				world.piece = k;
				try {
					features[k].placeWithBiomeCheck(region, gen, random, origin);
				} catch (RuntimeException ex) {
					failures.increment();
					if (reported.add(names[k] + ":" + ex.getClass().getName())) {
						ExtremeHorizons.LOG.warn("LOD trees: {} failed in a predicted chunk (shown once; the rest is drawn)", names[k], ex);
					}
				}
			}
		} finally {
			StampWorld.PLACING.set(false);
		}
		// the blocks, around the chunk's corner
		MaterialRegistry mats = MaterialRegistry.get();
		IntArrayList pos = new IntArrayList();
		it.unimi.dsi.fastutil.chars.CharArrayList mat = new it.unimi.dsi.fastutil.chars.CharArrayList();
		// the highest tree block per column (snow lands on it where it is cold up there)
		Int2IntOpenHashMap topIndex = new Int2IntOpenHashMap();
		topIndex.defaultReturnValue(-1);
		int lo = Integer.MAX_VALUE, hi = Integer.MIN_VALUE;
		for (StampWorld.Chunk c : world.chunks()) {
			int dx = (c.cx - cx) * 16 + REACH, dz = (c.cz - cz) * 16 + REACH;
			if (dx < 0 || dz < 0 || dx > 2 * REACH || dz > 2 * REACH) {
				continue;
			}
			for (Int2LongMap.Entry b : c.blocks.int2LongEntrySet()) {
				if ((int) (b.getLongValue() >>> 32) < 0) {
					continue; // a neighbour's tree, written before this chunk's
				}
				BlockState state = Block.stateById((int) b.getLongValue());
				if (state.isAir()) {
					continue;
				}
				int k = b.getIntKey();
				int x = dx + (k & 15), z = dz + (k >> 4 & 15), y = k >>> 8;
				int id = mats.idOf(state);
				if (id == 0 || id > Character.MAX_VALUE) {
					continue;
				}
				int col = x | z << 6;
				int at = pos.size();
				pos.add(col | y << 12);
				mat.add((char) id);
				lo = Math.min(lo, y);
				hi = Math.max(hi, y);
				int prev = topIndex.get(col);
				if (prev < 0 || (pos.getInt(prev) >>> 12) < y) {
					topIndex.put(col, at);
				}
			}
		}
		if (pos.isEmpty()) {
			chunkNanos.add(System.nanoTime() - t0);
			chunksBuilt.increment();
			return Trees.EMPTY;
		}
		// snow on the top leaves where it is cold enough (the game's freeze_top_layer, R121)
		if (!seed.hasCeiling) {
			BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
			var sampler = seed.sampler();
			int sea = seed.seaLevel;
			for (var te : topIndex.int2IntEntrySet()) {
				int at = te.getIntValue();
				int id = mat.getChar(at);
				if ((mats.flagsOf(id) & MaterialRegistry.FLAG_LEAVES) == 0) {
					continue;
				}
				int col = te.getIntKey();
				int wx = x0 - REACH + (col & 63), wz = z0 - REACH + (col >> 6), wy = minY + (pos.getInt(at) >>> 12);
				if (sampler.biome(wx, wy + 1, wz).value().coldEnoughToSnow(p.set(wx, wy + 1, wz), sea)) {
					mat.set(at, (char) mats.snowyOf(id));
				}
			}
		}
		Trees t = new Trees(pos.toIntArray(), mat.toCharArray(), lo, hi);
		chunksBuilt.increment();
		blocksKept.add(t.pos.length);
		groundColumns.add(world.groundColumns);
		groundNanos.add(world.groundNanos);
		chunkNanos.add(System.nanoTime() - t0);
		return t;
	}

	// ------------------------------------------------------------------ into a node

	/**
	 * the trees reaching into the node, into its voxels (levels with voxels of 1-2 blocks; coarser ones keep the hashed
	 * trees). topVoxel: each padded column's terrain top (world voxel row); biome: each column's biome index. True when
	 * anything was written.
	 */
	public boolean apply(NodeVolume vol, int[] topVoxel, int[] biome) {
		int lvl = vol.level;
		if (!active() || lvl > 1) {
			return false;
		}
		long t0 = System.nanoTime();
		final int s = 1 << lvl, P = NodeVolume.P, plane = NodeVolume.PLANE, h = vol.heightVoxels, span = Levels.sectionBlocks(lvl);
		final int x0 = vol.nodeX << Levels.sectionBlockShift(lvl), z0 = vol.nodeZ << Levels.sectionBlockShift(lvl);
		// the padded columns, in blocks
		final int bx0 = x0 - s, bz0 = z0 - s, bx1 = x0 + span + s - 1, bz1 = z0 + span + s - 1;
		final int nvy = vol.worldVoxelBottom();
		final int minY = level.getMinY();
		int[] data = vol.data;
		MaterialRegistry mats = MaterialRegistry.get();
		int lo = Integer.MAX_VALUE, hi = Integer.MIN_VALUE;
		// coarser voxels: blocks counted per voxel, the highest block's material wins (what is seen from above)
		Int2IntOpenHashMap count = lvl == 0 ? null : new Int2IntOpenHashMap();
		Int2IntOpenHashMap top = lvl == 0 ? null : new Int2IntOpenHashMap();
		for (int cz = (bz0 - REACH) >> 4; cz <= (bz1 + REACH) >> 4; cz++) {
			for (int cx = (bx0 - REACH) >> 4; cx <= (bx1 + REACH) >> 4; cx++) {
				Trees t = trees(cx, cz);
				if (t.pos.length == 0) {
					continue;
				}
				int ox = (cx << 4) - REACH, oz = (cz << 4) - REACH;
				int[] pos = t.pos;
				char[] mat = t.mat;
				for (int k = 0; k < pos.length; k++) {
					int v = pos[k];
					int wx = ox + (v & 63), wz = oz + (v >> 6 & 63);
					if (wx < bx0 || wx > bx1 || wz < bz0 || wz > bz1) {
						continue;
					}
					int wy = minY + (v >>> 12);
					int i = Math.floorDiv(wx - bx0, s), j = Math.floorDiv(wz - bz0, s);
					int py = Math.floorDiv(wy, s) - nvy;
					if (py < 0 || py >= h) {
						continue;
					}
					int c = j * P + i;
					if (lvl == 0) {
						int id = mat[k];
						int idx = c + py * plane;
						int cur = Voxel.material(data[idx]);
						byte cls = mats.classOf(id);
						if (cls == MaterialRegistry.CLASS_PLANT && cur != 0) {
							continue; // a vine or a carpet never takes a solid block's place
						}
						data[idx] = mats.voxel(id, biome[c], 0);
						lo = Math.min(lo, py);
						hi = Math.max(hi, py);
					} else {
						int id = mat[k];
						if (mats.classOf(id) == MaterialRegistry.CLASS_PLANT) {
							continue; // no plants in voxels of 2+ blocks
						}
						int key = c | py << 11;
						count.addTo(key, 1);
						int prev = top.get(key);
						// the highest block's material: wy kept in the high bits
						int packed = (wy - minY) << 16 | id;
						if (!top.containsKey(key) || (prev >>> 16) < (wy - minY)) {
							top.put(key, packed);
						}
					}
				}
			}
		}
		if (lvl > 0) {
			for (var e : count.int2IntEntrySet()) {
				if (e.getIntValue() < 2) {
					continue; // a voxel a leaf's corner reaches into stays as it was
				}
				int key = e.getIntKey();
				int c = key & 2047, py = key >>> 11;
				if (py + nvy < topVoxel[c]) {
					continue; // inside the coarse terrain
				}
				int id = top.get(key) & 0xFFFF;
				data[c + py * plane] = mats.voxel(id, biome[c], 0);
				lo = Math.min(lo, py);
				hi = Math.max(hi, py);
			}
		}
		nodes.increment();
		applyNanos.add(System.nanoTime() - t0);
		if (lo > hi) {
			return false;
		}
		for (int k = 0; k < vol.sections; k++) {
			int r0 = 1 + k * Levels.SECTION, r1 = r0 + Levels.SECTION - 1;
			if (r1 >= lo - 1 && r0 <= hi + 1) {
				vol.sectionState[k] = 0;
			}
		}
		return true;
	}

	// ------------------------------------------------------------------ harness

	/** the chunk's tree blocks as world positions and materials (harness treecmp): x, y, z, material per entry */
	public int[] blocksOf(int cx, int cz) {
		Trees t = trees(cx, cz);
		int[] out = new int[t.pos.length * 4];
		int ox = (cx << 4) - REACH, oz = (cz << 4) - REACH, minY = level.getMinY();
		for (int k = 0; k < t.pos.length; k++) {
			int v = t.pos[k];
			out[k * 4] = ox + (v & 63);
			out[k * 4 + 1] = minY + (v >>> 12);
			out[k * 4 + 2] = oz + (v >> 6 & 63);
			out[k * 4 + 3] = t.mat[k];
		}
		return out;
	}

	/** harness: everything made again when next asked for */
	public void forget() {
		entries.clear();
		bytes.set(0);
	}

	public String stats() {
		long n = chunksBuilt.sum();
		return String.format(Locale.ROOT,
			"trees: %d features, %d chunks made (%.2f ms each, ground %.2f ms of it, %.0f columns), %.0f blocks each, %d failures, %d kept (%.1f MiB, %d evicted); nodes %d (%.2f ms each)",
			index.length, n, n == 0 ? 0 : chunkNanos.sum() / 1e6 / n, n == 0 ? 0 : groundNanos.sum() / 1e6 / n, n == 0 ? 0 : (double) groundColumns.sum() / n,
			n == 0 ? 0 : (double) blocksKept.sum() / n, failures.sum(), entries.size(), bytes.get() / 1048576.0, evicted.sum(), nodes.sum(),
			nodes.sum() == 0 ? 0 : applyNanos.sum() / 1e6 / nodes.sum());
	}
}
