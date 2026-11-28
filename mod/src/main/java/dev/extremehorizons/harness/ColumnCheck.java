package dev.extremehorizons.harness;

import dev.extremehorizons.gen.NoiseColumns;
import dev.extremehorizons.mixin.access.NoiseGeneratorInvoker;
import java.util.Locale;
import java.util.Random;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;

/**
 * harness colcheck: the game's own biome and noise steps for scattered chunks, once with {@link NoiseColumns} off and
 * once with it on, on chunks of its own (nothing of the world is touched). Every block, every biome, the preliminary
 * surface level in and around the chunk and the aquifer's answer at scattered points must be the same.
 */
final class ColumnCheck {
	private ColumnCheck() {
	}

	/** no structures near: the terrain alone */
	private static final class NoBeard implements DensityFunctions.BeardifierOrMarker {
		@Override
		public double compute(FunctionContext c) {
			return 0.0;
		}

		@Override
		public void fillArray(double[] out, ContextProvider p) {
			java.util.Arrays.fill(out, 0.0);
		}

		@Override
		public double minValue() {
			return 0.0;
		}

		@Override
		public double maxValue() {
			return 0.0;
		}

		@Override
		public KeyDispatchDataCodec<? extends DensityFunction> codec() {
			return DensityFunctions.BeardifierOrMarker.super.codec();
		}
	}

	private static final class Out {
		BlockState[] blocks;
		Object[] biomes;
		int[] surface;
		BlockState[] fluid;
		long biomeNanos, fillNanos, restNanos;
	}

	/** only: -1 = both halves and the comparison; 0 / 1 = that half alone, twice (for a profile) */
	static String run(ServerLevel sl, int pcx, int pcz, int chunks, int spread, int only) {
		if (!(sl.getChunkSource().getGenerator() instanceof NoiseBasedChunkGenerator noise)) {
			return "colcheck: not a noise generator";
		}
		RandomState rs = sl.getChunkSource().randomState();
		Random rnd = new Random(0xC01C4ECL);
		long[] biomeNs = new long[2], fillNs = new long[2], restNs = new long[2];
		long blockDiff = 0, biomeDiff = 0, surfaceDiff = 0, fluidDiff = 0, blocks = 0;
		int bad = 0, before = NoiseColumns.COLUMNS.get();
		StringBuilder first = new StringBuilder();
		Thread me = Thread.currentThread();
		try {
			for (int i = -3; i < chunks; i++) {
				int cx = pcx + rnd.nextInt(2 * spread + 1) - spread, cz = pcz + rnd.nextInt(2 * spread + 1) - spread;
				Out[] o = new Out[2];
				// the order alternates: neither half always runs on the caches the other warmed
				for (int k = 0; k < 2; k++) {
					int mode = (i & 1) == 0 ? k : 1 - k;
					NoiseColumns.offThread = (only >= 0 ? only : mode) == 0 ? me : null;
					o[mode] = generate(sl, noise, rs, cx, cz);
				}
				NoiseColumns.offThread = null;
				if (i < 0) {
					continue; // warm-up
				}
				for (int m = 0; m < 2; m++) {
					biomeNs[m] += o[m].biomeNanos;
					fillNs[m] += o[m].fillNanos;
					restNs[m] += o[m].restNanos;
				}
				long d = 0;
				for (int j = 0; j < o[0].blocks.length; j++) {
					d += o[0].blocks[j] != o[1].blocks[j] ? 1 : 0;
				}
				long db = 0, dsf = 0, dfl = 0;
				for (int j = 0; j < o[0].biomes.length; j++) {
					db += o[0].biomes[j] != o[1].biomes[j] ? 1 : 0;
				}
				for (int j = 0; j < o[0].surface.length; j++) {
					dsf += o[0].surface[j] != o[1].surface[j] ? 1 : 0;
				}
				for (int j = 0; j < o[0].fluid.length; j++) {
					dfl += o[0].fluid[j] != o[1].fluid[j] ? 1 : 0;
				}
				blocks += o[0].blocks.length;
				blockDiff += d;
				biomeDiff += db;
				surfaceDiff += dsf;
				fluidDiff += dfl;
				if (d + db + dsf + dfl > 0) {
					bad++;
					if (first.length() < 400) {
						first.append(String.format(Locale.ROOT, " [chunk %d %d: %d blocks, %d biomes, %d surface, %d fluid]", cx, cz, d, db, dsf, dfl));
					}
				}
			}
		} finally {
			NoiseColumns.offThread = null;
		}
		int made = NoiseColumns.COLUMNS.get() - before;
		return String.format(Locale.ROOT,
			"colcheck %s: %d chunks, %d blocks compared: %s (blocks %d, biomes %d, surface levels %d, aquifer %d differ; %d chunks)%s"
				+ " | off -> on per chunk: biomes %.2f -> %.2f ms, noise fill %.2f -> %.2f ms, surface+aquifer probes %.2f -> %.2f ms"
				+ " | column caches made %d | %s",
			sl.dimension().identifier(), chunks, blocks, blockDiff + biomeDiff + surfaceDiff + fluidDiff == 0 ? "ALL THE SAME" : "DIFFERENT", blockDiff, biomeDiff,
			surfaceDiff, fluidDiff, bad, first, biomeNs[0] / 1e6 / chunks, biomeNs[1] / 1e6 / chunks, fillNs[0] / 1e6 / chunks, fillNs[1] / 1e6 / chunks,
			restNs[0] / 1e6 / chunks, restNs[1] / 1e6 / chunks, made, NoiseColumns.lastReport);
	}

