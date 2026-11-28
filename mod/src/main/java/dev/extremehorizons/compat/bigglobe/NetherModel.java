package dev.extremehorizons.compat.bigglobe;

import builderb0y.bigglobe.chunkgen.BigGlobeScriptedChunkGenerator;
import builderb0y.bigglobe.chunkgen.scripted.BlockSegmentList;
import builderb0y.bigglobe.columns.scripted.ScriptedColumn;
import builderb0y.bigglobe.noise.Permuter;
import dev.extremehorizons.data.Levels;
import dev.extremehorizons.data.MaterialRegistry;
import dev.extremehorizons.data.NodeVolume;
import dev.extremehorizons.data.Voxel;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.lang.invoke.MethodHandle;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.ticks.BlackholeTickAccess;
import org.jspecify.annotations.Nullable;

/**
 * Big Globe's nether decoration on the coarse levels (1+), where the exact one (NetherDecor: the decorator over every
 * column's raw terrain) costs too much - a level-1 ring is three times the area of level 0, a level-2 ring twelve.
 * <ul>
 * <li>the lava sea's magma crust: exact - the decorator's own rule (lava_normal / lava_soul: inside a magma cell, a
 * lava source at lava_y - 1 becomes magma) on every sample column, from the same column values</li>
 * <li>the obsidian spires: exact - each block column's 1/2048 roll replayed with the decorator's seeds (the bubble's
 * decorator, its feature salt, lava_normal's), and the spire grown by Big Globe's own feature with its own seed</li>
 * <li>trees (crimson / warped fungi, pale oaks, charred trees) and glowstone: their spots modelled - on the node's
 * floors of the bubble's surface block (ceilings of base stone), as many per column as the decorator plants (its
 * draws: one sampled y per 32-block band, then its chances) - and each one grown by Big Globe's own feature with
 * the random its marker would grow it with, into the node's terrain, so they are Big Globe's trees, their shape,
 * height and blocks; where it has no room they give up, as the real ones do</li>
 * </ul>
 * What they place goes into the voxels by the rule real chunks are reduced with (a voxel is theirs where at least half
 * its blocks are; a trunk keeps its voxel).
 */
final class NetherModel {
	private static final long FEATURE_SALT = BigGlobeExactTrees.FEATURE_SALT, DELAYED_SALT = BigGlobeExactTrees.DELAYED_SALT;
	/** where the decorator places lava_normal / lava_soul: world trait lava_y (every bubble's lavaLevel, 64) */
	static final int LAVA_Y = 64;
	/**
	 * levels the trees are grown on: Big Globe's tree features are heavy (they were 35% of all LOD work on levels 1-3,
	 * profile 2026-10-17), and from level 2 on (4-block voxels) a fungus cap rarely fills half a voxel
	 */
	static final int TREES_MAX_LEVEL = 1;
	/** levels the glowstone blobs are grown on (12-192 blocks: from level 3 on, under half an 8-block voxel) */
	static final int GLOW_MAX_LEVEL = 2;
	/** levels the spires are rolled on (from 5 on, no spire fills half of a 32-block voxel) */
	static final int SPIRES_MAX_LEVEL = 4;

	private final BigGlobeScriptedChunkGenerator gen;
	private final ServerLevel level;
	private final long worldSeed;
	private final int minY, maxY;
	private final MethodHandle magmaCell, bubble, isCenter;
	private final ScriptedColumn.Params featureParams;
	private final ThreadLocal<ScriptedColumn> scratchColumn;
	private final @Nullable ConfiguredFeature<?, ?> spire, crimson, warped, paleOak, paleStump, eyeblossom, charred, glowExtra, glowNormal;
	private final int spireId, lavaNormalId, lavaSoulId, glowExtraId, glowNormalId;
	private final BlockState lava, soulLava, magma, soulMagma;

	/** harness */
	static final java.util.concurrent.atomic.LongAdder CRUSTS = new java.util.concurrent.atomic.LongAdder(), SPIRES = new java.util.concurrent.atomic.LongAdder(),
		TREE_SPOTS = new java.util.concurrent.atomic.LongAdder(), TREES_GROWN = new java.util.concurrent.atomic.LongAdder(), GLOW = new java.util.concurrent.atomic.LongAdder(),
		NANOS = new java.util.concurrent.atomic.LongAdder(), NODES = new java.util.concurrent.atomic.LongAdder();

