package dev.extremehorizons.compat.bigglobe;

import builderb0y.bigglobe.chunkgen.BigGlobeScriptedChunkGenerator;
import builderb0y.bigglobe.columns.scripted.ScriptedColumn;
import builderb0y.bigglobe.dynamicRegistries.WoodPalette;
import dev.extremehorizons.data.MaterialRegistry;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.Holder;
import net.minecraft.world.level.block.Block;
import org.jspecify.annotations.Nullable;

/**
 * Big Globe's own tree rule, for LODs. Its overworld tree dispatcher tries 4 random spots per chunk and plants a tree
 * where the column's foliage is above 0 and it is not river; the species comes from the column's wood palette, and the
 * height from the foliage at the tree and a random draw (oak / cherry / mangrove: a branching crown, min(4 + 4 f E, 24);
 * spruce / dark oak: a cone, 12 + 12 f E, leaf radius height / 6 + 2 at the bottom; birch, acacia, jungle: Big Globe's
 * natural trees, 12 + 6 f E, 8 + 4 f E, 16 + 8 f E; E = -log2(u), u uniform, at most 8). The spots and draws here are
 * not Big Globe's own random numbers (those only exist inside its feature step), so single trees differ, but density,
 * species, heights and crowns follow the same rules: the forest looks as dense as the real one.
 * <p>
 * The LODs draw this model while Big Globe's exact forest (BigGlobeRegionGrowth) is still being computed: level 0 grows
 * each tree block by block the way its species' generator does (grow: cone, split and natural trees, bushes, snow),
 * levels 1-2 draw the kind's measured profile (discs layer by layer, Profile), levels 3+ a canopy from the share of
 * ground grown crowns cover and their mean top (cover, typicalTop). All of them go into voxels by the exact forest's
 * rule (VoxelForest), with the light under the canopy.
 * <p>
 * Trees per chunk are computed once (Big Globe column values are not cheap) and cached for every node and level.
 */
final class BigGlobeTrees {
	static final int OAK = 1, CONE = 2, BIRCH = 3, ACACIA = 4, JUNGLE = 5, BUSH = 6;

	/**
	 * one tree: block position of the trunk, ground (first block above the surface), crown kind, height, materials (leaves,
	 * trunk log, branch wood), foliage at the tree (its natural-tree rules use it) and the chance of snow on its tops
	 */
	record Tree(int x, int z, int ground, int kind, float height, int leaves, int log, int wood, float foliage, float snow,
		java.util.concurrent.atomic.AtomicLong ext) {
		Tree(int x, int z, int ground, int kind, float height, int leaves, int log, int wood, float foliage, float snow) {
			this(x, z, ground, kind, height, leaves, log, wood, foliage, snow, new java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE));
		}

		/**
		 * does the grown tree reach into [x0, x1) x [z0, z1): exactly once it has grown somewhere (ext: its blocks' x and z
		 * range from the trunk), by spread() before
		 */
		boolean reaches(int x0, int z0, int x1, int z1) {
			long e = ext.get();
			if (e == Long.MIN_VALUE) {
				float r = spread();
				return !(x + r < x0 || x - r >= x1 || z + r < z0 || z - r >= z1);
			}
			// min x, max x, min z, max z offsets from the trunk, 16 bits each
			int minX = (short) e, maxX = (short) (e >> 16), minZ = (short) (e >> 32), maxZ = (short) (e >> 48);
			return !(x + maxX < x0 || x + minX >= x1 || z + maxZ < z0 || z + minZ >= z1);
		}

		/** horizontal reach of the crown from the trunk, blocks (the old ellipsoid model: harness bgtrees) */
		float reach() {
			return switch (kind) {
				case CONE -> height / 6f + 2f;
				case OAK -> OAK_RADIUS * height + 1f;
				default -> NATURAL_RADIUS * height + 1.5f;
			};
		}

