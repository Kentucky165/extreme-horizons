package dev.extremehorizons.compat.bigglobe;

import builderb0y.bigglobe.chunkgen.BigGlobeScriptedChunkGenerator;
import builderb0y.bigglobe.chunkgen.QuadHolder;
import builderb0y.bigglobe.chunkgen.ScriptedColumnBiomeSource;
import builderb0y.bigglobe.chunkgen.scripted.BlockSegmentList;
import builderb0y.bigglobe.chunkgen.scripted.Layer;
import builderb0y.bigglobe.columns.scripted.ScriptedColumn;
import dev.extremehorizons.data.BiomeRegistry;
import dev.extremehorizons.data.Levels;
import dev.extremehorizons.data.MaterialRegistry;
import dev.extremehorizons.data.NodeVolume;
import dev.extremehorizons.data.Voxel;
import dev.extremehorizons.gen.NodeSource;
import dev.extremehorizons.gen.SeedNodeGenerator;
import dev.extremehorizons.gen.SurfacePalette;
import dev.extremehorizons.gen.Vegetation;
import dev.extremehorizons.gen.exact.BiomeLearning;
import java.util.Arrays;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.Nullable;

/**
 * Big Globe worlds: far terrain straight from Big Globe's own column scripts, the same way its Distant Horizons and
 * built-in LOD paths make theirs. Per 2x2 group of sample columns (one column per voxel, at the voxel centres) its root
 * layer emits the exact block segments of each column (underground filled as stone, no caves: Big Globe's own LOD
 * setting), which are voxelised with the real-chunk rules (a voxel is solid when at least half its blocks are, then
 * water likewise, else air with the sky light found there). The biome comes from Big Globe's biome script at the
 * surface. Big Globe places no features in this path, so trees come from {@link Vegetation} like in seed generation:
 * each Big Globe biome's species, density, leaves and logs are learned from exact generation (Big Globe's own features
 * on private chunks, near the player and at a sample spot per new biome), guessed until then.
 */
final class BigGlobeSource implements NodeSource {
	private static final int P = NodeVolume.P;

	private final BigGlobeScriptedChunkGenerator gen;
	private final Layer layer;
	private final int minY, maxY, sea;
	private final boolean skyLight, roof;
	/** no caves carved or marked here: the End (RealOverlay.noCaveLine, no roof - the nether keeps what it had) */
	private final boolean noCaves;
	private final @Nullable ScriptedColumnBiomeSource biomeScript;
	private final ServerLevel level;
	private final ThreadLocal<State> state = ThreadLocal.withInitial(State::new);
	private final long seed;
	private final net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> dimension;
	/** Big Globe's own tree rule (its overworld); null elsewhere: learned trees per biome then */
	private final @Nullable BigGlobeTrees bgTrees;
	/** Big Globe's rock replacers (bedrock, rock layer bands) for the columns (dimensions with a roof: its nether) */
	private final @Nullable NetherRock rock;
	/** Big Globe's nether decoration, exactly, for level-0 nodes (dimensions with a roof) */
	private final @Nullable NetherDecor decor;
	/** its trees in a fixed order (the game grows them from it too) */
	private final @Nullable NetherForest forest;
	/** the nether's coarse levels' decoration (null: not the nether, or off) */
	private final @Nullable NetherModel model;
	private static final java.util.concurrent.atomic.AtomicLong MODEL_FAILS = new java.util.concurrent.atomic.AtomicLong();
	private volatile @Nullable BiomeLearning learning;

	/** one per level: the LODs, the harness and the game's nether trees (NetherForest) share its caches */
	private static final java.util.Map<ServerLevel, BigGlobeSource> SOURCES = new java.util.WeakHashMap<>();

	static @Nullable NodeSource create(ServerLevel sl) {
		if (!(sl.getChunkSource().getGenerator() instanceof BigGlobeScriptedChunkGenerator g) || g.columnEntryRegistry == null) {
			return null;
		}
		synchronized (SOURCES) {
			return SOURCES.computeIfAbsent(sl, l -> new BigGlobeSource(l, g));
		}
	}

	/** the nether forest of a Big Globe level with a roof (null: none) */
	static @Nullable NetherForest netherForest(ServerLevel sl) {
		return create(sl) instanceof BigGlobeSource b ? b.forest : null;
	}

	private BigGlobeSource(ServerLevel sl, BigGlobeScriptedChunkGenerator g) {
		this.level = sl;
		this.gen = g;
		this.layer = g.layer.value();
		this.minY = g.height.min_y();
		this.maxY = g.height.max_y();
		this.sea = g.height.sea_level() != null ? g.height.sea_level() : sl.getSeaLevel();
		this.skyLight = sl.dimensionType().hasSkyLight();
		this.roof = sl.dimensionType().hasCeiling();
		this.noCaves = !roof && dev.extremehorizons.ingest.RealOverlay.noCaveLine(sl);
		this.biomeScript = g.getBiomeSource() instanceof ScriptedColumnBiomeSource b ? b : null;
		this.seed = sl.getSeed();
		this.dimension = sl.dimension();
		this.bgTrees = BigGlobeTrees.create(g, seed, sea);
		this.rock = roof && dev.extremehorizons.core.EhConfig.get().bigGlobeRockLayers ? NetherRock.create(g, minY, maxY) : null;
		this.decor = roof && g.feature_dispatcher != null && dev.extremehorizons.core.EhConfig.get().bigGlobeNetherDecoration
			? new NetherDecor(g, sl, minY, maxY, new NetherDecor.Raw() {
				@Override
				public int @Nullable [][] chunk(int cx, int cz) {
					return rawChunk(cx, cz);
				}

				@Override
				public java.util.@Nullable List<builderb0y.bigglobe.scripting.wrappers.StructureStartWrapper> starts(int cx, int cz) {
					return startsIn(cx, cz);
				}
			}) : null;
		this.forest = decor != null ? new NetherForest(decor, minY) : null;
		this.model = roof && dev.extremehorizons.core.EhConfig.get().bigGlobeNetherFarDecoration ? NetherModel.create(g, sl, minY, maxY) : null;
	}

	/**
	 * every structure start whose box reaches into chunk (cx, cz) - their pieces are placed in its feature step - or null
	 * while the regions are still being looked up
	 */
	java.util.@Nullable List<builderb0y.bigglobe.scripting.wrappers.StructureStartWrapper> startsIn(int cx, int cz) {
		if (structuresFailed || !gen.structuresEnabled || !dev.extremehorizons.core.EhConfig.get().bigGlobeStructureTerrain) {
			return java.util.List.of();
		}
		var raw = gen.getOverriders().rawColumnValues;
		int x0 = cx << 4, z0 = cz << 4, x1 = x0 + 15, z1 = z0 + 15;
		java.util.Map<String, builderb0y.bigglobe.scripting.wrappers.StructureStartWrapper> found = new java.util.LinkedHashMap<>();
		for (int rz = z0 >> REGION_SHIFT; rz <= z1 >> REGION_SHIFT; rz++) {
			for (int rx = x0 >> REGION_SHIFT; rx <= x1 >> REGION_SHIFT; rx++) {
				var f = regionFuture(regionsAll, rx, rz, true, raw);
				if (!f.isDone()) {
					return null;
				}
				if (f.isCompletedExceptionally()) {
					return java.util.List.of();
				}
				for (Found x : f.join()) {
					var bb = x.w.box();
					if (bb.maxX() >= x0 && bb.maxZ() >= z0 && bb.minX() <= x1 && bb.minZ() <= z1) {
						found.putIfAbsent(x.id + "@" + bb.minX() + "," + bb.minY() + "," + bb.minZ(), x.w);
					}
				}
			}
		}
		return new java.util.ArrayList<>(found.values());
	}

	/**
	 * per chunk: its raw terrain as NetherDecor reads it. Two tiers: the last RAW_HOT chunks as they are read (int runs),
	 * and every chunk kept in a compact form (rawCold: its block states in a palette, a run in 16 bits) - twice as many
	 * chunks in the same memory; a cold chunk asked for again is expanded back (~40 us)
	 */
	private final java.util.LinkedHashMap<Long, int[][]> rawChunks = new java.util.LinkedHashMap<>(4096, 0.75f, true);
	private final java.util.LinkedHashMap<Long, CompactRaw> rawCold = new java.util.LinkedHashMap<>(16384, 0.75f, true);
	private long rawColdBytes;
	private static final int RAW_HOT = 768;

	/** a raw chunk's runs with their states from a palette (top << 6 | index), or as they were (wide) past 64 states */
	private record CompactRaw(int @Nullable [] palette, char @Nullable [][] cols, int @Nullable [][] wide, long bytes) {
		static CompactRaw of(int[][] c) {
			it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap index = new it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap();
			index.defaultReturnValue(-1);
			int[] pal = new int[64];
			long bytes = 256 * 16L;
			for (int[] col : c) {
				for (int r : col) {
					int id = r & 0xFFFFF;
					if (index.get(id) < 0 || (r >>> 20) > 1023) {
						if (index.size() >= 64 || (r >>> 20) > 1023) { // past 64 states or 1024 blocks tall: kept as it was
							for (int[] w : c) {
								bytes += 16 + w.length * 4L;
							}
							return new CompactRaw(null, null, c, bytes);
						}
						pal[index.size()] = id;
						index.put(id, index.size());
					}
				}
			}
			char[][] cols = new char[c.length][];
			for (int i = 0; i < c.length; i++) {
				int[] col = c[i];
				char[] out = new char[col.length];
				for (int j = 0; j < col.length; j++) {
					out[j] = (char) ((col[j] >>> 20) << 6 | index.get(col[j] & 0xFFFFF));
				}
				cols[i] = out;
				bytes += 16 + out.length * 2L;
			}
			int[] palette = java.util.Arrays.copyOf(pal, index.size());
			return new CompactRaw(palette, cols, null, bytes + 16 + palette.length * 4L);
		}

		int[][] expand() {
			if (wide != null) {
				return wide;
			}
			int[][] c = new int[cols.length][];
			for (int i = 0; i < cols.length; i++) {
				char[] in = cols[i];
				int[] out = new int[in.length];
				for (int j = 0; j < in.length; j++) {
					out[j] = (in[j] >>> 6) << 20 | palette[in[j] & 63];
				}
				c[i] = out;
			}
			return c;
		}
	}

	/** a raw chunk into both tiers (caller holds rawChunks) */
	private void rawPut(long k, int[][] c, @Nullable CompactRaw compact) {
		rawChunks.put(k, c);
		while (rawChunks.size() > RAW_HOT) {
			var it = rawChunks.entrySet().iterator();
			var e = it.next();
			if (e.getKey() == k) {
				break;
			}
			it.remove();
		}
		if (compact != null) {
			CompactRaw old = rawCold.put(k, compact);
			rawColdBytes += compact.bytes() - (old == null ? 0 : old.bytes());
			var it = rawCold.entrySet().iterator();
			while (rawColdBytes > RAW_BYTES_MAX && it.hasNext()) {
				var e = it.next();
				if (e.getKey() == k) {
					continue;
				}
				rawColdBytes -= e.getValue().bytes();
				it.remove();
				rawChunks.remove(e.getKey());
			}
		}
	}
	/**
	 * ints held by rawChunks: a sixteenth of the heap (~630 MB of a 10 GB heap), at least 160 MB. The level-0 and level-1
	 * rings, their decoration and the forest all read the same chunks; at 160 MB half of the raw chunks made were made
	 * again (10226 of 19606 in a cold 4-minute build, at 70-90 ms each)
	 */
	private static final long RAW_BYTES_MAX = Math.max(160L << 20, Runtime.getRuntime().maxMemory() / 16);
	/** per thread: the columns and segment lists of rawChunk */
	private final ThreadLocal<Object[]> rawState = new ThreadLocal<>();

	/**
	 * Chunk (cx, cz)'s raw terrain, block for block as Big Globe's chunk generator makes it before its feature step: the
	 * level-0 columns with the structures' overriders, the pockets' fluid and the rock replacers (harness chunkcmp:
	 * 0.07% of blocks differ, all of them decoration). Per column the runs from the bottom up, (top - minY) << 20 |
	 * block state id. Null while the structures there are still being looked up.
	 */
	int @Nullable [][] rawChunk(int cx, int cz) {
		long k = BigGlobeRegionGrowth.key(cx, cz);
		int[][] c;
		RAW_ASKED.increment();
		synchronized (rawChunks) {
			c = rawChunks.get(k);
			if (c == null) {
				CompactRaw cold = rawCold.get(k);
				if (cold != null) {
					c = cold.expand();
					rawPut(k, c, null);
					RAW_EXPANDED.increment();
				}
			}
		}
		if (c != null) {
			return c;
		}
		int x0 = cx << 4, z0 = cz << 4;
		NodeStructures ns = structures(0, x0 - 1, z0 - 1, x0 + 17, z0 + 17);
		if (ns != null && ns.pending()) {
			return null;
		}
		// every structure start here: the raw ones (pockets, quartz geodes) are placed into these columns below
		java.util.List<builderb0y.bigglobe.scripting.wrappers.StructureStartWrapper> starts = startsIn(cx, cz);
		if (starts == null) {
			return null;
		}
		Object[] rs = rawState.get();
		if (rs == null) {
			ScriptedColumn.Params p = new ScriptedColumn.Params(gen, 0, 0, new ScriptedColumn.Hints(true, ScriptedColumn.UndergroundMode.FILL, 0,
				ScriptedColumn.ColumnUsage.RAW_GENERATION));
			ScriptedColumn.Factory f = gen.columnEntryRegistry.columnFactory;
			QuadHolder.QuadColumn q = new QuadHolder.QuadColumn();
			q.set(f.create(p), f.create(p), f.create(p), f.create(p));
			rs = new Object[] {p, q};
			rawState.set(rs);
		}
		ScriptedColumn.Params p = (ScriptedColumn.Params) rs[0];
		QuadHolder.QuadColumn quad = (QuadHolder.QuadColumn) rs[1];
		BlockSegmentList[] cols = new BlockSegmentList[256];
		NetherRock.Prepared prep = rock != null ? rock.prepare(cx, cz, minY, maxY - 1) : null;
		for (int dz = 0; dz < 16; dz += 2) {
			for (int dx = 0; dx < 16; dx += 2) {
				int wx = x0 + dx, wz = z0 + dz;
				quad.at(p, wx, wz, 1);
				if (ns != null && ns.reaches(wx, wz, wx + 1, wz + 1)) {
					override(quad, ns);
				}
				QuadHolder.QuadList lists = new QuadHolder.QuadList();
				lists.createNew(minY, maxY);
				QuadHolder.generate(quad, lists, layer);
				BlockSegmentList[] l = {lists.object00, lists.object01, lists.object10, lists.object11};
				ScriptedColumn[] col = {quad.object00, quad.object01, quad.object10, quad.object11};
				for (int q = 0; q < 4; q++) {
					int x = wx + (q & 1), z = wz + (q >> 1);
					if (rock != null) {
						rock.apply(l[q], x, z, col[q], l[q].minY(), l[q].maxY() - 1, l[q].minY() == minY && l[q].maxY() == maxY ? prep : null);
					}
					cols[(z & 15) << 4 | (x & 15)] = l[q];
				}
			}
		}
		if (rock != null) {
			rock.applyOres(cols, cx, cz); // the last rock replacers (after bedrock and the rock layers), per chunk section
		}
		// then the raw structures (BigGlobeScriptedChunkGenerator.generateRawStructures): the pockets' fluid, the quartz
		// geodes - their own raw placement scripts, writing into the columns
		if (!rawStructures(cols, cx, cz, ns, starts) && ns != null && ns.pockets().length > 0) {
			for (int c2 = 0; c2 < 256; c2++) {
				int x = x0 | (c2 & 15), z = z0 | (c2 >> 4);
				if (ns.reaches(x, z, x, z)) {
					pocket(cols[c2], ns, x, z);
				}
			}
		}
		c = new int[256][];
		java.util.IdentityHashMap<BlockState, Integer> ids = new java.util.IdentityHashMap<>();
		int[] runs = new int[2048];
		for (int ci = 0; ci < 256; ci++) {
			BlockSegmentList l = cols[ci];
			int n = 0, at = minY; // first y not yet covered
			for (int sg = 0, size = l.size(); sg < size; sg++) {
				BlockSegmentList.LitSegment seg = l.get(sg);
				if (seg.value == null || seg.value.isAir()) {
					continue;
				}
				if (n + 2 > runs.length) {
					runs = java.util.Arrays.copyOf(runs, runs.length * 2);
				}
				if (seg.minY > at) {
					runs[n++] = (seg.minY - 1 - minY) << 20 | net.minecraft.world.level.block.Block.getId(net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
				}
				Integer id = ids.get(seg.value);
				if (id == null) {
					id = net.minecraft.world.level.block.Block.getId(seg.value);
					ids.put(seg.value, id);
				}
				runs[n++] = (seg.maxY - minY) << 20 | id;
				at = seg.maxY + 1;
			}
			c[ci] = java.util.Arrays.copyOf(runs, n);
		}
		long ints = 0;
		for (int[] col : c) {
			ints += col.length;
		}
		CompactRaw compact = CompactRaw.of(c);
		synchronized (rawChunks) {
			rawPut(k, c, compact);
		}
		RAW_CHUNKS_MADE.increment();
		if (!RAW_EVER.add(k)) {
			RAW_REMADE.increment(); // made before and evicted since (the cache too small for the work in flight)
		}
		RAW_INTS_MADE.add(ints);
		return c;
	}

	/** harness: raw chunks made (each one again after it fell out of the cache) */
	/** harness: every raw chunk key made once, and how many were made again */
	static final java.util.Set<Long> RAW_EVER = java.util.concurrent.ConcurrentHashMap.newKeySet();
	static final java.util.concurrent.atomic.LongAdder RAW_REMADE = new java.util.concurrent.atomic.LongAdder(), RAW_EXPANDED = new java.util.concurrent.atomic.LongAdder();
	static final java.util.concurrent.atomic.LongAdder RAW_CHUNKS_MADE = new java.util.concurrent.atomic.LongAdder(), RAW_INTS_MADE = new java.util.concurrent.atomic.LongAdder(),
		RAW_ASKED = new java.util.concurrent.atomic.LongAdder();

	/** harness: raw structure pieces placed into raw chunks, and the ones that failed */
	static final java.util.concurrent.atomic.LongAdder RAW_PIECES = new java.util.concurrent.atomic.LongAdder(), RAW_PIECE_FAILS = new java.util.concurrent.atomic.LongAdder();

	/**
	 * the raw-generation structures' pieces in chunk (cx, cz) into its columns, as Big Globe's generateRawStructures
	 * places them (their seeds, a raw-generation world over the chunk with its overriders); false if there were none
	 * (or it failed: the pockets are then filled by BigGlobeSource's own rule)
	 */
	private boolean rawStructures(BlockSegmentList[] cols, int cx, int cz, @Nullable NodeStructures ns,
		java.util.List<builderb0y.bigglobe.scripting.wrappers.StructureStartWrapper> starts) {
		var cp = new net.minecraft.world.level.ChunkPos(cx, cz);
		var chunkBox = new net.minecraft.world.level.levelgen.structure.BoundingBox(cx << 4, minY, cz << 4, (cx << 4) | 15, maxY - 1, (cz << 4) | 15);
		boolean any = false;
		for (var st : starts) {
			if (st.start().getStructure() instanceof builderb0y.bigglobe.structures.RawGenerationStructure) {
				for (var piece : st.start().getPieces()) {
					if (piece instanceof builderb0y.bigglobe.structures.RawGenerationStructure.RawGenerationStructurePiece && piece.getBoundingBox().intersects(chunkBox)) {
						any = true;
					}
				}
			}
		}
		if (!any) {
			return false;
		}
		try {
			ColumnChunk chunk = new ColumnChunk(cp, level, cols);
			var sorted = gen.getOverriders();
			var ww = new builderb0y.bigglobe.scripting.wrappers.WorldWrapper(new builderb0y.bigglobe.util.WorldOrChunk.ChunkDelegator(chunk, gen.columnSeed), gen,
				new builderb0y.bigglobe.noise.Permuter(builderb0y.bigglobe.noise.Permuter.permute(gen.columnSeed, cp)),
				new builderb0y.bigglobe.scripting.wrappers.WorldWrapper.Coordination(builderb0y.bigglobe.util.SymmetricOffset.IDENTITY, chunkBox, chunkBox),
				ScriptedColumn.ColumnUsage.RAW_GENERATION.normalHints());
			builderb0y.bigglobe.structures.ScriptStructures[] lists;
			if (ns != null && ns.lists().length == sorted.rawColumnValues.overriders().length) {
				lists = ns.lists().clone();
			} else {
				lists = new builderb0y.bigglobe.structures.ScriptStructures[sorted.rawColumnValues.overriders().length];
				java.util.Arrays.fill(lists, builderb0y.bigglobe.structures.ScriptStructures.EMPTY_SCRIPT_STRUCTURES);
			}
			ww.overriders = new builderb0y.bigglobe.scripting.wrappers.WorldWrapper.AutoOverride(lists, sorted.rawColumnValues.overriders(), sorted.rawColumnValueDependencies);
			var reg = level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.STRUCTURE);
			builderb0y.bigglobe.columns.scripted.ScriptedColumnLookup.GLOBAL.run(ww, () -> {
				var ctx = new builderb0y.bigglobe.structures.RawGenerationStructure.RawGenerationStructurePiece.Context(chunk, gen, ww, false);
				for (var st : starts) {
					var structure = st.start().getStructure();
					if (!(structure instanceof builderb0y.bigglobe.structures.RawGenerationStructure)) {
						continue;
					}
					var id = reg.getKey(structure);
					if (id == null) {
						continue;
					}
					long structureSeed = BigGlobeScriptedChunkGenerator.getStructureSeed(gen.columnSeed, id, st);
					var children = st.start().getPieces();
					for (int i = 0; i < children.size(); i++) {
						if (children.get(i) instanceof builderb0y.bigglobe.structures.RawGenerationStructure.RawGenerationStructurePiece rp
							&& children.get(i).getBoundingBox().intersects(chunkBox)) {
							ctx.pieceSeed = builderb0y.bigglobe.noise.Permuter.permute(structureSeed, i);
							rp.generateRaw(ctx);
							RAW_PIECES.increment();
						}
					}
				}
			});
			return true;
		} catch (RuntimeException | LinkageError e) {
			RAW_PIECE_FAILS.increment();
			if (RAW_PIECE_FAILS.sum() <= 3) {
				dev.extremehorizons.ExtremeHorizons.LOG.warn("Big Globe raw structures for the nether LODs failed in chunk {} {}", cx, cz, e);
			}
			return false;
		}
	}

