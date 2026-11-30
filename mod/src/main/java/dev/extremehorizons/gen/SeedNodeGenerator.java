package dev.extremehorizons.gen;

import dev.extremehorizons.core.EhConfig;
import dev.extremehorizons.data.BiomeRegistry;
import dev.extremehorizons.data.Levels;
import dev.extremehorizons.data.MaterialRegistry;
import dev.extremehorizons.data.NodeVolume;
import dev.extremehorizons.data.Voxel;
import java.util.Arrays;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;

/**
 * Builds one node straight from the seed: one column sample per voxel column at the level's spacing (34 x 34 with
 * the border), each column = surface search + biome + palette + trees, then voxelised with nearest rounding so
 * coarse levels neither float nor sink on average.
 */
public final class SeedNodeGenerator {
	private static final int P = NodeVolume.P;
	/** vanilla draws a still water surface 1/9 block below the top of its block */
	public static final float WATER_DROP = 1f / 9f;

	/** per-thread scratch */
	public static final class Scratch {
		final int[] height = new int[P * P];
		final int[] biome = new int[P * P];
		final SurfacePalette[] palette = new SurfacePalette[P * P];
		final Holder<?>[] biomeHolder = new Holder<?>[P * P];
		final int[] topVoxel = new int[P * P];
		/** floating islands: world y of the island's underside per sample column */
		final int[] bottom = new int[P * P];
		/** floating rock over ground (Terralith's mirage isles, skylands): the ground's top under it, else MIN_VALUE */
		final int[] ground = new int[P * P];
		/** R149 overhangs: columns from the cliff's edge (-1 not looked at, MAX_VALUE tried), the hollow's middle, a queue */
		final int[] ohDepth = new int[P * P];
		final int[] ohMid = new int[P * P];
		final int[] ohQueue = new int[P * P];
		/** R149: heights one column past the grid on each side (i = -1, i = P, j = -1, j = P) */
		final int[] ohMargin = new int[4 * P];
		/** R149: the sky light of the air under an overhang (15 under floating rock) */
		final int[] hollowSky = new int[P * P];
		public long overhangProbes, overhangColumns;
		/** floating islands: the sky light (0..15) of the air under each rock column (islandShade) */
		final int[] shade = new int[P * P];
		/** islandShade: light * 2 per column of the node and the margin around it; margin cells looked up (0 no, 1 open, 2 rock) */
		int[] shadeField = new int[0];
		byte[] shadeCells = new byte[0];
		public long shadeSamples, shadeNanos;
		final Vegetation.Hit hit = new Vegetation.Hit();
		final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		public long columns;
		public long nanosSurface, nanosFill;

		/** the last generated node: the world voxel row of each padded column's terrain top */
		public int[] topVoxel() {
			return topVoxel;
		}

		/** the last generated node: each padded column's biome index */
		public int[] biome() {
			return biome;
		}
	}

	private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

	public static Scratch scratch() {
		return SCRATCH.get();
	}

	private SeedNodeGenerator() {
	}

	/** harness A/B (R95): the air under an island lit by the thickness of the rock over its own column, as before */
	public static volatile boolean debugOldIslandLight;
	/** islandShade, level 0: the columns around the node are looked up one in shadeGrid x shadeGrid (harness: 1, 2 or 3) */
	public static volatile int shadeGrid = 2;

