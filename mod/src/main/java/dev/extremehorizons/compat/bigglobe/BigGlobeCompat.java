package dev.extremehorizons.compat.bigglobe;

import dev.extremehorizons.ExtremeHorizons;
import dev.extremehorizons.gen.NodeSource;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.level.ServerLevel;
import org.jspecify.annotations.Nullable;

/** Big Globe support; touches Big Globe's classes only when it is installed. */
public final class BigGlobeCompat {
	public static final boolean LOADED = FabricLoader.getInstance().isModLoaded("bigglobe");

	private BigGlobeCompat() {
	}

	/** far terrain from Big Globe's column scripts when this level is a Big Globe one, else null */
	public static @Nullable NodeSource source(ServerLevel level) {
		if (!LOADED) {
			return null;
		}
		try {
			return BigGlobeSource.create(level);
		} catch (Throwable t) {
			ExtremeHorizons.LOG.warn("Big Globe terrain for LODs unavailable ({}): only real chunks are drawn", t.toString());
			return null;
		}
	}

	/**
	 * a tint source for real chunks of a Big Globe level (its colour scripts per position), else null. The returned
	 * hook gives a biome-table index (x, y, z) -> index, or -1.
	 */
	public static dev.extremehorizons.ingest.ChunkIngestor.@Nullable TintHook tints(net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> dim) {
		if (!LOADED) {
			return null;
		}
		return (x, y, z) -> dev.extremehorizons.core.EhConfig.get().bigGlobeTints ? BigGlobeTints.tint(dim, x, y, z) : -1;
	}