	/** the raw chunks over an area (blocks [x0, x1] x [z0, z1]) for a level-0 node */
	private static final class Long2ObjectOpenHashMapLike {
		private final int cx0, cz0, w;
		private final int[][][] chunks;

		Long2ObjectOpenHashMapLike(int cx0, int cz0, int w, int h) {
			this.cx0 = cx0;
			this.cz0 = cz0;
			this.w = w;
			this.chunks = new int[w * h][][];
		}

		int[] column(int x, int z) {
			return chunks[((z >> 4) - cz0) * w + ((x >> 4) - cx0)][(z & 15) << 4 | (x & 15)];
		}
	}

	/** every raw chunk over the area (made here if not cached), or null when one cannot be made yet */
	private @Nullable Long2ObjectOpenHashMapLike rawChunks(int x0, int z0, int x1, int z1) {
		int cx0 = x0 >> 4, cz0 = z0 >> 4, cx1 = x1 >> 4, cz1 = z1 >> 4;
		Long2ObjectOpenHashMapLike m = new Long2ObjectOpenHashMapLike(cx0, cz0, cx1 - cx0 + 1, cz1 - cz0 + 1);
		for (int cz = cz0; cz <= cz1; cz++) {
			for (int cx = cx0; cx <= cx1; cx++) {
				int[][] c = rawChunk(cx, cz);
				if (c == null) {
					return null;
				}
				m.chunks[(cz - cz0) * m.w + (cx - cx0)] = c;
			}
		}
		return m;
	}

	/** a raw column's runs back into a segment list */
	private void fromRaw(BlockSegmentList list, int[] runs) {
		list.reset();
		int lo = minY;
		for (int r : runs) {
			int top = (r >>> 20) + minY;
			BlockState b = net.minecraft.world.level.block.Block.stateById(r & 0xFFFFF);
			if (!b.isAir()) {
				list.setBlockStates(lo, top + 1, b);
			}
			lo = top + 1;
		}
	}

	/**
	 * level 0 under a roof: Big Globe's nether decoration (NetherDecor) of the chunks around the node, into its voxels
	 * - the fungi, vines, glowstone, magma crust, fire... block for block. Computed in the background: the node is
	 * built again once every chunk that can reach into it has its decoration.
	 */
	private void netherDecor(State st, NodeVolume vol, int x0, int z0) {
		NetherDecor d = decor;
		if (d == null || d.failed) {
			return;
		}
		MaterialRegistry mats = MaterialRegistry.get();
		int span = Levels.sectionBlocks(0), r = NetherDecor.REACH_CHUNKS;
		int voxelBottom = vol.worldVoxelBottom(), h = vol.heightVoxels;
		int[] data = vol.data;
		boolean missing = false;
		java.util.List<NetherDecor.Result> found = new java.util.ArrayList<>();
		// the trees: the fixed-order forest's (asked for in the background when not there)
		java.util.List<long[]> trees = new java.util.ArrayList<>();
		if (forest != null) {
			long[][] buf = {new long[1024]};
			int[] n = {0};
			boolean ok = forest.visitArea(x0 - 1, z0 - 1, x0 + span + 1, z0 + span + 1, (x, y, z, state) -> {
				if (n[0] + 2 > buf[0].length) {
					buf[0] = java.util.Arrays.copyOf(buf[0], buf[0].length * 2);
				}
				buf[0][n[0]++] = net.minecraft.core.BlockPos.asLong(x, y, z);
				buf[0][n[0]++] = net.minecraft.world.level.block.Block.getId(state);
			});
			if (!ok) {
				missing = true;
			} else {
				trees.add(java.util.Arrays.copyOf(buf[0], n[0]));
			}
		}
		for (int cz = (z0 >> 4) - r; cz <= ((z0 + span - 1) >> 4) + r; cz++) {
			for (int cx = (x0 >> 4) - r; cx <= ((x0 + span - 1) >> 4) + r; cx++) {
				NetherDecor.Result res = d.result(cx, cz);
				if (res == null) {
					d.request(cx, cz);
					missing = true;
					continue;
				}
				found.add(res);
			}
		}
		if (missing) {
			// nothing until all of it is there: half a decoration (a fungus cut at a chunk edge) looks worse than none
			vol.foliagePending = true;
			return;
		}
		it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap idOf = new it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap();
		idOf.defaultReturnValue(-1);
		// the decoration first (the feature step), the trees over it (they grow later)
		java.util.List<long[]> posLists = new java.util.ArrayList<>();
		java.util.List<int[]> stateLists = new java.util.ArrayList<>();
		for (NetherDecor.Result res : found) {
			posLists.add(res.pos());
			stateLists.add(res.state());
		}
		for (long[] t : trees) {
			long[] tp = new long[t.length / 2];
			int[] ts = new int[t.length / 2];
			for (int i = 0; i < tp.length; i++) {
				tp[i] = t[2 * i];
				ts[i] = (int) t[2 * i + 1];
			}
			posLists.add(tp);
			stateLists.add(ts);
		}
		for (int li = 0; li < posLists.size(); li++) {
			long[] pos = posLists.get(li);
			int[] sid = stateLists.get(li);
			for (int n = 0; n < pos.length; n++) {
				int x = net.minecraft.core.BlockPos.getX(pos[n]), y = net.minecraft.core.BlockPos.getY(pos[n]), z = net.minecraft.core.BlockPos.getZ(pos[n]);
				int i = x - x0 + 1, j = z - z0 + 1, py = y - voxelBottom;
				if (i < 0 || j < 0 || i >= P || j >= P || py < 0 || py >= h) {
					continue;
				}
				int id = idOf.get(sid[n]);
				if (id < 0) {
					BlockState bs = net.minecraft.world.level.block.Block.stateById(sid[n]);
					id = bs.isAir() ? 0 : mats.idOf(bs);
					idOf.put(sid[n], id);
				}
				int idx = py * NodeVolume.PLANE + j * P + i;
				int old = data[idx];
				int c = j * P + i;
				if (id == 0) {
					data[idx] = Voxel.of(0, 0, 0, 0) | (Voxel.material(old) == 0 ? old & Voxel.LIGHT_MASK : 0);
					continue;
				}
				byte cl = mats.classOf(id);
				if (cl == MaterialRegistry.CLASS_PLANT) {
					int om = Voxel.material(old);
					if (om != 0 && mats.classOf(om) != MaterialRegistry.CLASS_AIR) {
						continue; // a plant does not replace a block
					}
					data[idx] = (mats.voxel(id, st.colTint[c], 0) & Voxel.SURFACE_MASK) | (old & Voxel.LIGHT_MASK);
				} else {
					data[idx] = mats.voxel(id, st.colTint[c], 0);
				}
			}
		}
	}

	/** is every chunk that can reach into level-0 node (nx, nz) decorated (or nothing left to wait for)? */
	private boolean decorReady(int nx, int nz) {
		NetherDecor d = decor;
		if (d == null || d.failed) {
			return true;
		}
		int x0 = nx << Levels.sectionBlockShift(0), z0 = nz << Levels.sectionBlockShift(0), span = Levels.sectionBlocks(0), r = NetherDecor.REACH_CHUNKS;
		for (int cz = (z0 >> 4) - r; cz <= ((z0 + span - 1) >> 4) + r; cz++) {
			for (int cx = (x0 >> 4) - r; cx <= ((x0 + span - 1) >> 4) + r; cx++) {
				if (d.result(cx, cz) == null && d.queued(cx, cz)) {
					return false;
				}
			}
		}
		return forest == null || !forest.areaPending(x0 - 1, z0 - 1, x0 + span + 1, z0 + span + 1);
	}

	@Override
	public void setLearning(@Nullable BiomeLearning learning) {
		this.learning = learning;
	}

	@Override
	public String name() {
		return "Big Globe columns";
	}

	/** per worker thread: Big Globe's column objects (expensive, reused) and the voxelising counters */
	private final class State {
		final QuadHolder.QuadColumn quad = new QuadHolder.QuadColumn();
		final QuadHolder.QuadList lists = new QuadHolder.QuadList();
		final ScriptedColumn.Params[] params = new ScriptedColumn.Params[Levels.MAX_LEVELS];
		int[] solid = new int[0], water = new int[0], solidTop = new int[0], solidId = new int[0], waterId = new int[0], waterSky = new int[0],
			airSky = new int[0];
		// per voxel row: glowing solid blocks, and the highest solid block that does not glow (a coarse voxel glows only
		// when most of its solid blocks do: one glowing block in a cave wall made a 4-8 block full-bright voxel, long
		// glowing strips on cave ledges - light from nowhere)
		int[] emissiveN = new int[0], plainTop = new int[0], plainId = new int[0];
		boolean[] airSeen = new boolean[0];
		// per sample column of the node: ground (top opaque block, MIN_VALUE: none), water over it, top solid voxel
		// row (padded), biome
		final int[] colHeight = new int[P * P], colTopRow = new int[P * P], colBiome = new int[P * P], colTint = new int[P * P];
		// coarse levels: foliage per column, crown kind and leaves per 2x2 columns (Big Globe's tree rule)
		final float[] colFoliage = new float[P * P];
		final int[] colKind = new int[P * P], colLeaves = new int[P * P];
		final boolean[] colWet = new boolean[P * P];
		// the column's rock floor row (column()), and the one of the column being worked on (the row helpers' lower bound)
		final int[] colFloor = new int[P * P];
		int rowFloor;
		// level 0, before the trees: per column the ground's top block and the one under it, the water's top (the
		// terrain Big Globe's foliage is placed on, BigGlobeExactTrees.foliage)
		final int[] snapTop = new int[P * P], snapTopId = new int[P * P], snapBelowId = new int[P * P], snapWaterTop = new int[P * P];
		@SuppressWarnings("unchecked")
		final Holder<Biome>[] colHolder = new Holder[P * P];
		final Vegetation.Hit hit = new Vegetation.Hit();

		ScriptedColumn.Params quadParams;
		/** level 1 exactly: one segment list per block column of a voxel column */
		private BlockSegmentList[] multi = new BlockSegmentList[0];

		BlockSegmentList[] multi(int n) {
			if (multi.length < n) {
				BlockSegmentList[] m = java.util.Arrays.copyOf(multi, n);
				for (int k = multi.length; k < n; k++) {
					m[k] = new BlockSegmentList(minY, maxY);
				}
				multi = m;
			}
			return multi;
		}

		State() {
			ScriptedColumn.Params p = params(0);
			quadParams = p;
			ScriptedColumn.Factory f = gen.columnEntryRegistry.columnFactory;
			quad.set(f.create(p), f.create(p), f.create(p), f.create(p));
			lists.createNew(minY, maxY);
		}

		final ScriptedColumn.Params[] carveParams = new ScriptedColumn.Params[Levels.MAX_LEVELS];
		// windowed carving (deep underground): columns and segment lists that only span the window
		final ScriptedColumn.Params[] windowParams = new ScriptedColumn.Params[Levels.MAX_LEVELS];
		final int[] windowParamsAt = new int[Levels.MAX_LEVELS];
		final QuadHolder.QuadList windowLists = new QuadHolder.QuadList();
		int windowListsAt = Integer.MIN_VALUE;

		ScriptedColumn.Params windowParams(int lod, int w0, int w1) {
			ScriptedColumn.Params p = windowParams[lod];
			if (p == null || windowParamsAt[lod] != w0) {
				ScriptedColumn.Params full = params(lod, true);
				p = new ScriptedColumn.Params(full.seed(), 0, 0, w0, w1, full.hints(), full.worldTraits());
				windowParams[lod] = p;
				windowParamsAt[lod] = w0;
			}
			return p;
		}

		// band generation (surface levels): column params for the band's heights (by level and range, 64-block steps)
		final java.util.HashMap<Long, ScriptedColumn.Params> bandParams = new java.util.HashMap<>();

		ScriptedColumn.Params bandParams(int lod, ScriptedColumn.Params full, int lo, int hi) {
			long key = ((long) lod << 48) ^ ((long) (lo & 0xFFFFFF) << 24) ^ (hi & 0xFFFFFF);
			ScriptedColumn.Params p = bandParams.get(key);
			if (p == null) {
				if (bandParams.size() > 256) {
					bandParams.clear();
				}
				p = new ScriptedColumn.Params(full.seed(), 0, 0, lo, hi, full.hints(), full.worldTraits());
				bandParams.put(key, p);
			}
			return p;
		}

		// segment lists from the band's bottom up
		final QuadHolder.QuadList bandLists = new QuadHolder.QuadList();
		int bandListsLo = Integer.MIN_VALUE;

		int bandListsHi = Integer.MIN_VALUE;

		QuadHolder.QuadList bandLists(int lo, int hi) {
			if (bandListsLo != lo || bandListsHi != hi) {
				bandLists.createNew(lo, hi);
				bandListsLo = lo;
				bandListsHi = hi;
			}
			return bandLists;
		}

		QuadHolder.QuadList windowLists(int w0, int w1) {
			if (windowListsAt != w0) {
				windowLists.createNew(w0, w1);
				windowListsAt = w0;
			}
			return windowLists;
		}

		ScriptedColumn.Params params(int lod) {
			return params(lod, false);
		}

		ScriptedColumn.Params params(int lod, boolean carve) {
			ScriptedColumn.Params[] cache = carve ? carveParams : params;
			ScriptedColumn.Params p = cache[lod];
			if (p == null) {
				// an LOD request, detail for this voxel size: underground filled (no caves, no ores) or with Big Globe's
				// caves carved (no ores)
				p = new ScriptedColumn.Params(gen, 0, 0, new ScriptedColumn.Hints(true,
					carve ? ScriptedColumn.UndergroundMode.CARVE : ScriptedColumn.UndergroundMode.FILL, lod, ScriptedColumn.ColumnUsage.RAW_GENERATION));
				cache[lod] = p;
			}
			return p;
		}

		void ensure(int h) {
			if (solid.length < h) {
				solid = new int[h];
				water = new int[h];
				solidTop = new int[h];
				solidId = new int[h];
				waterId = new int[h];
				waterSky = new int[h];
				airSky = new int[h];
				airSeen = new boolean[h];
				emissiveN = new int[h];
				plainTop = new int[h];
				plainId = new int[h];
			}
		}
	}