	/**
	 * Floating islands: the sky light of the air under every rock column of the node (sc.shade), the way the game's own
	 * light engine leaves it - 15 in a column open to the sky, one level less for every block away from the nearest
	 * such column (light spreads sideways through the open air under the rock). By the thickness of the rock above the
	 * column alone (R89) neighbouring columns differed by several levels wherever the underside is rough: stripes and
	 * blocks of light and dark, glaring in an End flash (R95). A coarse voxel holds the mean of its blocks.
	 * <p>
	 * Light reaches 14 blocks: more than the node's one border column at levels 0-3, so the columns around the node are
	 * looked up as far as it reaches - rock or open only; at level 0 one column in 2 x 2 on a world-aligned grid (the
	 * edge is then known to a block: a level of light) - else the shade stopped at every node's edge.
	 */
	private static void islandShade(SeedContext ctx, SeedContext.ColumnSampler sampler, Scratch sc, int s, int x0, int z0, int precision) {
		final int minY = ctx.minY;
		int i0 = P, i1 = -1, j0 = P, j1 = -1;
		for (int j = 0; j < P; j++) {
			for (int i = 0; i < P; i++) {
				if (sc.height[j * P + i] >= minY) {
					i0 = Math.min(i0, i);
					i1 = Math.max(i1, i);
					j0 = Math.min(j0, j);
					j1 = Math.max(j1, j);
				}
			}
		}
		if (i1 < 0) {
			return; // no rock: no air under any
		}
		long t0 = System.nanoTime();
		// twice the light of a voxel column next to an open one: the mean of 15 - k over its blocks, k = 1..s
		int sum = s >= 15 ? 105 : 15 * s - s * (s + 1) / 2;
		final int rim = (4 * sum + s) / (2 * s), cost = 2 * s;
		final int reach = 1 + (rim - 1) / cost; // voxel columns from an open one that still get light
		// of them beyond the node's own border column. From 8-block voxels on the border column is all: what a second
		// one adds there is 2 levels of 15, and a lookup costs as much as two of the node's own columns (shadecheck: +6 ms
		// on a 35 ms node)
		final int M = s >= 8 ? 0 : reach - 1;
		final int E = P + 2 * M;
		final int q = s == 1 ? shadeGrid : 1;
		// the columns that can light the node's rock: its box, widened by the reach
		final int a0 = Math.max(-M, i0 - reach), a1 = Math.min(P - 1 + M, i1 + reach), b0 = Math.max(-M, j0 - reach), b1 = Math.min(P - 1 + M, j1 + reach);
		if (sc.shadeField.length < E * E) {
			sc.shadeField = new int[E * E];
		}
		final int[] f = sc.shadeField;
		// world voxel column of padded column 0, and the grid cell of the first margin column
		final int wx0 = Math.floorDiv(x0, s) - 1, wz0 = Math.floorDiv(z0, s) - 1;
		final int cellX0 = Math.floorDiv(wx0 - M, q), cellZ0 = Math.floorDiv(wz0 - M, q);
		final int cells = (E + q - 1) / q + 1;
		if (sc.shadeCells.length < cells * cells) {
			sc.shadeCells = new byte[cells * cells];
		}
		final byte[] cell = sc.shadeCells;
		if (M > 0) {
			Arrays.fill(cell, 0, cells * cells, (byte) 0);
		}
		final int half = s >> 1;
		for (int j = b0; j <= b1; j++) {
			for (int i = a0; i <= a1; i++) {
				boolean open;
				if (i >= 0 && i < P && j >= 0 && j < P) {
					open = sc.height[j * P + i] < minY;
				} else {
					// a margin column: its grid cell's middle column - one of the node's own where the cell reaches into it
					int cx = Math.floorDiv(wx0 + i, q), cz = Math.floorDiv(wz0 + j, q);
					int mi = cx * q + (q >> 1) - wx0, mj = cz * q + (q >> 1) - wz0;
					if (mi >= 0 && mi < P && mj >= 0 && mj < P) {
						open = sc.height[mj * P + mi] < minY;
					} else {
						int k = (cz - cellZ0) * cells + (cx - cellX0);
						if (cell[k] == 0) {
							cell[k] = (byte) (sampler.surface((wx0 + mi) * s + half, (wz0 + mj) * s + half, Math.max(precision, 8)) < minY ? 1 : 2);
							sc.shadeSamples++;
						}
						open = cell[k] == 1;
					}
				}
				f[(j + M) * E + i + M] = open ? rim + cost : 0;
			}
		}
		// the nearest open column by city-block distance, as light spreads: two passes
		for (int j = b0; j <= b1; j++) {
			for (int i = a0; i <= a1; i++) {
				int k = (j + M) * E + i + M, v = f[k];
				if (i > a0 && f[k - 1] - cost > v) {
					v = f[k - 1] - cost;
				}
				if (j > b0 && f[k - E] - cost > v) {
					v = f[k - E] - cost;
				}
				f[k] = v;
			}
		}
		for (int j = b1; j >= b0; j--) {
			for (int i = a1; i >= a0; i--) {
				int k = (j + M) * E + i + M, v = f[k];
				if (i < a1 && f[k + 1] - cost > v) {
					v = f[k + 1] - cost;
				}
				if (j < b1 && f[k + E] - cost > v) {
					v = f[k + E] - cost;
				}
				f[k] = v;
			}
		}
		for (int j = j0; j <= j1; j++) {
			for (int i = i0; i <= i1; i++) {
				sc.shade[j * P + i] = Math.max(0, Math.min(15, (f[(j + M) * E + i + M] + 1) >> 1));
			}
		}
		sc.shadeNanos += System.nanoTime() - t0;
	}

	@SuppressWarnings("unchecked")
	public static void generate(SeedContext ctx, int level, int nx, int nz, NodeVolume vol) {
		generate(ctx, level, nx, nz, vol, false);
	}