	private NetherModel(BigGlobeScriptedChunkGenerator gen, ServerLevel level, int minY, int maxY, MethodHandle magmaCell, MethodHandle bubble, MethodHandle isCenter) {
		this.gen = gen;
		this.level = level;
		this.worldSeed = level.getSeed();
		this.minY = minY;
		this.maxY = maxY;
		this.magmaCell = magmaCell;
		this.bubble = bubble;
		this.isCenter = isCenter;
		this.featureParams = new ScriptedColumn.Params(gen, 0, 0, ScriptedColumn.ColumnUsage.FEATURES.normalHints());
		this.scratchColumn = ThreadLocal.withInitial(() -> gen.columnEntryRegistry.columnFactory.create(featureParams));
		var reg = level.registryAccess().lookupOrThrow(Registries.CONFIGURED_FEATURE);
		this.spire = feature(reg, "bigglobe:nether/obsidian_spire");
		this.crimson = feature(reg, "bigglobe:nether/trees/natural/crimson");
		this.warped = feature(reg, "bigglobe:nether/trees/natural/warped");
		this.paleOak = feature(reg, "bigglobe:nether/trees/natural/pale_oak");
		this.paleStump = feature(reg, "bigglobe:nether/trees/natural/pale_oak_stump");
		this.eyeblossom = feature(reg, "bigglobe:nether/huge_eyeblossom");
		this.charred = feature(reg, "bigglobe:nether/trees/natural/charred");
		this.glowExtra = feature(reg, "bigglobe:nether/glowstone/extra");
		this.glowNormal = feature(reg, "bigglobe:nether/glowstone/normal");
		this.spireId = Identifier.parse("bigglobe:nether/obsidian_spire").hashCode();
		this.lavaNormalId = Identifier.parse("bigglobe:nether/decorators/lava_normal").hashCode();
		this.lavaSoulId = Identifier.parse("bigglobe:nether/decorators/lava_soul").hashCode();
		this.glowExtraId = Identifier.parse("bigglobe:nether/glowstone/extra").hashCode();
		this.glowNormalId = Identifier.parse("bigglobe:nether/glowstone/normal").hashCode();
		this.lava = Blocks.LAVA.defaultBlockState();
		var soul = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getValue(Identifier.parse("bigglobe:soul_lava"));
		this.soulLava = soul.defaultBlockState();
		this.magma = Blocks.MAGMA_BLOCK.defaultBlockState();
		this.soulMagma = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getValue(Identifier.parse("bigglobe:soul_magma")).defaultBlockState();
	}

	private static @Nullable ConfiguredFeature<?, ?> feature(net.minecraft.core.Registry<ConfiguredFeature<?, ?>> reg, String id) {
		return reg.getValue(Identifier.parse(id));
	}

	static @Nullable NetherModel create(BigGlobeScriptedChunkGenerator gen, ServerLevel level, int minY, int maxY) {
		MethodHandle magma = null, bubble = null, center = null;
		for (ScriptedColumn.ColumnValueInfo info : ScriptedColumn.getColumnValues(gen.columnEntryRegistry).values()) {
			if (info == null) {
				continue;
			}
			switch (info.id().toString()) {
				case "bigglobe:nether/magma_cell" -> magma = info.getter();
				case "bigglobe:nether/bubble" -> bubble = info.getter();
				case "bigglobe:nether/is_center" -> center = info.getter();
				default -> {
				}
			}
		}
		if (magma == null || bubble == null || center == null) {
			return null;
		}
		return new NetherModel(gen, level, minY, maxY, magma, bubble, center);
	}

	private double hard(ScriptedColumn c) throws Throwable {
		return ((builderb0y.bigglobe.classes.VoronoiSampler) magmaCell.invoke(c, 0)).hardDistance();
	}

	private double soft(ScriptedColumn c) throws Throwable {
		return ((builderb0y.bigglobe.classes.VoronoiSampler) bubble.invoke(c, 0)).softDistance();
	}

	private boolean center(ScriptedColumn c) throws Throwable {
		return (Boolean) isCenter.invoke(c, 0);
	}

	/**
	 * the magma crust of the lava sea in one sample column (any level; the column made for the node, at (x, z)): the
	 * decorator's lava_normal / lava_soul rule, exactly
	 */
	void crust(ScriptedColumn col, BlockSegmentList list) {
		int y = LAVA_Y - 1;
		if (y < list.minY() || y >= list.maxY()) {
			return;
		}
		BlockState b = list.getBlockState(y);
		if (b == null || b != lava && b != soulLava) {
			return;
		}
		try {
			if (center(col) && hard(col) < 1.0 - soft(col)) {
				list.setBlockState(y, b == lava ? magma : soulMagma);
				CRUSTS.increment();
			}
		} catch (Throwable t) {
			throw new IllegalStateException("Big Globe nether column values", t);
		}
	}

	// ------------------------------------------------------------------ the coarse node's decoration