	@Override
	public void generate(int lod, int nx, int nz, NodeVolume vol) {
		State st = state.get();
		final int s = 1 << lod;
		final int half = s >> 1;
		final int x0 = nx << Levels.sectionBlockShift(lod);
		final int z0 = nz << Levels.sectionBlockShift(lod);
		boolean carve = carves(lod);
		// deep underground: the caves in a band of heights around the camera only (Big Globe's 3D cave noise down a
		// whole 2048-block column was ~60% of a carved node: 300 ms a node, a cave took minutes to fill in)
		int wc = caveWindow;
		boolean windowed = carve && wc != Integer.MIN_VALUE;
		int w0 = wc - CAVE_WINDOW, w1 = wc + CAVE_WINDOW;
		ScriptedColumn.Params p = windowed ? st.windowParams(lod, w0, w1) : st.params(lod, carve);
		QuadHolder.QuadList lists = windowed ? st.windowLists(w0, w1) : st.lists;
		if (p != st.quadParams) {
			// the quad's columns were made for other hints (cave levels changed): new ones
			ScriptedColumn.Factory f = gen.columnEntryRegistry.columnFactory;
			st.quad.set(f.create(p), f.create(p), f.create(p), f.create(p));
			st.quadParams = p;
		}

		// the structures whose raw-generation overriders reach into this node: Big Globe's lakes (128-192 blocks
		// across, they move the ground and the water), the ground under villages and houses
		int span = Levels.sectionBlocks(lod);
		long tPhase = System.nanoTime();
		NodeStructures ns = structures(lod, x0 - s, z0 - s, x0 + span + s, z0 + span + s);
		tPhase = dev.extremehorizons.core.BuildPhases.add(dev.extremehorizons.core.BuildPhases.STRUCTURES, tPhase);
		long nOverride = 0, nColumns = 0, nBiome = 0, nVoxels = 0;
		// the band of heights the node needs (surface levels): from just under its lowest ground up to its highest
		// ground plus the trees. Big Globe then generates its columns only from the band's bottom up - a level 0 column
		// was ~1100 blocks of buried rock layers - and the volume holds only the band
		int bandLo = Integer.MIN_VALUE, bandHi = Integer.MIN_VALUE;
		long tBand = System.nanoTime();
		// (no band under a roof - the nether's caverns are stacked through its whole height: every band failed and the node
		// was built twice)
		if (!carve && !windowed && vol.allowBand && bgTrees != null && !roof && dev.extremehorizons.core.EhConfig.get().lodBand && vol.bandHintLo != Integer.MIN_VALUE) {
			// from an ancestor (LodManager): no heights to work out here
			int top = Math.max(vol.bandHintHi, sea);
			if (ns != null) {
				for (Disc d : ns.discs()) {
					top = Math.max(top, d.topY());
				}
			}
			bandLo = Math.max(minY, Math.min(vol.bandHintLo, sea - 8) - 4 * s - 4);
			bandHi = Math.min(maxY - 1, top + BAND_TOP + 4 * s);
		} else if (!carve && !windowed && vol.allowBand && bgTrees != null && !roof && dev.extremehorizons.core.EhConfig.get().lodBand && lod < 5) {
			// (levels 5+: 1024-block sections, the band is the whole height anyway - not worth the heights pass)
			double lo = Double.MAX_VALUE, hi = -Double.MAX_VALUE;
			for (int j = 0; j < P && lo == lo; j += 2) {
				int wz = z0 + (j - 1) * s + half;
				for (int i = 0; i < P; i += 2) {
					int wx = x0 + (i - 1) * s + half;
					st.quad.at(p, wx, wz, s);
					if (ns != null && ns.reaches(wx, wz, wx + s, wz + s)) {
						override(st.quad, ns);
					}
					double a = bgTrees.surfaceY(st.quad.object00), b = bgTrees.surfaceY(st.quad.object01),
						c = bgTrees.surfaceY(st.quad.object10), d = bgTrees.surfaceY(st.quad.object11);
					if (!(a == a && b == b && c == c && d == d)) {
						lo = Double.NaN; // not known: full height
						break;
					}
					lo = Math.min(lo, Math.min(Math.min(a, b), Math.min(c, d)));
					hi = Math.max(hi, Math.max(Math.max(a, b), Math.max(c, d)));
				}
			}
			if (lo == lo && lo != Double.MAX_VALUE) {
				int top = (int) Math.ceil(Math.max(hi, sea));
				if (ns != null) {
					for (Disc d : ns.discs()) {
						top = Math.max(top, d.topY());
					}
				}
				bandLo = Math.max(minY, (int) Math.floor(lo) - 4 * s - 4);
				bandHi = Math.min(maxY - 1, top + BAND_TOP + 4 * s);
			}
		}
		dev.extremehorizons.core.BuildPhases.add(dev.extremehorizons.core.BuildPhases.BAND, tBand);
		final int sectionMin, sectionTop;
		if (bandLo != Integer.MIN_VALUE) {
			sectionMin = Math.max(Levels.minSectionY(lod, minY), Math.floorDiv(bandLo, Levels.sectionBlocks(lod)));
			sectionTop = Math.min(Levels.maxSectionY(lod, maxY), Levels.maxSectionY(lod, bandHi + 1));
		} else {
			sectionMin = Levels.minSectionY(lod, minY);
			sectionTop = Levels.maxSectionY(lod, maxY);
		}
		vol.reset(lod, nx, nz, sectionMin, sectionTop - sectionMin);
		st.ensure(vol.heightVoxels);
		vol.carved = carve;
		vol.deepOnly = windowed;
		if (bandLo != Integer.MIN_VALUE) {
			vol.band = true;
			vol.bandAtFloor = sectionMin == Levels.minSectionY(lod, minY);
			vol.bandAtTop = sectionTop == Levels.maxSectionY(lod, maxY);
			// the segment lists span the band only (the voxel row under the volume included): Big Globe evaluates its 3D
			// layers just there. Anything it would put past the band's top fills the top rows and fails bandOk
			int listTop = Math.min(maxY, (vol.worldVoxelBottom() + vol.heightVoxels) * s);
			int listLo = Math.max(minY, vol.worldVoxelBottom() * s); // never under the world: Big Globe fills whatever span it gets
			lists = st.bandLists(listLo, listTop);
			if (dev.extremehorizons.core.EhConfig.get().lodBandParams) {
				// the columns themselves span the band too (in 64-block steps): Big Globe works its per-column values out over
				// the column's whole height range - 2048 blocks for every LOD column, nearly all of it buried
				int pLo = Math.max(minY, Math.floorDiv(listLo, 64) * 64), pHi = Math.min(maxY, Math.floorDiv(listTop + 63, 64) * 64);
				ScriptedColumn.Params bp = st.bandParams(lod, p, pLo, pHi);
				if (bp != st.quadParams) {
					ScriptedColumn.Factory f = gen.columnEntryRegistry.columnFactory;
					st.quad.set(f.create(bp), f.create(bp), f.create(bp), f.create(bp));
					st.quadParams = bp;
				}
				p = bp;
			}
		}
		if (ns != null && ns.pending()) {
			vol.forestPending = true; // a lake still being looked up: rebuilt when it is known (pendingReady)
		}
		// level 0 under a roof: the raw chunks the decoration reads (rawChunk: the same columns, with the rock replacers
		// and pockets, cached) - each column made once for both
		Long2ObjectOpenHashMapLike raws = lod == 0 && decor != null && !windowed && !carve ? rawChunks(x0 - 1, z0 - 1, x0 + span, z0 + span) : null;
		// level 1 under a roof, exactly: every voxel column from all its 2 x 2 block columns of the same raw chunks (one
		// sample column per voxel was 63% block-exact against the real chunks: farcheck3d 2026-10-17)
		boolean exact1 = lod == 1 && model != null && dev.extremehorizons.core.EhConfig.get().bigGlobeNetherExactL1 && !windowed && !carve && !vol.band;
		if (exact1 && !vol.shown && dev.extremehorizons.core.EhConfig.get().bigGlobeLazyExactL1) {
			// a first build: from sample columns now (~0.3 s instead of ~2 s: the level-1 ring was ~40% of a cold nether
			// build and every coarser node waited behind it), exactly once every node not shown yet is there
			exact1 = false;
			vol.forestPending = true;
			vol.upgradePending = true;
		}
		Long2ObjectOpenHashMapLike raws1 = exact1 ? rawChunks(x0 - s, z0 - s, x0 + span + s - 1, z0 + span + s - 1) : null;
		if (exact1 && raws1 == null) {
			vol.forestPending = true; // structures still being looked up: the sample columns now, exactly once they are known
		}
		// and Big Globe's decoration of the node's chunks and one chunk around, block for block into those columns before
		// they are reduced; the tree spots it leaves grow in NetherModel (exactSpots)
		it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<it.unimi.dsi.fastutil.longs.LongArrayList> deco1 = null;
		java.util.List<Object[]> spots1 = null;
		if (raws1 != null && decor != null && !decor.failed) {
			deco1 = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
			spots1 = new java.util.ArrayList<>();
			int bxa = x0 - s, bxb = x0 + span + s - 1, bza = z0 - s, bzb = z0 + span + s - 1;
			decorate1:
			for (int cz = (bza >> 4) - 1; cz <= (bzb >> 4) + 1; cz++) {
				for (int cx = (bxa >> 4) - 1; cx <= (bxb >> 4) + 1; cx++) {
					NetherDecor.Result res;
					try {
						res = decor.await(cx, cz);
					} catch (NetherDecor.NotYet e) {
						vol.forestPending = true;
						deco1 = null;
						spots1 = null;
						break decorate1;
					} catch (RuntimeException e) {
						dev.extremehorizons.ExtremeHorizons.LOG.warn("Big Globe nether decoration failed in chunk {} {}", cx, cz, e);
						continue;
					}
					for (int q = 0; q < res.pos().length; q++) {
						long pp = res.pos()[q];
						int x = net.minecraft.core.BlockPos.getX(pp), z = net.minecraft.core.BlockPos.getZ(pp);
						if (x < bxa || x > bxb || z < bza || z > bzb) {
							continue;
						}
						deco1.computeIfAbsent(colKey(x, z), k -> new it.unimi.dsi.fastutil.longs.LongArrayList())
							.add((long) net.minecraft.core.BlockPos.getY(pp) << 32 | (res.state()[q] & 0xFFFFFFFFL));
					}
					for (int q = 0; q < res.spawnPos().length; q++) {
						spots1.add(new Object[] {res.spawnPos()[q], res.spawnFeature()[q]});
					}
				}
			}
		}
		for (int j = 0; j < P; j += 2) {
			int wz = z0 + (j - 1) * s + half;
			for (int i = 0; i < P; i += 2) {
				int wx = x0 + (i - 1) * s + half;
				long q0 = System.nanoTime();
				st.quad.at(p, wx, wz, s);
				if (raws != null) {
					fromRaw(lists.object00, raws.column(wx, wz));
					fromRaw(lists.object01, raws.column(wx + 1, wz));
					fromRaw(lists.object10, raws.column(wx, wz + 1));
					fromRaw(lists.object11, raws.column(wx + 1, wz + 1));
				} else if (raws1 != null) {
					// the sample columns too (the tint's ground height); the voxels come from exactColumns
					fromRaw(lists.object00, raws1.column(wx, wz));
					fromRaw(lists.object01, raws1.column(wx + s, wz));
					fromRaw(lists.object10, raws1.column(wx, wz + s));
					fromRaw(lists.object11, raws1.column(wx + s, wz + s));
				}
				if (raws == null && raws1 == null && ns != null && ns.reaches(wx, wz, wx + s, wz + s)) {
					override(st.quad, ns);
				}
				long q1 = System.nanoTime();
				nOverride += q1 - q0;
				if (raws == null && raws1 == null) {
				lists.object00.reset();
				lists.object01.reset();
				lists.object10.reset();
				lists.object11.reset();
				QuadHolder.generate(st.quad, lists, layer);
				if (ns != null && ns.discs().length > 0 && ns.reaches(wx, wz, wx + s, wz + s) && bgTrees != null && !windowed) {
					fill(lists.object00, ns, wx, wz, bgTrees.surfaceY(st.quad.object00));
					fill(lists.object01, ns, wx + s, wz, bgTrees.surfaceY(st.quad.object01));
					fill(lists.object10, ns, wx, wz + s, bgTrees.surfaceY(st.quad.object10));
					fill(lists.object11, ns, wx + s, wz + s, bgTrees.surfaceY(st.quad.object11));
				}
				if (ns != null && ns.pockets().length > 0 && ns.reaches(wx, wz, wx + s, wz + s)) {
					// the nether's lava / soul lava pockets: their fluid (raw placement), in the hollow their overrider carved
					pocket(lists.object00, ns, wx, wz);
					pocket(lists.object01, ns, wx + s, wz);
					pocket(lists.object10, ns, wx, wz + s);
					pocket(lists.object11, ns, wx + s, wz + s);
				}
				if (rock != null) {
					// the generator's rock replacers: bedrock, the rock layer bands (soul sand / blackstone / basalt...)
					rock.apply(lists.object00, wx, wz, st.quad.object00, lists.object00.minY(), lists.object00.maxY() - 1);
					rock.apply(lists.object01, wx + s, wz, st.quad.object01, lists.object01.minY(), lists.object01.maxY() - 1);
					rock.apply(lists.object10, wx, wz + s, st.quad.object10, lists.object10.minY(), lists.object10.maxY() - 1);
					rock.apply(lists.object11, wx + s, wz + s, st.quad.object11, lists.object11.minY(), lists.object11.maxY() - 1);
				}
				if (model != null && lod >= 1) {
					// the lava sea's magma crust (the decorator's rule, from the same column values)
					model.crust(st.quad.object00, lists.object00);
					model.crust(st.quad.object01, lists.object01);
					model.crust(st.quad.object10, lists.object10);
					model.crust(st.quad.object11, lists.object11);
				}
				} // (not from the raw chunks)
				long q2 = System.nanoTime();
				nColumns += q2 - q1;
				// one biome per 2x2 columns: Big Globe's biome script was 40% of the time per column, and LOD tints
				// (grass, leaves, water) are blended across biome borders anyway
				int ground = surface(lists.object00) + 1;
				// the colours Big Globe gives the real blocks here (its biomes carry the vanilla olive)
				// far levels: coarser colour cells (merged faces; colour precision does not show from that far)
				int step = Math.max(dev.extremehorizons.core.EhConfig.get().tintStep, lod >= 5 ? 64 : lod >= 3 ? 32 : 0);
				int tint = dev.extremehorizons.core.EhConfig.get().bigGlobeTints ? BigGlobeTints.tint(dimension, wx, ground, wz, step) : -1;
				// the biome itself only where it is used: no Big Globe colour here, or the plain tree path. It was 28%
				// of a node (Big Globe's biome script), for an index the Big Globe tints made unused
				Holder<Biome> holder = null;
				int biome = 0;
				if (tint < 0 || bgTrees == null) {
					holder = biomeAt(st.quad.object00, wx, ground, wz);
					biome = BiomeRegistry.get().indexOf(holder);
				}
				int colour = tint >= 0 ? tint : biome;
				long q3 = System.nanoTime();
				nBiome += q3 - q2;
				// object01 = +x, object10 = +z (QuadColumn.at)
				int c00 = j * P + i, c01 = c00 + 1, c10 = c00 + P, c11 = c10 + 1;
				int wTop = windowed ? w1 : Integer.MAX_VALUE;
				if (raws1 != null) {
					exactColumns(st, vol, raws1, deco1, i, j, x0, z0, s, colour);
				} else {
				column(st, vol, c00, lists.object00, colour, s, carve ? bgTrees.surfaceY(st.quad.object00) : Double.NaN, wTop);
				column(st, vol, c01, lists.object01, colour, s, carve ? bgTrees.surfaceY(st.quad.object01) : Double.NaN, wTop);
				column(st, vol, c10, lists.object10, colour, s, carve ? bgTrees.surfaceY(st.quad.object10) : Double.NaN, wTop);
				column(st, vol, c11, lists.object11, colour, s, carve ? bgTrees.surfaceY(st.quad.object11) : Double.NaN, wTop);
				}
				nVoxels += System.nanoTime() - q3;
				st.colHolder[c00] = st.colHolder[c01] = st.colHolder[c10] = st.colHolder[c11] = holder;
				st.colBiome[c00] = st.colBiome[c01] = st.colBiome[c10] = st.colBiome[c11] = biome;
				st.colTint[c00] = st.colTint[c01] = st.colTint[c10] = st.colTint[c11] = colour;
				if (bgTrees != null && lod >= 3) {
					st.colFoliage[c00] = bgTrees.foliageOf(st.quad.object00);
					st.colFoliage[c01] = bgTrees.foliageOf(st.quad.object01);
					st.colFoliage[c10] = bgTrees.foliageOf(st.quad.object10);
					st.colFoliage[c11] = bgTrees.foliageOf(st.quad.object11);
					int[] sp = bgTrees.speciesOf(st.quad.object00, ground);
					st.colKind[c00] = st.colKind[c01] = st.colKind[c10] = st.colKind[c11] = sp[0];
					st.colLeaves[c00] = st.colLeaves[c01] = st.colLeaves[c10] = st.colLeaves[c11] = sp[1];
				}
			}
		}
		int nodeFloor = Integer.MAX_VALUE;
		for (int c = 0; c < P * P; c++) {
			nodeFloor = Math.min(nodeFloor, st.colFloor[c]);
			int g = st.colHeight[c];
			if (g != Integer.MIN_VALUE) {
				vol.groundMin = Math.min(vol.groundMin, g);
				vol.groundMax = Math.max(vol.groundMax, g);
			}
		}
		vol.solidFloor = nodeFloor == Integer.MAX_VALUE ? 0 : nodeFloor;
		st.rowFloor = 0;
		dev.extremehorizons.core.BuildPhases.addNanos(dev.extremehorizons.core.BuildPhases.OVERRIDE, nOverride);
		dev.extremehorizons.core.BuildPhases.addNanos(dev.extremehorizons.core.BuildPhases.COLUMNS, nColumns);
		dev.extremehorizons.core.BuildPhases.addNanos(dev.extremehorizons.core.BuildPhases.BIOME_TINT, nBiome);
		dev.extremehorizons.core.BuildPhases.addNanos(dev.extremehorizons.core.BuildPhases.VOXELS, nVoxels);
		tPhase = System.nanoTime();
		// plants (level 0) within the exact forest's reach only: farther a plant is under a pixel, and their per-chunk
		// foliage out to the end of the level-0 ring (1280 blocks at detail 80) queued ~25k tasks (R85). The node is
		// built again with them when the player comes near (treesFar)
		boolean plants = lod == 0 && dev.extremehorizons.core.EhConfig.get().plants && bgTrees != null && !foliageFailed && exactForestNearBox(x0, z0, span);
		if (plants) {
			snapshotSurface(st, vol);
		}
		if (dev.extremehorizons.core.EhConfig.get().trees) {
			if (bgTrees == null) {
				trees(st, vol, s, x0, z0);
			} else if (lod <= 2) {
				// Big Globe's forest exactly (its own trees and bushes, BigGlobeRegionGrowth) once computed; its
				// model of them meanwhile, and this node is built again when they are there. Far from the player only the
				// model (R85), built again with the exact forest once the player comes near
				if (!exactForestNearBox(x0, z0, span)) {
					bigGlobeTrees(st, vol, s, x0, z0);
					vol.treesFar = true;
					TREES_FAR.increment();
				} else if (exactTrees(st, vol, s, x0, z0)) {
					vol.exactTrees = true;
				} else {
					bigGlobeTrees(st, vol, s, x0, z0);
				}
			} else {
				bigGlobeCanopy(st, vol, s, x0, z0);
			}
		}
		tPhase = dev.extremehorizons.core.BuildPhases.add(dev.extremehorizons.core.BuildPhases.TREES, tPhase);
		if (plants) {
			foliage(st, vol, x0, z0);
		}
		// level 0 away from the player, a first build: its exact terrain now, Big Globe's decoration (and the forest's trees)
		// once every node not shown yet is there - near the player (where the real chunks meet the LODs) at once
		boolean lazyDecor = lod == 0 && decor != null && !vol.shown && dev.extremehorizons.core.EhConfig.get().bigGlobeLazyDecorL0
			&& Math.max(Math.abs(x0 + span / 2.0 - ForestPool.playerX), Math.abs(z0 + span / 2.0 - ForestPool.playerZ)) - span / 2.0
				> dev.extremehorizons.core.EhConfig.get().bigGlobeLazyDecorL0Blocks;
		if (lazyDecor) {
			vol.forestPending = true;
			vol.upgradePending = true;
		}
		if (lod == 0 && decor != null && !lazyDecor) {
			if (raws != null) {
				// this node's own chunks decorated now, while their terrain is in the cache (in the background later, it was
				// mostly made again: the decoration reads the 3 x 3 chunks around each)
				for (int cz = z0 >> 4; cz <= (z0 + span - 1) >> 4; cz++) {
					for (int cx = x0 >> 4; cx <= (x0 + span - 1) >> 4; cx++) {
						if (decor.result(cx, cz) == null) {
							try {
								decor.await(cx, cz);
							} catch (NetherDecor.NotYet e) {
								// asked for again below
							} catch (RuntimeException e) {
								dev.extremehorizons.ExtremeHorizons.LOG.warn("Big Globe nether decoration failed in chunk {} {}", cx, cz, e);
							}
						}
					}
				}
			}
			netherDecor(st, vol, x0, z0);
		}
		if (model != null && lod >= 1 && !windowed && !carve) {
			// the coarse levels' decoration: spires, glowstone, trees (NetherModel)
			try {
				model.decorate(vol, s, x0, z0, st.colHolder, st.colTint, spots1);
			} catch (RuntimeException e) {
				if (MODEL_FAILS.incrementAndGet() <= 3) {
					dev.extremehorizons.ExtremeHorizons.LOG.warn("Big Globe nether coarse decoration failed at {} {}", x0, z0, e);
				}
			}
		}
		tPhase = dev.extremehorizons.core.BuildPhases.add(dev.extremehorizons.core.BuildPhases.FOLIAGE, tPhase);
		if (roof && dev.extremehorizons.core.EhConfig.get().lodBlockLight) {
			blockLight(vol, s);
		}
		vol.computeSectionStates(MaterialRegistry.get().classes());
		dev.extremehorizons.core.BuildPhases.add(dev.extremehorizons.core.BuildPhases.SECTIONS, tPhase);
	}