	/**
	 * exactTrees (R125): the node gets the world's own trees afterwards (TreeLayer) - the hashed ones are left out (not
	 * cacti, chorus: those are no tree features)
	 */
	public static void generate(SeedContext ctx, int level, int nx, int nz, NodeVolume vol, boolean exactTrees) {
		Scratch sc = SCRATCH.get();
		SeedContext.ColumnSampler sampler = ctx.sampler();
		sampler.setSampleSpacing(1 << level);
		MaterialRegistry mats = MaterialRegistry.get();
		BiomeRegistry biomes = BiomeRegistry.get();
		final int s = 1 << level;
		final int half = s >> 1;
		final int precision = Math.max(1, half);
		final int x0 = nx << Levels.sectionBlockShift(level);
		final int z0 = nz << Levels.sectionBlockShift(level);
		final int sectionMin = Levels.minSectionY(level, ctx.minY);
		final int sections = Levels.maxSectionY(level, ctx.maxY) - sectionMin;
		vol.reset(level, nx, nz, sectionMin, sections);
		final int sea = ctx.seaLevel;
		final boolean trees = EhConfig.get().trees;
		final boolean plantsOn = EhConfig.get().plants;
		final int kelpStem = s == 1 ? mats.idOf(net.minecraft.world.level.block.Blocks.KELP_PLANT.defaultBlockState()) : 0;
		final int kelpTop = s == 1 ? mats.idOf(net.minecraft.world.level.block.Blocks.KELP.defaultBlockState()) : 0;

		long t0 = System.nanoTime();
		// 1. heights and biomes of the 34 x 34 sample columns (voxel centres)
		Holder<Biome> lastBiome = null;
		int lastIndex = 0;
		SurfacePalette lastPalette = null;
		boolean lastGuessed = false, lastMatters = true;
		for (int j = 0; j < P; j++) {
			int wz = z0 + (j - 1) * s + half;
			for (int i = 0; i < P; i++) {
				int wx = x0 + (i - 1) * s + half;
				int c = j * P + i;
				int h;
				int bx = wx, bz = wz;
				if (ctx.floatingIslands && s >= AREA_ISLANDS_MIN && !debugPointIslands) {
					// R135: the island's area, not its middle point. Far out the End's islands lie in rings (the game's
					// own int overflow) finer than these voxels: one sample in the middle of each picked the rings up in a
					// regular pattern - rings that are not there, repeated in a grid, cut off at the levels' edges, each
					// level a different share of rock. Four samples, one in each quarter at a hashed spot: rock where at
					// least half of them are (a tie by hash), its top and underside their average - the share of rock
					// right on average at every level, no pattern
					int hits = 0, miss = ctx.minY - 1;
					long sumTop = 0, sumBottom = 0;
					int fx = wx, fz = wz;
					for (int k = 0; k < 4; k++) {
						long hh = areaHash(wx, wz, k, level);
						int sx = x0 + (i - 1) * s + (k & 1) * half + (int) (((hh & 0xFFFFL) * half) >>> 16);
						int sz = z0 + (j - 1) * s + (k >> 1) * half + (int) ((((hh >>> 16) & 0xFFFFL) * half) >>> 16);
						int hk = sampler.surface(sx, sz, precision);
						if (hk >= ctx.minY) {
							if (hits == 0) {
								fx = sx;
								fz = sz;
							}
							hits++;
							sumTop += hk;
							sumBottom += sampler.bottom(sx, sz, hk, precision);
						} else {
							miss = hk;
						}
					}
					// rock with the chance of the share of samples that hit it (a majority vote pushed sparse island fields to
					// nothing and dense ones to solid: each level a different shade): the share of rock right on average
					boolean rock = hits > 0 && hits * 0x4000_0000L > (areaHash(wx, wz, 7, level) >>> 32);
					if (rock) {
						h = (int) Math.round(sumTop / (double) hits);
						sc.bottom[c] = Math.min(h, (int) Math.round(sumBottom / (double) hits));
					} else {
						h = miss;
						sc.bottom[c] = Integer.MIN_VALUE;
					}
					bx = fx; // (the biome where the rock was found)
					bz = fz;
				} else {
					h = sampler.surface(wx, wz, precision);
					sc.bottom[c] = ctx.floatingIslands && h >= ctx.minY ? sampler.bottom(wx, wz, h, precision) : Integer.MIN_VALUE;
				}
				sc.ground[c] = Integer.MIN_VALUE;
				Holder<Biome> b = sampler.biome(bx, Math.max(h, sea - 1), bz);
				if (!debugNoAerial && !ctx.floatingIslands && !ctx.hasCeiling && h >= ctx.minY && aerial(b)) {
					// floating rock: one above the surface found, or the surface found is a rock's top (the search
					// started inside it) - either way ground, open air and the rock, not one solid column (a pillar)
					int t = sampler.topAbove(wx, wz, h, 112, precision);
					if (t != Integer.MIN_VALUE) {
						int ib = sampler.bottom(wx, wz, t, precision);
						if (ib > h + 2) {
							sc.ground[c] = h;
							sc.bottom[c] = ib;
							h = t;
							b = sampler.biome(wx, Math.max(h, sea - 1), wz);
						}
					} else if (!sampler.solidAt(wx, h - 6, wz) || !sampler.solidAt(wx, h - 14, wz) || !sampler.solidAt(wx, h - 3, wz)
						|| !sampler.solidAt(wx, h - 10, wz) || !sampler.solidAt(wx, h - 20, wz)) {
						// (R147: an overhang's slab over a hill close under it had rock at both -6 and -14 and became a wall
						// down to the hill; three more probes, in these biomes only)
						int ib = sampler.bottom(wx, wz, h, precision);
						if (ib > ctx.minY + 2) {
							int g = sampler.surfaceBelow(wx, wz, ib - 2, precision);
							if (g >= ctx.minY && ib - g >= 3) {
								sc.ground[c] = g;
								sc.bottom[c] = ib;
							}
						}
					}
				}
				sc.height[c] = h;
				sc.biomeHolder[c] = b;
				if (b != lastBiome) {
					// (three map lookups by the biome's name per column: the same biome as the column before, nearly always)
					lastBiome = b;
					lastIndex = biomes.indexOf(b);
					lastPalette = RuleGround.palette(ctx, b, SurfacePalette.of(b), wx, wz);
					lastGuessed = SurfacePalette.isGuessed(b);
					// R152: what the learned palette would change in this node: nothing, when the ground is the rules'
					// (RuleGround) and the trees are the world's own (exactTrees: no hashed ones but cacti and chorus) -
					// then no rebuild when it is learned (Terralith: 4,500 rebuilds of near nodes in the first 200 s)
					lastMatters = !exactTrees || !RuleGround.covers(b) || lastPalette.trees == Vegetation.CACTUS || lastPalette.trees == Vegetation.CHORUS
						|| lastPalette.special != SurfacePalette.SPECIAL_NONE;
				}
				sc.biome[c] = lastIndex;
				sc.palette[c] = lastPalette;
				if (lastGuessed) {
					if (lastMatters) {
						vol.guessed.set(sc.biome[c]);
					}
					var learning = ctx.learning;
					if (learning != null) {
						learning.sawGuessed(b, wx, wz);
					}
				}
			}
		}
		sc.columns += P * P;
		java.util.Arrays.fill(sc.hollowSky, 15);
		if (!debugNoOverhangs && !ctx.floatingIslands && !ctx.hasCeiling && s <= OVERHANG_MAX_VOXEL) {
			overhangs(ctx, sampler, sc, s, x0, z0, half, precision);
		}
		final boolean shaded = ctx.floatingIslands && !debugOldIslandLight;
		if (shaded) {
			islandShade(ctx, sampler, sc, s, x0, z0, precision);
		}
		long t1 = System.nanoTime();

		// 2. voxelise
		final int[] data = vol.data;
		final int voxelBase = sectionMin * Levels.SECTION; // world voxel row of padded y = 1
		final int topPadded = vol.heightVoxels - 1;
		int minSolidTop = Integer.MAX_VALUE;
		int maxTop = Integer.MIN_VALUE;
		Vegetation.Ground ground = (tx, tz) -> {
			int gi = Math.floorDiv(tx - x0, s) + 1;
			int gj = Math.floorDiv(tz - z0, s) + 1;
			gi = Math.max(0, Math.min(P - 1, gi));
			gj = Math.max(0, Math.min(P - 1, gj));
			int h = sc.height[gj * P + gi];
			if (debugOldTrees) {
				return h;
			}
			// trees grow on soil: not on a slope steep enough to be bare rock, not under water
			if (h < sea - 1 && ctx.fluidMaterial != 0) {
				return Integer.MIN_VALUE;
			}
			int hl = sc.height[gj * P + Math.max(0, gi - 1)], hr = sc.height[gj * P + Math.min(P - 1, gi + 1)];
			int hd = sc.height[Math.max(0, gj - 1) * P + gi], hu = sc.height[Math.min(P - 1, gj + 1) * P + gi];
			float slope = Math.max(Math.abs(hr - hl), Math.abs(hu - hd)) / (2f * s);
			return slope < 1.0f ? h : Integer.MIN_VALUE;
		};

		for (int j = 0; j < P; j++) {
			for (int i = 0; i < P; i++) {
				int c = j * P + i;
				int h = sc.height[c];
				int t = Math.floorDiv(h + 1 + half, s) - 1; // top solid voxel row (world voxel units)
				// a column under the sea keeps a voxel of water at every level (R123): rounded to coarse voxels the sea
				// floor came up to the surface (64-block voxels: a floor at y 40 fills 0..63) and the water was gone -
				// from high up the oceans turned to gravel a few tens of thousands of blocks out. The floor steps down
				// to make room; the shaders put the water's top at the real sea level whatever the voxel
				if (h < sea - 1 && ctx.fluidMaterial != 0 && !debugNoCoarseWater) {
					t = Math.min(t, Math.floorDiv(sea + half, s) - 2);
				}
				// rock low in the world rounded to a voxel row under the node's lowest one: gone. The End's islands (tops
				// y 40-70, the node's floor y 0) all went from 128-block voxels on - no outer islands past ~65,000
				// blocks, no rings (R124). Such a column keeps the node's lowest row
				if (h >= ctx.minY && !debugNoFloorKeep) {
					t = Math.max(t, voxelBase);
				}
				sc.topVoxel[c] = t;
			}
		}

		for (int j = 0; j < P; j++) {
			int wz = z0 + (j - 1) * s + half;
			for (int i = 0; i < P; i++) {
				int wx = x0 + (i - 1) * s + half;
				int c = j * P + i;
				int h = sc.height[c];
				int t = sc.topVoxel[c];
				int biome = sc.biome[c];
				SurfacePalette pal = sc.palette[c];
				Biome b = (Biome) sc.biomeHolder[c].value();

				// slope from the 4 neighbours, in blocks per block
				int hl = sc.height[j * P + Math.max(0, i - 1)], hr = sc.height[j * P + Math.min(P - 1, i + 1)];
				int hd = sc.height[Math.max(0, j - 1) * P + i], hu = sc.height[Math.min(P - 1, j + 1) * P + i];
				float slope = Math.max(Math.abs(hr - hl), Math.abs(hu - hd)) / (2f * s);

				boolean underwater = h < sea - 1 && ctx.fluidMaterial != 0;
				int top;
				int filler = pal.filler;
				if (underwater) {
					top = pal.floor;
					filler = pal.floor;
				} else if (pal.special == SurfacePalette.SPECIAL_BADLANDS && (slope > 0.6f || h > 74)) {
					top = SurfacePalette.band(ctx.randomState.surfaceSystem(), wx, h, wz);
					filler = top;
				} else if (slope > (pal.top == SurfacePalette.MAT_SNOW ? 2.2f : 1.25f)) {
					top = pal.steep;
					filler = pal.steep;
				} else {
					top = pal.top;
				}
				// vanilla's freeze_top_layer runs in every biome: a snow layer wherever it is cold enough at the surface
				// (height lowers the temperature: snow caps on any mountain), steep ground included. Learned palettes of
				// modded biomes only know the block under the snow (Terralith's snowy highlands came out as grass)
				if (!underwater && !ctx.hasCeiling && top != SurfacePalette.MAT_SNOW && b.coldEnoughToSnow(sc.pos.set(wx, h + 1, wz), sea)) {
					top = SurfacePalette.MAT_SNOW;
				}

				int fillerVoxels = Math.max(0, (pal.fillerDepth + s - 1) / s - (s >= 4 ? 1 : 0));
				int pt = t - voxelBase + 1; // padded row of the top solid voxel
				int ptClamped = Math.min(pt, topPadded);
				// stone body, filler, top
				int idx = c; // index of padded row 0 for this column
				int stoneVoxel = mats.voxel(ctx.bodyMaterial != 0 ? ctx.bodyMaterial : SurfacePalette.MAT_STONE, biome, 0);
				int fillerVoxel = mats.voxel(filler, biome, 0);
				int topVoxelValue = mats.voxel(top, biome, 0);
				int pb = 0;
				if (sc.bottom[c] != Integer.MIN_VALUE) {
					// lowest voxel that is mostly solid, at least the top one
					int bv = Math.min(t, Math.floorDiv(sc.bottom[c] - half + s - 1, s));
					pb = Math.max(0, bv - voxelBase + 1);
					if (ctx.floatingIslands) {
						// the air under an island lies in its shade: the sky light the real chunks have there, by how thick
						// the rock above is (seedreal on real End chunks: 12.7 under 0-7 blocks, 9.6 under 8-15, 6.2, 4.3,
						// 1.6, 0.1 under 40-47: the rim is thin and lit from the side, the middle dark). Lit like open sky,
						// far islands had bright undersides - bright pink in an End flash - next to the dark real ones (R89)
						// (R95: by the distance to the island's edge - islandShade - the thickness alone left stripes)
						int under = Voxel.of(0, 0, shaded ? sc.shade[c] : Math.max(0, Math.min(15, Math.round(14f - 0.35f * (h - sc.bottom[c] + 1)))), 0);
						for (int py = 0; py < pb; py++) {
							data[idx + py * NodeVolume.PLANE] = under;
						}
					}
				}
				int groundTop = Integer.MIN_VALUE; // floating rock: the ground's top voxel under it
				if (sc.ground[c] != Integer.MIN_VALUE) {
					int g = sc.ground[c];
					int gt = Math.min(Math.floorDiv(g + 1 + half, s) - 1, pb + voxelBase - 2);
					groundTop = gt;
					boolean gUnder = g < sea - 1 && ctx.fluidMaterial != 0;
					int gTopV = mats.voxel(gUnder ? pal.floor : pal.top, biome, 0);
					int gFillV = mats.voxel(gUnder ? pal.floor : pal.filler, biome, 0);
					int pgt = Math.min(gt - voxelBase + 1, topPadded);
					for (int py = 0; py <= pgt; py++) {
						data[idx + py * NodeVolume.PLANE] = py == pgt ? gTopV : (py >= pgt - fillerVoxels ? gFillV : stoneVoxel);
					}
					if (sc.hollowSky[c] < 15) {
						// (R149: a cave's mouth under a cliff - the air goes darker inwards, as the game's sky light does)
						int hollow = Voxel.of(0, 0, sc.hollowSky[c], 0);
						for (int py = Math.max(0, pgt + 1); py < pb && py <= topPadded; py++) {
							data[idx + py * NodeVolume.PLANE] = hollow;
						}
					}
					if (gUnder) {
						// the sea under the rock, up to its surface or the rock's underside
						int wTop = Math.min(Math.floorDiv(sea - 1 + 1 + half, s) - 1, pb + voxelBase - 2);
						for (int vy = gt + 1; vy <= wTop; vy++) {
							int py = vy - voxelBase + 1;
							if (py < 0 || py > topPadded) {
								continue;
							}
							int sky = Math.max(0, 15 - (wTop - vy) * s);
							int v = mats.voxel(ctx.fluidMaterial, biome, ctx.fluidMaterial == SurfacePalette.MAT_WATER ? sky : 15);
							if (ctx.fluidMaterial == SurfacePalette.MAT_WATER) {
								v |= Voxel.WATER_AT_SEA << Voxel.BLOCK_SHIFT;
							}
							data[idx + py * NodeVolume.PLANE] = v;
						}
					}
				}
				for (int py = pb; py <= ptClamped; py++) {
					int v;
					if (py == pt) {
						v = topVoxelValue;
					} else if (py >= pt - fillerVoxels) {
						v = fillerVoxel;
					} else {
						v = stoneVoxel;
					}
					data[idx + py * NodeVolume.PLANE] = v;
				}
				int colTop = t;

				// water up to sea level (frozen at the surface in cold biomes)
				if (underwater) {
					int wTop = Math.floorDiv(sea - 1 + 1 + half, s) - 1;
					// vanilla's freeze_top_layer (every overworld biome): ice where it is cold enough at the surface
					boolean frozen = ctx.fluidMaterial == SurfacePalette.MAT_WATER && b.coldEnoughToSnow(sc.pos.set(wx, sea, wz), sea);
					// the water surface sits at the real sea level at every level (the shader puts the top face there),
					// so neighbouring levels meet without a step
					int waterOffset = Voxel.WATER_AT_SEA;
					for (int vy = t + 1; vy <= wTop; vy++) {
						int py = vy - voxelBase + 1;
						if (py < 0 || py > topPadded) {
							continue;
						}
						int depthBlocks = (wTop - vy) * s;
						int sky = Math.max(0, 15 - depthBlocks);
						int mat = frozen && vy == wTop ? SurfacePalette.MAT_ICE : ctx.fluidMaterial;
						int v = mats.voxel(mat, biome, mat == SurfacePalette.MAT_WATER ? sky : 15);
						if (mat == SurfacePalette.MAT_WATER) {
							v |= waterOffset << Voxel.BLOCK_SHIFT; // water carries its surface offset in the block-light nibble
						}
						data[idx + py * NodeVolume.PLANE] = v;
					}
					if (s == 1 && !frozen && ctx.fluidMaterial == SurfacePalette.MAT_WATER && wTop - t >= 2 && plantsOn) {
						// kelp where the game grows it (R110): from the sea floor up, its top at most one block under the
						// surface; water voxels with the kelp's material (Kelp, MaterialRegistry.isKelp)
						int kh = Kelp.height(b, ctx.seed, wx, wz);
						if (kh > 0) {
							int kTop = Math.min(t + kh, wTop - 1);
							for (int vy = t + 1; vy <= kTop; vy++) {
								int py = vy - voxelBase + 1;
								if (py >= 0 && py <= topPadded) {
									int at = idx + py * NodeVolume.PLANE;
									data[at] = (data[at] & ~Voxel.MATERIAL_MASK) | (vy == kTop ? kelpTop : kelpStem);
								}
							}
						}
					}
					colTop = Math.max(colTop, wTop);
				} else if (trees && pal.trees != Vegetation.NONE && (slope < 1.0f || !debugOldTrees)
					&& !(exactTrees && pal.trees != Vegetation.CACTUS && pal.trees != Vegetation.CHORUS)) {
					// a tree standing on good ground keeps all of its canopy, also where it hangs over a steep column
					// (before, only the parts over flat columns were drawn: leaves in loose pieces along cliffs)
					// 3. vegetation
					Vegetation.query(ctx.seed, wx, wz, pal.trees, pal.treeDensity, ground, sc.hit);
					if (pal.leavesOverride != 0) {
						// learned: the biome's own leaves and logs on the nearest built-in shape
						sc.hit.leaves = pal.leavesOverride;
						if (pal.logOverride != 0) {
							sc.hit.log = pal.logOverride;
						}
					}
					Vegetation.Hit hit = sc.hit;
					if (s >= 4) {
						// coarse: a canopy raises the column (you cannot see under it from this far)
						int top2 = Math.max(hit.hasLeaves() ? hit.leafTop : Integer.MIN_VALUE, hit.hasTrunk() ? hit.trunkTop : Integer.MIN_VALUE);
						boolean thin = top2 > h && (mats.flagsOf(hit.log) & MaterialRegistry.FLAG_THIN) != 0;
						// (a chorus plant is a block thick: its cube up to 4-block voxels as over real chunks (RealOverlay),
						// nothing in bigger ones - an 8- to 32-block cube for every plant peppered the far islands)
						if (top2 > h && !(thin && s > 4)) {
							int mat = hit.hasLeaves() && hit.leafTop >= top2 ? hit.leaves : hit.log;
							if (thin) {
								mat = mats.thinStandIn(); // no plant quads at this size
							}
							int vt = Math.floorDiv(top2 + 1 + half, s) - 1;
							int leafV = mats.voxel(mat, biome, 0);
							// snow lies on the leaves where it is cold enough up there, as the game's freeze_top_layer puts it
							// (R121: predicted trees stood green in the snow next to the real, white-topped ones)
							int snowV = !thin && snowOnTrees && !ctx.hasCeiling && mat == hit.leaves && b.coldEnoughToSnow(sc.pos.set(wx, top2 + 1, wz), sea)
								? mats.voxel(mats.snowyOf(mat), biome, 0) : leafV;
							for (int vy = t + 1; vy <= vt; vy++) {
								int py = vy - voxelBase + 1;
								if (py > 0 && py <= topPadded) {
									data[idx + py * NodeVolume.PLANE] = vy == vt ? snowV : leafV;
								}
							}
							colTop = Math.max(colTop, vt);
						}
					} else {
						if (hit.hasTrunk()) {
							int vb = Math.floorDiv(hit.trunkBottom + half, s);
							int vt = Math.floorDiv(hit.trunkTop + 1 + half, s) - 1;
							int logV = mats.voxel(hit.log, biome, 0);
							int tipV = logV;
							if ((mats.flagsOf(hit.log) & MaterialRegistry.FLAG_THIN) != 0) {
								// a chorus plant: its stem as plant quads with their own light and the flower on its tip - at
								// level 0; bigger voxels get its cube
								logV = s == 1 ? mats.voxel(hit.log, biome, 15) : mats.voxel(mats.thinStandIn(), biome, 0);
								tipV = s == 1 ? mats.voxel(mats.chorusFlower(), biome, 0) : logV;
							}
							for (int vy = Math.max(vb, t + 1); vy <= vt; vy++) {
								int py = vy - voxelBase + 1;
								if (py > 0 && py <= topPadded) {
									data[idx + py * NodeVolume.PLANE] = vy == vt ? tipV : logV;
								}
							}
							colTop = Math.max(colTop, vt);
						}
						if (hit.hasLeaves()) {
							int vb = Math.floorDiv(hit.leafBottom + half, s);
							int vt = Math.floorDiv(hit.leafTop + 1 + half, s) - 1;
							int leafV = mats.voxel(hit.leaves, biome, 0);
							int snowV = snowOnTrees && !ctx.hasCeiling && b.coldEnoughToSnow(sc.pos.set(wx, hit.leafTop + 1, wz), sea)
								? mats.voxel(mats.snowyOf(hit.leaves), biome, 0) : leafV;
							for (int vy = Math.max(vb, t + 1); vy <= vt; vy++) {
								int py = vy - voxelBase + 1;
								if (py > 0 && py <= topPadded && Voxel.material(data[idx + py * NodeVolume.PLANE]) == 0) {
									data[idx + py * NodeVolume.PLANE] = vy == vt ? snowV : leafV;
								}
							}
							colTop = Math.max(colTop, vt);
						}
					}
				}
				minSolidTop = Math.min(minSolidTop, groundTop != Integer.MIN_VALUE ? groundTop : t);
				maxTop = Math.max(maxTop, colTop);
			}
		}

		// 4. which sections can have faces at all
		for (int k = 0; k < sections; k++) {
			int rowMin = voxelBase + k * Levels.SECTION;
			int rowMax = rowMin + Levels.SECTION - 1;
			if (rowMax + 1 <= minSolidTop && !ctx.floatingIslands) { // islands have air under them
				vol.sectionState[k] = 1;
			} else if (rowMin > maxTop + 1) {
				// (+ 1, R124: the faces on top of row maxTop are made with the row above them. Where every column of a
				// node ended on a section's last row - low land and sea floors at the far levels, all rounded to y 0 -
				// the section over it counted as empty and the whole node lost its ground: only the walls between its
				// columns were left, stripes over the sky)
				vol.sectionState[k] = 2;
			}
		}
		long t2 = System.nanoTime();
		sc.nanosSurface += t1 - t0;
		sc.nanosFill += t2 - t1;
	}

