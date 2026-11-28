package dev.extremehorizons.harness;

import dev.extremehorizons.data.Levels;
import dev.extremehorizons.data.MaterialRegistry;
import dev.extremehorizons.data.NodeVolume;
import dev.extremehorizons.data.Voxel;
import dev.extremehorizons.ingest.ChunkIngestor;
import dev.extremehorizons.ingest.RealOverlay;
import dev.extremehorizons.ingest.RealStore;
import dev.extremehorizons.world.LodManager;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/**
 * harness "farcheck <distBlocks> <sideChunks> [levels]": how right the far prediction is. The server generates a
 * side x side patch of real chunks distBlocks east of the player (full chunks: every tree final), they go into a
 * private store, and for each level the nodes over the patch are built twice - predicted only (what the LOD shows
 * there before any real data) and with the real chunks laid over the same way real data always is - and compared
 * column by column wherever the real chunks cover the whole voxel footprint: top surface height (exact / within one
 * voxel), top block identical, top colour (map colour) identical, and the kind of top (leaves, water, ground).
 */
final class FarCheck {
	private final int[] levels;
	private final LongArrayList queue = new LongArrayList();
	private final Long2ObjectOpenHashMap<CompletableFuture<?>> inFlight = new Long2ObjectOpenHashMap<>();
	private final TicketType type;
	private final ExecutorService convert = Executors.newFixedThreadPool(4, r -> {
		Thread t = new Thread(r, "eh-farcheck");
		t.setDaemon(true);
		return t;
	});
	private final AtomicInteger pending = new AtomicInteger();
	private final RealStore store;
	private final int x0, z0, x1, z1;
	private int pos;
	private long start;
	/** compare every visible voxel (3D dimensions: the nether's stacked caverns), not the columns' tops */
	boolean threeD;
	/**
	 * let the real chunks settle before they are captured: the patch and a border of 9 chunks around its centre loaded
	 * and ticking until Big Globe's delayed trees (its markers wait for 65 blocks around them to be loaded) have grown
	 * - else the real side had markers where the trees stand once a player is there
	 */
	boolean settle;
	private int settleStage;
	private long settleSince, settleChange;
	private int settleMarkers = -1;
	private double genSeconds;
	volatile boolean generated;

	FarCheck(int dist, int side, int[] levels, double px, double pz, TicketType type, Path dir) {
		this.levels = levels;
		this.type = type;
		this.store = new RealStore(dir);
		int cx0 = ((int) Math.floor(px + dist)) >> 4, cz0 = (((int) Math.floor(pz)) >> 4) - side / 2;
		x0 = cx0 << 4;
		z0 = cz0 << 4;
		x1 = (cx0 + side) << 4;
		z1 = (cz0 + side) << 4;
		for (int dz = 0; dz < side; dz++) {
			for (int dx = 0; dx < side; dx++) {
				queue.add(ChunkPos.pack(cx0 + dx, cz0 + dz));
			}
		}
	}

	/** server thread, every server tick: full chunks, captured as they finish */
	boolean stepServer(ServerLevel level) {
		if (start == 0) {
			start = System.nanoTime();
		}
		var cache = level.getChunkSource();
		var it = inFlight.long2ObjectEntrySet().fastIterator();
		while (it.hasNext()) {
			var e = it.next();
			if (!e.getValue().isDone()) {
				continue;
			}
			int cx = ChunkPos.getX(e.getLongKey()), cz = ChunkPos.getZ(e.getLongKey());
			LevelChunk c = cache.getChunkNow(cx, cz);
			if (c != null && !settle) {
				ChunkIngestor.Snapshot snap = ChunkIngestor.capture(level, c);
				pending.incrementAndGet();
				convert.execute(() -> {
					try {
						var rc = ChunkIngestor.convertExact(snap);
						rc.stamp = 1;
						store.put(rc);
					} finally {
						pending.decrementAndGet();
					}
				});
			}
			if (!settle) {
				cache.removeTicketWithRadius(type, new ChunkPos(cx, cz), 0);
			}
			it.remove();
		}
		while (inFlight.size() < 160 && pos < queue.size()) {
			long k = queue.getLong(pos++);
			ChunkPos cp = new ChunkPos(ChunkPos.getX(k), ChunkPos.getZ(k));
			cache.addTicketWithRadius(type, cp, 0);
			inFlight.put(k, cache.getChunkFuture(cp.x(), cp.z(), ChunkStatus.FULL, true));
		}
		if (inFlight.isEmpty() && pos >= queue.size()) {
			if (settle && !settleStep(level)) {
				return false;
			}
			genSeconds = (System.nanoTime() - start) / 1e9;
			generated = true;
			return true;
		}
		return false;
	}