	/** per thread: the light flood's queue and levels */
	private static final ThreadLocal<int[][]> LIGHT_SCRATCH = ThreadLocal.withInitial(() -> new int[][] {new int[0], new int[0]});

	/**
	 * Block light for a predicted node under a roof (no sky there: only what glows lights it - the lava sea, glowstone,
	 * shroomlights, fire, magma, soul lanterns): flooded from every glowing voxel through the open ones, one level less
	 * a block as the game's light engine spreads it. A coarse voxel stands for s blocks: a step costs s, and the air
	 * right next to a glowing voxel gets what its blocks average (the real chunks' voxels carry their blocks' average
	 * too, RealOverlay). Only the node's own voxels (its border rows included): light from past them is left out.
	 */
	private static void blockLight(NodeVolume vol, int s) {
		MaterialRegistry mats = MaterialRegistry.get();
		byte[] cls = mats.classes();
		int[] data = vol.data;
		int n = vol.heightVoxels * NodeVolume.PLANE;
		int[][] sc = LIGHT_SCRATCH.get();
		if (sc[0].length < n) {
			sc[0] = new int[n];
			sc[1] = new int[n];
		}
		int[] level = sc[0], queue = sc[1];
		java.util.Arrays.fill(level, 0, n, 0);
		int head = 0, tail = 0;
		// the first step out of a glowing voxel: what an air voxel of s blocks next to it averages (E-1 at its near side,
		// falling by one a block across it)
		int first = s <= 1 ? 1 : 1 + (s - 1) / 2;
		final int P2 = NodeVolume.PLANE;
		for (int idx = 0; idx < n; idx++) {
			int m = Voxel.material(data[idx]);
			if (m == 0) {
				continue;
			}
			int e = mats.emissionOf(m);
			if (e <= first) {
				continue;
			}
			int v = e - first;
			int i = idx % P, j = (idx / P) % P;
			int[] nb = {i > 0 ? idx - 1 : -1, i < P - 1 ? idx + 1 : -1, j > 0 ? idx - P : -1, j < P - 1 ? idx + P : -1, idx >= P2 ? idx - P2 : -1,
				idx + P2 < n ? idx + P2 : -1};
			for (int q : nb) {
				if (q < 0 || level[q] >= v || !open(data[q], cls)) {
					continue;
				}
				level[q] = v;
				queue[tail++] = q;
			}
		}
		while (head < tail) {
			int idx = queue[head++];
			int v = level[idx] - s;
			if (v <= 0) {
				continue;
			}
			int i = idx % P, j = (idx / P) % P;
			if (i > 0) {
				tail = spread(idx - 1, v, level, queue, tail, data, cls);
			}
			if (i < P - 1) {
				tail = spread(idx + 1, v, level, queue, tail, data, cls);
			}
			if (j > 0) {
				tail = spread(idx - P, v, level, queue, tail, data, cls);
			}
			if (j < P - 1) {
				tail = spread(idx + P, v, level, queue, tail, data, cls);
			}
			if (idx >= P2) {
				tail = spread(idx - P2, v, level, queue, tail, data, cls);
			}
			if (idx + P2 < n) {
				tail = spread(idx + P2, v, level, queue, tail, data, cls);
			}
		}
		for (int idx = 0; idx < n; idx++) {
			int l = level[idx];
			if (l > 0) {
				int d = data[idx];
				if (Voxel.block(d) < l) {
					data[idx] = (d & ~(0xF << Voxel.BLOCK_SHIFT)) | (Math.min(15, l) << Voxel.BLOCK_SHIFT);
				}
			}
		}
	}

	private static int spread(int q, int v, int[] level, int[] queue, int tail, int[] data, byte[] cls) {
		if (level[q] >= v || !open(data[q], cls)) {
			return tail;
		}
		level[q] = v;
		queue[tail++] = q;
		return tail;
	}

	/** light passes it: air and plants (not water: its high nibble is its surface code, not light) */
	private static boolean open(int voxel, byte[] cls) {
		int m = Voxel.material(voxel);
		return m == 0 || m < cls.length && cls[m] == MaterialRegistry.CLASS_PLANT;
	}

	/**
	 * The raw-generation column overriders' structures over an area (Big Globe's real generator gets them per chunk,
	 * ScriptStructures.getStructures; its own LOD paths, Distant Horizons' included, skip them: no lakes there).
	 * Per overrider its structures, in Big Globe's order; boxes = where columns can change (structure boxes grown by
	 * OVERRIDE_REACH).
	 */
	record NodeStructures(builderb0y.bigglobe.structures.ScriptStructures[] lists, int[] boxes, Disc[] discs, Pocket[] pockets, boolean pending) {
		boolean reaches(int x0, int z0, int x1, int z1) {
			for (int i = 0; i < boxes.length; i += 4) {
				if (x1 >= boxes[i] && z1 >= boxes[i + 1] && x0 <= boxes[i + 2] && z0 <= boxes[i + 3]) {
					return true;
				}
			}
			return false;
		}
	}

	/** how far past a structure's box its overriders change columns (lakes: radius + 16 around a box of 2 radii) */
	private static final int OVERRIDE_REACH = 48;
	private volatile boolean structuresFailed;
	/** harness: nodes that had overriding structures, columns overridden */
	static final java.util.concurrent.atomic.LongAdder STRUCT_NODES = new java.util.concurrent.atomic.LongAdder(), STRUCT_COLUMNS = new java.util.concurrent.atomic.LongAdder(),
		STRUCT_NANOS = new java.util.concurrent.atomic.LongAdder();

	/**
	 * Structures with raw-generation overriders found per 512-block region (once: the locator generates every
	 * structure start in the box, villages included - asked per node it cost ~0.7 s of CPU a node). Coarse levels look
	 * for the big ones only (lakes: 128-192 blocks); the houses, wells and village paths move a few blocks.
	 */
	private record Found(builderb0y.bigglobe.scripting.wrappers.StructureStartWrapper w, int[] overriders, int minX, int minZ, int maxX, int maxZ,
		int step, String id, Disc[] discs, Pocket[] pockets) {
	}

	/**
	 * A nether pocket's fluid (script_template/underground_pocket_fill_with_fluid, its piece's raw placement): in the
	 * piece's ellipse, from (minY + 3 midY) / 4 - 1 down through the air its overrider carved, to the first solid block
	 * after fluid. Box inclusive, as the piece's.
	 */
	record Pocket(int minX, int minY, int minZ, int maxX, int maxY, int maxZ, BlockState fluid) {
	}

	private static Pocket[] pocketsOf(net.minecraft.world.level.levelgen.structure.StructureStart start) {
		java.util.List<Pocket> out = new java.util.ArrayList<>();
		for (var piece : start.getPieces()) {
			if (piece instanceof builderb0y.bigglobe.structures.scripted.ScriptedStructure.Piece sp) {
				String id;
				try {
					id = String.valueOf(sp.placement.id());
				} catch (RuntimeException e) {
					continue;
				}
				if (!id.contains("underground_pockets/")) {
					continue;
				}
				BlockState fluid = id.endsWith("soul_lava")
					? net.minecraft.core.registries.BuiltInRegistries.BLOCK.getValue(net.minecraft.resources.Identifier.parse("bigglobe:soul_lava")).defaultBlockState()
					: id.endsWith("water") ? net.minecraft.world.level.block.Blocks.WATER.defaultBlockState() : net.minecraft.world.level.block.Blocks.LAVA.defaultBlockState();
				if (fluid.isAir()) {
					continue;
				}
				var bb = sp.getBoundingBox();
				out.add(new Pocket(bb.minX(), bb.minY(), bb.minZ(), bb.maxX(), bb.maxY(), bb.maxZ(), fluid));
			}
		}
		return out.toArray(Pocket[]::new);
	}

	/** the pockets' fluid in one column, as their raw placement script fills it */
	private static void pocket(BlockSegmentList list, NodeStructures ns, int x, int z) {
		final double peek2 = 0.8427 * 0.8427;
		for (Pocket p : ns.pockets()) {
			if (x < p.minX() || x > p.maxX() || z < p.minZ() || z > p.maxZ()) {
				continue;
			}
			int midX = p.minX() + p.maxX() + 1 >> 1, midY = p.minY() + p.maxY() + 1 >> 1, midZ = p.minZ() + p.maxZ() + 1 >> 1;
			double rx = (x - midX) / (double) (p.maxX() - midX), rz = (z - midZ) / (double) (p.maxZ() - midZ);
			double r2 = rx * rx + rz * rz;
			if (!(r2 <= peek2)) {
				continue;
			}
			int minWaterY = (int) Math.ceil(midY - Math.sqrt(peek2 - r2) * (p.maxY() - midY));
			int waterLevel = (p.minY() + midY * 3 >> 2) - 1;
			boolean had = false;
			for (int y = waterLevel; y >= minWaterY; y--) {
				BlockState b = list.getBlockState(y);
				if (b == null || b.isAir()) {
					list.setBlockState(y, p.fluid());
					had = true;
				} else if (had) {
					break;
				}
			}
		}
	}

	/**
	 * A lake's fluid (its piece's raw placement, script_structure_piece/lake.json): inside the circle, from the
	 * lowered ground up to the lake's top - 5. The overriders move the ground; this fills it, else the LOD lake was an
	 * empty basin.
	 */
	record Disc(double midX, double midZ, double radius2, int topY, BlockState fluid) {
	}

	private static Disc[] discsOf(net.minecraft.world.level.levelgen.structure.StructureStart start) {
		java.util.List<Disc> out = new java.util.ArrayList<>();
		for (var piece : start.getPieces()) {
			if (piece instanceof builderb0y.bigglobe.structures.scripted.ScriptedStructure.Piece sp && sp.data.contains("fluid")) {
				var bb = sp.getBoundingBox();
				var block = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getValue(net.minecraft.resources.Identifier.parse(sp.data.getStringOr("fluid", "minecraft:air")));
				BlockState fluid = block.defaultBlockState();
				if (fluid.isAir()) {
					continue;
				}
				int r = (bb.maxX() - bb.minX() + 1) >> 1;
				out.add(new Disc((bb.minX() + bb.maxX()) / 2.0, (bb.minZ() + bb.maxZ()) / 2.0, (double) r * r, sp.data.getIntOr("topY", bb.maxY()), fluid));
			}
		}
		return out.toArray(Disc[]::new);
	}

	/** the lakes' fluid in one column: from its (lowered) ground up to the lake's top - 5, as Big Globe places it */
	private static void fill(BlockSegmentList list, NodeStructures ns, int x, int z, double surfaceY) {
		if (!(surfaceY == surfaceY)) {
			return;
		}
		for (Disc d : ns.discs()) {
			double dx = x - d.midX(), dz = z - d.midZ();
			if (dx * dx + dz * dz < d.radius2()) {
				int lo = (int) Math.ceil(surfaceY), hi = d.topY() - 5;
				if (lo <= hi) {
					list.setBlockStates(lo, hi, d.fluid());
				}
			}
		}
	}

	/** 512-block regions: one per lake cell (lakes.json spacing 32 chunks); 4x fewer lookups than 256 for the same area */
	private static final int REGION_SHIFT = 9;
	/**
	 * up to this level every overriding structure, above it only lakes. -1: lakes everywhere - the rest (houses,
	 * wells, village paths: a few blocks of ground; dungeons, ancient cities, pockets: underground) cost 0.5-2 s of
	 * CPU per node in a lived-in world (every start in the box is generated) and change little that a LOD shows
	 */
	private static final int ALL_STRUCTURES_MAX_LEVEL = -1;
	/**
	 * no structure terrain above this level: a lake (256-384 blocks) is 8+ voxels across at level 4, two at level 7;
	 * a far node asked for every 256-block region it covers (thousands at level 7+) and cost 10+ s of CPU a node
	 */
	private static final int STRUCTURES_MAX_LEVEL = 4;
	/**
	 * under a roof every structure is looked up (pillars: a candidate in every chunk), ~0.5 s a 512-block region on Big
	 * Globe's one structure thread: only up to level 2 (a pillar, ~10-20 blocks across, is a voxel or two from level 3 on)
	 */
	private static final int ROOF_STRUCTURES_MAX_LEVEL = 2;
	private final java.util.concurrent.ConcurrentHashMap<Long, java.util.concurrent.CompletableFuture<Found[]>> regionsAll = new java.util.concurrent.ConcurrentHashMap<>(),
		regionsLakes = new java.util.concurrent.ConcurrentHashMap<>();
	private volatile builderb0y.bigglobe.util.Streamable<net.minecraft.core.Holder<net.minecraft.world.level.levelgen.structure.Structure>> overriding, lakes;

	private @Nullable NodeStructures structures(int lod, int x0, int z0, int x1, int z1) {
		if (structuresFailed || !gen.structuresEnabled || !dev.extremehorizons.core.EhConfig.get().bigGlobeStructureTerrain || lod > (roof ? ROOF_STRUCTURES_MAX_LEVEL : STRUCTURES_MAX_LEVEL)) {
			return null;
		}
		long t0 = System.nanoTime();
		try {
			var raw = gen.getOverriders().rawColumnValues;
			int n = raw.overriders().length;
			if (n == 0) {
				return null;
			}
			// under a roof (the nether): every overriding structure - its pillars, pockets, the ground of fortresses and
			// bastions are all raw-generation overriders, and it has no lakes
			boolean all = lod <= ALL_STRUCTURES_MAX_LEVEL || roof;
			var cache = all ? regionsAll : regionsLakes;
			if (cache.size() > 8192) {
				cache.clear(); // a long flight: start over rather than grow without end
			}
			int rx0 = (x0 - OVERRIDE_REACH) >> REGION_SHIFT, rz0 = (z0 - OVERRIDE_REACH) >> REGION_SHIFT;
			int rx1 = (x1 + OVERRIDE_REACH) >> REGION_SHIFT, rz1 = (z1 + OVERRIDE_REACH) >> REGION_SHIFT;
			java.util.Map<String, Found> found = new java.util.HashMap<>();
			boolean missing = false;
			for (int rz = rz0; rz <= rz1; rz++) {
				for (int rx = rx0; rx <= rx1; rx++) {
					var f = regionFuture(cache, rx, rz, all, raw);
					if (!f.isDone()) {
						missing = true; // asked for: this node is built again when it is there (pendingReady)
						continue;
					}
					if (f.isCompletedExceptionally()) {
						f.join(); // throws: structure terrain off from here on
					}
					for (Found x : f.join()) {
						// a structure in several regions: once (the key is the structure and where it is)
						if (x.maxX >= x0 - OVERRIDE_REACH && x.maxZ >= z0 - OVERRIDE_REACH && x.minX <= x1 + OVERRIDE_REACH && x.minZ <= z1 + OVERRIDE_REACH) {
							found.putIfAbsent(x.id + "@" + x.minX + "," + x.minZ + "," + x.maxX + "," + x.maxZ, x);
						}
					}
				}
			}
			if (found.isEmpty()) {
				return missing ? PENDING_STRUCTURES : null;
			}
			// Big Globe's order: generation step, then structure id
			java.util.List<Found> sorted = new java.util.ArrayList<>(found.values());
			sorted.sort(java.util.Comparator.<Found>comparingInt(x -> x.step).thenComparing(x -> x.id).thenComparingInt(x -> x.minX).thenComparingInt(x -> x.minZ));
			@SuppressWarnings("unchecked")
			java.util.List<builderb0y.bigglobe.scripting.wrappers.StructureStartWrapper>[] lists = new java.util.List[n];
			int[] boxes = new int[sorted.size() * 4];
			int nb = 0;
			java.util.List<Disc> discs = new java.util.ArrayList<>();
			java.util.List<Pocket> pockets = new java.util.ArrayList<>();
			int b = 0;
			for (Found x : sorted) {
				java.util.Collections.addAll(discs, x.discs);
				java.util.Collections.addAll(pockets, x.pockets);
				if (x.overriders.length == 0) {
					continue; // (a structure that only places pieces: nothing for the columns)
				}
				for (int k : x.overriders) {
					if (lists[k] == null) {
						lists[k] = new java.util.ArrayList<>();
					}
					lists[k].add(x.w);
				}
				boxes[b++] = x.minX - OVERRIDE_REACH;
				boxes[b++] = x.minZ - OVERRIDE_REACH;
				boxes[b++] = x.maxX + OVERRIDE_REACH;
				boxes[b++] = x.maxZ + OVERRIDE_REACH;
				nb = b;
			}
			boxes = java.util.Arrays.copyOf(boxes, nb);
			builderb0y.bigglobe.structures.ScriptStructures[] out = new builderb0y.bigglobe.structures.ScriptStructures[n];
			for (int k = 0; k < n; k++) {
				out[k] = lists[k] == null ? builderb0y.bigglobe.structures.ScriptStructures.EMPTY_SCRIPT_STRUCTURES
					: new builderb0y.bigglobe.structures.ScriptStructures(lists[k].toArray(builderb0y.bigglobe.scripting.wrappers.StructureStartWrapper[]::new));
			}
			STRUCT_NODES.increment();
			return new NodeStructures(out, boxes, discs.toArray(Disc[]::new), pockets.toArray(Pocket[]::new), missing);
		} catch (RuntimeException | LinkageError e) {
			structuresFailed = true;
			dev.extremehorizons.ExtremeHorizons.LOG.warn("Big Globe structures for the LODs failed; LODs go without their terrain changes (lakes)", e);
			return null;
		} finally {
			STRUCT_NANOS.add(System.nanoTime() - t0);
		}
	}

	private static final NodeStructures PENDING_STRUCTURES = new NodeStructures(new builderb0y.bigglobe.structures.ScriptStructures[0], new int[0], new Disc[0], new Pocket[0], true);

	/**
	 * A region's structures, asked for once: worked out on their own thread, nearest to the player first. Big Globe
	 * runs every structure lookup on its one structure thread (the server's chunk generation too): LOD workers that
	 * waited for it sat idle by the dozen (0.8 s of every node in a test world) and slowed the real chunks down.
	 */
	private java.util.concurrent.CompletableFuture<Found[]> regionFuture(java.util.concurrent.ConcurrentHashMap<Long, java.util.concurrent.CompletableFuture<Found[]>> cache,
		int rx, int rz, boolean all, builderb0y.bigglobe.overriders.Overrider.ColumnValueOverridersWithRadiusCache raw) {
		long key = BigGlobeRegionGrowth.key(rx, rz);
		var f = cache.get(key);
		if (f == null) {
			var nf = new java.util.concurrent.CompletableFuture<Found[]>();
			f = cache.putIfAbsent(key, nf);
			if (f == null) {
				f = nf;
				double cx = ((rx << REGION_SHIFT) + (1 << REGION_SHIFT) / 2) - ForestPool.playerX, cz = ((rz << REGION_SHIFT) + (1 << REGION_SHIFT) / 2) - ForestPool.playerZ;
				int epoch = StructureThread.EPOCH.get();
				StructureThread.QUEUE.add(new StructureThread.Task(cx * cx + cz * cz, StructureThread.SEQ.incrementAndGet(), () -> {
					long t0 = System.nanoTime();
					if (epoch != StructureThread.EPOCH.get()) {
						nf.complete(new Found[0]); // the world closed
						return;
					}
					try {
						nf.complete(region(rx, rz, all, raw));
					} catch (Throwable e) {
						nf.completeExceptionally(e);
					} finally {
						STRUCT_REGIONS.increment();
						STRUCT_REGION_NANOS.add(System.nanoTime() - t0);
					}
				}, rx << REGION_SHIFT, rz << REGION_SHIFT));
			}
		}
		return f;
	}