	/** harness A/B: no water kept at coarse levels (R123, as before) */
	public static volatile boolean debugNoCoarseWater;
	/** harness A/B: rock rounded under the world's floor dropped (R124 End rings, as before) */
	public static volatile boolean debugNoFloorKeep;
	/** R135: floating islands sampled over each coarse voxel's area from this voxel size on (see the heights loop) */
	static final int AREA_ISLANDS_MIN = 64;
	/** harness A/B (R135): one sample in the middle of every coarse voxel, as before */
	public static volatile boolean debugPointIslands;

	private static long areaHash(int x, int z, int k, int level) {
		long h = x * 0x9E3779B97F4A7C15L ^ z * 0xC2B2AE3D27D4EB4FL ^ (k + 1L) * 0x165667B19E3779F9L ^ level * 0xD6E8FEB86659FD93L;
		h ^= h >>> 31;
		h *= 0xBF58476D1CE4E5B9L;
		h ^= h >>> 29;
		return h;
	}
	/** harness A/B (R149): no overhang probes along cliffs (one solid column under every top, as before) */
	public static volatile boolean debugNoOverhangs;
	/** R149: overhangs looked for up to this voxel size (blocks); coarser voxels cannot show them */
	static final int OVERHANG_MAX_VOXEL = 8;
	/** R149: how far in from a cliff's edge a hollow is followed (blocks): deeper the game's sky light is gone */
	static final int OVERHANG_INWARD = 16;