	/** settle mode, server thread: true once the patch's chunks are captured */
	private boolean settleStep(ServerLevel level) {
		var cache = level.getChunkSource();
		int side = (x1 - x0) >> 4;
		ChunkPos center = new ChunkPos((x0 >> 4) + side / 2, (z0 >> 4) + side / 2);
		int radius = side / 2 + 5;
		long now = System.nanoTime();
		if (settleStage == 0) {
			cache.addTicketWithRadius(type, center, radius);
			settleStage = 1;
			settleSince = now;
			settleChange = now;
			return false;
		}
		// markers left in the patch (trees not grown yet)
		int markers = 0;
		boolean loaded = true;
		for (int i = 0; i < queue.size(); i++) {
			long k = queue.getLong(i);
			LevelChunk c = cache.getChunkNow(ChunkPos.getX(k), ChunkPos.getZ(k));
			if (c == null) {
				loaded = false;
				continue;
			}
			markers += dev.extremehorizons.compat.bigglobe.BigGlobeCompat.markers(c).size();
		}
		if (markers != settleMarkers) {
			settleMarkers = markers;
			settleChange = now;
			dev.extremehorizons.ExtremeHorizons.LOG.info("[harness] farcheck settle: {} tree markers left in the patch after {} s{}", markers,
				(now - settleSince) / 1_000_000_000L, loaded ? "" : " (patch not all loaded)");
		}
		boolean timeUp = now - settleSince > settleLimitNanos;
		if (!timeUp && (!loaded || markers > 0 && now - settleChange < 60_000_000_000L || now - settleSince < 5_000_000_000L)) {
			return false;
		}
		settleLeft = markers;
		for (int i = 0; i < queue.size(); i++) {
			long k = queue.getLong(i);
			int cx = ChunkPos.getX(k), cz = ChunkPos.getZ(k);
			LevelChunk c = cache.getChunkNow(cx, cz);
			if (c != null) {
				ChunkIngestor.Snapshot snap = ChunkIngestor.capture(level, c);
				pending.incrementAndGet();
				convert.execute(() -> {
					try {
						var rc = ChunkIngestor.convertExact(snap);
						rc.stamp = 1;
						store.put(rc);
					} finally {
						pending.decrementAndGet();
					}
				});
			}
			cache.removeTicketWithRadius(type, new ChunkPos(cx, cz), 0);
		}
		cache.removeTicketWithRadius(type, center, radius);
		return true;
	}

	/** settle mode: markers still in the patch when it was captured */
	private int settleLeft = -1;
	/** settle mode: at most this long */
	long settleLimitNanos = 150_000_000_000L;
	/** settle only: the chunks are settled (and saved by the game later), nothing compared */
	boolean settleOnly;