	/** harness: regions looked up, and the time they took (on the structure thread) */
	static final java.util.concurrent.atomic.LongAdder STRUCT_REGIONS = new java.util.concurrent.atomic.LongAdder(),
		STRUCT_REGION_NANOS = new java.util.concurrent.atomic.LongAdder();

	/** the thread the regions' structures are worked out on (Big Globe's own structure thread does the heavy part) */
	private static final class StructureThread {
		record Task(double priority, long seq, Runnable run, int x0, int z0) implements Comparable<Task> {
			@Override
			public int compareTo(Task o) {
				int c = Double.compare(priority, o.priority);
				return c != 0 ? c : Long.compare(seq, o.seq);
			}
		}

		static final java.util.concurrent.PriorityBlockingQueue<Task> QUEUE = new java.util.concurrent.PriorityBlockingQueue<>();
		static final java.util.concurrent.atomic.AtomicLong SEQ = new java.util.concurrent.atomic.AtomicLong();
		/** a queued region within NEAR_LAKES blocks of the player (taken off the queue), or null */
		static Task nearTask() {
			double px = ForestPool.playerX, pz = ForestPool.playerZ;
			int size = 1 << REGION_SHIFT;
			for (Task t : QUEUE) {
				if (px >= t.x0() - NEAR_LAKES && px < t.x0() + size + NEAR_LAKES && pz >= t.z0() - NEAR_LAKES && pz < t.z0() + size + NEAR_LAKES) {
					if (QUEUE.remove(t)) {
						return t;
					}
				}
			}
			return null;
		}

		static final int NEAR_LAKES = 256;

		/** bumped when the server stops: lookups queued before are dropped (Big Globe's registries are gone then) */
		static final java.util.concurrent.atomic.AtomicInteger EPOCH = new java.util.concurrent.atomic.AtomicInteger();

		static {
			Thread t = new Thread(() -> {
				while (true) {
					try {
						// the server's own chunks first: these lookups queue on Big Globe's one structure thread, where
						// every real chunk's structure references wait too (flying 40 b/s: 36 ms a chunk on that step,
						// real chunks 28 a second; without the lookups 0.2 ms and 36 a second). Held while the player
						// flies or its chunks are behind; the LODs get their lakes once it slows down
						Task task = null;
						// and while the server is inside a long tick: it may be waiting on that structure thread itself
						// (Lithostitched asks it for the structure at each player every tick)
						while (dev.extremehorizons.core.ServerTickWatch.runningMs() > 100) {
							Thread.sleep(20);
						}
						while (realChunksBusy()) {
							// flying: only the regions the player is in or next to (their lakes go into the nodes the real
							// chunks come in beside; the trees there wait for them too). The rest once it slows down
							task = dev.extremehorizons.core.EhConfig.get().nearLakesFlying ? nearTask() : null;
							if (task != null) {
								break;
							}
							Thread.sleep(100);
						}
						if (task == null) {
							task = QUEUE.take();
						}
						task.run().run();
					} catch (InterruptedException e) {
						return;
					} catch (Throwable e) {
						dev.extremehorizons.ExtremeHorizons.LOG.warn("Big Globe structure lookup for the LODs failed", e);
					}
				}
			}, "EH Big Globe structures");
			t.setDaemon(true);
			t.setPriority(Thread.MIN_PRIORITY);
			t.start();
		}
	}

	/**
	 * is the server busy with the player's own chunks: moving (over 8 b/s), or its chunks fell behind after a flight
	 * (CpuBudget.gameBusy)? Not "any chunk of the view missing": the view's edge nearly always is, and the lakes then
	 * never came while walking
	 */
	private static boolean realChunksBusy() {
		return dev.extremehorizons.core.CpuBudget.gameBusy();
	}

	/** harness: structure lookups waiting, and whether the game holds them back now */
	static String structureQueue() {
		return StructureThread.QUEUE.size() + (realChunksBusy() ? " (held: the game is busy)" : "");
	}

	/** the server stops: queued structure lookups are dropped */
	static void stopStructureLookups() {
		StructureThread.EPOCH.incrementAndGet();
		StructureThread.QUEUE.clear();
	}

	/** every structure region this node needs is looked up (or none is needed) */
	private boolean structuresReady(int lod, int x0, int z0, int x1, int z1) {
		if (structuresFailed || !gen.structuresEnabled || !dev.extremehorizons.core.EhConfig.get().bigGlobeStructureTerrain || lod > (roof ? ROOF_STRUCTURES_MAX_LEVEL : STRUCTURES_MAX_LEVEL)) {
			return true;
		}
		var cache = lod <= ALL_STRUCTURES_MAX_LEVEL || roof ? regionsAll : regionsLakes;
		for (int rz = (z0 - OVERRIDE_REACH) >> REGION_SHIFT; rz <= (z1 + OVERRIDE_REACH) >> REGION_SHIFT; rz++) {
			for (int rx = (x0 - OVERRIDE_REACH) >> REGION_SHIFT; rx <= (x1 + OVERRIDE_REACH) >> REGION_SHIFT; rx++) {
				var f = cache.get(BigGlobeRegionGrowth.key(rx, rz));
				if (f != null && !f.isDone()) {
					return false; // (not there at all: dropped, the rebuild asks again)
				}
			}
		}
		return true;
	}

	/** the overriding structures (all, or the lakes) whose boxes reach into region (rx, rz) */
	private Found[] region(int rx, int rz, boolean all, builderb0y.bigglobe.overriders.Overrider.ColumnValueOverridersWithRadiusCache raw) {
		var locator = gen.structureLocator();
		if (overriding == null) {
			// only the structures something overrides columns for: the locator generates every start it is asked about
			java.util.List<net.minecraft.core.Holder<net.minecraft.world.level.levelgen.structure.Structure>> o = new java.util.ArrayList<>(), l = new java.util.ArrayList<>();
			locator.allStructures().stream().forEach(h -> {
				if (raw.getIndices(h.value()).length > 0) {
					o.add(h);
					if (builderb0y.bigglobe.structures.management.StructureLocator.structureID(h).getPath().contains("lake")) {
						l.add(h);
					}
				}
			});
			lakes = builderb0y.bigglobe.util.Streamable.of(l);
			overriding = builderb0y.bigglobe.util.Streamable.of(o);
		}
		int bx0 = rx << REGION_SHIFT, bz0 = rz << REGION_SHIFT, size = 1 << REGION_SHIFT;
		var box = new net.minecraft.world.level.levelgen.structure.BoundingBox(bx0, minY, bz0, bx0 + size - 1, maxY - 1, bz0 + size - 1);
		// under a roof every structure: the overriding ones change the raw terrain, all of them place their pieces in the
		// feature step (fortresses, bastions, temples, fossils, campfires: NetherDecor)
		// under a roof: every structure whose box reaches the region, wherever it starts (the one-box search over several of
		// the locator's cells only returns starts inside them: a quartz geode and a pillar 30 blocks into the region from
		// a start outside it were missing - its per-structure search widens each structure's area by its own radius)
		var what = roof && all ? new RegionSearch(locator.allStructures(), box)
			: new builderb0y.bigglobe.structures.management.StructureLocator.WhatToSearchFor.ManyStructuresOneBox(all ? overriding : lakes, box);
		var factory = gen.configuredColumnFactory(level, ScriptedColumn.ColumnUsage.GENERIC.normalHints());
		java.util.List<Found> out = new java.util.ArrayList<>();
		locator.getStructuresIntersecting(new builderb0y.bigglobe.structures.management.StructureLocator.Params(gen, factory, level, what)).forEach(w -> {
			var st = w.start().getStructure();
			int[] idx = raw.getIndices(st);
			if (idx.length == 0 && !roof) {
				return;
			}
			out.add(new Found(w, idx, w.box().minX(), w.box().minZ(), w.box().maxX(), w.box().maxZ(), st.step().ordinal(),
				builderb0y.bigglobe.structures.management.StructureLocator.structureID(st).toString(), discsOf(w.start()), pocketsOf(w.start())));
		});
		return out.toArray(Found[]::new);
	}

	/** every structure intersecting one box, searched per structure around the box widened by its own radius */
	private static final class RegionSearch extends builderb0y.bigglobe.structures.management.StructureLocator.WhatToSearchFor.ManyStructuresManyBoxes {
		private final net.minecraft.world.level.levelgen.structure.BoundingBox box;

		RegionSearch(builderb0y.bigglobe.util.Streamable<net.minecraft.core.Holder<net.minecraft.world.level.levelgen.structure.Structure>> structures,
			net.minecraft.world.level.levelgen.structure.BoundingBox box) {
			super(structures);
			this.box = box;
		}

		@Override
		public net.minecraft.world.level.levelgen.structure.BoundingBox getAreaFor(net.minecraft.core.Holder<net.minecraft.world.level.levelgen.structure.Structure> structure) {
			return box;
		}

		@Override
		public builderb0y.bigglobe.structures.management.StructureLocator.WhatToSearchFor filter(
			builderb0y.bigglobe.util.Streamable<net.minecraft.core.Holder<net.minecraft.world.level.levelgen.structure.Structure>> structures) {
			return new RegionSearch(structures, box);
		}
	}

	/**
	 * the column values to compute before the raw overriders run. Big Globe computes every value their scripts depend
	 * on, directly or not: under the nether's roof that is the cave noise of every bubble type for every column (the
	 * bubble's noise method picks one at run time), the nether wastes' Worley noise alone ~20% of a cold build. Only
	 * what an overrider reads or writes itself must be there before it runs (they write the noise; what the noise is
	 * made of is never written, so made when first read it is the same): the overriders' direct dependencies
	 */
	private ScriptedColumn.ColumnValueInfo @Nullable [] rawDirectDeps;

	private ScriptedColumn.ColumnValueInfo[] rawDeps() {
		var sorted = gen.getOverriders();
		if (!dev.extremehorizons.core.EhConfig.get().bigGlobeDirectDeps) {
			return sorted.rawColumnValueDependencies;
		}
		ScriptedColumn.ColumnValueInfo[] d = rawDirectDeps;
		if (d == null) {
			java.util.Set<Object> direct = new java.util.HashSet<>();
			for (var e : sorted.rawColumnValues.overriders()) {
				((builderb0y.bigglobe.overriders.ColumnValueOverrider.Entry) e.value()).script.streamDirectDependencies().forEach(direct::add);
			}
			d = java.util.Arrays.stream(sorted.rawColumnValueDependencies).filter(info -> direct.contains(info.holder()))
				.toArray(ScriptedColumn.ColumnValueInfo[]::new);
			rawDirectDeps = d;
			dev.extremehorizons.ExtremeHorizons.LOG.info("Big Globe raw overriders: {} of {} column values computed first ({})", d.length,
				sorted.rawColumnValueDependencies.length, java.util.Arrays.toString(d));
		}
		return d;
	}

	/** Big Globe's raw-generation overriders on a quad of columns, as its chunk generator applies them (fillFromNoise) */
	private void override(QuadHolder.QuadColumn quad, NodeStructures ns) {
		var sorted = gen.getOverriders();
		var raw = sorted.rawColumnValues.overriders();
		try {
			for (ScriptedColumn.ColumnValueInfo info : rawDeps()) {
				quad.preComputeColumnValue(info);
			}
			for (int k = 0; k < ns.lists().length; k++) {
				if (ns.lists()[k] != builderb0y.bigglobe.structures.ScriptStructures.EMPTY_SCRIPT_STRUCTURES) {
					quad.override(((builderb0y.bigglobe.overriders.ColumnValueOverrider.Entry) raw[k].value()).script, ns.lists()[k]);
				}
			}
			STRUCT_COLUMNS.add(4);
		} catch (Throwable t) {
			if (!structuresFailed) {
				structuresFailed = true;
				dev.extremehorizons.ExtremeHorizons.LOG.warn("Big Globe column overriders for the LODs failed; LODs go without lakes", t);
			}
		}
	}

	/** per chunk: Big Globe's foliage blocks there (x & 15 | (z & 15) << 4 | (y - minY) << 8, material id) */
	private final java.util.concurrent.ConcurrentHashMap<Long, int[]> foliageCache = new java.util.concurrent.ConcurrentHashMap<>();
	/** chunks whose foliage is being computed (ForestPool) */
	private final java.util.Set<Long> foliageQueued = java.util.concurrent.ConcurrentHashMap.newKeySet();
	private volatile boolean foliageFailed;

	/** forest thread: one chunk's foliage into the cache */
	private void computeFoliage(BigGlobeRegionGrowth f, int cx, int cz, NodeTerrain terrain) {
		long k = BigGlobeRegionGrowth.key(cx, cz);
		try {
			if (foliageFailed) {
				return;
			}
			MaterialRegistry mats = MaterialRegistry.get();
			java.util.List<BigGlobeTreeGrower.Block> placed = f.trees().foliage(cx, cz, f.grower(), terrain);
			int[] blocks = new int[placed.size() * 2];
			int n = 0;
			for (BigGlobeTreeGrower.Block b : placed) {
				if ((b.x() >> 4) != cx || (b.z() >> 4) != cz) {
					continue;
				}
				blocks[n++] = (b.x() & 15) | (b.z() & 15) << 4 | (b.y() - minY) << 8;
				blocks[n++] = b.state().isAir() ? 0 : mats.idOf(b.state());
			}
			if (foliageCache.size() > 16384) {
				foliageCache.clear();
			}
			foliageCache.put(k, Arrays.copyOf(blocks, n));
		} catch (RuntimeException | LinkageError e) {
			if (!foliageFailed) {
				foliageFailed = true;
				dev.extremehorizons.ExtremeHorizons.LOG.warn("Big Globe foliage for the LODs failed; LODs go without its plants", e);
			}
		} finally {
			foliageQueued.remove(k);
		}
	}

	/** is a level-0 node's foliage there (or nothing left to wait for)? */
	private boolean foliageReady(int nx, int nz) {
		if (foliageFailed || !dev.extremehorizons.core.EhConfig.get().plants || bgTrees == null) {
			return true;
		}
		int x0 = nx << Levels.sectionBlockShift(0), z0 = nz << Levels.sectionBlockShift(0), span = Levels.sectionBlocks(0);
		for (int cz = z0 >> 4; cz <= (z0 + span - 1) >> 4; cz++) {
			for (int cx = x0 >> 4; cx <= (x0 + span - 1) >> 4; cx++) {
				long k = BigGlobeRegionGrowth.key(cx, cz);
				// missing and not queued (dropped, or evicted since): built again, which queues it
				if (!foliageCache.containsKey(k) && foliageQueued.contains(k)) {
					return false;
				}
			}
		}
		return true;
	}

	/** level 0: the ground's top blocks and the water over them, before the trees go in */
	private void snapshotSurface(State st, NodeVolume vol) {
		MaterialRegistry mats = MaterialRegistry.get();
		int voxelBottom = vol.worldVoxelBottom();
		int h = vol.heightVoxels;
		int[] data = vol.data;
		for (int c = 0; c < P * P; c++) {
			int top = st.colHeight[c];
			st.snapTop[c] = top;
			if (top == Integer.MIN_VALUE) {
				continue;
			}
			int py = top - voxelBottom;
			st.snapTopId[c] = py >= 0 && py < h ? Voxel.material(data[c + py * NodeVolume.PLANE]) : 0;
			st.snapBelowId[c] = py >= 1 && py <= h ? Voxel.material(data[c + (py - 1) * NodeVolume.PLANE]) : st.snapTopId[c];
			int w = top;
			while (py + 1 < h && mats.classOf(Voxel.material(data[c + (py + 1) * NodeVolume.PLANE])) == MaterialRegistry.CLASS_WATER) {
				py++;
				w++;
			}
			st.snapWaterTop[c] = w;
		}
	}

	/** a level-0 node's ground as the foliage pass sees it (a column per block), copied for the forest thread */
	private static final class NodeTerrain implements BigGlobeTreeGrower.Terrain {
		private final int x0, z0;
		private final int[] top, topId, belowId, waterTop;

		NodeTerrain(State st, int x0, int z0) {
			this.x0 = x0;
			this.z0 = z0;
			top = st.snapTop.clone();
			topId = st.snapTopId.clone();
			belowId = st.snapBelowId.clone();
			waterTop = st.snapWaterTop.clone();
		}

		private int col(int x, int z) {
			int i = x - x0 + 1, j = z - z0 + 1;
			return i < 0 || j < 0 || i >= P || j >= P ? -1 : j * P + i;
		}

		@Override
		public @Nullable BlockState at(int x, int y, int z) {
			int c = col(x, z);
			if (c < 0 || top[c] == Integer.MIN_VALUE) {
				return null;
			}
			int t = top[c];
			if (y > t) {
				return y <= waterTop[c] ? net.minecraft.world.level.block.Blocks.WATER.defaultBlockState()
					: net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
			}
			int id = y == t ? topId[c] : belowId[c];
			return id == 0 ? net.minecraft.world.level.block.Blocks.STONE.defaultBlockState() : MaterialRegistry.get().stateOf(id);
		}

		@Override
		public int top(int x, int z) {
			int c = col(x, z);
			return c < 0 || top[c] == Integer.MIN_VALUE ? Integer.MIN_VALUE : top[c] + 1;
		}
	}

	/**
	 * level 0: Big Globe's foliage exactly (its grass, flowers, bamboo, cacti, sugar cane as its feature step places
	 * them, BigGlobeExactTrees.foliage) into the node's open voxels. Trees went in first and keep their voxels: in the
	 * world they grow later, over the plants.
	 */
	private void foliage(State st, NodeVolume vol, int x0, int z0) {
		BigGlobeRegionGrowth f = BigGlobeForest.forest(level);
		if (f == null) {
			return;
		}
		MaterialRegistry mats = MaterialRegistry.get();
		int voxelBottom = vol.worldVoxelBottom();
		int h = vol.heightVoxels;
		int[] data = vol.data;
		int span = Levels.sectionBlocks(0);
		NodeTerrain snap = null;
		for (int cz = z0 >> 4; cz <= (z0 + span - 1) >> 4; cz++) {
			for (int cx = x0 >> 4; cx <= (x0 + span - 1) >> 4; cx++) {
				long k = BigGlobeRegionGrowth.key(cx, cz);
				int[] blocks = foliageCache.get(k);
				if (blocks == null) {
					// computed in the background (2 ms a chunk in the open, 30 near Big Globe's small structures, whose
					// column overrides it needs), nearest first; this node is built again when it is there
					vol.foliagePending = true;
					if (foliageQueued.add(k)) {
						if (snap == null) {
							snap = new NodeTerrain(st, x0, z0);
						}
						NodeTerrain t = snap;
						int fx = cx, fz = cz;
						ForestPool.lod((cx << 4) + 8, (cz << 4) + 8, () -> computeFoliage(f, fx, fz, t));
					}
					continue;
				}
				for (int n = 0; n < blocks.length; n += 2) {
					int id = blocks[n + 1];
					byte cl = mats.classOf(id);
					if (id == 0 || cl == MaterialRegistry.CLASS_WATER) {
						continue; // seagrass, kelp: the water stays
					}
					int x = (cx << 4) | (blocks[n] & 15), z = (cz << 4) | ((blocks[n] >> 4) & 15), y = (blocks[n] >>> 8) + minY;
					int i = x - x0 + 1, j = z - z0 + 1, py = y - voxelBottom;
					if (i < 1 || j < 1 || i > P - 2 || j > P - 2 || py < 0 || py >= h) {
						continue;
					}
					int idx = py * NodeVolume.PLANE + j * P + i;
					int old = data[idx];
					int om = Voxel.material(old);
					if (om != 0 && mats.classOf(om) != MaterialRegistry.CLASS_AIR) {
						continue; // ground, water, a tree: stays
					}
					int c = j * P + i;
					// plants carry the light they are drawn with (the air's here); blocks are lit by their neighbours
					data[idx] = cl == MaterialRegistry.CLASS_PLANT ? (mats.voxel(id, st.colTint[c], 0) & Voxel.SURFACE_MASK) | (old & Voxel.LIGHT_MASK)
						: mats.voxel(id, st.colTint[c], 0);
				}
			}
		}
	}