	/**
	 * harness: the LOD tree model against the real (server-generated, loaded) chunks within {@code r} chunks of
	 * (pcx, pcz): share of columns topped by leaves, both ways, and crown tops. Server thread.
	 */
	public static String treeCheck(ServerLevel level, int pcx, int pcz, int r) {
		NodeSource s = source(level);
		if (!(s instanceof BigGlobeSource b) || b.treeModel() == null) {
			return "bgtrees: no Big Globe tree model here";
		}
		BigGlobeTrees m = b.treeModel();
		long cols = 0, real = 0, model = 0, both = 0, chunks = 0;
		double realTop = 0, modelTop = 0;
		long topN = 0;
		java.util.Map<Long, BigGlobeTrees.Tree[]> near = new java.util.HashMap<>();
		for (int cz = pcz - r; cz <= pcz + r; cz++) {
			for (int cx = pcx - r; cx <= pcx + r; cx++) {
				var ch = level.getChunkSource().getChunkNow(cx, cz);
				if (ch == null) {
					continue;
				}
				chunks++;
				for (int z = 0; z < 16; z++) {
					for (int x = 0; x < 16; x++) {
						int wx = (cx << 4) + x, wz = (cz << 4) + z;
						int y = ch.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, x, z);
						var st = ch.getBlockState(new net.minecraft.core.BlockPos(wx, y, wz));
						if (st.is(net.minecraft.world.level.block.Blocks.SNOW)) {
							y--;
							st = ch.getBlockState(new net.minecraft.core.BlockPos(wx, y, wz));
						}
						boolean rl = st.is(net.minecraft.tags.BlockTags.LEAVES);
						float mTop = Float.NEGATIVE_INFINITY;
						for (int dz = -2; dz <= 2; dz++) {
							for (int dx = -2; dx <= 2; dx++) {
								long key = (long) (cx + dx) << 32 ^ ((cz + dz) & 0xFFFFFFFFL);
								BigGlobeTrees.Tree[] ts = near.computeIfAbsent(key, k -> m.chunk((int) (k.longValue() >> 32), (int) k.longValue()));
								for (BigGlobeTrees.Tree t : ts) {
									float ddx = wx - t.x(), ddz = wz - t.z();
									float[] cr = BigGlobeTrees.crown(t, (float) Math.sqrt(ddx * ddx + ddz * ddz));
									if (cr != null && cr[1] >= t.ground()) {
										mTop = Math.max(mTop, cr[1]);
									}
								}
							}
						}
						boolean ml = mTop > Float.NEGATIVE_INFINITY;
						cols++;
						real += rl ? 1 : 0;
						model += ml ? 1 : 0;
						both += rl && ml ? 1 : 0;
						if (rl && ml) {
							realTop += y;
							modelTop += mTop;
							topN++;
						}
					}
				}
			}
		}
		return String.format(java.util.Locale.ROOT,
			"bgtrees %d chunks: leaf-topped columns real %.1f%% model %.1f%%, both %.1f%% of real; crown top where both: real %.1f model %.1f",
			chunks, 100.0 * real / Math.max(1, cols), 100.0 * model / Math.max(1, cols), 100.0 * both / Math.max(1, real),
			realTop / Math.max(1, topN), modelTop / Math.max(1, topN));
	}

	/** harness A/B: every exact-forest tree grown with its marker's random (cone trees really use the feature step's) */
	public static void oldTreeRandom(boolean on) {
		BigGlobeTreeGrower.debugMarkerRandomForAll = on;
	}

	/** harness A/B: the far canopy (levels 3+) from the first model's ellipsoid crowns instead of grown trees */
	public static void oldCanopy(boolean on) {
		BigGlobeTrees.debugOldCanopy = on;
	}

	/** harness: per tree species the nearest dense Big Globe forest of it (BigGlobeTrees.findForests) */
	public static String findForests(ServerLevel level, int x, int z, int radius, int step) {
		NodeSource s = source(level);
		if (!(s instanceof BigGlobeSource b) || b.treeModel() == null) {
			return "bgfind: no Big Globe tree model here";
		}
		return b.treeModel().findForests(x, z, radius, step);
	}

	/** harness: crown factors (oak: radius, center, half height; natural: the same) */
	public static void setCrowns(float or, float oc, float oh, float nr, float nc, float nh) {
		BigGlobeTrees.OAK_RADIUS = or;
		BigGlobeTrees.OAK_CENTER = oc;
		BigGlobeTrees.OAK_HALF = oh;
		BigGlobeTrees.NATURAL_RADIUS = nr;
		BigGlobeTrees.NATURAL_CENTER = nc;
		BigGlobeTrees.NATURAL_HALF = nh;
	}

	/** harness */
	public static String debugColumn(ServerLevel level, int x, int z, int lod) {
		return debugColumn(level, x, z, lod, false);
	}

	/** harness: forest tasks queued */
	public static String forestQueue() {
		return "forest queued " + ForestPool.queued() + " (" + ForestPool.stats() + ")";
	}

	/** harness (R82): real vs sample-column vs LOD-voxel coverage of a height layer (BigGlobeSource.layerCoverage) */
	public static String layerCoverage(ServerLevel level, int x0, int z0, int size, int lod, int y0, int y1) {
		return source(level) instanceof BigGlobeSource b ? b.layerCoverage(x0, z0, size, lod, y0, y1) : "not a Big Globe level";
	}

	/** harness: the same with caves carved (as deep underground) */
	public static String debugColumn(ServerLevel level, int x, int z, int lod, boolean carve) {
		NodeSource s = source(level);
		if (s instanceof BigGlobeSource b) {
			b.setCavesWanted(carve);
			try {
				return b.debugColumn(x, z, lod);
			} finally {
				b.setCavesWanted(false);
			}
		}
		return "not a Big Globe level";
	}

	/**
	 * harness: the delayed-generation markers of real chunks (server thread: "x y z featureId" per marker), keyed by
	 * packed chunk position
	 */
	public static java.util.List<String> markers(net.minecraft.world.level.chunk.LevelChunk c) {
		java.util.List<String> out = new java.util.ArrayList<>();
		if (!LOADED) {
			return out;
		}
		for (var be : c.getBlockEntities().values()) {
			if (be instanceof builderb0y.bigglobe.blockEntities.DelayedGenerationBlockEntity d && d.feature != null) {
				var p = be.getBlockPos();
				out.add(p.getX() + " " + p.getY() + " " + p.getZ() + " " + d.feature);
			}
		}
		return out;
	}

	/** harness: Big Globe's tree spots computed exactly (BigGlobeExactTrees) against the markers real chunks have */
	public static String spawnCheck(ServerLevel level, java.util.Map<Long, java.util.List<String>> markers) {
		if (!LOADED) {
			return "no Big Globe";
		}
		BigGlobeExactTrees t = BigGlobeExactTrees.create(level);
		if (t == null) {
			return "not a Big Globe overworld (no tree dispatcher)";
		}
		var reg = level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.CONFIGURED_FEATURE);
		long nMarkers = 0, nSpawns = 0, same = 0, samePos = 0;
		java.util.Set<String> spawnIds = new java.util.HashSet<>();
		java.util.List<String> examples = new java.util.ArrayList<>();
		long t0 = System.nanoTime();
		java.util.Map<Long, java.util.Set<String>> computed = new java.util.HashMap<>();
		for (long k : markers.keySet()) {
			java.util.Set<String> sp = new java.util.LinkedHashSet<>();
			for (var s : t.spawns(net.minecraft.world.level.ChunkPos.getX(k), net.minecraft.world.level.ChunkPos.getZ(k))) {
				var id = reg.getKey(s.feature());
				sp.add(s.x() + " " + s.y() + " " + s.z() + " " + id);
				spawnIds.add(String.valueOf(id));
			}
			computed.put(k, sp);
		}
		double ms = (System.nanoTime() - t0) / 1e6;
		long otherMarkers = 0;
		for (var e : markers.entrySet()) {
			java.util.Set<String> sp = computed.get(e.getKey());
			java.util.Set<String> spPos = new java.util.HashSet<>();
			for (String s : sp) {
				spPos.add(s.substring(0, s.lastIndexOf(' ')));
			}
			for (String m : e.getValue()) {
				String id = m.substring(m.lastIndexOf(' ') + 1);
				if (!spawnIds.contains(id)) {
					otherMarkers++; // another dispatcher's delayed feature (not a tree)
					continue;
				}
				nMarkers++;
				if (sp.contains(m)) {
					same++;
				} else if (spPos.contains(m.substring(0, m.lastIndexOf(' ')))) {
					samePos++;
				} else if (examples.size() < 6) {
					examples.add("real " + m + " vs computed " + sp);
				}
			}
			nSpawns += sp.size();
		}
		return String.format(java.util.Locale.ROOT,
			"bgspawns: %d chunks, %d tree markers in the real chunks (%d other delayed markers), %d computed spots; %d identical (%.2f%%), %d same spot other feature; computed in %.1f ms (%.3f ms/chunk)%s",
			markers.size(), nMarkers, otherMarkers, nSpawns, same, 100.0 * same / Math.max(1, nMarkers), samePos, ms, ms / Math.max(1, markers.size()),
			examples.isEmpty() ? "" : " | e.g. " + String.join(" | ", examples))
			+ String.format(java.util.Locale.ROOT, " | structures %.1f ms", BigGlobeExactTrees.STRUCT_NANOS.getAndSet(0) / 1e6)
			+ BigGlobeExactTrees.DISPATCH_NANOS.entrySet().stream().map(e -> String.format(java.util.Locale.ROOT, ", %s %.1f ms", e.getKey(), e.getValue().getAndSet(0) / 1e6))
				.collect(java.util.stream.Collectors.joining());
	}

	/** harness: delayed-generation markers left in these chunks (server thread) */
	public static int markerCount(ServerLevel level, java.util.Collection<Long> chunks) {
		if (!LOADED) {
			return 0;
		}
		int n = 0;
		for (long k : chunks) {
			var c = level.getChunkSource().getChunkNow(net.minecraft.world.level.ChunkPos.getX(k), net.minecraft.world.level.ChunkPos.getZ(k));
			if (c != null) {
				for (var be : c.getBlockEntities().values()) {
					if (be instanceof builderb0y.bigglobe.blockEntities.DelayedGenerationBlockEntity) {
						n++;
					}
				}
			}
		}
		return n;
	}

	private static boolean treeBlock(net.minecraft.world.level.block.state.BlockState s) {
		return s.is(net.minecraft.tags.BlockTags.LOGS) || s.is(net.minecraft.tags.BlockTags.LEAVES) || s.is(net.minecraft.world.level.block.Blocks.MANGROVE_ROOTS)
			|| s.is(net.minecraft.world.level.block.Blocks.MUDDY_MANGROVE_ROOTS);
	}

	/**
	 * harness: the tree blocks (logs, leaves, mangrove roots) of loaded chunks, from each column's top down to a few
	 * blocks under the first non-tree block (server thread): packed position -> block id
	 */
	public static java.util.Map<Long, String> captureTrees(ServerLevel level, java.util.Collection<Long> chunks) {
		java.util.Map<Long, String> out = new java.util.HashMap<>();
		var pos = new net.minecraft.core.BlockPos.MutableBlockPos();
		for (long k : chunks) {
			var c = level.getChunkSource().getChunkNow(net.minecraft.world.level.ChunkPos.getX(k), net.minecraft.world.level.ChunkPos.getZ(k));
			if (c == null) {
				continue;
			}
			int bx = c.getPos().getMinBlockX(), bz = c.getPos().getMinBlockZ();
			for (int z = 0; z < 16; z++) {
				for (int x = 0; x < 16; x++) {
					int top = c.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, x, z);
					int ground = Integer.MIN_VALUE;
					for (int y = top; y > top - 96 && y > level.getMinY(); y--) {
						var st = c.getBlockState(pos.set(bx + x, y, bz + z));
						if (treeBlock(st)) {
							out.put(net.minecraft.core.BlockPos.asLong(bx + x, y, bz + z), st.getBlock().getDescriptionId());
						} else if (!st.isAir() && !st.canBeReplaced() && st.getFluidState().isEmpty()) {
							if (ground == Integer.MIN_VALUE) {
								ground = y;
							}
							if (y < ground - 3) {
								break;
							}
						}
					}
				}
			}
		}
		return out;
	}

	/** harness A/B: grow the patch's trees one after another into one world (else each alone) */
	public static volatile boolean debugSharedGrowth;

	/** harness: trees grown by BigGlobeTreeGrower at the computed spots of these chunks vs the captured real ones */
	public static String shapeCheck(ServerLevel level, java.util.Collection<Long> chunks, java.util.Map<Long, String> real) {
		BigGlobeExactTrees t = BigGlobeExactTrees.create(level);
		BigGlobeTreeGrower g = t == null ? null : BigGlobeTreeGrower.create(t);
		if (g == null) {
			return "bgshapes: no Big Globe tree grower here";
		}
		java.util.Set<Long> inside = new java.util.HashSet<>(chunks);
		java.util.Map<Long, String> pred = new java.util.HashMap<>();
		long t0 = System.nanoTime();
		int trees = 0, failed = 0;
		String firstError = null;
		var cols = t.new Columns();
		var shared = debugSharedGrowth ? g.new Shared(cols) : null;
		BigGlobeRegionGrowth forest = BigGlobeForest.forest(level);
		int reach = 0, up = 0;
		BigGlobeTreeGrower.COLUMN_NANOS.set(0);
		int[] hist = new int[11]; // trees by the share of their blocks found in the real world (0-10%, ..., 100%)
		java.util.List<String> worst = new java.util.ArrayList<>();
		for (long k : chunks) {
			for (var s : t.spawns(net.minecraft.world.level.ChunkPos.getX(k), net.minecraft.world.level.ChunkPos.getZ(k))) {
				if (s.bush()) {
					if (forest != null) {
						// the bushes (real ones are there from the feature step on)
						for (var b : forest.bushes(net.minecraft.world.level.ChunkPos.getX(k), net.minecraft.world.level.ChunkPos.getZ(k))) {
							if (treeBlock(b.state())) {
								pred.putIfAbsent(net.minecraft.core.BlockPos.asLong(b.x(), b.y(), b.z()), b.state().getBlock().getDescriptionId());
							}
						}
					}
					continue;
				}
				trees++;
				try {
					int n = 0, found = 0;
					for (var b : forest != null ? forest.finalBlocksOf(s.x(), s.y(), s.z()) : shared != null ? g.grow(s, shared) : g.grow(s, cols)) {
						reach = Math.max(reach, Math.max(Math.abs(b.x() - s.x()), Math.abs(b.z() - s.z())));
						up = Math.max(up, b.y() - s.y());
						if (treeBlock(b.state())) {
							long bp = net.minecraft.core.BlockPos.asLong(b.x(), b.y(), b.z());
							pred.put(bp, b.state().getBlock().getDescriptionId());
							n++;
							if (real.containsKey(bp)) {
								found++;
							}
						}
					}
					if (n > 0) {
						int bucket = (int) Math.floor(10.0 * found / n);
						hist[Math.min(10, bucket)]++;
						if (found * 2 < n && worst.size() < 5) {
							worst.add(s.x() + " " + s.y() + " " + s.z() + " " + level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.CONFIGURED_FEATURE).getKey(s.feature())
								+ " " + found + "/" + n);
						}
					}
				} catch (Throwable e) {
					failed++;
					if (firstError == null) {
						firstError = e.toString();
						dev.extremehorizons.ExtremeHorizons.LOG.warn("bgshapes: growing failed", e);
					}
				}
			}
		}
		double ms = (System.nanoTime() - t0) / 1e6;
		// only blocks inside the patch, away from its edge (trees from outside reach in)
		java.util.function.LongPredicate in = p -> {
			int cx = net.minecraft.core.BlockPos.getX(p) >> 4, cz = net.minecraft.core.BlockPos.getZ(p) >> 4;
			for (int dz = -2; dz <= 2; dz++) {
				for (int dx = -2; dx <= 2; dx++) {
					if (!inside.contains(net.minecraft.world.level.ChunkPos.pack(cx + dx, cz + dz))) {
						return false;
					}
				}
			}
			return true;
		};
		long both = 0, sameBlock = 0, onlyReal = 0, onlyPred = 0;
		java.util.Map<String, Integer> onlyRealIds = new java.util.TreeMap<>(), onlyPredIds = new java.util.TreeMap<>();
		java.util.Map<String, Integer> realAtOnlyPred = new java.util.TreeMap<>();
		java.util.List<String> samples = new java.util.ArrayList<>();
		for (long p : pred.keySet()) {
			if (in.test(p) && !real.containsKey(p)) {
				onlyPredIds.merge(pred.get(p), 1, Integer::sum);
				// harness diagnostics: what the real world has there (chunks are loaded; read off-thread)
				var st = level.getBlockState(net.minecraft.core.BlockPos.of(p));
				realAtOnlyPred.merge(st.getBlock().getDescriptionId().replace("block.minecraft.", ""), 1, Integer::sum);
				if (samples.size() < 2 && pred.get(p).contains("leaves")) {
					samples.add("leaves " + net.minecraft.core.BlockPos.getX(p) + " " + net.minecraft.core.BlockPos.getY(p) + " " + net.minecraft.core.BlockPos.getZ(p) + " real " + st);
				}
				if (samples.size() < 4 && pred.get(p).contains("log")) {
					samples.add(net.minecraft.core.BlockPos.getX(p) + " " + net.minecraft.core.BlockPos.getY(p) + " " + net.minecraft.core.BlockPos.getZ(p) + " real " + st);
				}
			}
		}
		for (var e : real.entrySet()) {
			if (!in.test(e.getKey())) {
				continue;
			}
			String p = pred.get(e.getKey());
			if (p == null) {
				onlyReal++;
				onlyRealIds.merge(e.getValue(), 1, Integer::sum);
			} else {
				both++;
				if (p.equals(e.getValue())) {
					sameBlock++;
				}
			}
		}
		for (long p : pred.keySet()) {
			if (in.test(p) && !real.containsKey(p)) {
				onlyPred++;
			}
		}
		long union = both + onlyReal + onlyPred;
		return String.format(java.util.Locale.ROOT,
			"bgshapes: %d trees grown in %.1f ms (%.2f ms/tree, %d failed%s); tree blocks inside: real %d, predicted %d, same position %d (IoU %.2f%%), same block %d, only real %d, only predicted %d; unknown world calls %s",
			trees, ms, ms / Math.max(1, trees), failed, firstError == null ? "" : ": " + firstError, both + onlyReal, both + onlyPred, both, 100.0 * both / Math.max(1, union),
			sameBlock, onlyReal, onlyPred, BigGlobeTreeGrower.UNKNOWN) + " | trees by share found " + java.util.Arrays.toString(hist) + " worst " + worst
			+ String.format(java.util.Locale.ROOT, " | max reach %d blocks sideways, %d up; terrain columns %.1f ms of the growth", reach, up, BigGlobeTreeGrower.COLUMN_NANOS.get() / 1e6)
			+ " | " + BigGlobeForest.stats() + " | only real by block " + onlyRealIds + " | only predicted by block " + onlyPredIds + " | real blocks there " + realAtOnlyPred + " e.g. " + samples;
	}

	/** harness A/B switches of the exact tree spots: structure search off, Big Globe's eager column overrides */
	public static void exactTreesDebug(boolean noStructures, boolean eagerOverrides) {
		if (LOADED) {
			BigGlobeExactTrees.debugNoStructures = noStructures;
			BigGlobeExactTrees.debugEagerOverrides = eagerOverrides;
		}
	}

	/** mod init: where the player is, for the forest's work order */
	public static void registerServerHooks() {
		if (LOADED) {
			net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.END_SERVER_TICK.register(BigGlobeForest::trackPlayer);
			net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.END_SERVER_TICK.register(BigGlobeForest::grow);
			net.fabricmc.fabric.api.event.lifecycle.v1.ServerBlockEntityEvents.BLOCK_ENTITY_LOAD.register(BigGlobeForest::markerLoaded);
			net.fabricmc.fabric.api.event.lifecycle.v1.ServerBlockEntityEvents.BLOCK_ENTITY_UNLOAD.register(BigGlobeForest::markerUnloaded);
			net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STOPPING.register(s -> BigGlobeForest.stop());
		}
	}

	/**
	 * harness: the level-0 columns of chunk (cx, cz) against the real chunk's blocks ({@code real}: [z * 16 + x][y -
	 * minY]): blocks that differ by real -> predicted, those next to air (seen) apart, and where (y)
	 */
	public static String chunkCompare(ServerLevel level, int cx, int cz, net.minecraft.world.level.block.state.BlockState[][] real, boolean decorate)
		throws InterruptedException {
		NodeSource s = source(level);
		if (!(s instanceof BigGlobeSource b)) {
			return "not a Big Globe level";
		}
		long overriddenBefore = BigGlobeSource.STRUCT_COLUMNS.sum();
		var pred = b.debugChunk(cx, cz);
		long overridden = BigGlobeSource.STRUCT_COLUMNS.sum() - overriddenBefore;
		if (decorate) {
			b.debugDecorate(pred, cx, cz);
		}
		java.util.Map<String, int[]> diffs = new java.util.HashMap<>();
		long all = 0, seen = 0, differ = 0, seenDiffer = 0;
		int h = real[0].length;
		for (int c = 0; c < 256; c++) {
			for (int y = 0; y < h; y++) {
				var r = real[c][y];
				var p = pred[c][y];
				if (r.isAir()) {
					continue;
				}
				all++;
				boolean vis = (y + 1 < h && real[c][y + 1].isAir()) || (y > 0 && real[c][y - 1].isAir())
					|| ((c & 15) > 0 && real[c - 1][y].isAir()) || ((c & 15) < 15 && real[c + 1][y].isAir())
					|| (c >= 16 && real[c - 16][y].isAir()) || (c < 240 && real[c + 16][y].isAir());
				if (vis) {
					seen++;
				}
				if (r.getBlock() != p.getBlock()) {
					differ++;
					if (vis) {
						seenDiffer++;
					}
					String k = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(r.getBlock()).getPath() + "->"
						+ net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(p.getBlock()).getPath();
					int[] e = diffs.computeIfAbsent(k, q -> new int[] {0, 0, Integer.MAX_VALUE, Integer.MIN_VALUE});
					e[0]++;
					if (vis) {
						e[1]++;
					}
					e[2] = Math.min(e[2], y + level.getMinY());
					e[3] = Math.max(e[3], y + level.getMinY());
				}
			}
		}
		// tree trunks: a stem / log block whose block below is not one (where each tree stands)
		StringBuilder trunks = new StringBuilder();
		int markers = 0;
		for (int c = 0; c < 256; c++) {
			for (int y = 0; y < h; y++) {
				if (real[c][y].getBlock() instanceof builderb0y.bigglobe.blocks.DelayedGenerationBlock) {
					markers++;
				}
			}
		}
		trunks.append(" | real markers ").append(markers).append(" | overridden columns ").append(overridden);
		if (decorate) {
			for (int side = 0; side < 2; side++) {
				var arr = side == 0 ? real : pred;
				trunks.append(side == 0 ? " | trunks real:" : " | trunks pred:");
				for (int c = 0; c < 256; c++) {
					for (int y = 1; y < h; y++) {
						var tb = arr[c][y];
						if (tb.is(net.minecraft.tags.BlockTags.LOGS) && !arr[c][y - 1].is(net.minecraft.tags.BlockTags.LOGS)
							&& !arr[c][y - 1].isAir() && arr[c][y - 1].getFluidState().isEmpty()) {
							trunks.append(' ').append((cx << 4) + (c & 15)).append(',').append(y + level.getMinY()).append(',').append((cz << 4) + (c >> 4));
							if (side == 1) {
								// what the real chunk has there and under it
								trunks.append('[').append(net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(real[c][y].getBlock()).getPath()).append('/')
									.append(net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(real[c][y - 1].getBlock()).getPath()).append(']');
							}
						}
					}
				}
			}
		}
		StringBuilder sb = new StringBuilder(String.format(java.util.Locale.ROOT, (decorate ? "chunkcmp+decor" : "chunkcmp") + " %d %d: %d blocks, %d differ (%.2f%%); seen %d, differ %d (%.2f%%):",
			cx, cz, all, differ, 100.0 * differ / Math.max(1, all), seen, seenDiffer, 100.0 * seenDiffer / Math.max(1, seen)));
		diffs.entrySet().stream().sorted((x, y) -> Integer.compare(y.getValue()[0], x.getValue()[0])).limit(16)
			.forEach(e -> sb.append(' ').append(e.getKey()).append('=').append(e.getValue()[0]).append('/').append(e.getValue()[1])
				.append(" y").append(e.getValue()[2]).append("..").append(e.getValue()[3]));
		return sb.append(trunks).toString();
	}

	/** harness: the nether decoration's numbers over n x n chunks (blocking) */
	/** harness: structure starts reaching a chunk, ours and Big Globe's */
	public static String startsAt(ServerLevel level, int cx, int cz) {
		return source(level) instanceof BigGlobeSource b ? b.startsAt(cx, cz) : "not a Big Globe level";
	}

	/** harness (server thread): every loaded tree marker ticked once; markers there were */
	public static int tickMarkers(ServerLevel level) {
		return LOADED ? BigGlobeForest.tickAll(level) : 0;
	}

	/** harness: the block Big Globe's raw chunk (exact raw terrain) has there, or null */
	public static net.minecraft.world.level.block.state.@org.jspecify.annotations.Nullable BlockState rawBlock(ServerLevel level, int x, int y, int z) {
		return source(level) instanceof BigGlobeSource b ? b.rawBlock(x, y, z) : null;
	}

	public static String spireCheck(ServerLevel level, int cx0, int cz0, int n) {
		return source(level) instanceof BigGlobeSource b ? b.spireCheck(cx0, cz0, n) : "not a Big Globe level";
	}

	public static String netherCalib(ServerLevel level, int cx0, int cz0, int n) {
		return source(level) instanceof BigGlobeSource b ? b.calib(cx0, cz0, n) : "not a Big Globe level";
	}

	/** harness: the nether decoration's counters */
	public static String decorStats() {
		return NetherDecor.stats() + " | " + NetherForest.stats() + " | " + NetherModel.stats() + String.format(java.util.Locale.ROOT,
			" | raw chunks made %d (%d again, %d expanded) of %d asked (%.0f ints each) | real trees: from the forest %d, Big Globe's way %d, waiting %d | structure regions looked up %d (%.0f ms each), queued %s",
			BigGlobeSource.RAW_CHUNKS_MADE.sum(), BigGlobeSource.RAW_REMADE.sum(), BigGlobeSource.RAW_EXPANDED.sum(), BigGlobeSource.RAW_ASKED.sum(), BigGlobeSource.RAW_INTS_MADE.sum() / (double) Math.max(1, BigGlobeSource.RAW_CHUNKS_MADE.sum()),
			BigGlobeForest.pasted, BigGlobeForest.stock, BigGlobeForest.waiting, BigGlobeSource.STRUCT_REGIONS.sum(),
			BigGlobeSource.STRUCT_REGION_NANOS.sum() / 1e6 / Math.max(1, BigGlobeSource.STRUCT_REGIONS.sum()), BigGlobeSource.structureQueue())
			+ " | trees over a band's top (built again) " + BigGlobeSource.TREES_OVER_BAND.sum() + " | far nodes with the tree model "
			+ BigGlobeSource.TREES_FAR.sum();
	}

	/** harness: time spent in the nether rock layers so far (ns) */
	public static long rockNanos() {
		return NetherRock.NANOS.sum();
	}

	/** harness: Big Globe's foliage with the feature step's column hints vs the underground filled, around (x, z) */
	public static String foliageCheck(net.minecraft.server.level.ServerLevel level, int x, int z, int n) {
		if (!LOADED) {
			return "no Big Globe";
		}
		BigGlobeRegionGrowth f = BigGlobeForest.forest(level);
		return f == null ? "no forest" : f.trees().foliageCheck((x >> 4) - n / 2, (z >> 4) - n / 2, n, f.grower());
	}

	/**
	 * harness: plants of the real (generated, loaded) chunks n x n around (x, z) against the foliage pass's for them
	 * (terrain from the columns' model): how many real, predicted, at the same block with the same state
	 */
	public static String foliageReal(net.minecraft.server.level.ServerLevel level, int x, int z, int n) {
		if (!LOADED) {
			return "no Big Globe";
		}
		BigGlobeRegionGrowth f = BigGlobeForest.forest(level);
		if (f == null) {
			return "no forest";
		}
		dev.extremehorizons.data.MaterialRegistry mats = dev.extremehorizons.data.MaterialRegistry.get();
		int real = 0, pred = 0, same = 0, samePos = 0, chunks = 0;
		java.util.Map<String, Integer> realKinds = new java.util.TreeMap<>(), predKinds = new java.util.TreeMap<>();
		StringBuilder sample = new StringBuilder();
		for (int cz = (z >> 4) - n / 2; cz < (z >> 4) - n / 2 + n; cz++) {
			for (int cx = (x >> 4) - n / 2; cx < (x >> 4) - n / 2 + n; cx++) {
				// generated now if it is not (the server thread does it; this waits)
				net.minecraft.world.level.chunk.LevelChunk c = level.getChunk(cx, cz);
				if (c == null) {
					continue;
				}
				chunks++;
				java.util.Map<Long, net.minecraft.world.level.block.state.BlockState> r = new java.util.HashMap<>();
				var secs = c.getSections();
				for (int i = 0; i < secs.length; i++) {
					var sec = secs[i];
					if (sec == null || sec.hasOnlyAir()) {
						continue;
					}
					int by = level.getMinY() + i * 16;
					for (int yy = 0; yy < 16; yy++) {
						for (int zz = 0; zz < 16; zz++) {
							for (int xx = 0; xx < 16; xx++) {
								var st = sec.getBlockState(xx, yy, zz);
								if (!st.isAir() && dev.extremehorizons.data.MaterialRegistry.shapeOf(st) != 0) {
									r.put(net.minecraft.core.BlockPos.asLong((cx << 4) + xx, by + yy, (cz << 4) + zz), st);
								}
							}
						}
					}
				}
				java.util.Map<Long, net.minecraft.world.level.block.state.BlockState> p = new java.util.HashMap<>();
				for (BigGlobeTreeGrower.Block b : f.trees().foliage(cx, cz, f.grower(), null)) {
					if (dev.extremehorizons.data.MaterialRegistry.shapeOf(b.state()) != 0 && (b.x() >> 4) == cx && (b.z() >> 4) == cz) {
						p.put(net.minecraft.core.BlockPos.asLong(b.x(), b.y(), b.z()), b.state());
					}
				}
				real += r.size();
				pred += p.size();
				for (var e : r.entrySet()) {
					realKinds.merge(e.getValue().getBlock().getDescriptionId().replace("block.", ""), 1, Integer::sum);
					var q = p.get(e.getKey());
					if (q != null) {
						samePos++;
						if (q == e.getValue()) {
							same++;
						}
					} else if (sample.length() < 400) {
						var bp = net.minecraft.core.BlockPos.of(e.getKey());
						sample.append(' ').append(bp.getX()).append(',').append(bp.getY()).append(',').append(bp.getZ()).append('=')
							.append(e.getValue().getBlock().getDescriptionId().replace("block.minecraft.", ""));
					}
				}
				for (var e : p.values()) {
					predKinds.merge(e.getBlock().getDescriptionId().replace("block.", ""), 1, Integer::sum);
				}
			}
		}
		return "foliagereal " + chunks + " chunks: real plants " + real + ", predicted " + pred + ", same block " + samePos + ", same state " + same
			+ " | real " + realKinds + " | predicted " + predKinds + " | missed e.g." + sample;
	}

	public static void foliageCheckReach(int reach) {
		BigGlobeExactTrees.setCheckReach(reach);
	}

	public static String growthStats() {
		return LOADED ? BigGlobeForest.stats() : "no Big Globe";
	}

	/** harness: Big Globe's tree markers still waiting, per ring of chunks around (cx, cz); null without Big Globe */
	public static int @org.jspecify.annotations.Nullable [] markerRings(ServerLevel level, int cx, int cz, int rd) {
		return LOADED ? BigGlobeForest.markerRings(level, cx, cz, rd) : null;
	}

	/** a Big Globe level (its chunk generator), installed or not */
	public static boolean isBigGlobe(ServerLevel level) {
		return LOADED && level.getChunkSource().getGenerator().getClass().getName().startsWith("builderb0y.bigglobe.");
	}
}