	/**
	 * harness exactcmp: whole exact tiles (every generation step, structures included) made three times by generators
	 * of their own - caches off, on, off again. Off against on must be the same; off against off shows whether the
	 * generation repeats itself at all
	 */
	static String exact(ServerLevel sl, int pcx, int pcz, int tiles, int spread) {
		int T = dev.extremehorizons.gen.exact.ExactGenerator.TILE;
		Random rnd = new Random(0xE4AC7L);
		long chunks = 0, diffOn = 0, diffOff = 0, colsOn = 0, colsOff = 0;
		long[] ns = new long[3];
		StringBuilder first = new StringBuilder();
		boolean wasOn = NoiseColumns.on, wasBiomes = dev.extremehorizons.gen.exact.LodGenRegion.cacheOutsideBiomes;
		try {
			for (int i = 0; i < tiles; i++) {
				int tx = Math.floorDiv(pcx, T) + rnd.nextInt(2 * spread + 1) - spread, tz = Math.floorDiv(pcz, T) + rnd.nextInt(2 * spread + 1) - spread;
				java.util.List<java.util.List<dev.extremehorizons.ingest.RealChunk>> out = new java.util.ArrayList<>();
				for (int k = 0; k < 3; k++) {
					boolean on = k == 1;
					NoiseColumns.on = on;
					dev.extremehorizons.gen.exact.LodGenRegion.cacheOutsideBiomes = on;
					var gen = new dev.extremehorizons.gen.exact.ExactGenerator(sl, null);
					long t0 = System.nanoTime();
					out.add(gen.generate(tx, tz, tx * T * 16 + 64, tz * T * 16 + 64));
					ns[k] += System.nanoTime() - t0;
				}
				chunks += out.get(0).size();
				long[] d = differing(out.get(0), out.get(1)), e = differing(out.get(0), out.get(2));
				diffOn += d[0];
				colsOn += d[1];
				diffOff += e[0];
				colsOff += e[1];
				if (d[0] > 0 && first.length() < 300) {
					first.append(String.format(Locale.ROOT, " [tile %d %d: %d chunks, %d columns]", tx, tz, d[0], d[1]));
				}
			}
		} finally {
			NoiseColumns.on = wasOn;
			dev.extremehorizons.gen.exact.LodGenRegion.cacheOutsideBiomes = wasBiomes;
		}
		return String.format(Locale.ROOT, "exactcmp %s: %d tiles, %d chunks | caches off vs on: %s (%d chunks, %d columns differ)%s"
			+ " | off vs off again: %d chunks, %d columns differ | per tile: off %.0f ms, on %.0f ms, off %.0f ms",
			sl.dimension().identifier(), tiles, chunks, diffOn == 0 ? "ALL THE SAME" : "DIFFERENT", diffOn, colsOn, first, diffOff, colsOff,
			ns[0] / 1e6 / tiles, ns[1] / 1e6 / tiles, ns[2] / 1e6 / tiles);
	}

	/**
	 * exactreal: whole exact tiles against the same chunks as the server really generates them: blocks that are rock in
	 * one and not in the other, over the whole height (what a stored chunk does not hold, below its cut, counts as the
	 * rock the overlay takes it for), and columns whose lowest rock differs by 3 blocks or more
	 */
	static String exactReal(ServerLevel sl, int pcx, int pcz, int tiles, int spread) {
		int T = dev.extremehorizons.gen.exact.ExactGenerator.TILE;
		Random rnd = new Random(0x5EA1L);
		var reg = dev.extremehorizons.data.MaterialRegistry.get();
		int minY = sl.getMinY(), height = sl.getHeight();
		long chunks = 0, whole = 0, realRock = 0, genOnly = 0, realOnly = 0, cols = 0, undersides = 0, tops = 0;
		var gen = new dev.extremehorizons.gen.exact.ExactGenerator(sl, dev.extremehorizons.gen.SeedContext.create(sl));
		boolean[] g = new boolean[height], r = new boolean[height];
		long ns = 0;
		for (int i = 0; i < tiles; i++) {
			int tx = Math.floorDiv(pcx, T) + rnd.nextInt(2 * spread + 1) - spread, tz = Math.floorDiv(pcz, T) + rnd.nextInt(2 * spread + 1) - spread;
			long t0 = System.nanoTime();
			var out = gen.generate(tx, tz, tx * T * 16 + 64, tz * T * 16 + 64);
			ns += System.nanoTime() - t0;
			for (var e : out) {
				var snap = sl.getServer().submit(() -> dev.extremehorizons.ingest.ChunkIngestor.capture(sl, sl.getChunk(e.cx, e.cz))).join();
				var real = dev.extremehorizons.ingest.ChunkIngestor.convert(snap);
				chunks++;
				whole += e.full ? 1 : 0;
				for (int c = 0; c < 256; c++) {
					int gl = rock(e, c, g, minY, reg), rl = rock(real, c, r, minY, reg);
					int gt = -1, rt = -1;
					for (int y = 0; y < height; y++) {
						if (r[y]) {
							realRock++;
							rt = y;
						}
						if (g[y]) {
							gt = y;
						}
						if (g[y] != r[y]) {
							if (g[y]) {
								genOnly++;
							} else {
								realOnly++;
							}
						}
					}
					if (gl >= 0 || rl >= 0) {
						cols++;
						if (gl < 0 || rl < 0 || Math.abs(gl - rl) >= 3) {
							undersides++;
						}
						if (Math.abs(gt - rt) >= 3) {
							tops++;
						}
					}
				}
			}
		}
		return String.format(Locale.ROOT, "exactreal %s%s: %d tiles, %d chunks (%d kept whole), %.0f ms a tile | rock really there: %d blocks | exact tiles have rock"
			+ " where there is none: %d (%.2f%%), miss rock: %d (%.2f%%) | columns with rock: %d, lowest rock 3+ blocks off in %d (%.2f%%), highest in %d (%.2f%%)",
			sl.dimension().identifier(), dev.extremehorizons.ingest.ChunkIngestor.debugPartialTiles ? " (stored as before R89)" : "", tiles, chunks, whole,
			ns / 1e6 / Math.max(1, tiles), realRock, genOnly, 100.0 * genOnly / Math.max(1, realRock), realOnly, 100.0 * realOnly / Math.max(1, realRock), cols,
			undersides, 100.0 * undersides / Math.max(1, cols), tops, 100.0 * tops / Math.max(1, cols));
	}