	/**
	 * Trees on the voxelised columns, as seed generation draws them: on dry ground that is not steep, by the biome's
	 * learned (or guessed) species and density; a whole canopy also where it hangs over a steep neighbour. Fine levels
	 * get trunk and leaf voxels, coarse ones (4+ blocks) raise the column to the canopy top.
	 */
	private void trees(State st, NodeVolume vol, int s, int x0, int z0) {
		MaterialRegistry mats = MaterialRegistry.get();
		int half = s >> 1;
		int voxelBottom = vol.worldVoxelBottom();
		int topPadded = vol.heightVoxels - 1;
		int[] data = vol.data;
		int[] height = st.colHeight;
		boolean[] wet = st.colWet;
		Vegetation.Ground ground = (tx, tz) -> {
			int gi = Math.max(0, Math.min(P - 1, Math.floorDiv(tx - x0, s) + 1));
			int gj = Math.max(0, Math.min(P - 1, Math.floorDiv(tz - z0, s) + 1));
			int c = gj * P + gi;
			int h = height[c];
			if (h == Integer.MIN_VALUE || wet[c]) {
				return Integer.MIN_VALUE;
			}
			// trees grow on soil: not on a slope steep enough to be bare rock
			int hl = heightOr(height, gj * P + Math.max(0, gi - 1), h), hr = heightOr(height, gj * P + Math.min(P - 1, gi + 1), h);
			int hd = heightOr(height, Math.max(0, gj - 1) * P + gi, h), hu = heightOr(height, Math.min(P - 1, gj + 1) * P + gi, h);
			float slope = Math.max(Math.abs(hr - hl), Math.abs(hu - hd)) / (2f * s);
			return slope < 1.0f ? h : Integer.MIN_VALUE;
		};
		BiomeLearning learn = learning;
		Vegetation.Hit hit = st.hit;
		for (int j = 0; j < P; j++) {
			int wz = z0 + (j - 1) * s + half;
			for (int i = 0; i < P; i++) {
				int c = j * P + i;
				int h = height[c];
				Holder<Biome> b = st.colHolder[c];
				if (h == Integer.MIN_VALUE || wet[c] || b == null) {
					continue;
				}
				int wx = x0 + (i - 1) * s + half;
				if (SurfacePalette.isGuessed(b)) {
					// rebuilt once exact generation has learned this biome
					vol.guessed.set(st.colBiome[c]);
					if (learn != null) {
						learn.sawGuessed(b, wx, wz);
					}
				}
				SurfacePalette pal = SurfacePalette.of(b);
				if (pal.trees == Vegetation.NONE) {
					continue;
				}
				Vegetation.query(seed, wx, wz, pal.trees, pal.treeDensity, ground, hit);
				if (pal.leavesOverride != 0) {
					hit.leaves = pal.leavesOverride;
					if (pal.logOverride != 0) {
						hit.log = pal.logOverride;
					}
				}
				int biome = st.colTint[c]; // the tint entry colours the leaves
				int t = voxelBottom + st.colTopRow[c]; // top solid voxel row (world voxel units)
				int idx = c;
				if (s >= 4) {
					// coarse: a canopy raises the column (you cannot see under it from this far)
					int top2 = Math.max(hit.hasLeaves() ? hit.leafTop : Integer.MIN_VALUE, hit.hasTrunk() ? hit.trunkTop : Integer.MIN_VALUE);
					if (top2 > h) {
						int mat = hit.hasLeaves() && hit.leafTop >= top2 ? hit.leaves : hit.log;
						int vt = Math.floorDiv(top2 + 1 + half, s) - 1;
						int v = mats.voxel(mat, biome, 0);
						for (int vy = t + 1; vy <= vt; vy++) {
							int py = vy - voxelBottom;
							if (py > 0 && py <= topPadded) {
								data[idx + py * NodeVolume.PLANE] = v;
							}
						}
					}
				} else {
					if (hit.hasTrunk()) {
						int vb = Math.floorDiv(hit.trunkBottom + half, s);
						int vt = Math.floorDiv(hit.trunkTop + 1 + half, s) - 1;
						int v = mats.voxel(hit.log, biome, 0);
						for (int vy = Math.max(vb, t + 1); vy <= vt; vy++) {
							int py = vy - voxelBottom;
							if (py > 0 && py <= topPadded) {
								data[idx + py * NodeVolume.PLANE] = v;
							}
						}
					}
					if (hit.hasLeaves()) {
						int vb = Math.floorDiv(hit.leafBottom + half, s);
						int vt = Math.floorDiv(hit.leafTop + 1 + half, s) - 1;
						int v = mats.voxel(hit.leaves, biome, 0);
						for (int vy = Math.max(vb, t + 1); vy <= vt; vy++) {
							int py = vy - voxelBottom;
							if (py > 0 && py <= topPadded && Voxel.material(data[idx + py * NodeVolume.PLANE]) == 0) {
								data[idx + py * NodeVolume.PLANE] = v;
							}
						}
					}
				}
			}
		}
	}

	private @Nullable BigGlobeRegionGrowth forest() {
		return dev.extremehorizons.core.EhConfig.get().bigGlobeExactTrees ? BigGlobeForest.forest(level) : null;
	}

	/** caves carved into the nearest levels: only once the camera went deep underground (LodManager.updateCaves) */
	private volatile boolean cavesWanted;

	@Override
	public void setCavesWanted(boolean wanted) {
		cavesWanted = wanted;
	}

	@Override
	public boolean carves(int lod) {
		var cfg = dev.extremehorizons.core.EhConfig.get();
		// up to the configured level, and only levels whose ring starts within CAVE_REACH blocks (quality 64 rings are
		// twice as wide: level 2 already reaches as far as level 3 does at 32)
		// not where the real chunks have no cave line either (RealOverlay.noCaveLine: the End - caves are told by dark air,
		// and every void cloud's shade was a "cave", its caps huge flat walls down to the islands, R82)
		return !noCaves && cavesWanted && bgTrees != null && lod <= cfg.bigGlobeCaveLevels
			&& (lod == 0 || dev.extremehorizons.world.LodManager.qualityNow / 2 * Levels.sectionBlocks(lod - 1) < CAVE_REACH);
	}

	/** how far out caves are carved (blocks): a cavern's far wall, not the next valley's */
	private static final int CAVE_REACH = 4096;
	/** band volumes: room over the highest ground for the trees (Big Globe's tallest are ~60 blocks) */
	private static final int BAND_TOP = 72;
	/** windowed carving: this many blocks above and below the window's centre */
	private static final int CAVE_WINDOW = 160;
	private volatile int caveWindow = Integer.MIN_VALUE;

	@Override
	public void setCaveWindow(int centerY) {
		caveWindow = centerY;
	}

	@Override
	public boolean foliageReady(int lod, int nx, int nz) {
		return lod != 0 || foliageReady(nx, nz) && decorReady(nx, nz);
	}

	@Override
	public boolean treesReady(int lod, int nx, int nz) {
		BigGlobeRegionGrowth f = lod <= 2 ? forest() : null;
		if (f == null) {
			return true;
		}
		int s = 1 << lod, span = Levels.sectionBlocks(lod);
		int x0 = nx << Levels.sectionBlockShift(lod), z0 = nz << Levels.sectionBlockShift(lod);
		return f.areaReady(x0 - s, z0 - s, x0 + span + s, z0 + span + s);
	}

	/** levels 0-2: is the node's box within bigGlobeExactForestBlocks of the player (the exact forest; else the model) */
	private static boolean exactForestNearBox(int x0, int z0, int span) {
		int r = dev.extremehorizons.core.EhConfig.get().bigGlobeExactForestBlocks;
		if (r < 0) {
			return true;
		}
		double h = span / 2.0;
		double dx = Math.max(0, Math.abs(x0 + h - ForestPool.playerX) - h), dz = Math.max(0, Math.abs(z0 + h - ForestPool.playerZ) - h);
		return Math.max(dx, dz) <= r;
	}

	@Override
	public boolean exactForestNear(int lod, int nx, int nz) {
		return exactForestNearBox(nx << Levels.sectionBlockShift(lod), nz << Levels.sectionBlockShift(lod), Levels.sectionBlocks(lod));
	}

	static final java.util.concurrent.atomic.LongAdder TREES_FAR = new java.util.concurrent.atomic.LongAdder();

	@Override
	public boolean pendingReady(int lod, int nx, int nz) {
		int s = 1 << lod, span = Levels.sectionBlocks(lod);
		int x0 = nx << Levels.sectionBlockShift(lod), z0 = nz << Levels.sectionBlockShift(lod);
		if (!structuresReady(lod, x0 - s, z0 - s, x0 + span + s, z0 + span + s)) {
			return false;
		}
		BigGlobeRegionGrowth f = lod <= 2 ? forest() : null; // levels 3+: the canopy model, no forest to wait for
		if (f == null) {
			return true;
		}
		return f.areaReady(x0 - s, z0 - s, x0 + span + s, z0 + span + s);
	}

	/** harness: time spent putting trees into nodes, per level (exact forest, grown model) and nodes */
	static final java.util.concurrent.atomic.LongAdder[] TREE_NANOS = new java.util.concurrent.atomic.LongAdder[6], TREE_NODES = new java.util.concurrent.atomic.LongAdder[6];

	static {
		for (int i = 0; i < 6; i++) {
			TREE_NANOS[i] = new java.util.concurrent.atomic.LongAdder();
			TREE_NODES[i] = new java.util.concurrent.atomic.LongAdder();
		}
	}

	/**
	 * fine levels: Big Globe's forest exactly - every block its trees and bushes place (BigGlobeRegionGrowth), into
	 * the node's voxels by the rule real chunks are reduced with (BigGlobeTrees.VoxelForest: a voxel is the tree's where
	 * at least half its blocks are; trunks kept; the light under the canopy). False (nothing drawn) while the regions it
	 * needs are still being computed.
	 */
	private boolean exactTrees(State st, NodeVolume vol, int s, int x0, int z0) {
		BigGlobeRegionGrowth f = forest();
		if (f == null) {
			return false;
		}
		long t0 = System.nanoTime();
		MaterialRegistry mats = MaterialRegistry.get();
		int span = Levels.sectionBlocks(vol.level);
		BigGlobeTrees.VoxelForest forest = new BigGlobeTrees.VoxelForest(s, x0, z0, vol.worldVoxelBottom(), vol.heightVoxels, true);
		// the forest's few states: material and kind looked up once each
		java.util.IdentityHashMap<BlockState, Integer> codes = new java.util.IdentityHashMap<>();
		boolean ok = f.visitArea(x0 - s, z0 - s, x0 + span + s, z0 + span + s, (x, y, z, state) -> {
			Integer v = codes.get(state);
			if (v == null) {
				int kind = state.is(net.minecraft.tags.BlockTags.LOGS) ? BigGlobeTrees.LOG
					: state.is(net.minecraft.world.level.block.Blocks.SNOW) ? BigGlobeTrees.SNOW : BigGlobeTrees.LEAF;
				v = (state.isAir() ? 0 : mats.idOf(state)) << 2 | kind;
				codes.put(state, v);
			}
			forest.add(x, y, z, v >>> 2, v & 3);
		});
		if (!ok) {
			vol.forestPending = true;
			return false;
		}
		forest.write(vol.data, st.colTint, st.colTopRow);
		treesOverBand(vol, forest);
		TREE_NANOS[Math.min(vol.level, 2)].add(System.nanoTime() - t0);
		TREE_NODES[Math.min(vol.level, 2)].increment();
		return true;
	}

	/** a tree reached past a band volume's top (R83: cut flat): the node is built again at full height */
	private static void treesOverBand(NodeVolume vol, BigGlobeTrees.VoxelForest forest) {
		if (forest.over && vol.band && !vol.bandAtTop) {
			vol.bandOverflow = true;
			TREES_OVER_BAND.increment();
		}
	}

	static final java.util.concurrent.atomic.LongAdder TREES_OVER_BAND = new java.util.concurrent.atomic.LongAdder();

	/**
	 * fine levels while the exact forest is computed: Big Globe's trees as its generators grow them (BigGlobeTrees.grow:
	 * the species' trunk, branches and crown, this model's spots and random numbers), into the voxels by the exact
	 * forest's rule - so the switch to the exact forest changes which trees stand where, not what kind of trees they are
	 */
	private void bigGlobeTrees(State st, NodeVolume vol, int s, int x0, int z0) {
		long t0 = System.nanoTime();
		BigGlobeTrees model = bgTrees;
		int span = Levels.sectionBlocks(vol.level);
		BigGlobeTrees.VoxelForest forest = new BigGlobeTrees.VoxelForest(s, x0, z0, vol.worldVoxelBottom(), vol.heightVoxels, false);
		int ax0 = x0 - s, az0 = z0 - s, ax1 = x0 + span + s, az1 = z0 + span + s, reach = BigGlobeTrees.MAX_SPREAD;
		int half = s >> 1, voxelBottom = vol.worldVoxelBottom(), h = vol.heightVoxels;
		for (int cz = Math.floorDiv(az0 - reach, 16); cz <= Math.floorDiv(az1 + reach, 16); cz++) {
			for (int cx = Math.floorDiv(ax0 - reach, 16); cx <= Math.floorDiv(ax1 + reach, 16); cx++) {
				for (BigGlobeTrees.Tree t : model.chunk(cx, cz)) {
					if (!t.reaches(ax0, az0, ax1, az1)) {
						continue;
					}
					// a trunk standing in water or off the ground this node knows: no tree (Big Globe needs dry ground)
					int ti = Math.floorDiv(t.x() - x0, s) + 1, tj = Math.floorDiv(t.z() - z0, s) + 1;
					if (ti >= 0 && tj >= 0 && ti < P && tj < P) {
						int tc = tj * P + ti;
						if (st.colWet[tc] || st.colHeight[tc] == Integer.MIN_VALUE) {
							continue;
						}
						// the model's spots read Big Globe's columns without its structures' overriders: where a lake or a
						// building moved the ground the tree stands on the ground this node has (no tree floating over a
						// dry lake bed)
						int g = st.colHeight[tc] + 1;
						if (s == 1 && Math.abs(g - t.ground()) > 1) {
							t = new BigGlobeTrees.Tree(t.x(), t.z(), g, t.kind(), t.height(), t.leaves(), t.log(), t.wood(), t.foliage(), t.snow());
						}
					}
					if (s == 1) {
						model.growCached(t, forest::add);
						continue;
					}
					// 2- and 4-block voxels: the kind's grown profile as discs around the trunk, layer by layer (the
					// trunk's column keeps its wood however thin: crowns do not float)
					BigGlobeTrees.Profile p = BigGlobeTrees.profile(t.kind(), t.height());
					float cxw = t.x() + 0.5f, czw = t.z() + 0.5f, rr = p.maxR() + s;
					int i0 = Math.max(0, Math.floorDiv((int) Math.floor(cxw - rr) - x0, s) + 1), i1 = Math.min(P - 1, Math.floorDiv((int) Math.ceil(cxw + rr) - x0, s) + 1);
					int j0 = Math.max(0, Math.floorDiv((int) Math.floor(czw - rr) - z0, s) + 1), j1 = Math.min(P - 1, Math.floorDiv((int) Math.ceil(czw + rr) - z0, s) + 1);
					int len = p.totalR().length;
					for (int j = j0; j <= j1; j++) {
						float dz = z0 + (j - 1) * s + half - czw;
						for (int i = i0; i <= i1; i++) {
							float dx = x0 + (i - 1) * s + half - cxw;
							float d = (float) Math.sqrt(dx * dx + dz * dz);
							if (d >= p.maxR() && !(i == ti && j == tj)) {
								continue;
							}
							int c = j * P + i;
							for (int vy = Math.floorDiv(t.ground(), s); vy <= Math.floorDiv(t.ground() + len - 1, s); vy++) {
								int dy = vy * s + half - t.ground(), py = vy - voxelBottom;
								if (dy < 0 || dy >= len || py < 0 || py >= h) {
									if (py >= h && dy >= 0 && dy < len) {
										forest.over = true;
									}
									continue;
								}
								float wr = p.woodR()[dy];
								// the crown's edge frayed per voxel (+-25%): smooth discs stacked up read as terraced
								// cakes, real crowns reduced to these voxels are ragged
								float fray = 0.75f + 0.5f * ((BigGlobeTrees.mix(seed, x0 + (i - 1) * s, vy, z0 + (j - 1) * s) >>> 40) / (float) (1L << 24));
								int mat = d < wr || (i == ti && j == tj && wr > 0) ? t.log() : d < p.totalR()[dy] * fray ? t.leaves() : 0;
								if (mat != 0) {
									forest.setVoxel(vol.data, c + py * NodeVolume.PLANE, mat, st.colTint[c]);
								}
							}
						}
					}
				}
			}
		}
		if (s == 1) {
			// and Big Globe's bushes (up to 12 a chunk in a dense forest; the exact forest has them too), after the trees:
			// where they overlap, the trees' leaves stay
			for (int cz = Math.floorDiv(az0 - 4, 16); cz <= Math.floorDiv(az1 + 4, 16); cz++) {
				for (int cx = Math.floorDiv(ax0 - 4, 16); cx <= Math.floorDiv(ax1 + 4, 16); cx++) {
					for (BigGlobeTrees.Tree b : model.bushes(cx, cz)) {
						int bi = Math.floorDiv(b.x() - x0, s) + 1, bj = Math.floorDiv(b.z() - z0, s) + 1;
						if (bi >= 0 && bj >= 0 && bi < P && bj < P && (st.colWet[bj * P + bi] || st.colHeight[bj * P + bi] == Integer.MIN_VALUE)) {
							continue;
						}
						if (b.reaches(ax0, az0, ax1, az1)) {
							model.growCached(b, forest::add);
						}
					}
				}
			}
			forest.write(vol.data, st.colTint, st.colTopRow);
		} else {
			forest.finish(vol.data, st.colTopRow);
		}
		treesOverBand(vol, forest);
		TREE_NANOS[3 + Math.min(vol.level, 2)].add(System.nanoTime() - t0);
		TREE_NODES[3 + Math.min(vol.level, 2)].increment();
	}

	/**
	 * coarse levels (8+ block voxels): single trees are below a voxel; a column is raised to the crown tops by the
	 * share of ground Big Globe's forest covers there (its foliage), dithered per column
	 */
	private void bigGlobeCanopy(State st, NodeVolume vol, int s, int x0, int z0) {
		MaterialRegistry mats = MaterialRegistry.get();
		int half = s >> 1;
		int voxelBottom = vol.worldVoxelBottom();
		int topPadded = vol.heightVoxels - 1;
		int[] data = vol.data;
		for (int j = 0; j < P; j++) {
			int wz = z0 + (j - 1) * s + half;
			for (int i = 0; i < P; i++) {
				int c = j * P + i;
				int h = st.colHeight[c];
				if (h == Integer.MIN_VALUE || st.colWet[c] || st.colKind[c] == 0 || st.colLeaves[c] == 0) {
					continue;
				}
				float cover = BigGlobeTrees.cover(st.colKind[c], st.colFoliage[c]);
				int wx = x0 + (i - 1) * s + half;
				if (dev.extremehorizons.core.EhConfig.get().canopyDither) {
					double u = (BigGlobeTrees.mix(seed, wx, wz, 11) >>> 40) / (double) (1L << 24);
					if (u >= cover) {
						continue;
					}
				} else if (cover < 0.5f) {
					// a voxel this size is mostly crowns or mostly ground: a solid blanket where the forest closes
					// (merges into big faces) instead of single raised voxels, each a box of its own
					continue;
				}
				int top = h + Math.round(BigGlobeTrees.typicalTop(st.colKind[c], st.colFoliage[c]));
				int t = voxelBottom + st.colTopRow[c];
				int vt = Math.floorDiv(top + half, s);
				int v = mats.voxel(st.colLeaves[c], st.colTint[c], 0);
				for (int vy = t + 1; vy <= vt; vy++) {
					int py = vy - voxelBottom;
					if (py > 0 && py <= topPadded) {
						data[c + py * NodeVolume.PLANE] = v;
					}
				}
			}
		}
	}