		/** how far the grown shape (grow) can reach sideways from the trunk, blocks */
		float spread() {
			return switch (kind) {
				case CONE -> height / 6f + 4f;
				case OAK -> height * 2.2f + 6f; // Big Globe's split trees: each branch 0.7 of the one before, at 45 degrees
				case BUSH -> 4f;
				case BIRCH -> height * 0.25f + 6f;
				case JUNGLE -> height * 0.6f + 8f;
				default -> height * 1.0f + 6f; // acacia: branches up to twice the crown band, drooping out
			};
		}
	}

	/** how far any grown tree reaches sideways (nodes look this far around them for trees) */
	static final int MAX_SPREAD = 64;

	/** crown shape factors, calibrated against real Big Globe chunks (harness bgtrees): leaf-topped columns 78.4% vs 77.4% real in an oak forest, 41% vs 40% in spruce taiga */
	static volatile float OAK_RADIUS = 0.42f, OAK_CENTER = 0.5f, OAK_HALF = 0.3f;
	static volatile float NATURAL_RADIUS = 0.33f, NATURAL_CENTER = 0.65f, NATURAL_HALF = 0.25f;

	private final BigGlobeScriptedChunkGenerator gen;
	private final long seed;
	private final int sea;
	private final MethodHandle foliage, rawFoliage, river, palette, surface;
	/** Big Globe's snow line (snow_y; its trees snow over as far as it is above the ground); null: no snow */
	private final @Nullable MethodHandle snowY;
	private final ThreadLocal<ScriptedColumn> column;
	private final dev.extremehorizons.core.ChunkKeyMap<Tree[]> chunks = new dev.extremehorizons.core.ChunkKeyMap<>();
	private static final Tree[] NONE = new Tree[0];
	/** per chunk its bushes (level 0 only) */
	private final dev.extremehorizons.core.ChunkKeyMap<Tree[]> bushChunks = new dev.extremehorizons.core.ChunkKeyMap<>();

	private BigGlobeTrees(BigGlobeScriptedChunkGenerator gen, long seed, int sea, MethodHandle foliage, MethodHandle rawFoliage, MethodHandle river,
		MethodHandle palette, MethodHandle surface, @Nullable MethodHandle snowY) {
		this.gen = gen;
		this.snowY = snowY;
		this.seed = seed;
		this.sea = sea;
		this.foliage = foliage;
		this.rawFoliage = rawFoliage;
		this.river = river;
		this.palette = palette;
		this.surface = surface;
		ScriptedColumn.Params p = new ScriptedColumn.Params(gen, 0, 0,
			new ScriptedColumn.Hints(false, ScriptedColumn.UndergroundMode.FILL, 0, ScriptedColumn.ColumnUsage.RAW_GENERATION));
		this.column = ThreadLocal.withInitial(() -> gen.columnEntryRegistry.columnFactory.create(p));
	}

	/** the model for this generator, or null when its overworld column values are not there (another dimension) */
	static @Nullable BigGlobeTrees create(BigGlobeScriptedChunkGenerator gen, long seed, int sea) {
		MethodHandle foliage = null, rawFoliage = null, river = null, palette = null, surface = null, snowY = null;
		for (ScriptedColumn.ColumnValueInfo info : ScriptedColumn.getColumnValues(gen.columnEntryRegistry).values()) {
			if (info == null) {
				continue;
			}
			switch (info.id().toString()) {
				case "bigglobe:overworld/foliage" -> foliage = info.getter();
				case "bigglobe:overworld/raw/foliage" -> rawFoliage = info.getter();
				case "bigglobe:overworld/in_river" -> river = info.getter();
				case "bigglobe:overworld/wood_palette" -> palette = info.getter();
				case "bigglobe:overworld/exact_surface_y" -> surface = info.getter();
				case "bigglobe:overworld/snow_y" -> snowY = info.getter();
				default -> {
				}
			}
		}
		if (foliage == null || rawFoliage == null || river == null || palette == null || surface == null) {
			return null;
		}
		return new BigGlobeTrees(gen, seed, sea, foliage, rawFoliage, river, palette, surface, snowY);
	}

	/** the terrain's surface (Big Globe's exact_surface_y: caves and islands not counted) of a column */
	double surfaceY(ScriptedColumn col) {
		try {
			return number(surface.invoke(col, 0));
		} catch (Throwable t) {
			return Double.NaN;
		}
	}

	/** the trees of chunk (cx, cz) */
	Tree[] chunk(int cx, int cz) {
		long key = (long) cx << 32 ^ (cz & 0xFFFFFFFFL);
		Tree[] t = chunks.get(key);
		if (t == null) {
			t = compute(cx, cz);
			if (chunks.size() > 400_000) {
				chunks.clear(); // a long flight: start over rather than grow without end
			}
			chunks.put(key, t);
		}
		return t;
	}

	/**
	 * chunk (cx, cz)'s bushes the way Big Globe's bush dispatcher spreads them: (foliage at the chunk's middle + 0.25)^2 * 8
	 * of them at random spots, none in rivers or on the beach, each from the wood palette there (a wood block and a mat of
	 * its leaves, BigGlobeTrees.bush). Their own spots and draws, like the trees'
	 */
	Tree[] bushes(int cx, int cz) {
		long key = (long) cx << 32 ^ (cz & 0xFFFFFFFFL);
		Tree[] t = bushChunks.get(key);
		if (t == null) {
			t = computeBushes(cx, cz);
			if (bushChunks.size() > 100_000) {
				bushChunks.clear();
			}
			bushChunks.put(key, t);
		}
		return t;
	}

	private Tree[] computeBushes(int cx, int cz) {
		ScriptedColumn col = column.get();
		MaterialRegistry mats = MaterialRegistry.get();
		try {
			col.setParamsUnchecked(col.params.at((cx << 4) | 8, (cz << 4) | 8));
			double m = Math.max(number(foliage.invoke(col, 0)) + 0.25, 0);
			long h0 = mix(seed ^ 0x3C6EF372FE94F82BL, cx, cz, 0);
			int n = (int) Math.floor(m * m * 8 + (h0 >>> 11) * 0x1.0p-53);
			if (n <= 0) {
				return NONE;
			}
			Tree[] out = new Tree[n];
			int k = 0;
			for (int i = 0; i < n; i++) {
				long h = mix(seed ^ 0x3C6EF372FE94F82BL, cx, cz, i + 1);
				int x = (cx << 4) | (int) (h & 15), z = (cz << 4) | (int) ((h >>> 4) & 15);
				col.setParamsUnchecked(col.params.at(x, z));
				if (Boolean.TRUE.equals(river.invoke(col, 0))) {
					continue;
				}
				double sf = number(surface.invoke(col, 0));
				int ground = (int) Math.floor(sf) + 1;
				if (ground < sea + 2) {
					continue; // the beach and the sea floor
				}
				WoodPalette wp = woodPalette(palette.invoke(col, ground));
				if (wp == null) {
					continue;
				}
				long bs = mix(seed, x, z, 7);
				float snow = snowY != null && sf >= sea ? Math.max(0f, Math.min(1f, (float) (number(snowY.invoke(col, 0)) - sf))) : 0f;
				int wood = mats.idOf(wp.woodBlock(bs).defaultBlockState());
				out[k++] = new Tree(x, z, ground, BUSH, 0f, mats.idOf(wp.leavesBlock(bs).defaultBlockState()), wood, wood, (float) m, snow);
			}
			return k == 0 ? NONE : java.util.Arrays.copyOf(out, k);
		} catch (Throwable e) {
			return NONE;
		}
	}

	private Tree[] compute(int cx, int cz) {
		ScriptedColumn col = column.get();
		MaterialRegistry mats = MaterialRegistry.get();
		Tree[] out = new Tree[4];
		int n = 0;
		for (int k = 0; k < 4; k++) {
			long h = mix(seed ^ 0x5DEECE66DL, cx, cz, k);
			int x = (cx << 4) | (int) (h & 15), z = (cz << 4) | (int) ((h >>> 4) & 15);
			try {
				col.setParamsUnchecked(col.params.at(x, z));
				float f = number(foliage.invoke(col, 0));
				if (!(f > 0f) || Boolean.TRUE.equals(river.invoke(col, 0))) {
					continue;
				}
				int ground = (int) Math.floor(number(surface.invoke(col, 0))) + 1;
				if (ground < sea + 4) {
					continue; // beaches and sea floor grow no trees
				}
				Object pv = palette.invoke(col, ground);
				WoodPalette wp = woodPalette(pv);
				if (wp == null) {
					continue;
				}
				int kind = kindOf(wp);
				if (kind == 0) {
					continue;
				}
				float fa = Math.max(0f, number(rawFoliage.invoke(col, ground)));
				double u = Math.max(((h >>> 12) & 0xFFFFFF) / (double) (1 << 24), 1.0 / 256.0);
				float e = (float) (-Math.log(u) / Math.log(2));
				float height = heightOf(kind, fa, e);
				long bs = mix(seed, x, z, 7);
				int leaves = mats.idOf(wp.leavesBlock(bs).defaultBlockState());
				int log = mats.idOf(wp.logBlock(bs).defaultBlockState());
				int wood = mats.idOf(wp.woodBlock(bs).defaultBlockState());
				// snow on the tree's tops: Big Globe's chance snow_y - surface (0 under the sea level)
				double sf = number(surface.invoke(col, 0));
				float snow = 0f;
				if (snowY != null && sf >= sea) {
					snow = Math.max(0f, Math.min(1f, (float) (number(snowY.invoke(col, 0)) - sf)));
				}
				out[n++] = new Tree(x, z, ground, kind, height, leaves, log, wood, fa, snow);
			} catch (Throwable e) {
				// a column Big Globe cannot evaluate here: no tree
			}
		}
		return n == 0 ? NONE : java.util.Arrays.copyOf(out, n);
	}

	private static float number(Object o) {
		return o instanceof Number num ? num.floatValue() : Float.NaN;
	}

	@SuppressWarnings("unchecked")
	private static @Nullable WoodPalette woodPalette(Object v) {
		if (v instanceof WoodPalette p) {
			return p;
		}
		if (v instanceof builderb0y.bigglobe.scripting.wrappers.entries.WoodPaletteEntry e) {
			return e.entry.value();
		}
		if (v instanceof Holder<?> h && h.value() instanceof WoodPalette p) {
			return p;
		}
		return null;
	}

	/** the palette's natural tree feature's name (spruce, oak, jungle, ...), "" = none */
	static String speciesName(WoodPalette p) {
		var f = p.features.get("natural_surface");
		if (f == null) {
			return "";
		}
		String id = f.unwrapKey().map(k -> k.identifier().getPath()).orElse("");
		return id.substring(id.lastIndexOf('/') + 1);
	}

	/**
	 * harness: per species the nearest dense forest of it around (x0, z0) - a spiral of sample columns {@code step}
	 * apart out to {@code radius}, a hit is foliage >= 0.5 on dry ground with the same species 48 blocks around it.
	 * One line per species: name x z ground foliage.
	 */
	String findForests(int x0, int z0, int radius, int step) {
		ScriptedColumn col = column.get();
		java.util.Map<String, String> found = new java.util.TreeMap<>();
		int rings = radius / step;
		for (int r = 0; r <= rings && found.size() < 8; r++) {
			for (int i = -r; i <= r; i++) {
				for (int side = 0; side < 4; side++) {
					if (r == 0 && side > 0) {
						break;
					}
					int dx = side == 0 ? i : side == 1 ? r : side == 2 ? -i : -r;
					int dz = side == 0 ? -r : side == 1 ? i : side == 2 ? r : -i;
					if ((side == 1 || side == 3) && Math.abs(i) == r) {
						continue; // corners once
					}
					int x = x0 + dx * step, z = z0 + dz * step;
					String sp = forestAt(col, x, z, 0.5f);
					if (sp == null || found.containsKey(sp)) {
						continue;
					}
					boolean same = true;
					for (int k = 0; k < 4 && same; k++) {
						String n = forestAt(col, x + (k == 0 ? 48 : k == 1 ? -48 : 0), z + (k == 2 ? 48 : k == 3 ? -48 : 0), 0.3f);
						same = sp.equals(n);
					}
					if (same) {
						col.setParamsUnchecked(col.params.at(x, z));
						found.put(sp, String.format(java.util.Locale.ROOT, "%s %d %d %d %.2f", sp, x, z, (int) Math.floor(surfaceY(col)) + 1, foliageOf(col)));
					}
				}
			}
		}
		return "bgfind around " + x0 + " " + z0 + ":\n  " + String.join("\n  ", found.values()) + "\n" + grownTable();
	}

	/** the species of a forest column (foliage >= min, dry, above the beaches), else null */
	private @Nullable String forestAt(ScriptedColumn col, int x, int z, float min) {
		try {
			col.setParamsUnchecked(col.params.at(x, z));
			float f = number(foliage.invoke(col, 0));
			if (!(f >= min) || Boolean.TRUE.equals(river.invoke(col, 0))) {
				return null;
			}
			int ground = (int) Math.floor(number(surface.invoke(col, 0))) + 1;
			if (ground < sea + 4) {
				return null;
			}
			WoodPalette wp = woodPalette(palette.invoke(col, ground));
			String n = wp == null ? "" : speciesName(wp);
			return n.isEmpty() ? null : n;
		} catch (Throwable t) {
			return null;
		}
	}

	/** the crown kind from the palette's natural tree feature (by name), 0 = none */
	private static int kindOf(WoodPalette p) {
		String name = speciesName(p);
		return switch (name) {
			case "spruce", "dark_oak" -> CONE;
			case "birch" -> BIRCH;
			case "acacia" -> ACACIA;
			case "jungle" -> JUNGLE;
			case "" -> 0;
			default -> OAK; // oak, cherry, mangrove and anything else branching
		};
	}

	/**
	 * The first model's crowns (ellipsoids, cones; harness bgtrees still compares them with real chunks): leaf range of
	 * {@code t} over a column {@code d} blocks from its trunk (horizontally): {lo, hi} world y, or null when the crown
	 * does not reach it.
	 */
	static float @Nullable [] crown(Tree t, float d) {
		float hgt = t.height;
		switch (t.kind) {
			case CONE -> {
				// leaves from a quarter of the height up; radius shrinks linearly to ~0.7 at the top
				float r0 = hgt / 6f + 2f;
				float rTop = 0.7f;
				// r(fr) = r0 + (rTop - r0) * fr >= d  ->  fr <= (r0 - d) / (r0 - rTop)
				if (d > r0 * 0.75f + rTop * 0.25f) {
					return null;
				}
				float frMax = Math.min(1f, (r0 - d) / (r0 - rTop));
				return new float[] {t.ground + 0.25f * hgt, t.ground + frMax * hgt};
			}
			case OAK -> {
				return ellipsoid(t.ground + OAK_CENTER * hgt, OAK_RADIUS * hgt + 1f, OAK_HALF * hgt + 1f, d);
			}
			default -> {
				return ellipsoid(t.ground + NATURAL_CENTER * hgt, NATURAL_RADIUS * hgt + 1.5f, NATURAL_HALF * hgt + 1f, d);
			}
		}
	}

	private static float @Nullable [] ellipsoid(float cy, float a, float b, float d) {
		if (d >= a) {
			return null;
		}
		float dy = b * (float) Math.sqrt(1f - (d / a) * (d / a));
		return new float[] {cy - dy, cy + dy};
	}

	/** a tree's height by Big Globe's rule for its kind: foliage f at the tree, e = -log2(u) of a uniform draw (at most 8) */
	static float heightOf(int kind, float f, float e) {
		return switch (kind) {
			case CONE -> 12f + 12f * f * e;
			case BIRCH -> 12f + 6f * f * e;
			case ACACIA -> 8f + 4f * f * e;
			case JUNGLE -> 16f + 8f * f * e;
			default -> Math.min(4f + 4f * f * e, 24f);
		};
	}

	/**
	 * coarse levels: the share of ground the crowns cover where the forest has foliage f - 4 trees per chunk (Big Globe's
	 * dispatcher), each covering what grown trees of the kind cover on average (grownStats), overlapping at random
	 */
	static float cover(int kind, float f) {
		if (!(f > 0f) || kind == 0) {
			return 0f;
		}
		if (debugOldCanopy) {
			return oldCover(kind, f);
		}
		return (float) (1.0 - Math.exp(-4.0 / 256.0 * grownStats(kind, f)[0]));
	}

	/** coarse levels: the crown top over the ground there, the mean over the columns grown trees of the kind cover */
	static float typicalTop(int kind, float f) {
		return debugOldCanopy ? oldTypicalTop(kind, f) : grownStats(kind, f)[1];
	}

	/** harness A/B (bgoldcanopy): the canopy from the ellipsoid crowns of the first model */
	static volatile boolean debugOldCanopy;

	private static float oldCover(int kind, float f) {
		float h = heightOf(kind, f, 1.44f);
		float r = switch (kind) {
			case CONE -> (h / 6f + 2f) * 0.75f;
			case OAK -> OAK_RADIUS * h + 1f;
			default -> NATURAL_RADIUS * h + 1.5f;
		};
		return (float) (1.0 - Math.exp(-4.0 / 256.0 * Math.PI * r * r));
	}

	private static float oldTypicalTop(int kind, float f) {
		float h = heightOf(kind, f, 1.44f);
		return switch (kind) {
			case CONE -> h * 0.85f;
			case OAK -> h * (OAK_CENTER + OAK_HALF * 0.6f);
			default -> h * (NATURAL_CENTER + NATURAL_HALF * 0.6f);
		};
	}

	/** per kind and foliage tenth: {ground under the crown (blocks), mean top of the crown over the ground}, measured once */
	private static final float[][][] GROWN = new float[6][11][];

	private static float[] grownStats(int kind, float f) {
		int b = Math.max(0, Math.min(10, Math.round(f * 10)));
		float[] s = GROWN[kind][b];
		if (s == null) {
			s = measureGrown(kind, b / 10f);
			GROWN[kind][b] = s; // two threads may both measure: the same numbers
		}
		return s;
	}

	/** 32 trees of the kind grown on flat ground with heights drawn as Big Globe draws them */
	private static float[] measureGrown(int kind, float f) {
		int n = 32;
		long area = 0;
		double top = 0;
		it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap cols = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
		for (int k = 0; k < n; k++) {
			Rng r = new Rng(mix(0x51ED270B27FB5E9DL, kind, k, Float.floatToIntBits(f)));
			float e = (float) (-Math.log(Math.max(r.next(), 1.0 / 256.0)) / Math.log(2));
			Tree t = new Tree(k * 256, 0, 0, kind, heightOf(kind, f, e), 1, 2, 3, f, 0f);
			cols.clear();
			grow(t, (x, y, z, mat, kd) -> {
				long c = pack(x, 0, z);
				if (y > cols.getOrDefault(c, Integer.MIN_VALUE)) {
					cols.put(c, y);
				}
			});
			area += cols.size();
			for (int v : cols.values()) {
				top += v + 1;
			}
		}
		return new float[] {area / (float) n, (float) (top / Math.max(1, area))};
	}

	/** harness: the grown crowns per kind at foliage 0.25 / 0.5 / 1 (area, top, cover) */
	static String grownTable() {
		StringBuilder sb = new StringBuilder("grown crowns (area blocks, top, cover) at foliage 0.25 / 0.5 / 1:");
		String[] names = {"", "oak", "cone", "birch", "acacia", "jungle"};
		for (int k = 1; k <= 5; k++) {
			sb.append("\n  ").append(names[k]);
			for (float f : new float[] {0.25f, 0.5f, 1f}) {
				float[] s = grownStats(k, f);
				sb.append(String.format(java.util.Locale.ROOT, "  %.0f %.1f %.2f", s[0], s[1], cover(k, f)));
			}
		}
		return sb.toString();
	}

	/** foliage of a column that is already set to its spot (the node's sample columns) */
	float foliageOf(ScriptedColumn col) {
		try {
			return number(foliage.invoke(col, 0));
		} catch (Throwable e) {
			return Float.NaN;
		}
	}

	/** crown kind and leaves material of a column already set to its spot: {kind, leaves, log}, kind 0 = none */
	int[] speciesOf(ScriptedColumn col, int y) {
		try {
			WoodPalette wp = woodPalette(palette.invoke(col, y));
			if (wp == null) {
				return new int[3];
			}
			int kind = kindOf(wp);
			long bs = mix(seed, col.x(), col.z(), 7);
			MaterialRegistry mats = MaterialRegistry.get();
			return new int[] {kind, kind == 0 ? 0 : mats.idOf(wp.leavesBlock(bs).defaultBlockState()), kind == 0 ? 0 : mats.idOf(wp.logBlock(bs).defaultBlockState())};
		} catch (Throwable e) {
			return new int[3];
		}
	}

	static long mix(long seed, long a, long b, long c) {
		long h = seed ^ (a * 0x9E3779B97F4A7C15L) ^ (b * 0xC2B2AE3D27D4EB4FL) ^ (c * 0x165667B19E3779F9L);
		h ^= h >>> 31;
		h *= 0x7FB5D329728EA185L;
		h ^= h >>> 27;
		h *= 0x81DADEF4BC2DD44DL;
		h ^= h >>> 33;
		return h;
	}

	// ---- grown model trees: Big Globe's own generators step by step, with this model's random numbers --------------
	// (data/bigglobe/bigglobe/custom_class/trees: ConeTreeGenerator for spruce and dark oak, SplitTreeGenerator for oak,
	// cherry and mangrove; NaturalTreeFeature with the configs of overworld/trees/natural/birch, jungle and acacia).
	// The real draws come from a random seeded inside Big Globe's delayed tree growth, so each tree here differs from
	// the real one at its spot, but it has the real one's build: trunk thickness, branching, crown shape and size.

	/** what a grown model tree places, by kind */
	static final int LEAF = 0, LOG = 1, SNOW = 2;

	/** receives a grown tree's blocks */
	interface Sink {
		void place(int x, int y, int z, int mat, int kind);
	}

	private static final double TAU = Math.PI * 2, SQRT_HALF = Math.sqrt(0.5), SQRT2 = Math.sqrt(2), GOLDEN = Math.PI * (3 - Math.sqrt(5));

	/** a small fast random (splitmix64), one per tree */
	static final class Rng {
		private long s;

		Rng(long seed) {
			s = seed;
		}

		long nextLong() {
			long z = s += 0x9E3779B97F4A7C15L;
			z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
			z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
			return z ^ (z >>> 31);
		}

		double next() {
			return (nextLong() >>> 11) * 0x1.0p-53;
		}

		double next(double lo, double hi) {
			return lo + (hi - lo) * next();
		}

		/** lo .. hi - 1 */
		int nextInt(int lo, int hi) {
			return lo + (int) Math.floorMod(nextLong(), (long) (hi - lo));
		}

		/** Big Globe's roundRandomly: floor(v + u) */
		int round(double v) {
			return (int) Math.floor(v + next());
		}

		boolean chance(double c) {
			return c > 0 && (c >= 1 || next() < c);
		}

		/** a normal draw from a table of its quantiles (an oak's crown takes tens of thousands: log/sin/cos were most of its time) */
		double gaussian() {
			return GAUSS[(int) (nextLong() >>> 52)];
		}
	}

	/** standard normal quantiles at (i + 0.5) / 4096 */
	private static final double[] GAUSS = new double[4096];

	static {
		for (int i = 0; i < GAUSS.length; i++) {
			GAUSS[i] = normalQuantile((i + 0.5) / GAUSS.length);
		}
	}

	/** inverse of the standard normal CDF (Acklam's rational approximation, |error| < 1.2e-9) */
	private static double normalQuantile(double p) {
		double[] a = {-3.969683028665376e+01, 2.209460984245205e+02, -2.759285104469687e+02, 1.383577518672690e+02, -3.066479806614716e+01, 2.506628277459239e+00};
		double[] b = {-5.447609879822406e+01, 1.615858368580409e+02, -1.556989798598866e+02, 6.680131188771972e+01, -1.328068155288572e+01};
		double[] c = {-7.784894002430293e-03, -3.223964580411365e-01, -2.400758277161838e+00, -2.549732539343734e+00, 4.374664141464968e+00, 2.938163982698783e+00};
		double[] d = {7.784695709041462e-03, 3.224671290700398e-01, 2.445134137142996e+00, 3.754408661907416e+00};
		if (p < 0.02425) {
			double q = Math.sqrt(-2 * Math.log(p));
			return (((((c[0] * q + c[1]) * q + c[2]) * q + c[3]) * q + c[4]) * q + c[5]) / ((((d[0] * q + d[1]) * q + d[2]) * q + d[3]) * q + 1);
		}
		if (p > 1 - 0.02425) {
			return -normalQuantile(1 - p);
		}
		double q = p - 0.5, r = q * q;
		return (((((a[0] * r + a[1]) * r + a[2]) * r + a[3]) * r + a[4]) * r + a[5]) * q / (((((b[0] * r + b[1]) * r + b[2]) * r + b[3]) * r + b[4]) * r + 1);
	}

	/** one tree's own blocks while it grows (position -> material << 2 | kind), per thread */
	private static final ThreadLocal<it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap> GROWING = ThreadLocal
		.withInitial(it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap::new);

	/** grown model trees, packed (a big oak takes a few ms to grow and reaches 2-4 level-0 nodes), most recent last */
	private final java.util.LinkedHashMap<Long, int[]> grownCache = new java.util.LinkedHashMap<>(1024, 0.75f, true);
	private long grownInts;
	/** cache budget: ints, 4 bytes each (32 MB) */
	private static final long GROWN_BUDGET = 8_000_000L;

	/**
	 * grow(), remembered: a block per int (x, z offsets from the trunk 7 bits each, y over the ground 9 bits, which of the
	 * tree's materials 2 bits); trees reaching further than that are grown each time
	 */
	void growCached(Tree t, Sink out) {
		long key = pack(t.x, t.ground, t.z) ^ t.kind * 0x9E3779B97F4A7C15L; // a bush may share its spot with a tree
		int[] c;
		synchronized (grownCache) {
			c = grownCache.get(key);
		}
		int snowId = MaterialRegistry.get().idOf(net.minecraft.world.level.block.Blocks.SNOW.defaultBlockState());
		if (c != null) {
			for (int v : c) {
				int m = v >>> 23;
				out.place(t.x + (v & 127) - 64, t.ground + ((v >>> 14) & 511) - 32, t.z + ((v >>> 7) & 127) - 64,
					m == 0 ? t.leaves : m == 1 ? t.log : m == 2 ? t.wood : snowId, m == 0 ? LEAF : m == 3 ? SNOW : LOG);
			}
			return;
		}
		it.unimi.dsi.fastutil.ints.IntArrayList enc = new it.unimi.dsi.fastutil.ints.IntArrayList();
		boolean[] fits = {true};
		grow(t, (x, y, z, mat, kind) -> {
			out.place(x, y, z, mat, kind);
			int dx = x - t.x + 64, dz = z - t.z + 64, dy = y - t.ground + 32;
			if (dx < 0 || dx > 127 || dz < 0 || dz > 127 || dy < 0 || dy > 511) {
				fits[0] = false;
				return;
			}
			int m = kind == SNOW ? 3 : kind == LEAF ? 0 : mat == t.log ? 1 : 2;
			enc.add(dx | dz << 7 | dy << 14 | m << 23);
		});
		if (!fits[0]) {
			return;
		}
		int[] packed = enc.toIntArray();
		synchronized (grownCache) {
			if (grownCache.put(key, packed) == null) {
				grownInts += packed.length;
			}
			var it = grownCache.entrySet().iterator();
			while (grownInts > GROWN_BUDGET && it.hasNext()) {
				grownInts -= it.next().getValue().length;
				it.remove();
			}
		}
	}

	/** the tree's blocks, the way its species' Big Globe generator lays them out */
	static void grow(Tree t, Sink out) {
		it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap b = GROWING.get();
		boolean big = b.size() > 4096;
		b.clear();
		if (big) {
			b.trim(1024); // after a big oak: walking a map still sized for it cost every small tree after it
		}
		Rng r = new Rng(mix(0x2545F4914F6CDD1DL, t.x, t.z, t.ground));
		switch (t.kind) {
			case CONE -> cone(t, r, b);
			case BIRCH, JUNGLE, ACACIA -> natural(t, r, b);
			case BUSH -> bush(t, r, b);
			default -> split(t, r, b);
		}
		if (t.snow > 0f) {
			// Big Globe's placeSnow / snow decorator: a snow layer over the tree's blocks that have air above them
			long[] keys = b.keySet().toLongArray();
			java.util.Arrays.sort(keys); // the same snow every time, whatever the map's order
			int snowId = MaterialRegistry.get().idOf(net.minecraft.world.level.block.Blocks.SNOW.defaultBlockState());
			for (long k : keys) {
				long above = pack(px(k), py(k) + 1, pz(k));
				if (!b.containsKey(above) && r.chance(t.snow)) {
					b.put(above, snowId << 2 | SNOW);
				}
			}
		}
		int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
		for (var it = b.long2IntEntrySet().fastIterator(); it.hasNext(); ) {
			var e = it.next();
			long k = e.getLongKey();
			int v = e.getIntValue(), x = px(k), z = pz(k);
			minX = Math.min(minX, x);
			maxX = Math.max(maxX, x);
			minZ = Math.min(minZ, z);
			maxZ = Math.max(maxZ, z);
			out.place(x, py(k), z, v >>> 2, v & 3);
		}
		if (t.ext.get() == Long.MIN_VALUE && minX <= maxX) {
			// the same numbers whoever writes them
			t.ext.set((minX - t.x) & 0xFFFFL | ((maxX - t.x) & 0xFFFFL) << 16 | ((minZ - t.z) & 0xFFFFL) << 32 | ((long) (maxZ - t.z) & 0xFFFFL) << 48);
		}
	}

	/**
	 * A kind's grown tree of one height, layer by layer over its ground (index = blocks above it): how far out its crown
	 * fills the layer, and the radius of a disc as large as its wood - the coarse levels (2- and 4-block voxels) draw
	 * these discs around each trunk: the kind's shape at a fraction of growing every tree
	 */
	record Profile(float[] totalR, float[] woodR, float maxR) {
	}

	private static final ConcurrentHashMap<Integer, Profile> PROFILES = new ConcurrentHashMap<>();

	/** the profile of the kind's trees of about this height (4-block steps), measured once from 16 grown trees */
	static Profile profile(int kind, float height) {
		int hb = Math.max(1, Math.round(height / 4f));
		return PROFILES.computeIfAbsent(kind << 16 | hb, k -> measureProfile(kind, hb * 4f));
	}

	private static Profile measureProfile(int kind, float height) {
		// split trees (oak) reach about 3.4 times their height: each branch is 0.7 as long as the one it grows from
		int n = 16, len = (int) Math.ceil(height * (kind == OAK ? 3.6f : 1.2f)) + 16, rings = MAX_SPREAD + 8;
		// per layer and 1-block ring around the trunk: blocks there; and wood per layer
		double[] ring = new double[len * rings], wood = new double[len];
		for (int k = 0; k < n; k++) {
			Tree t = new Tree(k * 256, 0, 0, kind, height, 1, 2, 3, 0.5f, 0f);
			grow(t, (x, y, z, mat, kd) -> {
				if (y >= 0 && y < len && kd != SNOW) {
					double dx = x + 0.5 - (t.x + 0.5), dz = z + 0.5 - (t.z + 0.5);
					ring[y * rings + Math.min(rings - 1, (int) Math.sqrt(dx * dx + dz * dz))]++;
					if (kd == LOG) {
						wood[y]++;
					}
				}
			});
		}
		// a layer's radius: out to the last ring the trees fill at least a third of (a sparse crown - random walks of
		// leaves - keeps its size, filled; the coarse voxels it falls into are mostly leaves too), at least a disc as
		// large as its blocks (crowns off the trunk's axis - oaks lean - fill no ring that well)
		float[] totalR = new float[len], woodR = new float[len];
		float maxR = 0;
		for (int y = 0; y < len; y++) {
			int last = -1;
			double all = 0;
			for (int r = rings - 1; r >= 0; r--) {
				double area = Math.PI * ((r + 1) * (r + 1) - r * r);
				all += ring[y * rings + r];
				if (last < 0 && ring[y * rings + r] / n / area >= 1.0 / 3.0) {
					last = r;
				}
			}
			totalR[y] = (float) Math.max(last + 1, Math.sqrt(all / n / Math.PI));
			woodR[y] = (float) Math.sqrt(wood[y] / n / Math.PI);
			maxR = Math.max(maxR, totalR[y]);
		}
		return new Profile(totalR, woodR, maxR);
	}

	/** a log replaces leaves; leaves only go where nothing of the tree is yet (Big Globe places logs first) */
	private static void put(it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap b, Tree t, int x, int y, int z, int mat, int kind) {
		if (y < t.ground) {
			return; // the ground: Big Globe's trees only replace what can be replaced (dirt under a trunk stays ground)
		}
		long k = pack(x, y, z);
		if (kind == LOG) {
			b.put(k, mat << 2 | LOG);
		} else {
			b.putIfAbsent(k, mat << 2 | kind);
		}
	}

	/** a block position packed the way BlockPos.asLong packs it (x, z 26 bits, y 12), without loading its class */
	static long pack(int x, int y, int z) {
		return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFF);
	}

	static int px(long k) {
		return (int) (k >> 38);
	}

	static int py(long k) {
		return (int) (k << 52 >> 52);
	}

	static int pz(long k) {
		return (int) (k << 26 >> 38);
	}

	private static double mixLinear(double a, double b, double f) {
		return a + (b - a) * f;
	}

	/**
	 * ConeTreeGenerator (spruce, dark oak): a trunk tapering from height / 12 to 0.7, discs of leaves from a quarter of
	 * the height up whose radius shrinks from 2 * trunk + 2 to 0.7 and whose centre spirals by the golden angle, and
	 * short branches through the lower crown
	 */
	private static void cone(Tree t, Rng r, it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap b) {
		double cx = t.x + r.next(), cz = t.z + r.next();
		double h = t.height, bottomR = h / 12.0;
		int minY = t.ground, maxY = t.ground + Math.max(1, r.round(h));
		double gs = Math.sin(GOLDEN), gc = Math.cos(GOLDEN);
		double ba = r.next() * TAU, bs = Math.sin(ba), bc = Math.cos(ba);
		double la = r.next() * TAU, ls = Math.sin(la), lc = Math.cos(la);
		for (int y = maxY; y >= minY; y--) {
			double fr = (y - minY) / (double) (maxY - minY);
			double logR = mixLinear(bottomR, SQRT_HALF, fr), leafR = mixLinear(bottomR * 2 + 2, SQRT_HALF, fr);
			double off = 1 - fr, lx = cx + lc * off, lz = cz + ls * off;
			double branchR = leafR - off - SQRT2;
			if (branchR > 0 && fr > 0.25 + 1.0 / (maxY - minY)) {
				int n = r.round(branchR);
				for (int k = 0; k < n; k++) {
					double rcp = 1.0 / Math.max(Math.abs(bs), Math.abs(bc)), ax = bc * rcp, az = bs * rcp, x = cx, z = cz;
					for (double dist = 0; dist <= branchR; x += ax, z += az, dist += rcp) {
						put(b, t, (int) Math.floor(x), y, (int) Math.floor(z), t.wood, LOG);
					}
					double nc = bc * gc - bs * gs, ns = bc * gs + bs * gc;
					bc = nc;
					bs = ns;
				}
			}
			double iterR = Math.max(logR, leafR + off);
			for (int z = (int) Math.floor(cz - iterR); z <= (int) Math.ceil(cz + iterR); z++) {
				for (int x = (int) Math.floor(cx - iterR); x <= (int) Math.ceil(cx + iterR); x++) {
					double tx = x + 0.5 - cx, tz = z + 0.5 - cz;
					if (y < maxY && tx * tx + tz * tz < logR * logR) {
						put(b, t, x, y, z, t.log, LOG);
					} else if (fr >= 0.25) {
						double qx = x + 0.5 - lx, qz = z + 0.5 - lz;
						if (qx * qx + qz * qz < leafR * leafR) {
							put(b, t, x, y, z, t.leaves, LEAF);
						}
					}
				}
			}
			double nc = lc * gc - ls * gs, ns = lc * gs + ls * gc;
			lc = nc;
			ls = ns;
		}
	}

	/**
	 * SplitTreeGenerator (oak, cherry, mangrove): a thick slanted trunk (radius height / 4) that splits into 1-3 branches,
	 * each about half as long, again and again; where a branch gets shorter than a block a cloud of leaves (gaussian,
	 * height^0.25 wide) grows at its end
	 */
	private static void split(Tree t, Rng r, it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap b) {
		double slant = r.next() * TAU, slantR = r.next() * 0.25;
		double x1 = t.x + r.next(), y1 = t.ground, z1 = t.z + r.next();
		double h = t.height;
		double x2 = x1 + h * Math.cos(slant) * slantR, y2 = y1 + h, z2 = z1 + h * Math.sin(slant) * slantR;
		double r1 = h * 0.25;
		splitBranch(t, r, b, x1, y1, z1, r1, x2, y2, z2, r1 * 0.75 + 0.25, Math.sqrt(Math.sqrt(h)), 0);
	}

	private static void splitBranch(Tree t, Rng r, it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap b, double x1, double y1, double z1, double r1, double x2,
		double y2, double z2, double r2, double leafR, int level) {
		capsule(t, b, x1, y1, z1, r1, x2, y2, z2, r2);
		double dx = x2 - x1, dy = y2 - y1, dz = z2 - z1, dr = Math.sqrt(dx * dx + dy * dy + dz * dz);
		if (dr >= 1.0 && level < 16) {
			dx /= dr;
			dy /= dr;
			dz /= dr;
			double lat = r.next(-1, 1), lon = r.next() * TAU, cyl = Math.sqrt(1 - lat * lat);
			double ox = Math.cos(lon) * cyl, oy = lat, oz = Math.sin(lon) * cyl;
			double dot = dx * ox + dy * oy + dz * oz;
			ox -= dot * dx;
			oy -= dot * dy;
			oz -= dot * dz;
			double or = Math.sqrt(ox * ox + oy * oy + oz * oz);
			if (or < 1e-9) {
				or = 1;
			}
			ox /= or;
			oy /= or;
			oz /= or;
			// Big Globe's side vector, as written there
			double sx = dy * oz - dz * oy, sy = dz * ox - dx * oz, sz = dz * oy - dy * ox;
			int count = r.nextInt(1, 4);
			for (int k = 0; k < count; k++) {
				double sn = Math.sin(k * TAU / count), cs = Math.cos(k * TAU / count);
				double x3 = dx + ox * cs + sx * sn, y3 = dy + oy * cs + sy * sn + 0.25, z3 = dz + oz * cs + sz * sn;
				double r3 = SQRT_HALF * dr / Math.sqrt(x3 * x3 + y3 * y3 + z3 * z3);
				splitBranch(t, r, b, x2, y2, z2, r2, x2 + x3 * r3, y2 + y3 * r3, z2 + z3 * r3, r2 * 0.75 + 0.25, leafR, level + 1);
			}
		} else {
			int n = r.round(leafR * leafR * leafR * 32);
			for (int k = 0; k < n; k++) {
				int bx = (int) Math.round(x2 + r.gaussian() * leafR), by = (int) Math.round(y2 + r.gaussian() * leafR),
					bz = (int) Math.round(z2 + r.gaussian() * leafR);
				put(b, t, bx, by, bz, t.leaves, LEAF);
			}
		}
	}

	/** SplitTreeGenerator.queueBranchBlocks: wood where a block is within the branch's (tapering) radius of its axis */
	private static void capsule(Tree t, it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap b, double x1, double y1, double z1, double r1, double x2, double y2,
		double z2, double r2) {
		double dx = x2 - x1, dy = y2 - y1, dz = z2 - z1, len2 = dx * dx + dy * dy + dz * dz;
		double inv = len2 > 0 ? 1.0 / len2 : 0;
		int minX = (int) Math.floor(Math.min(x1 - r1, x2 - r2)) + 1, minY = (int) Math.floor(Math.min(y1 - r1, y2 - r2));
		int minZ = (int) Math.floor(Math.min(z1 - r1, z2 - r2)) + 1;
		int maxX = (int) Math.ceil(Math.max(x1 + r1, x2 + r2)) - 1, maxY = (int) Math.ceil(Math.max(y1 + r1, y2 + r2)) - 1;
		int maxZ = (int) Math.ceil(Math.max(z1 + r1, z2 + r2)) - 1;
		for (int z = minZ; z <= maxZ; z++) {
			for (int x = minX; x <= maxX; x++) {
				for (int y = maxY; y >= Math.max(minY, t.ground); y--) {
					double rx = x - x1, ry = y - y1, rz = z - z1;
					double d = Math.max(0, Math.min(1, (rx * dx + ry * dy + rz * dz) * inv));
					double px = rx - dx * d, py = ry - dy * d, pz = rz - dz * d;
					double th = mixLinear(r1, r2, d);
					if (px * px + py * py + pz * pz < th * th) {
						put(b, t, x, y, z, t.wood, LOG);
					}
				}
			}
		}
	}

	/**
	 * NaturalTreeFeature (birch, jungle, acacia): a straight trunk (radius height * 1/16 or 3/32 at the base down to a
	 * block at the top), branches from a start height up - so many per block of trunk, each turned by the next step of a
	 * van der Corput sequence, as long as the species' length rule says - with random walks of leaves around every
	 * branch block and the trunk's top, a leaf here and there next to the trunk
	 */
	private static void natural(Tree t, Rng r, it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap b) {
		double thick, start0, start1, cpl0, cpl1, adjacent;
		switch (t.kind) {
			case BIRCH -> {
				thick = 0.0625;
				start0 = 0.25;
				start1 = 0.5;
				cpl0 = 2;
				cpl1 = 4;
				adjacent = 0.25;
			}
			case JUNGLE -> {
				thick = 0.09375;
				start0 = 0;
				start1 = 0.25;
				cpl0 = 4;
				cpl1 = 8;
				adjacent = 0.5;
			}
			default -> {
				thick = 0.09375;
				start0 = 0.5;
				start1 = 0.75;
				cpl0 = 4;
				cpl1 = 8;
				adjacent = 0.25;
			}
		}
		double sx = t.x + r.next(-0.5, 0.5), sz = t.z + r.next(-0.5, 0.5);
		double height = t.height;
		int trunkH = Math.max(r.round(height), 4);
		double minT = Math.sqrt(sq(sx - Math.floor(sx + 0.5)) + sq(sz - Math.floor(sz + 0.5))) + 0.001;
		double baseR = Math.max(trunkH * thick, minT);
		// trunk, top layer first (Big Globe's order), with the trunk decorators per block
		for (int oy = trunkH; oy >= 0; oy--) {
			double fr = oy / (double) trunkH, rad = mixLinear(baseR, minT, fr);
			int y = t.ground + oy;
			for (int x = (int) Math.ceil(sx - rad); x <= (int) Math.floor(sx + rad); x++) {
				for (int z = (int) Math.ceil(sz - rad); z <= (int) Math.floor(sz + rad); z++) {
					if (sq(x - sx) + sq(z - sz) >= rad * rad) {
						continue;
					}
					put(b, t, x, y, z, t.log, LOG);
					if (oy == trunkH) {
						randomWalk(t, r, b, x, y, z, rad * 0.5 + 2);
					}
					if (r.chance(adjacent)) {
						int d = r.nextInt(0, 6);
						put(b, t, x + DX[d], y + DY[d], z + DZ[d], t.leaves, LEAF);
					}
					if (t.kind == JUNGLE && r.chance(0.125)) {
						// stubby branch: a piece of wood off the trunk wrapped in leaves
						int d = r.nextInt(0, 6), wx = x + DX[d], wy = y + DY[d], wz = z + DZ[d];
						if (!b.containsKey(pack(wx, wy, wz))) {
							put(b, t, wx, wy, wz, t.wood, LOG);
							for (int e = 0; e < 6; e++) {
								put(b, t, wx + DX[e], wy + DY[e], wz + DZ[e], t.leaves, LEAF);
							}
						}
					}
				}
			}
		}
		// branches
		double startFrac = r.next(start0, start1);
		int count = r.round(r.next(cpl0, cpl1) * height * (1 - startFrac));
		double startAngle = r.next() * TAU;
		boolean thickBranches = baseR >= 2.598076211353316;
		for (int i = 0; i < count; i++) {
			double bf = i / (double) count, tf = mixLinear(startFrac, 1, bf);
			double ty = t.ground + trunkH * tf, trunkR = mixLinear(baseR, minT, tf);
			double angle = startAngle, inc = Math.PI;
			for (int bits = i; ; inc *= 0.5) {
				if ((bits & 1) != 0) {
					angle += inc;
				}
				if ((bits >>>= 1) == 0) {
					break;
				}
			}
			double lf = switch (t.kind) {
				case BIRCH -> bf - bf * bf;
				case JUNGLE -> bf * 2 - (bf > 0.5 ? 1.5 : 0.75);
				default -> bf * r.next(1.5, 2.0);
			};
			double length = lf * trunkH * (1 - startFrac);
			r.nextLong(); // the branch's own seed (its height rule here has no randomness)
			if (!(length > 0)) {
				continue;
			}
			double nx = Math.cos(angle), nz = Math.sin(angle), walk = trunkR * 0.5 + 2;
			for (double off = r.next(); off <= length; off++) {
				double fl = off / length;
				double rise = t.kind == BIRCH ? fl * 0.25 : -0.25 * fl * fl;
				int bx = (int) Math.floor(sx + nx * off), by = (int) Math.floor(ty + rise * off), bz = (int) Math.floor(sz + nz * off);
				if (thickBranches) {
					// a thick branch: a ball of wood whose radius runs from the trunk's down to 0.87 at the tip
					double br = mixLinear(0.8660254037844386, trunkR, sq(1 - fl));
					int ir = (int) Math.ceil(br);
					for (int ex = -ir; ex <= ir; ex++) {
						for (int ey = -ir; ey <= ir; ey++) {
							for (int ez = -ir; ez <= ir; ez++) {
								if (ex * ex + ey * ey + ez * ez < br * br) {
									put(b, t, bx + ex, by + ey, bz + ez, t.wood, LOG);
								}
							}
						}
					}
				} else {
					put(b, t, bx, by, bz, t.wood, LOG);
				}
				randomWalk(t, r, b, bx, by, bz, walk);
			}
		}
	}

	private static final int[] DX = {-1, 1, 0, 0, 0, 0}, DY = {0, 0, -1, 1, 0, 0}, DZ = {0, 0, 0, 0, -1, 1};

	/** overworld/bush: a wood block on the ground in a mat of leaves 1-3 blocks round, a second layer over its middle */
	private static void bush(Tree t, Rng r, it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap b) {
		int y = t.ground;
		put(b, t, t.x, y, t.z, t.wood, LOG);
		double cx = r.next() - 0.5, cz = r.next() - 0.5, rh = r.next(1, 3), rv = r.next(1, 2), rcpH = 1 / rh, rcpV = 1 / rv;
		for (int z = (int) Math.ceil(cz - rh); z <= (int) Math.floor(cz + rh); z++) {
			for (int x = (int) Math.ceil(cx - rh); x <= (int) Math.floor(cx + rh); x++) {
				double d2 = sq((x - cx) * rcpH) + sq((z - cz) * rcpH);
				if (d2 >= 1) {
					continue;
				}
				put(b, t, t.x + x, y, t.z + z, t.leaves, LEAF);
				if (d2 + rcpV * rcpV < 1) {
					put(b, t, t.x + x, y + 1, t.z + z, t.leaves, LEAF);
				}
			}
		}
	}

	/** RandomWalkLeafDecorator: radius^3 walks of radius steps from the block, a leaf on each step where nothing is */
	private static void randomWalk(Tree t, Rng r, it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap b, int x0, int y0, int z0, double radius) {
		int walks = r.round(radius * radius * radius);
		for (int w = 0; w < walks; w++) {
			int x = x0, y = y0, z = z0, steps = r.round(radius);
			for (int s = 0; s < steps; s++) {
				int d = r.nextInt(0, 6);
				x += DX[d];
				y += DY[d];
				z += DZ[d];
				put(b, t, x, y, z, t.leaves, LEAF);
			}
		}
	}

	private static double sq(double v) {
		return v * v;
	}

	// ---- forest blocks into a node's voxels (the exact forest and the grown model alike) ----------------------------

	/**
	 * A forest's blocks (Big Globe's exact forest, or grown model trees) into one node's voxels, by the rule real chunks
	 * are reduced with: a voxel is the forest's where at least half its blocks are, showing its block (level 0) or the
	 * material most of them are (coarser). Two additions for trees: where a trunk runs through a coarser voxel it stays
	 * there (a one-block trunk is a quarter of a 2-block voxel: the rule alone left the crowns floating from level 1 up),
	 * and plants (vines) keep the light of the air they hang in. Terrain is never replaced.
	 */
	static final class VoxelForest {
		private final int s, x0, z0, voxelBottom, h;
		/** the exact forest: a later block at a position replaces the earlier (the forest's own order); model trees: the first stays, logs win */
		private final boolean laterWins;
		private final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap blocks = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
		/** voxels the forest took (padded node index), for the light under it */
		private final it.unimi.dsi.fastutil.ints.IntArrayList written = new it.unimi.dsi.fastutil.ints.IntArrayList();
		/**
		 * a block of the forest lay above the volume (R83): a band volume dropped it silently - a crown's sparse top past
		 * the band's two empty guard rows left the tree cut flat. The caller then builds the node at full height
		 */
		boolean over;

		VoxelForest(int s, int x0, int z0, int voxelBottom, int h, boolean laterWins) {
			this.s = s;
			this.x0 = x0;
			this.z0 = z0;
			this.voxelBottom = voxelBottom;
			this.h = h;
			this.laterWins = laterWins;
		}

		/** is (x, z) in the node's padded columns */
		boolean covers(int x, int z) {
			int i = Math.floorDiv(x - x0, s) + 1, j = Math.floorDiv(z - z0, s) + 1;
			return i >= 0 && j >= 0 && i < dev.extremehorizons.data.NodeVolume.P && j < dev.extremehorizons.data.NodeVolume.P;
		}

		/** a forest block; material 0 = removed again */
		void add(int x, int y, int z, int mat, int kind) {
			int py = Math.floorDiv(y, s) - voxelBottom;
			if (py < 0 || py >= h || !covers(x, z)) {
				if (py >= h && mat != 0 && covers(x, z)) {
					over = true;
				}
				return;
			}
			long k = pack(x, y, z);
			int v = mat << 2 | kind;
			if (laterWins || kind == LOG) {
				blocks.put(k, v);
			} else {
				blocks.putIfAbsent(k, v);
			}
		}

		/** coarse model trees: one voxel straight away (the first tree's stays; never over terrain) */
		void setVoxel(int[] data, int idx, int mat, int tint) {
			int old = data[idx], om = dev.extremehorizons.data.Voxel.material(old);
			if (om != 0 && MaterialRegistry.get().classOf(om) == MaterialRegistry.CLASS_OPAQUE) {
				return; // terrain, or an earlier tree's voxel
			}
			data[idx] = MaterialRegistry.get().voxel(mat, tint, 0);
			written.add(idx);
		}

		/** after setVoxel: the light under the trees */
		void finish(int[] data, int[] colTopRow) {
			shade(data, colTopRow);
		}

		/** the forest into the node's voxels (tinted per column), then the light under it */
		void write(int[] data, int[] colTint, int[] colTopRow) {
			MaterialRegistry mats = MaterialRegistry.get();
			int P = dev.extremehorizons.data.NodeVolume.P, plane = dev.extremehorizons.data.NodeVolume.PLANE;
			it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap count = new it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap(),
				logs = new it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap(), topY = new it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap(),
				topMat = new it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap(), logMat = new it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap();
			// coarse levels: votes per (voxel, material)
			it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap votes = s > 1 ? new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap() : null;
			for (var e : blocks.long2IntEntrySet()) {
				int v = e.getIntValue(), mat = v >>> 2, kind = v & 3;
				if (mat == 0 || (s > 1 && mats.classOf(mat) == MaterialRegistry.CLASS_PLANT)) {
					continue; // removed; plants are drawn at level 0 only
				}
				long k = e.getLongKey();
				int x = px(k), y = py(k), z = pz(k);
				int i = Math.floorDiv(x - x0, s) + 1, j = Math.floorDiv(z - z0, s) + 1, py = Math.floorDiv(y, s) - voxelBottom;
				int idx = j * P + i + py * plane;
				count.addTo(idx, 1);
				if (kind == LOG) {
					logs.addTo(idx, 1);
					logMat.put(idx, mat);
				}
				if (y >= topY.getOrDefault(idx, Integer.MIN_VALUE)) {
					topY.put(idx, y);
					topMat.put(idx, mat);
				}
				if (votes != null) {
					votes.addTo((long) idx << 24 | mat, 1);
				}
			}
			it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap best = null, bestN = null;
			if (votes != null) {
				best = new it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap();
				bestN = new it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap();
				for (var e : votes.long2IntEntrySet()) {
					int idx = (int) (e.getLongKey() >>> 24), mat = (int) (e.getLongKey() & 0xFFFFFF), n = e.getIntValue();
					int bn = bestN.getOrDefault(idx, 0);
					// most blocks wins; a tie goes to the top block's material (what is seen from above)
					if (n > bn || n == bn && mat == topMat.get(idx)) {
						bestN.put(idx, n);
						best.put(idx, mat);
					}
				}
			}
			int need = Math.max(1, s * s * s / 2);
			byte[] cls = mats.classes();
			for (var e : count.int2IntEntrySet()) {
				int idx = e.getIntKey(), n = e.getIntValue();
				boolean trunk = s > 1 && logs.get(idx) >= s;
				if (n < need && !trunk) {
					continue;
				}
				int old = data[idx], om = dev.extremehorizons.data.Voxel.material(old);
				byte k = om == 0 ? MaterialRegistry.CLASS_AIR : om < cls.length ? cls[om] : MaterialRegistry.CLASS_OPAQUE;
				if (k == MaterialRegistry.CLASS_OPAQUE) {
					continue; // terrain stays (trees only replace air, plants and water)
				}
				int mat = s == 1 ? topMat.get(idx) : n < need ? logMat.get(idx) : best.get(idx);
				int c = idx % plane;
				data[idx] = mats.classOf(mat) == MaterialRegistry.CLASS_PLANT
					? (mats.voxel(mat, colTint[c], 0) & dev.extremehorizons.data.Voxel.SURFACE_MASK) | (old & dev.extremehorizons.data.Voxel.LIGHT_MASK)
					: mats.voxel(mat, colTint[c], 0);
				written.add(idx);
			}
			shade(data, colTopRow);
		}

		/**
		 * Sky light under the trees. Real chunks are lit by vanilla's light engine: sky light loses one per leaf block,
		 * one per block further down once it is below 15, and spreads sideways from open sky one less per block - the
		 * ground, trunks and undersides under a closed canopy are dark. The node's air was all full sky; the voxels around
		 * the forest get that light here (never more than they had).
		 */
		private void shade(int[] data, int[] colTopRow) {
			if (written.isEmpty()) {
				return;
			}
			MaterialRegistry mats = MaterialRegistry.get();
			int P = dev.extremehorizons.data.NodeVolume.P, plane = dev.extremehorizons.data.NodeVolume.PLANE;
			int hi = -1, lo = Integer.MAX_VALUE;
			for (int n = 0; n < written.size(); n++) {
				int idx = written.getInt(n);
				hi = Math.max(hi, idx / plane);
				lo = Math.min(lo, colTopRow[idx % plane] + 1);
			}
			lo = Math.max(0, Math.max(lo, hi - 160 / s));
			if (hi < lo) {
				return;
			}
			int bh = hi - lo + 1;
			// per band voxel: its light, -1 where light does not pass (logs, the ground). Leaves and water pass it on like
			// air does - one less per block in every direction (vanilla: opacity 1) - only full sky does not fall through
			// them undimmed; their own value is not written (their faces take the air's)
			int[] L = new int[P * P * bh];
			boolean[] dim = new boolean[L.length];
			byte[] cls = mats.classes();
			for (int c = 0; c < P * P; c++) {
				int light = 15;
				for (int py = hi; py >= lo; py--) {
					int b = (py - lo) * P * P + c;
					int v = data[c + py * plane], m = dev.extremehorizons.data.Voxel.material(v);
					byte k = m == 0 ? MaterialRegistry.CLASS_AIR : m < cls.length ? cls[m] : MaterialRegistry.CLASS_OPAQUE;
					if (k == MaterialRegistry.CLASS_OPAQUE || k == MaterialRegistry.CLASS_WATER) {
						boolean dims = k == MaterialRegistry.CLASS_WATER || (mats.flagsOf(m) & MaterialRegistry.FLAG_LEAVES) != 0;
						if (dims && py > colTopRow[c]) {
							light = Math.max(0, light - s);
							L[b] = light;
							dim[b] = true;
							continue;
						}
						light = 0;
						L[b] = -1;
						if (py <= colTopRow[c]) {
							// the ground: nothing under it is ours
							for (int q = py - 1; q >= lo; q--) {
								L[(q - lo) * P * P + c] = -1;
							}
							break;
						}
						continue;
					}
					if (light < 15) {
						light = Math.max(0, light - s);
					}
					L[b] = light;
				}
			}
			// sideways (and up and down): one less per block, brightest first
			it.unimi.dsi.fastutil.ints.IntArrayList[] queue = new it.unimi.dsi.fastutil.ints.IntArrayList[16];
			for (int q = 0; q < 16; q++) {
				queue[q] = new it.unimi.dsi.fastutil.ints.IntArrayList();
			}
			for (int b = 0; b < L.length; b++) {
				if (L[b] > s) {
					queue[L[b]].add(b);
				}
			}
			int layer = P * P;
			for (int level = 15; level > s; level--) {
				it.unimi.dsi.fastutil.ints.IntArrayList qa = queue[level];
				for (int n = 0; n < qa.size(); n++) {
					int b = qa.getInt(n);
					if (L[b] != level) {
						continue;
					}
					int c = b % layer, ry = b / layer, i = c % P, j = c / P, next = level - s;
					for (int d = 0; d < 6; d++) {
						int ni = i + DX[d], nj = j + DZ[d], ny = ry + DY[d];
						if (ni < 0 || nj < 0 || ni >= P || nj >= P || ny < 0 || ny >= bh) {
							continue;
						}
						int nb = ny * layer + nj * P + ni;
						if (L[nb] >= 0 && L[nb] < next) {
							L[nb] = next;
							queue[next].add(nb);
						}
					}
				}
			}
			// stand-ins (the model, while the exact forest is computed) are not the real trees: their dense crowns over
			// another grove left near-black floors for a while (a cherry grove under model oaks). Not darker than 8 there
			int floor = laterWins ? 0 : 8;
			for (int b = 0; b < L.length; b++) {
				if (L[b] < 0 || dim[b]) {
					continue;
				}
				int idx = (b / layer + lo) * plane + b % layer;
				int v = data[idx];
				int lb = Math.max(L[b], floor);
				if (lb < dev.extremehorizons.data.Voxel.sky(v)) {
					data[idx] = (v & ~(0xF << dev.extremehorizons.data.Voxel.SKY_SHIFT)) | (lb << dev.extremehorizons.data.Voxel.SKY_SHIFT);
				}
			}
		}
	}
}