	/** which blocks of a stored column are rock (opaque), by y - minY; returns the lowest one's index or -1 */
	private static int rock(dev.extremehorizons.ingest.RealChunk c, int col, boolean[] out, int minY, dev.extremehorizons.data.MaterialRegistry reg) {
		java.util.Arrays.fill(out, false);
		int[] runs = c.columns[col];
		int n = runs.length / 2;
		for (int k = 0; k < n; k++) {
			int mat = runs[k * 2] & dev.extremehorizons.data.Voxel.MATERIAL_MASK;
			int top = runs[k * 2 + 1];
			int bottom = k + 1 < n ? runs[(k + 1) * 2 + 1] + 1 : c.full ? minY : c.cut[col] + 1;
			if (mat != 0 && reg.classOf(mat) == dev.extremehorizons.data.MaterialRegistry.CLASS_OPAQUE) {
				for (int y = Math.max(bottom, minY); y <= Math.min(top, minY + out.length - 1); y++) {
					out[y - minY] = true;
				}
			}
		}
		if (!c.full) {
			for (int y = minY; y <= Math.min(c.cut[col], minY + out.length - 1); y++) {
				out[y - minY] = true; // not held: the overlay takes it for stone
			}
		}
		for (int y = 0; y < out.length; y++) {
			if (out[y]) {
				return y;
			}
		}
		return -1;
	}

	/**
	 * seedreal: the seed sampler's columns (top and underside, the way level 0 asks) against the really generated chunks
	 * on a grid around (px, pz) - with the island search as before R89 and as now. The real column: its highest
	 * solid block and the bottom of the solid run under it (the server makes the chunks: on a copy of a save only)
	 */
	static String seedReal(ServerLevel sl, int px, int pz, int radius, int step) {
		var ctx = dev.extremehorizons.gen.SeedContext.create(sl);
		if (ctx == null) {
			return "seedreal: no seed generation here";
		}
		var s = ctx.sampler();
		s.setSampleSpacing(1);
		int minY = sl.getMinY(), maxY = sl.getMaxY() + 1;
		int n = 2 * (radius / step) + 1;
		long cols = 0, real = 0, extraOld = 0, extraNew = 0;
		long[] found = new long[2], topOff = new long[2], underOff = new long[2];
		long[] ns = new long[2];
		// the real sky light just under an island by how thick it is there (8-block steps): what LOD islands should get
		long[] lightN = new long[8], lightSum = new long[8], lightDark = new long[8];
		boolean was = dev.extremehorizons.gen.SeedContext.debugOldIslandSearch;
		try {
			for (int j = 0; j < n; j++) {
				final int z = pz - radius + j * step;
				int[] row = sl.getServer().submit(() -> {
					int[] out = new int[n * 3];
					var p = new net.minecraft.core.BlockPos.MutableBlockPos();
					for (int i = 0; i < n; i++) {
						int x = px - radius + i * step;
						var ch = sl.getChunk(x >> 4, z >> 4);
						int top = minY - 1, bottom = minY - 1;
						for (int y = maxY - 1; y >= minY; y--) {
							var st = ch.getBlockState(p.set(x, y, z));
							boolean solid = !st.isAir() && st.isSolidRender();
							if (top < minY) {
								if (solid) {
									top = y;
									bottom = y;
								}
							} else if (solid) {
								bottom = y;
							} else {
								break;
							}
						}
						out[i * 3] = top;
						out[i * 3 + 1] = bottom;
						out[i * 3 + 2] = top >= minY && bottom - 1 >= minY ? sl.getBrightness(net.minecraft.world.level.LightLayer.SKY, p.set(x, bottom - 1, z)) : -1;
					}
					return out;
				}).join();
				for (int i = 0; i < n; i++) {
					int x = px - radius + i * step;
					int rt = row[i * 3], rb = row[i * 3 + 1];
					if (row[i * 3 + 2] >= 0) {
						int bkt = Math.min(7, (rt - rb + 1) / 8);
						lightN[bkt]++;
						lightSum[bkt] += row[i * 3 + 2];
						lightDark[bkt] += row[i * 3 + 2] == 0 ? 1 : 0;
					}
					cols++;
					real += rt >= minY ? 1 : 0;
					for (int k = 0; k < 2; k++) {
						dev.extremehorizons.gen.SeedContext.debugOldIslandSearch = k == 0;
						long t0 = System.nanoTime();
						int h = s.surface(x, z, 1);
						int b = h >= minY && ctx.floatingIslands ? s.bottom(x, z, h, 1) : minY;
						ns[k] += System.nanoTime() - t0;
						if (h >= minY && rt < minY) {
							if (k == 0) {
								extraOld++;
							} else {
								extraNew++;
							}
						} else if (h >= minY) {
							found[k]++;
							topOff[k] += Math.abs(h - rt) >= 3 ? 1 : 0;
							underOff[k] += Math.abs(b - rb) >= 3 ? 1 : 0;
						}
					}
				}
			}
		} finally {
			dev.extremehorizons.gen.SeedContext.debugOldIslandSearch = was;
		}
		StringBuilder lights = new StringBuilder(" | real sky light under the rock by its thickness:");
		for (int b = 0; b < 8; b++) {
			if (lightN[b] > 0) {
				lights.append(String.format(Locale.ROOT, " %d-%d: %.1f (%d%% dark, n %d)", b * 8, b * 8 + 7, (double) lightSum[b] / lightN[b], 100 * lightDark[b] / lightN[b],
					lightN[b]));
			}
		}
		return String.format(Locale.ROOT, "seedreal %s around %d %d: %d columns, rock in %d of the real ones | the seed sampler finds: before %d (%.1f%%), now %d (%.1f%%)"
			+ " | rock where the real chunk has none: before %d, now %d | of those found, top 3+ blocks off: before %d, now %d; underside 3+ off: before %d, now %d"
			+ " | per column: before %.1f us, now %.1f us",
			sl.dimension().identifier(), px, pz, cols, real, found[0], 100.0 * found[0] / Math.max(1, real), found[1], 100.0 * found[1] / Math.max(1, real), extraOld,
			extraNew, topOff[0], topOff[1], underOff[0], underOff[1], ns[0] / 1e3 / Math.max(1, cols), ns[1] / 1e3 / Math.max(1, cols)) + lights;
	}