	/** harness: Big Globe tree model vs a real chunk - leaf-topped columns and crown tops */
	@Nullable BigGlobeTrees treeModel() {
		return bgTrees;
	}

	private static int heightOr(int[] height, int c, int fallback) {
		int h = height[c];
		return h == Integer.MIN_VALUE ? fallback : h;
	}

	/** top of the highest segment that is not air (sea level when there is none) */
	/**
	 * level 1 under a roof: the quad's four voxel columns (i0, j0 .. i0 + 1, j0 + 1) each from its s x s block columns of
	 * the raw chunks, the lava sea's magma crust on each (the decorator's rule), reduced by columnMulti
	 */
	private static long colKey(int x, int z) {
		return (long) x << 32 | (z & 0xFFFFFFFFL);
	}

	private void exactColumns(State st, NodeVolume vol, Long2ObjectOpenHashMapLike raws,
		it.unimi.dsi.fastutil.longs.@Nullable Long2ObjectOpenHashMap<it.unimi.dsi.fastutil.longs.LongArrayList> deco, int i0, int j0, int x0, int z0, int s,
		int colour) {
		BlockSegmentList[] ml = st.multi(s * s);
		for (int dj = 0; dj < 2; dj++) {
			for (int di = 0; di < 2; di++) {
				int i = i0 + di, j = j0 + dj;
				int bx = x0 + (i - 1) * s, bz = z0 + (j - 1) * s;
				int k = 0;
				// the order real chunks are reduced in (RealOverlay: z, then x; the first column wins a tie)
				for (int dz = 0; dz < s; dz++) {
					for (int dx = 0; dx < s; dx++) {
						fromRaw(ml[k], raws.column(bx + dx, bz + dz));
						var d = deco == null ? null : deco.get(colKey(bx + dx, bz + dz));
						if (d != null) {
							// the decoration (its magma crust included)
							for (int q = 0; q < d.size(); q++) {
								long e = d.getLong(q);
								int y = (int) (e >> 32);
								if (y >= ml[k].minY() && y < ml[k].maxY()) {
									ml[k].setBlockState(y, net.minecraft.world.level.block.Block.stateById((int) e));
								}
							}
						} else if (deco == null && model != null) {
							model.crustAt(bx + dx, bz + dz, ml[k]);
						}
						k++;
					}
				}
				columnMulti(st, vol, j * P + i, ml, k, colour, s);
			}
		}
	}

	/**
	 * a voxel column from several block columns, by the rule real chunks are reduced with (RealOverlay): a voxel is
	 * solid where at least half its blocks are, its block the highest solid one inside (the first column's at a tie;
	 * the highest plain one where glowing blocks are under half), water likewise, else air. Under a roof only (no sky,
	 * no band, no carving)
	 */
	private void columnMulti(State st, NodeVolume vol, int c, BlockSegmentList[] lists, int n, int biome, int s) {
		MaterialRegistry mats = MaterialRegistry.get();
		int voxelBottom = vol.worldVoxelBottom();
		int top = Integer.MIN_VALUE;
		for (int k = 0; k < n; k++) {
			top = Math.max(top, surface(lists[k]));
		}
		int h = Math.min(vol.heightVoxels, Math.floorDiv(top, s) - voxelBottom + 1);
		st.colHeight[c] = Integer.MIN_VALUE;
		st.colWet[c] = false;
		st.colTopRow[c] = -1;
		if (h <= 0) {
			st.colFloor[c] = 0;
			return;
		}
		// the rock floor: rows wholly inside every column's lowest opaque run, written straight (the first column's block)
		int deepHi = Integer.MAX_VALUE, deepId = 0;
		for (int k = 0; k < n; k++) {
			BlockSegmentList list = lists[k];
			int hi, id;
			if (list.size() == 0) {
				hi = maxY - 1;
				id = SurfacePalette.MAT_STONE;
			} else {
				BlockState b0 = list.get(0).value;
				int id0 = b0 == null || b0.isAir() ? 0 : mats.idOf(b0);
				if (id0 != 0 && mats.classOf(id0) == MaterialRegistry.CLASS_OPAQUE && list.get(0).minY <= minY) {
					hi = list.get(0).maxY;
					id = id0;
				} else if (list.get(0).minY > minY) {
					hi = list.get(0).minY - 1;
					id = SurfacePalette.MAT_STONE;
				} else {
					hi = minY - 1;
					id = 0;
				}
			}
			if (k == 0) {
				deepId = id;
			}
			deepHi = Math.min(deepHi, hi);
		}
		int r0 = Math.max(0, Math.floorDiv(minY, s) - voxelBottom);
		int floor = Math.max(r0, Math.min(h, Math.floorDiv(deepHi + 1, s) - voxelBottom));
		int[] data = vol.data;
		if (floor > r0 && deepId != 0) {
			int v = mats.voxel(deepId, biome, 0);
			for (int py = r0; py < floor; py++) {
				data[c + py * NodeVolume.PLANE] = v;
			}
			st.colTopRow[c] = floor - 1;
		} else {
			floor = r0;
		}
		st.colFloor[c] = floor;
		st.rowFloor = floor;
		Arrays.fill(st.solid, floor, h, 0);
		Arrays.fill(st.water, floor, h, 0);
		Arrays.fill(st.solidTop, floor, h, Integer.MIN_VALUE);
		Arrays.fill(st.emissiveN, floor, h, 0);
		Arrays.fill(st.plainTop, floor, h, Integer.MIN_VALUE);
		Arrays.fill(st.airSky, floor, h, 0);
		Arrays.fill(st.airSeen, floor, h, false);
		int waterTop = Integer.MIN_VALUE;
		for (int k = 0; k < n; k++) {
			BlockSegmentList list = lists[k];
			int above = maxY;
			for (int q = list.size() - 1; q >= 0; q--) {
				BlockSegmentList.LitSegment seg = list.get(q);
				int lo = seg.minY, hi = seg.maxY;
				if (hi + 1 < above) {
					air(st, hi + 1, above - 1, 0, s, voxelBottom, h);
				}
				BlockState bs = seg.value;
				int id = bs == null || bs.isAir() ? 0 : mats.idOf(bs);
				byte cls = id == 0 ? MaterialRegistry.CLASS_AIR : mats.classOf(id);
				if (cls == MaterialRegistry.CLASS_OPAQUE) {
					count(st, st.solid, lo, hi, s, voxelBottom, h);
					top(st, lo, hi, id, s, voxelBottom, h);
					if (hi > st.colHeight[c]) {
						st.colHeight[c] = hi;
					}
				} else if (cls == MaterialRegistry.CLASS_WATER) {
					count(st, st.water, lo, hi, s, voxelBottom, h);
					waterRows(st, lo, hi, id, 0, s, voxelBottom, h);
					waterTop = Math.max(waterTop, hi + 1);
				} else {
					air(st, lo, hi, 0, s, voxelBottom, h);
				}
				above = lo;
			}
			if (above > minY) {
				count(st, st.solid, minY, above - 1, s, voxelBottom, h);
				top(st, minY, above - 1, SurfacePalette.MAT_STONE, s, voxelBottom, h);
			}
		}
		int total = s * n; // blocks per voxel row: s high, n columns
		for (int py = floor; py < h; py++) {
			int v;
			if (st.solid[py] * 2 >= total && st.solid[py] > 0) {
				int sid = st.solidId[py];
				if (s > 1 && st.emissiveN[py] * 2 < st.solid[py] && st.plainTop[py] != Integer.MIN_VALUE
					&& (mats.flagsOf(sid) & MaterialRegistry.FLAG_EMISSIVE) != 0) {
					sid = st.plainId[py];
				}
				v = mats.voxel(sid, biome, 0);
				st.colTopRow[c] = py;
			} else if ((st.solid[py] + st.water[py]) * 2 >= total && st.water[py] > 0) {
				v = mats.voxel(st.waterId[py], biome, st.waterSky[py]);
			} else {
				v = st.airSeen[py] ? Voxel.of(0, 0, st.airSky[py], 0) : Voxel.SKY_AIR;
			}
			data[c + py * NodeVolume.PLANE] = v;
		}
		st.colWet[c] = waterTop != Integer.MIN_VALUE;
	}

	private int surface(BlockSegmentList list) {
		for (int k = list.size() - 1; k >= 0; k--) {
			BlockSegmentList.LitSegment seg = list.get(k);
			if (seg.value != null && !seg.value.isAir()) {
				return seg.maxY;
			}
		}
		return sea - 1;
	}

	/**
	 * @param surfaceY the terrain's surface (carved levels): dark air under it is the cave region (NodeVolume.cave: drawn
	 *                 from inside a cave only, as the stone it was from outside), NaN = none
	 */
	private void column(State st, NodeVolume vol, int c, BlockSegmentList list, int biome, int s, double surfaceY, int windowTop) {
		MaterialRegistry mats = MaterialRegistry.get();
		int voxelBottom = vol.worldVoxelBottom(); // world voxel row of padded y = 0
		// windowed (deep underground): the list only spans the window; rock above it up to the ground's surface
		boolean rockAbove = windowTop != Integer.MAX_VALUE && surfaceY == surfaceY && windowTop < surfaceY - 1;
		// rows above the highest non-air segment are open sky: they stay as vol.reset() left them (SKY_AIR)
		int top = rockAbove ? (int) Math.floor(surfaceY) - 1 : surface(list);
		if (vol.band && !vol.bandAtTop && Math.floorDiv(top, s) - voxelBottom + 1 > vol.heightVoxels - 2) {
			vol.bandOverflow = true; // reaches into the band's top rows: built again at full height
		}
		int h = Math.min(vol.heightVoxels, Math.floorDiv(top, s) - voxelBottom + 1);
		st.colHeight[c] = Integer.MIN_VALUE;
		st.colWet[c] = false;
		st.colTopRow[c] = -1;
		if (h <= 0) {
			st.colFloor[c] = 0;
			return;
		}
		// the rock floor: the voxel rows wholly inside the lowest opaque run (Big Globe: one stone segment from the
		// bottom of the world to just under the surface, ~1100 rows at level 0) are written straight; the rows
		// above go through the per-row counting. That counting over every row was a third of a node
		int deepHi = minY - 1, deepId = 0;
		if (list.size() == 0) {
			deepHi = maxY - 1; // nothing emitted: rock
			deepId = SurfacePalette.MAT_STONE;
		} else {
			BlockState b0 = list.get(0).value;
			int id0 = b0 == null || b0.isAir() ? 0 : mats.idOf(b0);
			if (id0 != 0 && mats.classOf(id0) == MaterialRegistry.CLASS_OPAQUE) {
				deepHi = list.get(0).maxY; // the lowest run is rock (and what is under it: emitted or not)
				deepId = id0;
			} else if (list.get(0).minY > minY) {
				deepHi = list.get(0).minY - 1; // nothing emitted down there: rock
				deepId = SurfacePalette.MAT_STONE;
			}
		}
		// the first row wholly in the world (row 0 is the border under it); a band volume: row 0 too (rock under the band)
		int r0 = Math.max(0, Math.floorDiv(minY, s) - voxelBottom);
		int floor = Math.max(r0, Math.min(h, Math.floorDiv(deepHi + 1, s) - voxelBottom));
		if (floor > r0) {
			int[] data = vol.data;
			int v = mats.voxel(deepId, biome, 0);
			for (int py = r0; py < floor; py++) {
				data[c + py * NodeVolume.PLANE] = v;
			}
			st.colTopRow[c] = floor - 1;
		}
		st.colFloor[c] = floor;
		st.rowFloor = floor;
		Arrays.fill(st.solid, floor, h, 0);
		Arrays.fill(st.water, floor, h, 0);
		Arrays.fill(st.solidTop, floor, h, Integer.MIN_VALUE);
		Arrays.fill(st.emissiveN, floor, h, 0);
		Arrays.fill(st.plainTop, floor, h, Integer.MIN_VALUE);
		Arrays.fill(st.airSky, floor, h, 0);
		Arrays.fill(st.airSeen, floor, h, false);
		int light = skyLight ? 15 : 0;
		int above = maxY; // lowest y of what was handled so far (exclusive bound for the next run up)
		int waterTop = Integer.MIN_VALUE;
		if (rockAbove) {
			count(st, st.solid, windowTop + 1, top, s, voxelBottom, h);
			top(st, windowTop + 1, top, SurfacePalette.MAT_STONE, s, voxelBottom, h);
			st.colHeight[c] = top;
			above = windowTop + 1;
			light = 0;
		}
		for (int k = list.size() - 1; k >= 0; k--) {
			BlockSegmentList.LitSegment seg = list.get(k);
			int lo = seg.minY, hi = seg.maxY; // inclusive
			if (hi + 1 < above) {
				air(st, hi + 1, above - 1, light, s, voxelBottom, h); // a gap between segments is air
			}
			BlockState bs = seg.value;
			int id = bs == null || bs.isAir() ? 0 : mats.idOf(bs);
			byte cls = id == 0 ? MaterialRegistry.CLASS_AIR : mats.classOf(id);
			if (cls == MaterialRegistry.CLASS_OPAQUE) {
				count(st, st.solid, lo, hi, s, voxelBottom, h);
				top(st, lo, hi, id, s, voxelBottom, h);
				if (st.colHeight[c] == Integer.MIN_VALUE) {
					st.colHeight[c] = hi;
					st.colWet[c] = waterTop != Integer.MIN_VALUE;
				}
			} else if (cls == MaterialRegistry.CLASS_WATER) {
				count(st, st.water, lo, hi, s, voxelBottom, h);
				waterRows(st, lo, hi, id, light, s, voxelBottom, h);
				if (waterTop == Integer.MIN_VALUE) {
					waterTop = hi + 1;
				}
			} else {
				air(st, lo, hi, light, s, voxelBottom, h); // plants and the like: not drawn at LOD scale
			}
			if (light > 0 && bs != null) {
				light = Math.max(0, light - bs.getLightDampening() * (hi - lo + 1));
			}
			above = lo;
		}
		if (above > minY) {
			// nothing emitted down there: rock
			count(st, st.solid, minY, above - 1, s, voxelBottom, h);
			top(st, minY, above - 1, SurfacePalette.MAT_STONE, s, voxelBottom, h);
		}

		int[] data = vol.data;
		int topWater = -1;
		int rowStart = floor > r0 ? floor : 0;
		// carved, coarse levels: rock wins from a quarter of a voxel (else from half). A cavern's thin ceilings and
		// walls fell under half of an 8-block voxel and vanished: from inside, holes through to the next cave and
		// the sky (bright in Bliss). Below the ground only: the surface keeps the usual rule.
		int rockShare = surfaceY == surfaceY && s >= 4 ? 4 : 2;
		for (int py = rowStart; py < h; py++) {
			int v;
			boolean under = rockShare == 4 && (voxelBottom + py + 1) * s <= surfaceY - 1;
			if (st.solid[py] * (under ? 4 : 2) >= s && st.solid[py] > 0) {
				int sid = st.solidId[py];
				if (s > 1 && st.emissiveN[py] * 2 < st.solid[py] && st.plainTop[py] != Integer.MIN_VALUE
					&& (mats.flagsOf(sid) & MaterialRegistry.FLAG_EMISSIVE) != 0) {
					sid = st.plainId[py];
				}
				v = mats.voxel(sid, biome, 0);
				st.colTopRow[c] = py;
			} else if ((st.solid[py] + st.water[py]) * 2 >= s && st.water[py] > 0) {
				v = mats.voxel(st.waterId[py], biome, st.waterSky[py]);
				topWater = py;
			} else {
				v = st.airSeen[py] ? Voxel.of(0, 0, st.airSky[py], 0) : Voxel.SKY_AIR;
				// carved caves: dark air whose voxel lies wholly under the surface (a cave's mouth too: from outside it
				// is the stone it was, like the real chunks' cave region)
				if (!noCaves && surfaceY == surfaceY && st.airSeen[py] && st.airSky[py] == 0 && (voxelBottom + py + 1) * s <= surfaceY - 1) {
					vol.setCave(c + py * NodeVolume.PLANE);
				}
			}
			data[c + py * NodeVolume.PLANE] = v;
		}
		if (topWater >= 0 && waterTop != Integer.MIN_VALUE) {
			// the top water face at the real surface, like the seed and real paths
			int voxelTopY = (voxelBottom + topWater + 1) * s;
			int off;
			if (waterTop == sea) {
				off = Voxel.WATER_AT_SEA;
			} else {
				off = Math.round((waterTop - SeedNodeGenerator.WATER_DROP - voxelTopY) / (float) s * 16f);
				off = Math.max(-7, Math.min(7, off)) & 15;
			}
			int idx = c + topWater * NodeVolume.PLANE;
			data[idx] = (data[idx] & ~(0xF << Voxel.BLOCK_SHIFT)) | (off << Voxel.BLOCK_SHIFT);
		}
	}

	/**
	 * harness: chunk (cx, cz) as the level-0 columns make it - Big Globe's segments with the structures' overriders, the
	 * pockets' fluid and the rock replacers, as a node gets them - [column z * 16 + x][y - minY] (waits for the
	 * structure lookups)
	 */
	BlockState[][] debugChunk(int cx, int cz) throws InterruptedException {
		State st = state.get();
		ScriptedColumn.Params p = st.params(0);
		if (p != st.quadParams) {
			ScriptedColumn.Factory f = gen.columnEntryRegistry.columnFactory;
			st.quad.set(f.create(p), f.create(p), f.create(p), f.create(p));
			st.quadParams = p;
		}
		int x0 = cx << 4, z0 = cz << 4;
		NodeStructures ns = structures(0, x0 - 1, z0 - 1, x0 + 17, z0 + 17);
		for (int tries = 0; ns != null && ns.pending() && tries < 600; tries++) {
			Thread.sleep(200);
			ns = structures(0, x0 - 1, z0 - 1, x0 + 17, z0 + 17);
		}
		QuadHolder.QuadList lists = new QuadHolder.QuadList();
		lists.createNew(minY, maxY);
		BlockState[][] out = new BlockState[256][];
		for (int dz = 0; dz < 16; dz += 2) {
			for (int dx = 0; dx < 16; dx += 2) {
				int wx = x0 + dx, wz = z0 + dz;
				st.quad.at(p, wx, wz, 1);
				if (ns != null && ns.reaches(wx, wz, wx + 1, wz + 1)) {
					override(st.quad, ns);
				}
				lists.object00.reset();
				lists.object01.reset();
				lists.object10.reset();
				lists.object11.reset();
				QuadHolder.generate(st.quad, lists, layer);
				BlockSegmentList[] l = {lists.object00, lists.object01, lists.object10, lists.object11};
				ScriptedColumn[] c = {st.quad.object00, st.quad.object01, st.quad.object10, st.quad.object11};
				for (int k = 0; k < 4; k++) {
					int x = wx + (k & 1), z = wz + (k >> 1);
					if (ns != null && ns.pockets().length > 0 && ns.reaches(x, z, x, z)) {
						pocket(l[k], ns, x, z);
					}
					if (rock != null) {
						rock.apply(l[k], x, z, c[k], l[k].minY(), l[k].maxY() - 1);
					}
					BlockState[] col = new BlockState[maxY - minY];
					for (int y = minY; y < maxY; y++) {
						BlockState b = l[k].getBlockState(y);
						col[y - minY] = b == null ? net.minecraft.world.level.block.Blocks.AIR.defaultBlockState() : b;
					}
					out[(z & 15) * 16 + (x & 15)] = col;
				}
			}
		}
		return out;
	}