	/** worker thread, once generated: the comparison */
	String compare(ServerLevel level) throws InterruptedException {
		if (settleOnly) {
			while (pending.get() > 0) {
				Thread.sleep(20);
			}
			convert.shutdown();
			store.close();
			return String.format(Locale.ROOT, "settled %d chunks at x %d..%d z %d..%d in %.1f s, %d tree markers left", queue.size(), x0, x1, z0, z1, genSeconds, settleLeft);
		}
		while (pending.get() > 0) {
			Thread.sleep(20);
		}
		convert.shutdown();
		convert.awaitTermination(10, TimeUnit.SECONDS);
		if (threeD) {
			return compare3d(level);
		}
		LodManager m = LodManager.get();
		StringBuilder out = new StringBuilder(String.format(Locale.ROOT, "farcheck: %d chunks at x %d..%d z %d..%d generated in %.1f s",
			queue.size(), x0, x1, z0, z1, genSeconds));
		MaterialRegistry reg = MaterialRegistry.get();
		byte[] cls = reg.classes();
		int minY = level.getMinY(), maxY = level.getMaxY() + 1, sea = level.getSeaLevel();
		NodeVolume vol = new NodeVolume();
		for (int lvl : levels) {
			int s = 1 << lvl, span = Levels.sectionBlocks(lvl), shift = Levels.sectionBlockShift(lvl);
			long cols = 0, hExact = 0, hNear = 0, matSame = 0, colourSame = 0, kindSame = 0, leavesReal = 0, leavesPred = 0, waterReal = 0;
			long[] kindConf = new long[9];
			for (int nz = Math.floorDiv(z0, span); nz <= Math.floorDiv(z1 - 1, span); nz++) {
				for (int nx = Math.floorDiv(x0, span); nx <= Math.floorDiv(x1 - 1, span); nx++) {
					vol.shown = true;
					if (m == null || !m.predict(lvl, nx, nz, vol)) {
						return out + " | no prediction for this world";
					}
					int[] pred = vol.data.clone();
					int h = vol.heightVoxels;
					RealOverlay.apply(vol, store, minY, maxY, sea, RealOverlay.noCaveLine(level));
					int[] real = vol.data;
					int bx0 = nx << shift, bz0 = nz << shift;
					for (int j = 1; j <= Levels.SECTION; j++) {
						int bz = bz0 + (j - 1) * s;
						for (int i = 1; i <= Levels.SECTION; i++) {
							int bx = bx0 + (i - 1) * s;
							if (!covered(bx, bz, s)) {
								continue;
							}
							int tp = top(pred, i, j, h, cls), tr = top(real, i, j, h, cls);
							if (tr < 0) {
								continue;
							}
							cols++;
							if (tp == tr) {
								hExact++;
							}
							if (tp >= 0 && Math.abs(tp - tr) <= 1) {
								hNear++;
							}
							int mr = Voxel.material(real[NodeVolume.index(i, tr, j)]);
							int mp = tp >= 0 ? Voxel.material(pred[NodeVolume.index(i, tp, j)]) : 0;
							if (mr == mp) {
								matSame++;
							}
							if (colour(reg, mr) == colour(reg, mp)) {
								colourSame++;
							}
							int kr = kind(reg, cls, mr), kp = kind(reg, cls, mp);
							kindConf[kr * 3 + kp]++;
							if (kr == kp) {
								kindSame++;
							}
							if (kr == 1) {
								leavesReal++;
							}
							if (kp == 1) {
								leavesPred++;
							}
							if (kr == 2) {
								waterReal++;
							}
						}
					}
				}
			}
			double c = Math.max(1, cols);
			out.append(String.format(Locale.ROOT,
				" | L%d (%d-block voxels): %d columns, height exact %.1f%% within 1 voxel %.1f%%, top block %.1f%%, top colour %.1f%%, kind %.1f%% (leaves real %.1f%% pred %.1f%%, water %.1f%%; ground/leaves/water real x pred %s)",
				lvl, s, cols, 100 * hExact / c, 100 * hNear / c, 100 * matSame / c, 100 * colourSame / c, 100 * kindSame / c,
				100 * leavesReal / c, 100 * leavesPred / c, 100 * waterReal / c, java.util.Arrays.toString(kindConf)));
		}
		store.close();
		return out.toString();
	}