	/** what the bubble's decorator places, by biome (the nether's biome is its bubble type's: 2D, exact per column) */
	enum Kind {
		CRIMSON("crimson_forest", 32), WARPED("warped_forest", 32), PALE("pale_garden", 32), ASHEN("ashen_wastes", 32), WASTES("nether_wastes", 32),
		INFERNO("inferno", 16), VALLEY("valley_of_souls", 32);

		final String name;
		/** the decorator's band: one sampled y per this many blocks */
		final int band;
		final int decoratorHash;

		Kind(String name, int band) {
			this.name = name;
			this.band = band;
			this.decoratorHash = Identifier.parse("bigglobe:nether/decorators/" + name).hashCode();
		}
	}

	private static final Kind[] KINDS = Kind.values();

	static @Nullable Kind kind(@Nullable Holder<Biome> b) {
		if (b == null) {
			return null;
		}
		String p = b.unwrapKey().map(k -> k.identifier().getPath()).orElse("");
		for (Kind k : KINDS) {
			if (p.endsWith(k.name)) {
				return k;
			}
		}
		return null;
	}

	private @Nullable Kind kindAt(int x, int z) {
		ScriptedColumn col = scratchColumn.get();
		col.setParamsUnchecked(featureParams.at(x, z));
		return kind(biome(col));
	}

	/** the dispatcher runs the bubble's decorator in this column (is_center) */
	private boolean centerAt(int x, int z) {
		ScriptedColumn col = scratchColumn.get();
		col.setParamsUnchecked(featureParams.at(x, z));
		try {
			return center(col);
		} catch (Throwable t) {
			return false;
		}
	}

	private @Nullable Holder<Biome> biome(ScriptedColumn col) {
		if (gen.getBiomeSource() instanceof builderb0y.bigglobe.chunkgen.ScriptedColumnBiomeSource b) {
			return b.script.get(col, LAVA_Y).entry;
		}
		return gen.getBiomeSource().getNoiseBiome(col.x() >> 2, LAVA_Y >> 2, col.z() >> 2, level.getChunkSource().randomState().sampler());
	}

	/** the tree the decorator asks for on a floor of this surface block (null: none) and its chance per floor column */
	private static @Nullable Kind floorKind(BlockState s) {
		if (s.is(Blocks.CRIMSON_NYLIUM)) {
			return Kind.CRIMSON;
		}
		if (s.is(Blocks.WARPED_NYLIUM)) {
			return Kind.WARPED;
		}
		String p = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath();
		return p.equals("pale_netherrack") ? Kind.PALE : p.equals("ashen_netherrack") ? Kind.ASHEN : null;
	}

	/**
	 * chance per floor column that the decorator plants a tree: its sampled y lands on the air over the floor (1 in its
	 * band), then its chances - crimson / warped: 0.5 then 0.75 (the rest fungi as plants, grass); pale garden: always
	 * (pale oak 7/8, stump 3/32, huge eyeblossom 1/32); ashen wastes: 0.25 (charred)
	 */
	private static double treeChance(Kind k) {
		double hit = 1.0 / k.band;
		return switch (k) {
			case CRIMSON, WARPED -> hit * 0.5 * 0.75;
			case PALE -> hit;
			case ASHEN -> hit * 0.25;
			default -> 0;
		};
	}

	/** chance per ceiling column of a glowstone blob (the decorator's sampled y on the air under base stone, then its chance) */
	private static double glowChance(Kind k) {
		double hit = 1.0 / k.band;
		return switch (k) {
			case CRIMSON, WARPED, PALE -> hit / 16.0;
			case ASHEN -> hit / 32.0;
			case WASTES -> hit / 64.0;
			case INFERNO -> hit / 64.0;
			default -> 0;
		};
	}

	/** harness: the model's tree rate times this (calibration) */
	static volatile double treeScale = 1.0;

	private static long mix(long a, long b, long c, long d) {
		long h = a * 0x9E3779B97F4A7C15L ^ b * 0xC2B2AE3D27D4EB4FL ^ c * 0x165667B19E3779F9L ^ d * 0x27D4EB2F165667C5L;
		h ^= h >>> 31;
		h *= 0x94D049BB133111EBL;
		h ^= h >>> 29;
		h *= 0xBF58476D1CE4E5B9L;
		return h ^ h >>> 32;
	}

	private static double unit(long h) {
		return (h >>> 11) * 0x1.0p-53;
	}

	/** the salt the bubble decorator in column (x, z) gives what it places (ScriptedFeature: its first draw) */
	private long decoratorSalt(Kind k, int x, int z) {
		return new Permuter(Permuter.permute(worldSeed ^ FEATURE_SALT, k.decoratorHash, x, 0, z)).nextLong();
	}