	/**
	 * harness: the nether decoration of the chunks around (cx, cz) (computed here, waiting for nothing) laid over
	 * debugChunk's blocks of (cx, cz); false when there is none
	 */
	boolean debugDecorate(BlockState[][] blocks, int cx, int cz) {
		NetherDecor d = decor;
		if (d == null) {
			return false;
		}
		int r = NetherDecor.REACH_CHUNKS;
		for (int z = cz - r; z <= cz + r; z++) {
			for (int x = cx - r; x <= cx + r; x++) {
				NetherDecor.Result res;
				try {
					res = d.await(x, z);
				} catch (NetherDecor.NotYet e) {
					continue;
				}
				for (int n = 0; n < res.pos().length; n++) {
					long p = res.pos()[n];
					int bx = net.minecraft.core.BlockPos.getX(p), by = net.minecraft.core.BlockPos.getY(p), bz = net.minecraft.core.BlockPos.getZ(p);
					if ((bx >> 4) != cx || (bz >> 4) != cz || by < minY || by >= maxY) {
						continue;
					}
					blocks[(bz & 15) * 16 + (bx & 15)][by - minY] = net.minecraft.world.level.block.Block.stateById(res.state()[n]);
				}
			}
		}
		// the forest's trees over it, region by region in colour order
		if (forest != null) {
			java.util.List<NetherForest.Result> rs = new java.util.ArrayList<>();
			int x0 = cx << 4, z0 = cz << 4;
			for (int rz = (z0 - NetherForest.REACH) >> NetherForest.SHIFT; rz <= (z0 + 15 + NetherForest.REACH) >> NetherForest.SHIFT; rz++) {
				for (int rx = (x0 - NetherForest.REACH) >> NetherForest.SHIFT; rx <= (x0 + 15 + NetherForest.REACH) >> NetherForest.SHIFT; rx++) {
					try {
						rs.add(forest.result(rx, rz));
					} catch (RuntimeException e) {
						// not there: left out
					}
				}
			}
			rs.sort((a, b) -> Integer.compare(NetherForest.colour(a.rx, a.rz), NetherForest.colour(b.rx, b.rz)));
			for (NetherForest.Result fr : rs) {
				for (int i = 0; i < fr.size(); i++) {
					int bx = fr.x(i), by = fr.y(i), bz = fr.z(i);
					if ((bx >> 4) == cx && (bz >> 4) == cz && by >= minY && by < maxY) {
						blocks[(bz & 15) * 16 + (bx & 15)][by - minY] = fr.state(i);
					}
				}
			}
		}
		return true;
	}

	/** harness: NetherCalib over n x n chunks from (cx0, cz0) */
	/**
	 * harness: the coarse model's exact parts against the exact decoration over n x n chunks - spire origins (obsidian at
	 * lava_y in the decorated chunks) vs the model's rolls, magma crust (magma at lava_y - 1) vs the model's rule
	 */
	String spireCheck(int cx0, int cz0, int n) {
		if (decor == null || model == null) {
			return "spirecheck: no nether decoration / model here";
		}
		int y = NetherModel.LAVA_Y;
		it.unimi.dsi.fastutil.longs.LongOpenHashSet obsidian = new it.unimi.dsi.fastutil.longs.LongOpenHashSet(), magma = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
		long lavaCols = 0, ruleHits = 0, both = 0;
		for (int cz = cz0; cz < cz0 + n; cz++) {
			for (int cx = cx0; cx < cx0 + n; cx++) {
				NetherDecor.Result d;
				try {
					d = decor.await(cx, cz);
				} catch (NetherDecor.NotYet e) {
					return "spirecheck: decoration " + cx + " " + cz + " not ready";
				}
				for (int i = 0; i < d.pos().length; i++) {
					long pp = d.pos()[i];
					int px = net.minecraft.core.BlockPos.getX(pp), py = net.minecraft.core.BlockPos.getY(pp), pz = net.minecraft.core.BlockPos.getZ(pp);
					if ((px >> 4) != cx || (pz >> 4) != cz) {
						continue;
					}
					BlockState b = net.minecraft.world.level.block.Block.stateById(d.state()[i]);
					if (py == y && b.is(net.minecraft.world.level.block.Blocks.OBSIDIAN)) {
						obsidian.add(net.minecraft.core.BlockPos.asLong(px, 0, pz));
					}
					if (py == y - 1 && net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(b.getBlock()).getPath().contains("magma")) {
						magma.add(net.minecraft.core.BlockPos.asLong(px, 0, pz));
					}
				}
				int[][] raw = rawChunk(cx, cz);
				if (raw == null) {
					return "spirecheck: raw chunk not ready";
				}
				for (int c = 0; c < 256; c++) {
					int x = (cx << 4) | (c & 15), z = (cz << 4) | (c >> 4);
					int rel = y - 1 - minY;
					BlockState at = null;
					for (int run : raw[c]) {
						if ((run >>> 20) >= rel) {
							at = net.minecraft.world.level.block.Block.stateById(run & 0xFFFFF);
							break;
						}
					}
					if (at == null || !(at.getBlock() instanceof net.minecraft.world.level.block.LiquidBlock) || !at.getFluidState().isSource()) {
						continue;
					}
					lavaCols++;
					boolean rule = model.crustAt(x, z), real = magma.contains(net.minecraft.core.BlockPos.asLong(x, 0, z));
					if (rule) {
						ruleHits++;
					}
					if (rule && real) {
						both++;
					}
				}
			}
		}
		java.util.List<net.minecraft.core.BlockPos> rolls = model.spireRolls(cx0 << 4, cz0 << 4, n << 4);
		StringBuilder sb = new StringBuilder(String.format(java.util.Locale.ROOT,
			"spirecheck %d x %d chunks at %d %d: crust - lava source columns %d, exact magma %d, model rule %d, both %d | spires - exact obsidian columns at y %d: %d, model rolls %d:",
			n, n, cx0, cz0, lavaCols, magma.size(), ruleHits, both, y, obsidian.size(), rolls.size()));
		for (net.minecraft.core.BlockPos r : rolls) {
			int best = Integer.MAX_VALUE;
			for (long o : obsidian) {
				best = Math.min(best, Math.max(Math.abs(net.minecraft.core.BlockPos.getX(o) - r.getX()), Math.abs(net.minecraft.core.BlockPos.getZ(o) - r.getZ())));
			}
			sb.append(' ').append(r.getX()).append(',').append(r.getZ()).append(" (nearest exact obsidian ").append(best == Integer.MAX_VALUE ? "none" : best).append(')');
		}
		// the exact spires' columns, clustered (8 blocks): their centres
		java.util.List<long[]> clusters = new java.util.ArrayList<>();
		for (long o : obsidian) {
			int ox = net.minecraft.core.BlockPos.getX(o), oz = net.minecraft.core.BlockPos.getZ(o);
			long[] hit = null;
			for (long[] c : clusters) {
				if (Math.abs(c[0] / c[2] - ox) <= 8 && Math.abs(c[1] / c[2] - oz) <= 8) {
					hit = c;
					break;
				}
			}
			if (hit == null) {
				clusters.add(new long[] {ox, oz, 1});
			} else {
				hit[0] += ox;
				hit[1] += oz;
				hit[2]++;
			}
		}
		sb.append(" | exact spire clusters:");
		for (long[] c : clusters) {
			sb.append(' ').append(c[0] / c[2]).append(',').append(c[1] / c[2]).append('(').append(c[2]).append(')');
		}
		return sb.toString();
	}

	/** harness: the structure starts reaching chunk (cx, cz) - the LODs' lookup (startsIn) and Big Globe's own locator */
	String startsAt(int cx, int cz) {
		StringBuilder sb = new StringBuilder("startsat " + cx + " " + cz + ": ours");
		var ours = startsIn(cx, cz);
		if (ours == null) {
			sb.append(" pending");
		} else {
			for (var st : ours) {
				sb.append(' ').append(describe(st));
			}
		}
		sb.append(" | Big Globe's:");
		var box = new net.minecraft.world.level.levelgen.structure.BoundingBox(cx << 4, minY, cz << 4, (cx << 4) | 15, maxY - 1, (cz << 4) | 15);
		var hints = ScriptedColumn.ColumnUsage.GENERIC.normalHints();
		gen.structureLocator().getStructuresIntersecting(new builderb0y.bigglobe.structures.management.StructureLocator.Params(gen,
			gen.configuredColumnFactory(level, hints), level,
			new builderb0y.bigglobe.structures.management.StructureLocator.WhatToSearchFor.ManyStructuresOneBox(gen.structureLocator().allStructures(), box)))
			.forEachOrdered(st -> sb.append(' ').append(describe(st)));
		return sb.toString();
	}

	private String describe(builderb0y.bigglobe.scripting.wrappers.StructureStartWrapper st) {
		var reg = level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.STRUCTURE);
		var id = reg.getKey(st.start().getStructure());
		var bb = st.box();
		return (id == null ? "?" : id.getPath()) + "[" + bb.minX() + "," + bb.minY() + "," + bb.minZ() + ".." + bb.maxX() + "," + bb.maxY() + "," + bb.maxZ() + " "
			+ st.start().getPieces().size() + (st.start().getStructure() instanceof builderb0y.bigglobe.structures.RawGenerationStructure ? " raw" : "") + "]";
	}

	/** harness: the raw chunk's block at (x, y, z), or null (not made: structures pending) */
	@Nullable BlockState rawBlock(int x, int y, int z) {
		int[][] raw = rawChunk(x >> 4, z >> 4);
		if (raw == null) {
			return null;
		}
		int rel = y - minY;
		for (int run : raw[(z & 15) << 4 | (x & 15)]) {
			if ((run >>> 20) >= rel) {
				return net.minecraft.world.level.block.Block.stateById(run & 0xFFFFF);
			}
		}
		return net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
	}

	String calib(int cx0, int cz0, int n) {
		return decor == null || forest == null ? "calib: no nether decoration here" : NetherCalib.run(this, decor, forest, cx0, cz0, n, minY);
	}

	/** true when the column (made for these params) has a non-air block in y0..y1 */
	private boolean layerHas(State st, ScriptedColumn.Params p, int x, int z, int s, int y0, int y1) {
		st.quad.at(p, x, z, s);
		st.lists.object00.reset();
		st.lists.object01.reset();
		st.lists.object10.reset();
		st.lists.object11.reset();
		QuadHolder.generate(st.quad, st.lists, layer);
		BlockSegmentList l = st.lists.object00;
		for (int k = 0; k < l.size(); k++) {
			BlockSegmentList.LitSegment seg = l.get(k);
			if (seg.maxY >= y0 && seg.minY <= y1 && !seg.value.isAir()) {
				return true;
			}
		}
		return false;
	}

	/**
	 * harness (R82, the End's void clouds): over a size x size patch at (x0, z0), per voxel of this level - the share of
	 * its block columns with something in y0..y1 (level-0 columns, 4 x 4 samples a voxel), whether the voxel's own sample
	 * column at this level's detail has, and whether the built node's voxel column has
	 */
	String layerCoverage(int x0, int z0, int size, int lod, int y0, int y1) {
		State st = state.get();
		int s = 1 << lod, n = size / s, sub = Math.max(1, s / 4);
		double truth = 0;
		int truthAny = 0, hint = 0, vox = 0, voxNoTruth = 0, hintNoTruth = 0;
		java.util.Map<Long, NodeVolume> nodes = new java.util.HashMap<>();
		for (int j = 0; j < n; j++) {
			for (int i = 0; i < n; i++) {
				int vx = x0 + i * s, vz = z0 + j * s;
				int has = 0, all = 0;
				for (int dz = sub / 2; dz < s; dz += sub) {
					for (int dx = sub / 2; dx < s; dx += sub) {
						all++;
						if (layerHas(st, st.params(0), vx + dx, vz + dz, 1, y0, y1)) {
							has++;
						}
					}
				}
				truth += has / (double) all;
				truthAny += has > 0 ? 1 : 0;
				boolean h = layerHas(st, st.params(lod), vx + s / 2, vz + s / 2, s, y0, y1);
				hint += h ? 1 : 0;
				hintNoTruth += h && has == 0 ? 1 : 0;
				int nx = Math.floorDiv(vx, Levels.sectionBlocks(lod)), nz = Math.floorDiv(vz, Levels.sectionBlocks(lod));
				NodeVolume vol = nodes.computeIfAbsent(((long) nx << 32) | (nz & 0xFFFFFFFFL), k -> {
					NodeVolume v = new NodeVolume();
					v.shown = true;
					generate(lod, nx, nz, v);
					return v;
				});
				int vi = Math.floorDiv(vx - (nx << Levels.sectionBlockShift(lod)), s) + 1, vj = Math.floorDiv(vz - (nz << Levels.sectionBlockShift(lod)), s) + 1;
				boolean v = false;
				for (int py = 0; py < vol.heightVoxels && !v; py++) {
					int wy = (vol.worldVoxelBottom() + py) * s;
					if (wy + s - 1 >= y0 && wy <= y1 && (vol.data[vj * P + vi + py * NodeVolume.PLANE] & Voxel.MATERIAL_MASK) != 0) {
						v = true;
					}
				}
				vox += v ? 1 : 0;
				voxNoTruth += v && has == 0 ? 1 : 0;
			}
		}
		double t = n * n;
		return String.format(java.util.Locale.ROOT, "layercov L%d %d voxels of %d blocks, y %d..%d: real share %.1f%% (any %.1f%%) | sample column at this detail %.1f%% (%.1f%% where none real) | LOD voxels %.1f%% (%.1f%% where none real)",
			lod, n * n, s, y0, y1, 100 * truth / t, 100 * truthAny / t, 100 * hint / t, 100 * hintNoTruth / t, 100 * vox / t, 100 * voxNoTruth / t);
	}

	/** harness: Big Globe's segments for one column at this LOD level, and the node's voxel column there */
	String debugColumn(int x, int z, int lod) {
		State st = state.get();
		StringBuilder sb = new StringBuilder("bgcol " + x + " " + z + " lod " + lod + " segments (bottom..top inclusive):");
		st.quad.at(st.params(lod), x, z, 1 << lod);
		st.lists.object00.reset();
		st.lists.object01.reset();
		st.lists.object10.reset();
		st.lists.object11.reset();
		QuadHolder.generate(st.quad, st.lists, layer);
		BlockSegmentList l = st.lists.object00;
		for (int k = l.size() - 1; k >= 0; k--) {
			BlockSegmentList.LitSegment seg = l.get(k);
			sb.append("\n  ").append(seg.minY).append("..").append(seg.maxY).append(' ').append(seg.value);
		}
		int s = 1 << lod;
		int nx = Math.floorDiv(x, Levels.sectionBlocks(lod)), nz = Math.floorDiv(z, Levels.sectionBlocks(lod));
		NodeVolume vol = new NodeVolume();
		long t0 = System.nanoTime();
		generate(lod, nx, nz, vol);
		sb.append(String.format(java.util.Locale.ROOT, "%n node generated in %.1f ms", (System.nanoTime() - t0) / 1e6));
		int i = Math.floorDiv(x - (nx << Levels.sectionBlockShift(lod)), s) + 1, j = Math.floorDiv(z - (nz << Levels.sectionBlockShift(lod)), s) + 1;
		sb.append("\n voxel runs (world y of the voxel bottom, material id, sky):");
		int last = Integer.MIN_VALUE;
		for (int py = vol.heightVoxels - 1; py >= 0; py--) {
			int v = vol.data[j * P + i + py * NodeVolume.PLANE];
			int key = v & 0x0F00FFFF;
			if (key != last) {
				int vm = v & Voxel.MATERIAL_MASK, vb = (v >>> 16) & 255;
				sb.append("\n  ").append((vol.worldVoxelBottom() + py) * s).append(" mat ").append(vm).append(vm == 0 ? "" : " " + MaterialRegistry.get().stateOf(vm))
					.append(" tint ").append(vb).append(String.format(java.util.Locale.ROOT, " g%06x f%06x", BiomeRegistry.get().grass(vb), BiomeRegistry.get().foliage(vb)))
					.append(" sky ").append(Voxel.sky(v));
				last = key;
			}
		}
		return sb.toString();
	}

	private Holder<Biome> biomeAt(ScriptedColumn col, int x, int y, int z) {
		ScriptedColumnBiomeSource b = biomeScript;
		if (b != null) {
			// the column already holds this x/z: Big Globe's biome script reads its values
			return b.script.get(col, y).entry;
		}
		Climate.Sampler sampler = level.getChunkSource().randomState().sampler();
		return gen.getBiomeSource().getNoiseBiome(x >> 2, y >> 2, z >> 2, sampler);
	}

	private static void count(State st, int[] counts, int bottom, int top, int s, int voxelBottom, int h) {
		int r0 = Math.max(st.rowFloor, Math.floorDiv(bottom, s) - voxelBottom), r1 = Math.min(h - 1, Math.floorDiv(top, s) - voxelBottom);
		for (int py = r0; py <= r1; py++) {
			int vy = py + voxelBottom;
			counts[py] += Math.min(top, vy * s + s - 1) - Math.max(bottom, vy * s) + 1;
		}
	}

	/** the highest solid block of each voxel row gives its material (glowing ones only where most of it glows) */
	private static void top(State st, int bottom, int top, int id, int s, int voxelBottom, int h) {
		int r0 = Math.max(st.rowFloor, Math.floorDiv(bottom, s) - voxelBottom), r1 = Math.min(h - 1, Math.floorDiv(top, s) - voxelBottom);
		boolean glows = s > 1 && (MaterialRegistry.get().flagsOf(id) & MaterialRegistry.FLAG_EMISSIVE) != 0;
		for (int py = r0; py <= r1; py++) {
			int hi = Math.min(top, (py + voxelBottom) * s + s - 1);
			if (hi > st.solidTop[py]) {
				st.solidTop[py] = hi;
				st.solidId[py] = id;
			}
			if (glows) {
				st.emissiveN[py] += hi - Math.max(bottom, (py + voxelBottom) * s) + 1;
			} else if (hi > st.plainTop[py]) {
				st.plainTop[py] = hi;
				st.plainId[py] = id;
			}
		}
	}

	private static void waterRows(State st, int bottom, int top, int id, int lightAtTop, int s, int voxelBottom, int h) {
		int r0 = Math.max(st.rowFloor, Math.floorDiv(bottom, s) - voxelBottom), r1 = Math.min(h - 1, Math.floorDiv(top, s) - voxelBottom);
		for (int py = r0; py <= r1; py++) {
			int vyTop = Math.min(top, (py + voxelBottom) * s + s - 1);
			st.waterId[py] = id;
			st.waterSky[py] = Math.max(0, lightAtTop - (top - vyTop)); // water dims by one per block
		}
	}

	private static void air(State st, int bottom, int top, int light, int s, int voxelBottom, int h) {
		if (top < bottom) {
			return;
		}
		int r0 = Math.max(st.rowFloor, Math.floorDiv(bottom, s) - voxelBottom), r1 = Math.min(h - 1, Math.floorDiv(top, s) - voxelBottom);
		for (int py = r0; py <= r1; py++) {
			if (!st.airSeen[py] || light > st.airSky[py]) {
				st.airSky[py] = light;
			}
			st.airSeen[py] = true;
		}
	}
}