	/**
	 * shadecheck: the sky light of the air under the islands as the seed LODs get it at level 0 - by the rock's thickness
	 * (R89) and by the distance to the island's edge (R95) - against the light the real chunks have there, over
	 * (2 * nodes + 1)^2 nodes around (px, pz): how far off it is, and how much it jumps between neighbouring columns
	 */
	static String shadeCheck(ServerLevel sl, int px, int pz, int nodes) {
		var ctx = dev.extremehorizons.gen.SeedContext.create(sl);
		if (ctx == null || !ctx.floatingIslands) {
			return "shadecheck: no floating islands here";
		}
		final int minY = sl.getMinY(), maxY = sl.getMaxY() + 1, P = dev.extremehorizons.data.NodeVolume.P, plane = dev.extremehorizons.data.NodeVolume.PLANE;
		final int N = P - 2;
		var mats = dev.extremehorizons.data.MaterialRegistry.get();
		var vol = new dev.extremehorizons.data.NodeVolume();
		var sc = dev.extremehorizons.gen.SeedNodeGenerator.scratch();
		long[] n = new long[2], abs = new long[2], in1 = new long[2], in3 = new long[2], pairs = new long[2], jump = new long[2], jump3 = new long[2];
		long realPairs = 0, realJump = 0, realJump3 = 0, count = 0;
		long[] ns = new long[2];
		long samples0 = sc.shadeSamples, shade0 = sc.shadeNanos;
		boolean was = dev.extremehorizons.gen.SeedNodeGenerator.debugOldIslandLight;
		try {
			for (int nz = (pz >> 5) - nodes; nz <= (pz >> 5) + nodes; nz++) {
				for (int nx = (px >> 5) - nodes; nx <= (px >> 5) + nodes; nx++) {
					final int x0 = nx * N, z0 = nz * N;
					int[] real = sl.getServer().submit(() -> {
						int[] out = new int[N * N];
						var p = new net.minecraft.core.BlockPos.MutableBlockPos();
						for (int j = 0; j < N; j++) {
							for (int i = 0; i < N; i++) {
								int x = x0 + i, z = z0 + j;
								var ch = sl.getChunk(x >> 4, z >> 4);
								int y = maxY - 1;
								while (y >= minY && !solid(ch.getBlockState(p.set(x, y, z)))) {
									y--;
								}
								boolean rock = y >= minY;
								while (y >= minY && solid(ch.getBlockState(p.set(x, y, z)))) {
									y--;
								}
								out[j * N + i] = !rock || y < minY ? -1 : sl.getBrightness(net.minecraft.world.level.LightLayer.SKY, p.set(x, y, z));
							}
						}
						return out;
					}).join();
					count++;
					for (int j = 0; j < N; j++) {
						for (int i = 0; i + 1 < N; i++) {
							int a = real[j * N + i], b = real[j * N + i + 1];
							if (a >= 0 && b >= 0) {
								realPairs++;
								realJump += Math.abs(a - b);
								realJump3 += Math.abs(a - b) >= 3 ? 1 : 0;
							}
						}
					}
					for (int k = 0; k < 2; k++) {
						dev.extremehorizons.gen.SeedNodeGenerator.debugOldIslandLight = k == 0;
						long t0 = System.nanoTime();
						dev.extremehorizons.gen.SeedNodeGenerator.generate(ctx, 0, nx, nz, vol);
						ns[k] += System.nanoTime() - t0;
						int[] lod = new int[N * N];
						for (int j = 0; j < N; j++) {
							for (int i = 0; i < N; i++) {
								int c = (j + 1) * P + i + 1, py = vol.heightVoxels - 1;
								while (py >= 0 && mats.classOf(dev.extremehorizons.data.Voxel.material(vol.data[c + py * plane])) != dev.extremehorizons.data.MaterialRegistry.CLASS_OPAQUE) {
									py--;
								}
								boolean rock = py >= 0;
								while (py >= 0 && mats.classOf(dev.extremehorizons.data.Voxel.material(vol.data[c + py * plane])) == dev.extremehorizons.data.MaterialRegistry.CLASS_OPAQUE) {
									py--;
								}
								lod[j * N + i] = !rock || py < 0 ? -1 : dev.extremehorizons.data.Voxel.sky(vol.data[c + py * plane]);
							}
						}
						for (int j = 0; j < N; j++) {
							for (int i = 0; i < N; i++) {
								int a = lod[j * N + i], r = real[j * N + i];
								if (a >= 0 && r >= 0) {
									n[k]++;
									abs[k] += Math.abs(a - r);
									in1[k] += Math.abs(a - r) <= 1 ? 1 : 0;
									in3[k] += Math.abs(a - r) <= 3 ? 1 : 0;
								}
								if (i + 1 < N && a >= 0 && lod[j * N + i + 1] >= 0) {
									pairs[k]++;
									jump[k] += Math.abs(a - lod[j * N + i + 1]);
									jump3[k] += Math.abs(a - lod[j * N + i + 1]) >= 3 ? 1 : 0;
								}
							}
						}
					}
				}
			}
			// what the edge lookup costs at each level (the node at the player)
			StringBuilder cost = new StringBuilder();
			for (int l = 0; l <= 5; l++) {
				int shift = dev.extremehorizons.data.Levels.sectionBlockShift(l);
				long[] t = new long[2];
				long smp = 0;
				for (int k = 0; k < 2; k++) {
					dev.extremehorizons.gen.SeedNodeGenerator.debugOldIslandLight = k == 0;
					for (int rep = 0; rep < 3; rep++) {
						long s0 = sc.shadeSamples, t0 = System.nanoTime();
						dev.extremehorizons.gen.SeedNodeGenerator.generate(ctx, l, px >> shift, pz >> shift, vol);
						long dt = System.nanoTime() - t0;
						t[k] = rep == 0 ? dt : Math.min(t[k], dt);
						smp = sc.shadeSamples - s0;
					}
				}
				cost.append(String.format(Locale.ROOT, " L%d %.1f -> %.1f ms (%d edge lookups)", l, t[0] / 1e6, t[1] / 1e6, smp));
			}
			return String.format(Locale.ROOT,
				"shadecheck %s around %d %d: %d nodes | columns with air under rock in both: %d | off from the real light: by thickness %.2f levels (%.1f%% within 1, %.1f%% within 3), by edge distance %.2f (%.1f%% within 1, %.1f%% within 3)"
					+ " | step to the next column: real %.2f (%.1f%% of 3+), by thickness %.2f (%.1f%% of 3+), by edge distance %.2f (%.1f%% of 3+)"
					+ " | level 0 node: %.1f -> %.1f ms, the shade %.2f ms and %d edge lookups a node | node at the player:%s",
				sl.dimension().identifier(), px, pz, count, n[1], (double) abs[0] / Math.max(1, n[0]), 100.0 * in1[0] / Math.max(1, n[0]), 100.0 * in3[0] / Math.max(1, n[0]),
				(double) abs[1] / Math.max(1, n[1]), 100.0 * in1[1] / Math.max(1, n[1]), 100.0 * in3[1] / Math.max(1, n[1]), (double) realJump / Math.max(1, realPairs),
				100.0 * realJump3 / Math.max(1, realPairs), (double) jump[0] / Math.max(1, pairs[0]), 100.0 * jump3[0] / Math.max(1, pairs[0]),
				(double) jump[1] / Math.max(1, pairs[1]), 100.0 * jump3[1] / Math.max(1, pairs[1]), ns[0] / 1e6 / Math.max(1, count), ns[1] / 1e6 / Math.max(1, count),
				(sc.shadeNanos - shade0) / 1e6 / Math.max(1, count), (sc.shadeSamples - samples0) / Math.max(1, count), cost);
		} finally {
			dev.extremehorizons.gen.SeedNodeGenerator.debugOldIslandLight = was;
		}
	}