	/**
	 * a coarse node (level 1+, under a roof) decorated: spires, glowstone, trees, into its voxels (colHolder: each
	 * column's biome where the node had it, colTint: its tint)
	 */
	void decorate(NodeVolume vol, int s, int x0, int z0, @Nullable Holder<Biome>[] colHolder, int[] colTint, java.util.@Nullable List<Object[]> exactSpots) {
		if (s < 2) {
			return;
		}
		if (exactSpots != null) {
			// level 1 with Big Globe's decoration pasted in already (spires, glowstone, crust): only its trees to grow
			growExact(vol, s, x0, z0, colTint, exactSpots);
			return;
		}
		long t0 = System.nanoTime();
		int lod = Integer.numberOfTrailingZeros(s);
		final int P = NodeVolume.P, PLANE = NodeVolume.PLANE;
		// each column's bubble: from the node's biomes, else every 4th column's own (bubbles are hundreds of blocks)
		Kind[] kinds = new Kind[P * P];
		for (int j = 0; j < P; j++) {
			for (int i = 0; i < P; i++) {
				Holder<Biome> h = colHolder[j * P + i];
				if (h != null) {
					kinds[j * P + i] = kind(h);
				}
			}
		}
		for (int j = 0; j < P; j += 4) {
			for (int i = 0; i < P; i += 4) {
				if (colHolder[j * P + i] != null) {
					continue;
				}
				Kind k = kindAt(x0 + (i - 1) * s + (s >> 1), z0 + (j - 1) * s + (s >> 1));
				for (int jj = j; jj < Math.min(P, j + 4); jj++) {
					for (int ii = i; ii < Math.min(P, i + 4); ii++) {
						if (colHolder[jj * P + ii] == null) {
							kinds[jj * P + ii] = k;
						}
					}
				}
			}
		}
		Stand stand = new Stand(vol, s, x0, z0);
		WorldGenLevel world = (WorldGenLevel) Proxy.newProxyInstance(WorldGenLevel.class.getClassLoader(), new Class<?>[] {WorldGenLevel.class}, stand);
		MaterialRegistry mats = MaterialRegistry.get();
		int span = Levels.sectionBlocks(lod);
		BigGlobeGrowFlag.set(true);
		try {
			BigGlobeGrowFlag.resetShared();
			if (lod <= SPIRES_MAX_LEVEL && spire != null) {
				spires(world, x0, z0, span, s, kinds);
			}
			if (lod <= GLOW_MAX_LEVEL) {
				int voxelBottom = vol.worldVoxelBottom(), h = vol.heightVoxels;
				int[] data = vol.data;
				// glowstone first (the decoration), then the trees (they grow later, around it)
				for (int pass = 0; pass < (lod <= TREES_MAX_LEVEL ? 2 : 1); pass++) {
					// the border columns too: the neighbour's trees there reach into this node (the same spots, from the
					// same world positions)
					for (int j = 0; j < P; j++) {
						for (int i = 0; i < P; i++) {
							int c = j * P + i;
							Kind ck = kinds[c];
							if (pass == 0 && (ck == null || glowChance(ck) <= 0)) {
								continue;
							}
							int bx = x0 + (i - 1) * s, bz = z0 + (j - 1) * s;
							for (int py = 1; py < h - 1; py++) {
								int m = Voxel.material(data[c + py * PLANE]);
								if (m == 0) {
									continue;
								}
								Kind k;
								double chance;
								if (pass == 1) {
									// a floor of a tree bubble's surface block, air over it
									if (Voxel.material(data[c + (py + 1) * PLANE]) != 0 || (k = floorKind(mats.stateOf(m))) == null) {
										continue;
									}
									chance = treeChance(k) * treeScale;
								} else {
									// a ceiling of base stone, air under it
									if (Voxel.material(data[c + (py - 1) * PLANE]) != 0 || !mats.stateOf(m).is(BlockTags.BASE_STONE_NETHER)) {
										continue;
									}
									k = ck;
									chance = glowChance(k);
								}
								int vy = (voxelBottom + py) * s;
								double expect = chance * s * s;
								long hh = mix(worldSeed, bx, vy, (long) bz << 1 | pass);
								int n = (int) expect + (unit(hh) < expect - (int) expect ? 1 : 0);
								for (int q = 0; q < n; q++) {
									long hq = mix(hh, q, 0x51ED27, 0x3C6EF3);
									int x = bx + (int) Math.floorMod(hq, (long) s), z = bz + (int) Math.floorMod(hq >>> 24, (long) s);
									if (!centerAt(x, z)) {
										continue; // no decorator in this column
									}
									if (pass == 0) {
										int y = vy - 1; // the air under the ceiling
										ConfiguredFeature<?, ?> g = k == Kind.CRIMSON || k == Kind.WARPED || k == Kind.INFERNO ? glowExtra : glowNormal;
										if (g != null && place(world, g, new BlockPos(x, y, z), nested(decoratorSalt(k, x, z), g == glowExtra ? glowExtraId : glowNormalId, x, y, z))) {
											GLOW.increment();
										}
										continue;
									}
									int y = vy + s; // on the floor
									ConfiguredFeature<?, ?> f = switch (k) {
										case CRIMSON -> crimson;
										case WARPED -> warped;
										case ASHEN -> charred;
										case PALE -> {
											double u = unit(mix(hq, 3, 5, 7));
											yield u < 0.875 ? paleOak : u < 0.875 + 0.125 * 0.25 ? eyeblossom : paleStump;
										}
										default -> null;
									};
									if (f == null) {
										continue;
									}
									TREE_SPOTS.increment();
									stand.recentCount = 0;
									BlockPos pos = new BlockPos(x, y, z);
									// the random its marker grows it with (positional): Big Globe's tree for this spot
									if (place(world, f, pos, RandomSource.create(Permuter.permute(worldSeed ^ DELAYED_SALT, pos))) && stand.recentCount > 0) {
										TREES_GROWN.increment();
									}
								}
							}
						}
					}
				}
			}
		} finally {
			BigGlobeGrowFlag.set(false);
			BigGlobeGrowFlag.resetShared();
		}
		stand.write(colTint);
		NODES.increment();
		NANOS.add(System.nanoTime() - t0);
	}