	/**
	 * R149: overhangs in every biome. A column whose neighbour stands much lower is a cliff's edge: the air in front of
	 * it is open down to that neighbour's ground (or water), so air found in this column at those heights is open too -
	 * an overhang, or a cave's mouth seen from outside. Searched from the top, such a column was rock down to the ground
	 * (a noise cave under a cliff over a lake: a striped grey wall down to the water where the game has a cave's mouth
	 * under a slab). Probed every few blocks down the face; where one is air the column becomes ground, air (or water)
	 * and the slab, as aerial() does. Then inwards: a neighbour with air at the hollow's height is part of it, up to
	 * OVERHANG_INWARD blocks in, its air darker the deeper it lies (hollowSky)
	 */
	private static void overhangs(SeedContext ctx, SeedContext.ColumnSampler sampler, Scratch sc, int s, int x0, int z0, int half, int precision) {
		final int minY = ctx.minY, sea = ctx.seaLevel;
		final int drop = Math.max(6, 2 * s); // a cliff: a neighbour this much lower
		final int step = Math.max(5, s); // (a mouth lower than this does not show from where coarse voxels are drawn)
		final int maxDepth = Math.max(1, OVERHANG_INWARD / s);
		int[] depth = sc.ohDepth, mid = sc.ohMid, queue = sc.ohQueue;
		java.util.Arrays.fill(depth, -1);
		int qn = 0;
		long probes = 0;
		// The two outer rings (the border columns and the ones beside them) are another node's border columns as well, and
		// both nodes must decide them alike: where one made a column hollow and the other not, neither drew the wall between
		// them (the sky through the hill in one-column slits). There only the edge rule, which needs nothing but the
		// column's own neighbours (one ring of heights past the grid, the edge columns'); the spreading inwards stays out
		final int[] margin = sc.ohMargin;
		for (int k = 0; k < P; k++) {
			margin[k] = sampler.surface(x0 - 2 * s + half, z0 + (k - 1) * s + half, precision); // i = -1
			margin[P + k] = sampler.surface(x0 + P * s - s + half, z0 + (k - 1) * s + half, precision); // i = P
			margin[2 * P + k] = sampler.surface(x0 + (k - 1) * s + half, z0 - 2 * s + half, precision); // j = -1
			margin[3 * P + k] = sampler.surface(x0 + (k - 1) * s + half, z0 + P * s - s + half, precision); // j = P
		}
		for (int j = 0; j < P; j++) {
			for (int i = 0; i < P; i++) {
				int c = j * P + i;
				int h = sc.height[c];
				if (h < minY || sc.ground[c] != Integer.MIN_VALUE || sc.bottom[c] != Integer.MIN_VALUE) {
					continue;
				}
				int lo = Math.min(h, Math.min(i > 0 ? sc.height[c - 1] : margin[j], i < P - 1 ? sc.height[c + 1] : margin[P + j]));
				lo = Math.min(lo, Math.min(j > 0 ? sc.height[c - P] : margin[2 * P + i], j < P - 1 ? sc.height[c + P] : margin[3 * P + i]));
				if (h - lo < drop) {
					continue;
				}
				int wx = x0 + (i - 1) * s + half, wz = z0 + (j - 1) * s + half;
				// down the face to the ground in front (under water: a few blocks under the surface - deeper is the sea's)
				int floor = Math.max(minY + 1, lo < sea - 1 ? Math.max(lo + 1, sea - 4) : lo + 1);
				int found = Integer.MIN_VALUE;
				for (int y = h - 3, n = 0; y >= floor && n < 12; y -= step, n++) {
					probes++;
					if (!sampler.solidAt(wx, y, wz)) {
						found = y;
						break;
					}
				}
				if (found == Integer.MIN_VALUE) {
					depth[c] = Integer.MAX_VALUE;
					continue;
				}
				if (hollow(ctx, sampler, sc, c, wx, wz, h, found, precision, 0, s)) {
					depth[c] = 0;
					queue[qn++] = c;
				} else {
					depth[c] = Integer.MAX_VALUE;
				}
			}
		}
		// inwards, nearest first (breadth first)
		for (int q = 0; q < qn; q++) {
			int c = queue[q];
			int d = depth[c];
			if (d >= maxDepth) {
				continue;
			}
			int i = c % P, j = c / P;
			for (int k = 0; k < 4; k++) {
				int ni = i + (k == 0 ? -1 : k == 1 ? 1 : 0), nj = j + (k == 2 ? -1 : k == 3 ? 1 : 0);
				if (ni < 2 || nj < 2 || ni >= P - 2 || nj >= P - 2) {
					continue;
				}
				int n = nj * P + ni;
				int h = sc.height[n];
				if (depth[n] != -1 || h < minY || sc.ground[n] != Integer.MIN_VALUE || sc.bottom[n] != Integer.MIN_VALUE || h <= mid[c] + 2) {
					continue;
				}
				int wx = x0 + (ni - 1) * s + half, wz = z0 + (nj - 1) * s + half;
				probes++;
				if (!sampler.solidAt(wx, mid[c], wz) && hollow(ctx, sampler, sc, n, wx, wz, h, mid[c], precision, d + 1, s)) {
					depth[n] = d + 1;
					queue[qn++] = n;
				} else {
					depth[n] = Integer.MAX_VALUE;
				}
			}
		}
		sc.overhangProbes += probes;
		sc.overhangColumns += qn;
	}