	private static boolean tree(BlockState st) {
		return st.is(net.minecraft.tags.BlockTags.LOGS) || st.is(net.minecraft.tags.BlockTags.LEAVES) || st.is(net.minecraft.world.level.block.Blocks.SNOW);
	}

	private static boolean solid(BlockState st) {
		return !st.isAir() && st.isSolidRender();
	}

	/**
	 * beardcheck: the nearest structure whose set's name contains {@code text} as the level 0 LOD predicts it - its
	 * blocks AND the ground under and around its pieces - against the world's own chunks, block by block over the
	 * footprint of every piece the world shapes its ground to (one column around it, from 8 under its ground level to
	 * its top). Once with the ground raised to each column's lowest block (before R94: the shells of grass under the
	 * eaves) and once as it is now.
	 */
	/** the nearest structure of a set whose name contains text, itself named with {@code filter} (null: any); (set, chunk x, chunk z, model) or null */
	static Object[] findNamed(dev.extremehorizons.gen.structure.StructureLayer layer, String text, String filter, int ccx, int ccz, int minChunks, int maxChunks) {
		int min = minChunks;
		for (int tries = 0; tries < 24; tries++) {
			Object[] f = layer.find(text, ccx, ccz, min, maxChunks, 0);
			if (f == null || filter == null || ((dev.extremehorizons.gen.structure.StructureModel) f[3]).name.contains(filter)) {
				return f;
			}
			long dx = (Integer) f[1] - ccx, dz = (Integer) f[2] - ccz;
			min = (int) Math.sqrt(dx * dx + dz * dz) + 1;
		}
		return null;
	}