	/**
	 * the decoration's tree spots (its delayed features: {BlockPos long, ConfiguredFeature}) within a chunk of the node,
	 * grown in the order the nether forest grows them (by position) with the random their markers grow with, into the
	 * node's voxels
	 */
	private void growExact(NodeVolume vol, int s, int x0, int z0, int[] colTint, java.util.List<Object[]> spots) {
		long t0 = System.nanoTime();
		int span = Levels.sectionBlocks(Integer.numberOfTrailingZeros(s));
		java.util.List<Object[]> near = new java.util.ArrayList<>();
		for (Object[] o : spots) {
			long p = (Long) o[0];
			int x = BlockPos.getX(p), z = BlockPos.getZ(p);
			if (x >= x0 - 16 && x < x0 + span + 16 && z >= z0 - 16 && z < z0 + span + 16) {
				near.add(o);
			}
		}
		near.sort((a, b) -> Long.compare((Long) a[0], (Long) b[0]));
		Stand stand = new Stand(vol, s, x0, z0);
		WorldGenLevel world = (WorldGenLevel) Proxy.newProxyInstance(WorldGenLevel.class.getClassLoader(), new Class<?>[] {WorldGenLevel.class}, stand);
		BigGlobeGrowFlag.set(true);
		try {
			BigGlobeGrowFlag.resetShared();
			for (Object[] o : near) {
				BlockPos pos = BlockPos.of((Long) o[0]);
				TREE_SPOTS.increment();
				stand.recentCount = 0;
				if (place(world, (ConfiguredFeature<?, ?>) o[1], pos, RandomSource.create(Permuter.permute(worldSeed ^ DELAYED_SALT, pos))) && stand.recentCount > 0) {
					TREES_GROWN.increment();
				}
			}
		} finally {
			BigGlobeGrowFlag.set(false);
			BigGlobeGrowFlag.resetShared();
		}
		stand.write(colTint);
		NODES.increment();
		NANOS.add(System.nanoTime() - t0);
	}

	/** the random of a feature the decorator places (its salt, the feature, the position) */
	private RandomSource nested(long salt, int featureHash, int x, int y, int z) {
		return new Permuter(Permuter.permute(worldSeed ^ salt, featureHash, x, y, z)).mojang();
	}

	private boolean place(WorldGenLevel world, ConfiguredFeature<?, ?> f, BlockPos pos, RandomSource random) {
		@SuppressWarnings({"unchecked", "rawtypes"})
		ConfiguredFeature<net.minecraft.world.level.levelgen.feature.configurations.FeatureConfiguration, ?> cf = (ConfiguredFeature) f;
		try {
			return cf.feature().place(new FeaturePlaceContext<>(Optional.of(cf), world, gen, random, pos, cf.config()));
		} catch (RuntimeException e) {
			if (FAILS.incrementAndGet() <= 3) {
				dev.extremehorizons.ExtremeHorizons.LOG.warn("Big Globe nether feature for a coarse LOD failed at {}", pos, e);
			}
			return false;
		}
	}

	static final java.util.concurrent.atomic.AtomicLong FAILS = new java.util.concurrent.atomic.AtomicLong();