	/** column c has air at {@code air}: the slab over it, the ground under it - accepted when the air is 3+ blocks tall */
	private static boolean hollow(SeedContext ctx, SeedContext.ColumnSampler sampler, Scratch sc, int c, int wx, int wz, int h, int air, int precision,
		int depth, int s) {
		int ib = sampler.bottom(wx, wz, h, precision);
		if (ib <= air) {
			return false; // another pocket nearer the top: not this hollow's slab
		}
		int g = sampler.surfaceBelow(wx, wz, ib - 2, precision);
		if (g < ctx.minY || g >= air || ib - g < 3) {
			return false;
		}
		sc.ground[c] = g;
		sc.bottom[c] = ib;
		// light from the mouth: 14 just under the edge, one less per block in (the game's sky light under a roof)
		sc.hollowSky[c] = Math.max(0, 14 - depth * s);
		// (the open part: over the water under a cliff over a lake)
		int lowOpen = Math.max(g, ctx.seaLevel - 1);
		sc.ohMid[c] = lowOpen < ib - 1 ? (lowOpen + ib) >> 1 : (g + ib) >> 1;
		return true;
	}

	/** harness A/B: snow on the predicted trees' leaves (R121) */
	public static volatile boolean snowOnTrees = true;
	/** harness A/B: trees placed as before (anywhere, canopy only over flat columns) */
	public static volatile boolean debugOldTrees;