	/**
	 * 3D: every voxel that can be seen in the real data (not air, an air voxel next to it) and every one the prediction
	 * would show where the real data has air. Shape = the prediction has something there; block / colour = the same
	 * block / map colour. The share is over real surface voxels plus predicted ones over real air (extra geometry).
	 * The commonest real -> predicted differences are listed (what is missing or wrong).
	 */
	private String compare3d(ServerLevel level) throws InterruptedException {
		LodManager m = LodManager.get();
		StringBuilder out = new StringBuilder(String.format(Locale.ROOT, "farcheck3d: %d chunks at x %d..%d z %d..%d generated in %.1f s%s",
			queue.size(), x0, x1, z0, z1, genSeconds, settle ? " (settled, " + settleLeft + " tree markers left)" : ""));
		MaterialRegistry reg = MaterialRegistry.get();
		byte[] cls = reg.classes();
		int minY = level.getMinY(), maxY = level.getMaxY() + 1, sea = level.getSeaLevel();
		NodeVolume vol = new NodeVolume();
		for (int lvl : levels) {
			int s = 1 << lvl, span = Levels.sectionBlocks(lvl), shift = Levels.sectionBlockShift(lvl);
			long realSurf = 0, extra = 0, shape = 0, same = 0, colourSame = 0, nodeNanos = 0, nodes = 0;
			// decoration only (what the terrain's share hides: trees, glowstone, spires, magma): real decoration voxels on
			// the surface and how many the LOD has with the same block; predicted ones and how many are real
			long decoReal = 0, decoHit = 0, decoPred = 0, decoPredHit = 0;
			java.util.HashMap<String, long[]> decoBy = new java.util.HashMap<>();
			long rock0 = dev.extremehorizons.compat.bigglobe.BigGlobeCompat.rockNanos();
			java.util.HashMap<String, Long> diffs = new java.util.HashMap<>();
			// per difference: lowest and highest world y it was seen at
			java.util.HashMap<String, int[]> diffY = new java.util.HashMap<>();
			java.util.HashMap<String, Long> missingByBlock = new java.util.HashMap<>();
			// a few solid-vs-solid block differences, with the blocks of that voxel in the real world and in the raw chunks
			java.util.List<String> samples = new java.util.ArrayList<>();
			for (int nz = Math.floorDiv(z0, span); nz <= Math.floorDiv(z1 - 1, span); nz++) {
				for (int nx = Math.floorDiv(x0, span); nx <= Math.floorDiv(x1 - 1, span); nx++) {
					// what the LOD finally shows: built again while anything it waits for (structure lookups, Big Globe's
					// decoration) is still being computed
					long tn = System.nanoTime();
					for (int tries = 0; ; tries++) {
						// the LOD world's prediction, or (LODs off for the test: nothing else competing for the CPU) Big Globe's
						// source for the level straight
						var src = m == null ? dev.extremehorizons.compat.bigglobe.BigGlobeCompat.source(level) : null;
						vol.shown = true; // the final version, not a quick first one
							if (m != null ? !m.predict(lvl, nx, nz, vol) : src == null) {
							return out + " | no prediction for this world";
						}
						if (src != null) {
							src.generate(lvl, nx, nz, vol);
							if (vol.foliagePending && src.foliageReady(lvl, nx, nz) || vol.forestPending && src.pendingReady(lvl, nx, nz)) {
								continue; // what it waited for is there: built again at once
							}
						}
						if (!(vol.forestPending || vol.foliagePending) || tries >= 600) {
							if (tries >= 600) {
								out.append(" | L").append(lvl).append(" node still pending after 120 s");
							}
							break;
						}
						Thread.sleep(200);
					}
					nodeNanos += System.nanoTime() - tn;
					nodes++;
					int[] pred = vol.data.clone();
					int h = vol.heightVoxels;
					RealOverlay.apply(vol, store, minY, maxY, sea, RealOverlay.noCaveLine(level));
					int[] real = vol.data;
					if (real.length != pred.length) {
						out.append(" | L").append(lvl).append(" volume changed size");
						continue;
					}
					int bx0 = nx << shift, bz0 = nz << shift;
					for (int j = 2; j < Levels.SECTION; j++) {
						int bz = bz0 + (j - 1) * s;
						for (int i = 2; i < Levels.SECTION; i++) {
							int bx = bx0 + (i - 1) * s;
							// the neighbours' columns must be real too (a surface is decided by them)
							if (!covered(bx - s, bz - s, 3 * s)) {
								continue;
							}
							for (int y = 1; y < h - 1; y++) {
								// not the world's own floor and roof rows: the volume's border rows past them read as air
								int wy0 = (vol.worldVoxelBottom() + y) * s;
								if (wy0 <= minY || wy0 + s >= maxY) {
									continue;
								}
								int idx = NodeVolume.index(i, y, j);
								int mr = Voxel.material(real[idx]), mp = Voxel.material(pred[idx]);
								boolean sr = solid(cls, mr), sp = solid(cls, mp);
								boolean surfR = sr && airNext(real, cls, i, y, j), surfP = sp && airNext(pred, cls, i, y, j);
								if (surfR && deco(reg, mr)) {
									decoReal++;
									long[] by = decoBy.computeIfAbsent(name(reg, mr), q -> new long[4]);
									by[0]++;
									if (mr == mp) {
										decoHit++;
										by[1]++;
									}
								}
								if (surfP && deco(reg, mp)) {
									decoPred++;
									long[] by = decoBy.computeIfAbsent(name(reg, mp), q -> new long[4]);
									by[2]++;
									if (mr == mp) {
										decoPredHit++;
										by[3]++;
									}
								}
								if (surfR) {
									realSurf++;
									if (sp) {
										shape++;
									}
									if (mr == mp) {
										same++;
									} else {
										String dk = name(reg, mr) + "->" + name(reg, mp);
										diffs.merge(dk, 1L, Long::sum);
										int wy = (vol.worldVoxelBottom() + y) * s;
										int[] yr = diffY.computeIfAbsent(dk, q -> new int[] {Integer.MAX_VALUE, Integer.MIN_VALUE});
										yr[0] = Math.min(yr[0], wy);
										yr[1] = Math.max(yr[1], wy);
										if (!sp) {
											missingByBlock.merge(name(reg, mr), 1L, Long::sum);
											if (samples.size() < 6 && (i + j + y) % 5 == 0) {
												samples.add(sample(level, reg, mr, mp, bx, wy, bz, s));
											}
										} else if (samples.size() < 6 && (i + j + y) % 7 == 0) {
											samples.add(sample(level, reg, mr, mp, bx, wy, bz, s));
										}
									}
									if (colour(reg, mr) == colour(reg, mp)) {
										colourSame++;
									}
								} else if (surfP && !sr) {
									extra++;
									diffs.merge("air->" + name(reg, mp), 1L, Long::sum);
								}
							}
						}
					}
				}
			}
			double d = Math.max(1, realSurf + extra);
			out.append(String.format(Locale.ROOT,
				" | L%d (%d-block voxels): %d real surface voxels, %d extra predicted; shape %.1f%%, block %.1f%%, colour %.1f%% (%d nodes, %.0f ms each incl. waits, rock layers %.1f ms each)",
				lvl, s, realSurf, extra, 100 * shape / d, 100 * same / d, 100 * colourSame / d, nodes, nodeNanos / 1e6 / Math.max(1, nodes),
				(dev.extremehorizons.compat.bigglobe.BigGlobeCompat.rockNanos() - rock0) / 1e6 / Math.max(1, nodes)));
			out.append(String.format(Locale.ROOT, " | L%d decoration: recall %.1f%% of %d real, precision %.1f%% of %d predicted:", lvl,
				100.0 * decoHit / Math.max(1, decoReal), decoReal, 100.0 * decoPredHit / Math.max(1, decoPred), decoPred));
			decoBy.entrySet().stream().sorted((a, b) -> Long.compare(Math.max(b.getValue()[0], b.getValue()[2]), Math.max(a.getValue()[0], a.getValue()[2]))).limit(10)
				.forEach(e -> out.append(' ').append(e.getKey()).append(' ').append(e.getValue()[1]).append('/').append(e.getValue()[0])
					.append(" pred ").append(e.getValue()[3]).append('/').append(e.getValue()[2]));
			out.append(" | top differences:");
			diffs.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue(), a.getValue())).limit(14)
				.forEach(e -> {
					out.append(' ').append(e.getKey()).append('=').append(String.format(Locale.ROOT, "%.2f%%", 100.0 * e.getValue() / d));
					int[] yr = diffY.get(e.getKey());
					if (yr != null) {
						out.append("(y").append(yr[0]).append("..").append(yr[1]).append(')');
					}
				});
			for (String smp : samples) {
				out.append(" | L").append(lvl).append(" sample ").append(smp);
			}
			out.append(" | missing (real surface, predicted air):");
			missingByBlock.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue(), a.getValue())).limit(10)
				.forEach(e -> out.append(' ').append(e.getKey()).append('=').append(String.format(Locale.ROOT, "%.2f%%", 100.0 * e.getValue() / d)));
		}
		store.close();
		return out.toString();
	}

	/** harness: one differing voxel's blocks, real (loaded chunks) and raw (Big Globe's raw chunks), column by column */
	private static String sample(ServerLevel level, MaterialRegistry reg, int mr, int mp, int bx, int wy, int bz, int s) {
		StringBuilder sb = new StringBuilder(String.format(Locale.ROOT, "%d %d %d real %s pred %s:", bx, wy, bz, name(reg, mr), name(reg, mp)));
		for (int dz = 0; dz < s; dz++) {
			for (int dx = 0; dx < s; dx++) {
				int x = bx + dx, z = bz + dz;
				var ch = level.getServer().submit(() -> level.getChunk(x >> 4, z >> 4)).join();
				sb.append(" [").append(dx).append(',').append(dz).append(" real");
				for (int y = wy + s - 1; y >= wy; y--) {
					sb.append(' ').append(ch == null ? "?" : shortName(ch.getBlockState(new net.minecraft.core.BlockPos(x, y, z))));
				}
				sb.append(" raw");
				for (int y = wy + s - 1; y >= wy; y--) {
					var b = dev.extremehorizons.compat.bigglobe.BigGlobeCompat.rawBlock(level, x, y, z);
					sb.append(' ').append(b == null ? "?" : shortName(b));
				}
				sb.append(']');
			}
		}
		return sb.toString();
	}

	private static String shortName(net.minecraft.world.level.block.state.BlockState b) {
		return net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(b.getBlock()).getPath();
	}

	/** a block the decoration places (not the terrain's): trees, glowstone, shroomlights, spires, magma, anything glowing */
	private static boolean deco(MaterialRegistry reg, int mat) {
		if (mat == 0) {
			return false;
		}
		net.minecraft.world.level.block.state.BlockState st = reg.stateOf(mat);
		if (st.is(net.minecraft.tags.BlockTags.LOGS) || st.is(net.minecraft.tags.BlockTags.LEAVES) || st.is(net.minecraft.tags.BlockTags.WART_BLOCKS)
			|| st.is(net.minecraft.world.level.block.Blocks.OBSIDIAN) || st.is(net.minecraft.world.level.block.Blocks.MAGMA_BLOCK)) {
			return true;
		}
		String n = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
		return n.contains("magma") || st.getLightEmission() > 0 && st.getFluidState().isEmpty();
	}

	private static boolean solid(byte[] cls, int mat) {
		if (mat == 0) {
			return false;
		}
		byte k = mat < cls.length ? cls[mat] : MaterialRegistry.CLASS_OPAQUE;
		return k != MaterialRegistry.CLASS_AIR && k != MaterialRegistry.CLASS_PLANT;
	}

	private static boolean airNext(int[] data, byte[] cls, int i, int y, int j) {
		return !solid(cls, Voxel.material(data[NodeVolume.index(i - 1, y, j)])) || !solid(cls, Voxel.material(data[NodeVolume.index(i + 1, y, j)]))
			|| !solid(cls, Voxel.material(data[NodeVolume.index(i, y - 1, j)])) || !solid(cls, Voxel.material(data[NodeVolume.index(i, y + 1, j)]))
			|| !solid(cls, Voxel.material(data[NodeVolume.index(i, y, j - 1)])) || !solid(cls, Voxel.material(data[NodeVolume.index(i, y, j + 1)]));
	}

	private static String name(MaterialRegistry reg, int mat) {
		if (mat <= 0) {
			return "air";
		}
		try {
			return net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(reg.stateOf(mat).getBlock()).getPath();
		} catch (RuntimeException e) {
			return "#" + mat;
		}
	}

	private boolean covered(int bx, int bz, int s) {
		if (bx < x0 || bz < z0 || bx + s > x1 || bz + s > z1) {
			return false;
		}
		for (int cz = bz >> 4; cz <= (bz + s - 1) >> 4; cz++) {
			for (int cx = bx >> 4; cx <= (bx + s - 1) >> 4; cx++) {
				if (!store.has(cx, cz)) {
					return false;
				}
			}
		}
		return true;
	}

	/** padded y of the highest non-air voxel of column (i, j), -1 if none */
	private static int top(int[] data, int i, int j, int h, byte[] cls) {
		for (int y = h - 1; y >= 0; y--) {
			int mat = Voxel.material(data[NodeVolume.index(i, y, j)]);
			byte k = mat == 0 ? MaterialRegistry.CLASS_AIR : mat < cls.length ? cls[mat] : MaterialRegistry.CLASS_OPAQUE;
			if (k != MaterialRegistry.CLASS_AIR && k != MaterialRegistry.CLASS_PLANT) {
				return y;
			}
		}
		return -1;
	}

	/** 0 ground, 1 leaves, 2 water */
	private static int kind(MaterialRegistry reg, byte[] cls, int mat) {
		if (mat > 0 && mat < cls.length && cls[mat] == MaterialRegistry.CLASS_WATER) {
			return 2;
		}
		return mat > 0 && (reg.flagsOf(mat) & MaterialRegistry.FLAG_LEAVES) != 0 ? 1 : 0;
	}

	private static int colour(MaterialRegistry reg, int mat) {
		if (mat <= 0) {
			return -1;
		}
		try {
			return reg.stateOf(mat).getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col;
		} catch (RuntimeException e) {
			return -2;
		}
	}
}