	/**
	 * the spires in the node's area, exactly: every block column's roll replayed as Big Globe draws it - the bubble
	 * decorator the dispatcher places at (x, 0, z) gives its salt, lava_normal / lava_soul at (x, lava_y, z) takes its
	 * own salt (first draw), then its 1/2048 chance - for each bubble kind in the node; a hit counts where the column
	 * is that bubble's and the decorator runs there (is_center), and the spire grows with its own seed
	 */
	private void spires(WorldGenLevel world, int x0, int z0, int span, int s, Kind[] kinds) {
		java.util.EnumSet<Kind> present = java.util.EnumSet.noneOf(Kind.class);
		for (Kind k : kinds) {
			if (k != null) {
				present.add(k);
			}
		}
		if (present.isEmpty()) {
			return;
		}
		for (int z = z0; z < z0 + span; z++) {
			for (int x = x0; x < x0 + span; x++) {
				for (Kind k : present) {
					long salt = decoratorSalt(k, x, z);
					Permuter p2 = new Permuter(Permuter.permute(worldSeed ^ salt, k == Kind.VALLEY ? lavaSoulId : lavaNormalId, x, LAVA_Y, z));
					long salt2 = p2.nextLong();
					if (!Permuter.nextChancedBoolean(p2, 1.0 / 2048.0)) {
						continue;
					}
					ScriptedColumn col = scratchColumn.get();
					col.setParamsUnchecked(featureParams.at(x, z));
					try {
						if (!center(col) || kind(biome(col)) != k) {
							continue;
						}
					} catch (Throwable t) {
						continue;
					}
					SPIRE_ROLLS.increment();
					if (place(world, spire, new BlockPos(x, LAVA_Y, z), nested(salt2, spireId, x, LAVA_Y, z))) {
						SPIRES.increment();
					}
				}
			}
		}
	}

	static final java.util.concurrent.atomic.LongAdder SPIRE_ROLLS = new java.util.concurrent.atomic.LongAdder();

	static String stats() {
		return String.format(java.util.Locale.ROOT,
			"nether coarse model: %d nodes, %.1f ms each, crusts %d, spires %d of %d rolls, tree spots %d grown %d, glowstone %d, failed %d, %d blocks placed, %d voxels written",
			NODES.sum(), NANOS.sum() / 1e6 / Math.max(1, NODES.sum()), CRUSTS.sum(), SPIRES.sum(), SPIRE_ROLLS.sum(), TREE_SPOTS.sum(), TREES_GROWN.sum(), GLOW.sum(),
			FAILS.get(), PLACED.sum(), WRITTEN.sum());
	}

	static final java.util.concurrent.atomic.LongAdder PLACED = new java.util.concurrent.atomic.LongAdder(), WRITTEN = new java.util.concurrent.atomic.LongAdder();

	/** the magma crust in block column (x, z) of a raw list (level 1, exactly): the decorator's rule where lava is there */
	void crustAt(int x, int z, BlockSegmentList list) {
		int y = LAVA_Y - 1;
		if (y < list.minY() || y >= list.maxY()) {
			return;
		}
		BlockState b = list.getBlockState(y);
		if (b == null || b != lava && b != soulLava) {
			return;
		}
		if (crustAt(x, z)) {
			list.setBlockState(y, b == lava ? magma : soulMagma);
			CRUSTS.increment();
		}
	}

	/** harness: the decorator's magma crust rule in column (x, z) (lava source at lava_y - 1 assumed) */
	boolean crustAt(int x, int z) {
		ScriptedColumn col = scratchColumn.get();
		col.setParamsUnchecked(featureParams.at(x, z));
		try {
			return center(col) && hard(col) < 1.0 - soft(col);
		} catch (Throwable t) {
			return false;
		}
	}

	/** harness: the spires a coarse node would have (exact rolls) in an area, as "x z" lines */
	java.util.List<BlockPos> spireRolls(int x0, int z0, int size) {
		java.util.List<BlockPos> out = new java.util.ArrayList<>();
		for (int z = z0; z < z0 + size; z++) {
			for (int x = x0; x < x0 + size; x++) {
				Kind k = kindAt(x, z);
				if (k == null) {
					continue;
				}
				long salt = decoratorSalt(k, x, z);
				Permuter p2 = new Permuter(Permuter.permute(worldSeed ^ salt, k == Kind.VALLEY ? lavaSoulId : lavaNormalId, x, LAVA_Y, z));
				p2.nextLong();
				if (!Permuter.nextChancedBoolean(p2, 1.0 / 2048.0)) {
					continue;
				}
				ScriptedColumn col = scratchColumn.get();
				col.setParamsUnchecked(featureParams.at(x, z));
				try {
					if (center(col)) {
						out.add(new BlockPos(x, LAVA_Y, z));
					}
				} catch (Throwable t) {
					// no
				}
			}
		}
		return out;
	}