	static String beardCheck(dev.extremehorizons.world.LodManager m, ServerLevel sl, String text, String filter, int ccx, int ccz, int minChunks, int maxChunks) {
		var layer = m.structureLayer();
		if (layer == null) {
			return "beardcheck: no structure layer";
		}
		var mats = dev.extremehorizons.data.MaterialRegistry.get();
		final int P = dev.extremehorizons.data.NodeVolume.P, plane = dev.extremehorizons.data.NodeVolume.PLANE;
		StringBuilder sb = new StringBuilder();
		boolean was = dev.extremehorizons.gen.structure.StructureModel.FILL_TO_LOWEST;
		int wasCut = dev.extremehorizons.gen.structure.StructureLayer.padCut;
		float wasSlope = dev.extremehorizons.gen.structure.StructureLayer.padSlope;
		// the boxes left alone (-1), or the ground in them levelled where it lies up to that many blocks over the piece;
		// the ground around them eased towards them with that slope (0: not at all)
		int[] cuts = {-1, -1, 6, 6, 6, 6, 6, 6};
		float[] slopes = {0f, 0f, 0f, 0.33f, 0.5f, 1f, -8f, -12f};
		try {
			for (int k = 0; k < cuts.length; k++) {
				dev.extremehorizons.gen.structure.StructureModel.FILL_TO_LOWEST = k == 0;
				dev.extremehorizons.gen.structure.StructureLayer.padCut = cuts[k];
				dev.extremehorizons.gen.structure.StructureLayer.padSlope = slopes[k];
				layer.forgetModels();
				Object[] f = findNamed(layer, text, filter, ccx, ccz, minChunks, maxChunks);
				if (f == null) {
					return "beardcheck " + text + ": none found";
				}
				var model = (dev.extremehorizons.gen.structure.StructureModel) f[3];
				int[] pads = model.pads;
				// the columns to compare, per level 0 node: x, z, y from, y to, ground level
				java.util.Map<Long, java.util.List<int[]>> byNode = new java.util.HashMap<>();
				it.unimi.dsi.fastutil.longs.LongOpenHashSet seen = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
				for (int q = 0; q + 5 < pads.length; q += 6) {
					int g = pads[q + 4], top = Math.min(pads[q + 5], g + 14);
					for (int z = pads[q + 1] - 1; z <= pads[q + 3] + 1; z++) {
						for (int x = pads[q] - 1; x <= pads[q + 2] + 1; x++) {
							if (seen.add((long) x << 32 ^ (z & 0xFFFFFFFFL))) {
								byNode.computeIfAbsent((long) (x >> 5) << 32 ^ ((z >> 5) & 0xFFFFFFFFL), kk -> new java.util.ArrayList<>()).add(new int[] {x, z, g - 8, top, g});
							}
						}
					}
				}
				// and the columns around the boxes, up to 6 blocks out (not inside any): x, z, y from, y to, ground level, distance
				final int ringCols0 = seen.size();
				it.unimi.dsi.fastutil.longs.LongOpenHashSet boxed = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
				for (int q = 0; q + 5 < pads.length; q += 6) {
					for (int z = pads[q + 1]; z <= pads[q + 3]; z++) {
						for (int x = pads[q]; x <= pads[q + 2]; x++) {
							boxed.add((long) x << 32 ^ (z & 0xFFFFFFFFL));
						}
					}
				}
				java.util.Map<Long, int[]> ring = new java.util.HashMap<>();
				for (int q = 0; q + 5 < pads.length; q += 6) {
					int g = pads[q + 4];
					for (int z = pads[q + 1] - 6; z <= pads[q + 3] + 6; z++) {
						for (int x = pads[q] - 6; x <= pads[q + 2] + 6; x++) {
							long key = (long) x << 32 ^ (z & 0xFFFFFFFFL);
							if (boxed.contains(key)) {
								continue;
							}
							int dx = x < pads[q] ? pads[q] - x : x > pads[q + 2] ? x - pads[q + 2] : 0, dz = z < pads[q + 1] ? pads[q + 1] - z : z > pads[q + 3] ? z - pads[q + 3] : 0;
							int r = (int) Math.ceil(Math.sqrt(dx * dx + dz * dz));
							if (r < 1 || r > 6) {
								continue;
							}
							int[] have = ring.get(key);
							if (have == null || r < have[5]) {
								ring.put(key, new int[] {x, z, g - 14, g + 14, g, r});
							}
						}
					}
				}
				for (int[] c : ring.values()) {
					byNode.computeIfAbsent((long) (c[0] >> 5) << 32 ^ ((c[1] >> 5) & 0xFFFFFFFFL), kk -> new java.util.ArrayList<>()).add(c);
				}
				var vol = new dev.extremehorizons.data.NodeVolume();
				java.util.List<int[]> cols = new java.util.ArrayList<>();
				java.util.List<int[]> lodMats = new java.util.ArrayList<>();
				for (var e : byNode.entrySet()) {
					int nx = (int) (e.getKey() >> 32), nz = (int) (long) e.getKey();
					vol.shown = true;
					if (!m.predict(0, nx, nz, vol)) {
						return "beardcheck: no prediction";
					}
					int nvy = vol.worldVoxelBottom();
					for (int[] c : e.getValue()) {
						int ci = (c[1] - (nz << 5) + 1) * P + (c[0] - (nx << 5) + 1);
						int[] col = new int[c[3] - c[2] + 1];
						for (int y = c[2]; y <= c[3]; y++) {
							int py = y - nvy;
							int v = py < 0 || py >= vol.heightVoxels ? 0 : dev.extremehorizons.data.Voxel.material(vol.data[ci + py * plane]);
							col[y - c[2]] = mats.classOf(v) == dev.extremehorizons.data.MaterialRegistry.CLASS_OPAQUE ? v : 0;
						}
						cols.add(c);
						lodMats.add(col);
					}
				}
				// 0 both solid, 1 LOD only above the ground level, 2 LOD only under it, 3 world only above, 4 world only under, 5 both open
				long[] n = new long[6];
				// per distance 1..6 around the boxes: columns, the world's top over the piece's ground level (sum of |.|), the
				// LOD's, and how far the two are apart
				long[] ringN = new long[7], ringWorld = new long[7], ringLod = new long[7], ringOff = new long[7];
				java.util.Map<String, Integer> lodOnly = new java.util.HashMap<>(), realOnly = new java.util.HashMap<>();
				sl.getServer().submit(() -> {
					var p = new net.minecraft.core.BlockPos.MutableBlockPos();
					for (int q = 0; q < cols.size(); q++) {
						int[] c = cols.get(q), col = lodMats.get(q);
						var ch = sl.getChunk(c[0] >> 4, c[1] >> 4);
						if (c.length > 5) {
							// around a box: the highest ground in the window, in the world and in the LOD (tree trunks and leaves aside)
							int wt = Integer.MIN_VALUE, lt = Integer.MIN_VALUE;
							for (int y = c[3]; y >= c[2] && (wt == Integer.MIN_VALUE || lt == Integer.MIN_VALUE); y--) {
								var st = ch.getBlockState(p.set(c[0], y, c[1]));
								if (wt == Integer.MIN_VALUE && mats.classOf(mats.idOf(st)) == dev.extremehorizons.data.MaterialRegistry.CLASS_OPAQUE && !tree(st)) {
									wt = y;
								}
								if (lt == Integer.MIN_VALUE && col[y - c[2]] != 0 && !tree(mats.stateOf(col[y - c[2]]))) {
									lt = y;
								}
							}
							if (wt != Integer.MIN_VALUE && lt != Integer.MIN_VALUE) {
								ringN[c[5]]++;
								ringWorld[c[5]] += Math.abs(wt - (c[4] - 1));
								ringLod[c[5]] += Math.abs(lt - (c[4] - 1));
								ringOff[c[5]] += Math.abs(wt - lt);
							}
							continue;
						}
						for (int y = c[2]; y <= c[3]; y++) {
							var st = ch.getBlockState(p.set(c[0], y, c[1]));
							boolean real = mats.classOf(mats.idOf(st)) == dev.extremehorizons.data.MaterialRegistry.CLASS_OPAQUE;
							int lod = col[y - c[2]];
							boolean above = y >= c[4];
							if (real && lod != 0) {
								n[0]++;
							} else if (lod != 0) {
								n[above ? 1 : 2]++;
								if (above) {
									lodOnly.merge(mats.stateOf(lod).getBlock().getDescriptionId().replace("block.minecraft.", ""), 1, Integer::sum);
								}
							} else if (real) {
								n[above ? 3 : 4]++;
								if (above) {
									realOnly.merge(st.getBlock().getDescriptionId().replace("block.minecraft.", ""), 1, Integer::sum);
								}
							} else {
								n[5]++;
							}
						}
					}
				}).join();
				StringBuilder a = new StringBuilder(), b = new StringBuilder();
				lodOnly.entrySet().stream().sorted((x, y) -> y.getValue() - x.getValue()).limit(6).forEach(en -> a.append(' ').append(en.getKey()).append('=').append(en.getValue()));
				realOnly.entrySet().stream().sorted((x, y) -> y.getValue() - x.getValue()).limit(6).forEach(en -> b.append(' ').append(en.getKey()).append('=').append(en.getValue()));
				StringBuilder rg = new StringBuilder();
				long offAll = 0, nAll = 0;
				for (int r = 1; r <= 6; r++) {
					rg.append(String.format(Locale.ROOT, " %d: %.2f / %.2f / %.2f", r, (double) ringWorld[r] / Math.max(1, ringN[r]), (double) ringLod[r] / Math.max(1, ringN[r]),
						(double) ringOff[r] / Math.max(1, ringN[r])));
					offAll += ringOff[r];
					nAll += ringN[r];
				}
				sb.append(String.format(Locale.ROOT,
					"%n  %s: %s at %d %d (%d pieces shape the ground, %d columns): solid in both %d | LOD only: %d above the ground level (%s ), %d under it | world only: %d above (%s ), %d under | open in both %d"
						+ "%n      around the boxes, by distance: world's ground off the piece's level / the LOD's / the two apart:%s | all %d columns: %.3f apart",
					k == 0 ? "before (raised to the lowest block)" : k == 1 ? "raised to the ground level" : "and levelled in the boxes, slope around them " + slopes[k], model.name,
					(model.minX + model.maxX) / 2, (model.minZ + model.maxZ) / 2, pads.length / 6, ringCols0, n[0], n[1], a, n[2], n[3], b, n[4], n[5], rg, nAll,
					(double) offAll / Math.max(1, nAll)));
			}
		} finally {
			dev.extremehorizons.gen.structure.StructureModel.FILL_TO_LOWEST = was;
			dev.extremehorizons.gen.structure.StructureLayer.padCut = wasCut;
			dev.extremehorizons.gen.structure.StructureLayer.padSlope = wasSlope;
			layer.forgetModels();
		}
		return "beardcheck " + text + ":" + sb;
	}