	/** harness A/B: floating rock in aerial biomes off (one solid column per sample, as before) */
	public static volatile boolean debugNoAerial;

	private static final java.util.Map<Holder<?>, Boolean> AERIAL = new java.util.concurrent.ConcurrentHashMap<>();

	/** biomes made of floating rock over ground or sea (by name: Terralith's mirage isles and skylands, ...) */
	@SuppressWarnings("unchecked")
	public static boolean aerial(Holder<Biome> b) {
		return AERIAL.computeIfAbsent(b, h -> ((Holder<Biome>) h).unwrapKey().map(k -> {
			String p = k.identifier().getPath();
			// R147: vanilla's windswept savanna is the "shattered" terrain - rock spires, overhangs and loose floating
			// pieces. Searched as one solid column from its highest rock, every overhang and floating piece became a wall
			// or a pillar down to the ground: tall grey cliffs in stripes where the world has lower, broken hills
			return p.contains("mirage") || p.contains("skyland") || p.contains("floating") || p.contains("sky_island") || p.contains("levitat")
				|| p.contains("windswept_savanna") || p.contains("shattered");
		}).orElse(false));
	}

	/** sanity helper for tests: fraction of non-air voxels */
	static double fill(NodeVolume v) {
		int n = v.heightVoxels * NodeVolume.PLANE, solid = 0;
		for (int i = 0; i < n; i++) {
			if (Voxel.material(v.data[i]) != 0) {
				solid++;
			}
		}
		return solid / (double) n;
	}

	static void clear(int[] a) {
		Arrays.fill(a, 0);
	}
}