	/**
	 * The coarse node as a world: each block reads its voxel's block (air where the voxel is air); what the features
	 * place is kept by position and voxelized at the end (write)
	 */
	private final class Stand implements InvocationHandler {
		private final NodeVolume vol;
		private final int s, x0, z0, voxelBottom;
		private final Long2IntOpenHashMap placed = new Long2IntOpenHashMap();
		int recentCount;

		Stand(NodeVolume vol, int s, int x0, int z0) {
			this.vol = vol;
			this.s = s;
			this.x0 = x0;
			this.z0 = z0;
			this.voxelBottom = vol.worldVoxelBottom();
			placed.defaultReturnValue(-1);
		}

		private int voxelIndex(int x, int y, int z) {
			int i = Math.floorDiv(x - x0, s) + 1, j = Math.floorDiv(z - z0, s) + 1, py = Math.floorDiv(y, s) - voxelBottom;
			if (i < 0 || j < 0 || i >= NodeVolume.P || j >= NodeVolume.P || py < 0 || py >= vol.heightVoxels) {
				return -1;
			}
			return py * NodeVolume.PLANE + j * NodeVolume.P + i;
		}

		BlockState state(BlockPos p) {
			int v = placed.get(p.asLong());
			if (v >= 0) {
				return Block.stateById(v);
			}
			if (p.getY() < minY || p.getY() >= maxY) {
				return Blocks.AIR.defaultBlockState();
			}
			int idx = voxelIndex(p.getX(), p.getY(), p.getZ());
			if (idx < 0) {
				return Blocks.AIR.defaultBlockState(); // past the node: unknown (a crown grows on, its blocks there are not kept)
			}
			int m = Voxel.material(vol.data[idx]);
			return m == 0 ? Blocks.AIR.defaultBlockState() : MaterialRegistry.get().stateOf(m);
		}

		boolean set(BlockPos p, BlockState st) {
			if (p.getY() < minY || p.getY() >= maxY || voxelIndex(p.getX(), p.getY(), p.getZ()) < 0) {
				return false;
			}
			placed.put(p.asLong(), Block.getId(st));
			recentCount++;
			PLACED.increment();
			return true;
		}

		/**
		 * what was placed into the voxels, by the rule real chunks are reduced with (RealOverlay): a voxel is solid where
		 * at least half its blocks are, its block the highest one inside - the highest plain one where glowing blocks are
		 * under half of them (a shroomlight under a cap's top does not light the whole voxel); plants count at level 0 only
		 */
		void write(int[] colTint) {
			if (placed.isEmpty()) {
				return;
			}
			MaterialRegistry mats = MaterialRegistry.get();
			int[] data = vol.data;
			int total = s * s * s;
			// per voxel: {solid, glowing, highest y, its block, highest plain y, its block}
			it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<int[]> acc = new it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<>();
			it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap idOf = new it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap();
			idOf.defaultReturnValue(-1);
			for (var e : placed.long2IntEntrySet()) {
				long k = e.getLongKey();
				int sid = e.getIntValue();
				int mat = idOf.get(sid);
				if (mat < 0) {
					BlockState st = Block.stateById(sid);
					mat = st.isAir() ? 0 : mats.idOf(st);
					idOf.put(sid, mat);
				}
				if (mat == 0 || mats.classOf(mat) == MaterialRegistry.CLASS_PLANT || mats.classOf(mat) == MaterialRegistry.CLASS_AIR) {
					continue;
				}
				int y = BlockPos.getY(k);
				int idx = voxelIndex(BlockPos.getX(k), y, BlockPos.getZ(k));
				if (idx < 0) {
					continue;
				}
				int[] a = acc.computeIfAbsent(idx, q -> new int[] {0, 0, Integer.MIN_VALUE, 0, Integer.MIN_VALUE, 0});
				a[0]++;
				boolean glows = (mats.flagsOf(mat) & MaterialRegistry.FLAG_EMISSIVE) != 0;
				if (glows) {
					a[1]++;
				} else if (y > a[4]) {
					a[4] = y;
					a[5] = mat;
				}
				if (y > a[2]) {
					a[2] = y;
					a[3] = mat;
				}
			}
			byte[] cls = mats.classes();
			for (var e : acc.int2ObjectEntrySet()) {
				int idx = e.getIntKey();
				int[] a = e.getValue();
				if (a[0] * 2 < total) {
					continue;
				}
				int old = data[idx], om = Voxel.material(old);
				byte k = om == 0 ? MaterialRegistry.CLASS_AIR : om < cls.length ? cls[om] : MaterialRegistry.CLASS_OPAQUE;
				if (k != MaterialRegistry.CLASS_AIR && k != MaterialRegistry.CLASS_PLANT) {
					continue; // terrain there already: what was placed into it at block scale was a few of its blocks
				}
				int mat = a[3];
				if (s > 1 && a[1] * 2 < a[0] && a[4] != Integer.MIN_VALUE) {
					mat = a[5];
				}
				data[idx] = mats.voxel(mat, colTint[idx % NodeVolume.PLANE], 0);
				WRITTEN.increment();
			}
		}