	/** {chunks, columns} that are not the same in two results of one tile */
	private static long[] differing(java.util.List<dev.extremehorizons.ingest.RealChunk> a, java.util.List<dev.extremehorizons.ingest.RealChunk> b) {
		java.util.HashMap<Long, dev.extremehorizons.ingest.RealChunk> byPos = new java.util.HashMap<>();
		for (var c : b) {
			byPos.put(ChunkPos.pack(c.cx, c.cz), c);
		}
		long chunks = Math.abs(a.size() - b.size()), cols = 0;
		for (var c : a) {
			var o = byPos.get(ChunkPos.pack(c.cx, c.cz));
			if (o == null) {
				chunks++;
				continue;
			}
			int n = 0;
			for (int i = 0; i < 256; i++) {
				n += java.util.Arrays.equals(c.columns[i], o.columns[i]) && c.cut[i] == o.cut[i] ? 0 : 1;
			}
			if (n > 0 || c.full != o.full) {
				chunks++;
				cols += n;
			}
		}
		return new long[] {chunks, cols};
	}

	private static Out generate(ServerLevel sl, NoiseBasedChunkGenerator noise, RandomState rs, int cx, int cz) {
		NoiseGeneratorSettings settings = noise.generatorSettings().value();
		ProtoChunk c = new ProtoChunk(new ChunkPos(cx, cz), UpgradeData.EMPTY, sl, sl.palettedContainerFactory(), null);
		NoiseSettings ns = settings.noiseSettings().clampToHeightAccessor(c.getHeightAccessorForGeneration());
		NoiseGeneratorInvoker inv = (NoiseGeneratorInvoker) (Object) noise;
		long t0 = System.nanoTime();
		NoiseChunk nc = new NoiseChunk(16 / ns.getCellWidth(), rs, c.getPos().getMinBlockX(), c.getPos().getMinBlockZ(), ns, new NoBeard(), settings,
			inv.eh$fluidPicker().get(), Blender.empty());
		c.getOrCreateNoiseChunk(x -> nc);
		long t1 = System.nanoTime();
		inv.eh$doCreateBiomes(Blender.empty(), rs, null, c);
		long t2 = System.nanoTime();
		int cellMinY = Mth.floorDiv(ns.minY(), ns.getCellHeight());
		int cellCountY = Mth.floorDiv(ns.height(), ns.getCellHeight());
		inv.eh$doFill(Blender.empty(), null, rs, c, cellMinY, cellCountY);
		long t3 = System.nanoTime();
		Out o = new Out();
		int minY = sl.getMinY(), h = sl.getHeight(), x0 = cx << 4, z0 = cz << 4;
		// what the surface rules and the carvers ask the noise chunk afterwards
		o.surface = new int[12 * 12];
		for (int j = 0; j < 12; j++) {
			for (int i = 0; i < 12; i++) {
				o.surface[j * 12 + i] = nc.preliminarySurfaceLevel(x0 - 16 + i * 4, z0 - 16 + j * 4);
			}
		}
		Random rnd = new Random(cx * 341873128712L + cz * 132897987541L);
		o.fluid = new BlockState[96];
		for (int i = 0; i < o.fluid.length; i++) {
			int x = x0 + rnd.nextInt(16), z = z0 + rnd.nextInt(16), y = minY + rnd.nextInt(h);
			o.fluid[i] = nc.aquifer().computeSubstance(new DensityFunction.SinglePointContext(x, y, z), rnd.nextInt(3) == 0 ? 0.0 : rnd.nextDouble() - 0.5);
		}
		long t4 = System.nanoTime();
		o.blocks = new BlockState[256 * h];
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		for (int col = 0; col < 256; col++) {
			for (int y = 0; y < h; y++) {
				o.blocks[col * h + y] = c.getBlockState(pos.set(x0 + (col & 15), minY + y, z0 + (col >> 4)));
			}
		}
		int qh = h >> 2;
		o.biomes = new Object[16 * qh];
		for (int col = 0; col < 16; col++) {
			for (int y = 0; y < qh; y++) {
				// (the chunk itself refuses before its status says "biomes")
				o.biomes[col * qh + y] = c.getSection(y >> 2).getNoiseBiome(col & 3, y & 3, col >> 2).value();
			}
		}
		o.biomeNanos = t2 - t1;
		o.fillNanos = (t1 - t0) + (t3 - t2);
		o.restNanos = t4 - t3;
		return o;
	}
}