		@Override
		public Object invoke(Object proxy, Method m, Object[] a) throws Throwable {
			String n = m.getName();
			int argc = a == null ? 0 : a.length;
			switch (n) {
				case "getBlockState":
					return state((BlockPos) a[0]);
				case "getFluidState":
					return state((BlockPos) a[0]).getFluidState();
				case "setBlock":
					return set((BlockPos) a[0], (BlockState) a[1]);
				case "removeBlock":
				case "destroyBlock":
					return set((BlockPos) a[0], Blocks.AIR.defaultBlockState());
				case "isStateAtPosition": {
					@SuppressWarnings("unchecked")
					Predicate<BlockState> p = (Predicate<BlockState>) a[1];
					return p.test(state((BlockPos) a[0]));
				}
				case "isFluidAtPosition": {
					@SuppressWarnings("unchecked")
					Predicate<net.minecraft.world.level.material.FluidState> p = (Predicate<net.minecraft.world.level.material.FluidState>) a[1];
					return p.test(state((BlockPos) a[0]).getFluidState());
				}
				case "getMinY":
					return minY;
				case "getHeight":
					return argc == 0 ? maxY - minY : maxY;
				case "getSeed":
					return worldSeed;
				case "getSeaLevel":
					return level.getSeaLevel();
				case "registryAccess":
					return level.registryAccess();
				case "enabledFeatures":
					return level.enabledFeatures();
				case "dimensionType":
					return level.dimensionType();
				case "getLevel":
					return level;
				case "getServer":
					return level.getServer();
				case "getChunkSource":
					return level.getChunkSource();
				case "getRandom":
					return RandomSource.create(0L);
				case "getBlockEntity": {
					BlockPos p = (BlockPos) a[0];
					BlockState st = state(p);
					if (st.hasBlockEntity() && st.getBlock() instanceof net.minecraft.world.level.block.EntityBlock eb) {
						try {
							return eb.newBlockEntity(p.immutable(), st);
						} catch (RuntimeException e) {
							return null;
						}
					}
					return null;
				}
				case "isClientSide":
					return false;
				case "getCurrentDifficultyAt":
					// structure templates' entities (bastion piglins) ask before they are dropped (addFreshEntity): the
					// level's difficulty, no chunk read off the server thread
					return new net.minecraft.world.DifficultyInstance(level.getDifficulty(), 0L, 0L, 0f);
				case "getBlockTicks":
				case "getFluidTicks":
					return BlackholeTickAccess.emptyLevelList();
				case "scheduleTick":
					return null;
				case "hasChunk":
				case "ensureCanWrite":
					return Boolean.TRUE;
				case "addFreshEntity":
					return Boolean.FALSE;
				case "players":
				case "getEntities":
				case "getEntitiesOfClass":
					return List.of();
				case "playSound":
				case "addParticle":
				case "levelEvent":
				case "gameEvent":
				case "blockUpdated":
				case "updateNeighborsAt":
					return null;
				case "getWorldBorder":
					return level.getWorldBorder();
				case "getLevelData":
					return level.getLevelData();
				case "environmentAttributes":
					return level.environmentAttributes();
				case "nextSubTickCount":
					return 0L;
				case "getBiome": {
					BlockPos p = (BlockPos) a[0];
					return gen.getBiomeSource().getNoiseBiome(p.getX() >> 2, p.getY() >> 2, p.getZ() >> 2, level.getChunkSource().randomState().sampler());
				}
				case "getChunk":
					if (argc == 4 && Boolean.FALSE.equals(a[3])) {
						return null;
					}
					break;
				case "toString":
					return "EH coarse nether stand-in world";
				case "hashCode":
					return System.identityHashCode(proxy);
				case "equals":
					return proxy == a[0];
				default:
					break;
			}
			if (m.isDefault()) {
				return InvocationHandler.invokeDefault(proxy, m, a);
			}
			throw new UnsupportedOperationException("EH coarse nether stand-in world: " + n);
		}
	}
}
