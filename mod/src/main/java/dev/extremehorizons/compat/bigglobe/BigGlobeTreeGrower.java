package dev.extremehorizons.compat.bigglobe;

import builderb0y.bigglobe.columns.scripted.ScriptedColumn;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.lang.invoke.MethodHandle;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.ticks.BlackholeTickAccess;
import org.jspecify.annotations.Nullable;

/**
 * One of Big Globe's trees grown the way its delayed-generation marker grows it in the real world: the tree feature,
 * run with the marker's random (seeded by the position alone, BigGlobeExactTrees.delayedRandom), against a stand-in
 * world that knows Big Globe's terrain surface there and records every block the tree places. The feature only asks
 * the world what is at a spot (can a trunk / branch / leaf go there) and places its blocks, so this is the real tree.
 */
final class BigGlobeTreeGrower {
	/** one placed block */
	record Block(int x, int y, int z, BlockState state) {
	}

	/** harness: stand-in world calls */
	static final java.util.concurrent.atomic.LongAdder CALLS = new java.util.concurrent.atomic.LongAdder();
	/** harness: time spent making terrain columns */
	static final java.util.concurrent.atomic.AtomicLong COLUMN_NANOS = new java.util.concurrent.atomic.AtomicLong();

	/** methods the stand-in world was asked for and does not know (the log names them once) */
	static final Set<String> UNKNOWN = ConcurrentHashMap.newKeySet();

	private final BigGlobeExactTrees trees;
	private final ServerLevel level;
	private final MethodHandle surface, riverWater;
	private final int sea;
	/** column surface / water top, shared by every tree (they are fixed by the seed) */
	private final java.util.concurrent.ConcurrentHashMap<Long, double[]> surfaceCache = new java.util.concurrent.ConcurrentHashMap<>();
	private final ThreadLocal<BigGlobeExactTrees.Columns> threadColumns;

	private BigGlobeTreeGrower(BigGlobeExactTrees trees, ServerLevel level, MethodHandle surface, @Nullable MethodHandle riverWater, int sea) {
		this.trees = trees;
		this.level = level;
		this.surface = surface;
		this.riverWater = riverWater;
		this.sea = sea;
		this.threadColumns = ThreadLocal.withInitial(() -> trees.new Columns());
	}

	static @Nullable BigGlobeTreeGrower create(BigGlobeExactTrees trees) {
		ServerLevel level = trees.level();
		if (level == null) {
			return null;
		}
		MethodHandle surface = null, river = null;
		for (ScriptedColumn.ColumnValueInfo info : ScriptedColumn.getColumnValues(trees.generator().columnEntryRegistry).values()) {
			if (info == null) {
				continue;
			}
			switch (info.id().toString()) {
				case "bigglobe:overworld/exact_surface_y" -> surface = info.getter();
				case "bigglobe:overworld/river_water_y" -> river = info.getter();
				default -> {
				}
			}
		}
		if (surface == null) {
			return null;
		}
		Integer s = trees.generator().height.sea_level();
		return new BigGlobeTreeGrower(trees, level, surface, river, s != null ? s : level.getSeaLevel());
	}

	/**
	 * What a level-0 LOD node knows of the terrain under it: the exact blocks around its columns' surfaces (null where it
	 * does not know: the columns' model then)
	 */
	interface Terrain {
		@Nullable BlockState at(int x, int y, int z);

		/** first free block above the ground (heightmaps), Integer.MIN_VALUE when not known here */
		int top(int x, int z);
	}

	/**
	 * A stand-in world over a node's terrain that records what is placed in it: Big Globe's foliage dispatchers place
	 * their grass, flowers, bamboo... into it (BigGlobeExactTrees.foliage)
	 */
	final class Placer {
		final Stand stand;
		final WorldGenLevel world;

		Placer(Terrain terrain) {
			stand = new Stand(threadColumns.get());
			stand.terrain = terrain;
			world = (WorldGenLevel) Proxy.newProxyInstance(WorldGenLevel.class.getClassLoader(), new Class<?>[] {WorldGenLevel.class}, stand);
		}

		/** every block placed, as it ended up (air where something was removed again: left out) */
		List<Block> blocks() {
			List<Block> out = new ArrayList<>(stand.recent.size());
			for (long k : stand.recent) {
				BlockState s = stand.placed.get(k);
				if (s != null && !s.isAir()) {
					out.add(new Block(BlockPos.getX(k), BlockPos.getY(k), BlockPos.getZ(k), s));
				}
			}
			return out;
		}
	}

	/** a world trees grow into one after another: each sees what the earlier ones placed */
	final class Shared {
		final Stand stand;

		Shared(BigGlobeExactTrees.Columns columns) {
			stand = new Stand(columns);
		}

		/** a block already there (placed by trees grown before, elsewhere) */
		void prefill(long pos, BlockState state) {
			stand.placed.put(pos, state);
		}
	}

	/** the blocks the tree at this spot places (empty if Big Globe's feature placed none) */
	List<Block> grow(BigGlobeExactTrees.Spawn spawn, BigGlobeExactTrees.Columns columns) {
		return grow(spawn, new Stand(columns));
	}

	/** the same, growing into a shared world (the blocks it placed there; earlier trees' blocks stay) */
	List<Block> grow(BigGlobeExactTrees.Spawn spawn, Shared shared) {
		return grow(spawn, shared.stand);
	}

	private List<Block> grow(BigGlobeExactTrees.Spawn spawn, Stand stand) {
		stand.mark();
		WorldGenLevel world = (WorldGenLevel) Proxy.newProxyInstance(WorldGenLevel.class.getClassLoader(), new Class<?>[] {WorldGenLevel.class}, stand);
		BlockPos pos = new BlockPos(spawn.x(), spawn.y(), spawn.z());
		@SuppressWarnings({"unchecked", "rawtypes"})
		ConfiguredFeature<net.minecraft.world.level.levelgen.feature.configurations.FeatureConfiguration, ?> cf = (ConfiguredFeature) spawn.feature();
		// a tree Big Globe places right in the feature step (bushes, and the cone trees - spruce, dark oak - whose
		// feature has no delayed queue) grows with the feature step's random; only the delayed ones with their marker's
		// (the cones grew with the marker's random before: every LOD spruce had another height, shape and snow)
		RandomSource random = spawn.bush() || !delayed(cf)
			? trees.immediateRandom(pos, level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.CONFIGURED_FEATURE).getKey(cf))
			: trees.delayedRandom(pos);
		BigGlobeGrowFlag.set(true);
		try {
			cf.feature().place(new FeaturePlaceContext<>(Optional.of(cf), world, trees.generator(), random, pos, cf.config()));
		} finally {
			BigGlobeGrowFlag.set(false);
		}
		List<Block> out = new ArrayList<>(stand.recent.size());
		for (long k : stand.recent) {
			out.add(new Block(BlockPos.getX(k), BlockPos.getY(k), BlockPos.getZ(k), stand.placed.get(k)));
		}
		return out;
	}

	/** harness A/B (bgoldrandom): every tree with its marker's random, as before cones got the feature step's */
	static volatile boolean debugMarkerRandomForAll;

	/** does Big Globe grow this feature later from a delayed-generation marker (else at once, in the feature step) */
	static boolean delayed(ConfiguredFeature<?, ?> cf) {
		if (debugMarkerRandomForAll) {
			return true;
		}
		if (cf.config() instanceof builderb0y.bigglobe.features.ScriptedFeature.Config sc) {
			return sc.queueType == builderb0y.bigglobe.features.ScriptedFeature.QueueType.DELAYED;
		}
		if (cf.config() instanceof builderb0y.bigglobe.features.NaturalTreeFeature.Config nc) {
			return nc.delay_generation();
		}
		return false;
	}

	/** the stand-in world: terrain from the columns, what the tree placed over it */
	private final class Stand implements InvocationHandler {
		final Long2ObjectOpenHashMap<BlockState> placed = new Long2ObjectOpenHashMap<>();
		/** positions the current tree placed */
		final it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet recent = new it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet();

		void mark() {
			recent.clear();
		}
		private final BigGlobeExactTrees.Columns columns;
		private final Long2ObjectOpenHashMap<double[]> surfaces = new Long2ObjectOpenHashMap<>();
		/** the exact terrain where known (foliage on a level-0 node), else the columns' model */
		@Nullable Terrain terrain;

		Stand(BigGlobeExactTrees.Columns columns) {
			this.columns = columns;
		}

		/** surface y (blocks below it are ground) and water top for column (x, z) */
		double[] column(int x, int z) {
			long k = net.minecraft.server.level.ColumnPos.asLong(x, z);
			double[] c = surfaces.get(k);
			if (c == null) {
				c = surfaceCache.get(k);
			}
			if (c == null) {
				long t0 = System.nanoTime();
				ScriptedColumn col = threadColumns.get().at(x, z);
				double s, w = sea;
				try {
					s = ((Number) surface.invoke(col, 0)).doubleValue();
					if (riverWater != null) {
						double r = ((Number) riverWater.invoke(col, 0)).doubleValue();
						if (r == r) {
							w = Math.max(w, r);
						}
					}
				} catch (Throwable t) {
					throw new IllegalStateException("Big Globe column value", t);
				}
				c = new double[] {s, w};
				if (surfaceCache.size() > 2_000_000) {
					surfaceCache.clear();
				}
				surfaceCache.put(k, c);
				COLUMN_NANOS.addAndGet(System.nanoTime() - t0);
			}
			if (surfaces.size() < 65536) {
				surfaces.put(k, c);
			}
			return c;
		}

		BlockState state(BlockPos pos) {
			BlockState p = placed.get(pos.asLong());
			if (p != null) {
				return p;
			}
			if (terrain != null) {
				BlockState t = terrain.at(pos.getX(), pos.getY(), pos.getZ());
				if (t != null) {
					return t;
				}
			}
			double[] c = column(pos.getX(), pos.getZ());
			int y = pos.getY();
			if (y < c[0]) {
				return y + 1 >= c[0] ? Blocks.GRASS_BLOCK.defaultBlockState() : Blocks.DIRT.defaultBlockState();
			}
			if (y < c[1]) {
				return Blocks.WATER.defaultBlockState();
			}
			return Blocks.AIR.defaultBlockState();
		}

		@Override
		public Object invoke(Object proxy, Method m, Object[] a) throws Throwable {
			CALLS.increment();
			String n = m.getName();
			int argc = a == null ? 0 : a.length;
			switch (n) {
				case "getBlockState":
					return state((BlockPos) a[0]);
				case "getFluidState":
					return state((BlockPos) a[0]).getFluidState();
				case "setBlock":
					placed.put(((BlockPos) a[0]).asLong(), (BlockState) a[1]);
					recent.add(((BlockPos) a[0]).asLong());
					return true;
				case "removeBlock":
				case "destroyBlock":
					placed.put(((BlockPos) a[0]).asLong(), Blocks.AIR.defaultBlockState());
					return true;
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
					return trees.minY();
				case "getHeight":
					if (argc == 0) {
						return trees.maxY() - trees.minY();
					}
					// heightmap: first free block above the terrain (trees only ask near their own spot)
					if (terrain != null) {
						int t = terrain.top((Integer) a[1], (Integer) a[2]);
						if (t != Integer.MIN_VALUE) {
							return t;
						}
					}
					return (int) Math.ceil(column((Integer) a[1], (Integer) a[2])[0]);
				case "getSeed":
					return trees.worldSeed();
				case "getSeaLevel":
					return sea;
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
					// tree decorators only take the chunk generator from it (to place their small features)
					return level.getChunkSource();
				case "getRandom":
					return RandomSource.create(0L);
				case "getBlockEntity":
					return null;
				case "isClientSide":
					return false;
				case "getBlockTicks":
				case "getFluidTicks":
					return BlackholeTickAccess.emptyLevelList();
				case "hasChunk":
				case "ensureCanWrite":
				case "addFreshEntity":
					return n.equals("addFreshEntity") ? Boolean.FALSE : Boolean.TRUE;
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
				case "nextSubTickCount":
					return 0L; // a fluid tick scheduled into the stand-in (dropped: BlackholeTickAccess)
				case "getChunk":
					if (argc == 4 && Boolean.FALSE.equals(a[3])) {
						return null; // "is it loaded": no real chunk behind the stand-in
					}
					break;
				case "toString":
					return "EH stand-in world";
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
			if (UNKNOWN.add(n)) {
				dev.extremehorizons.ExtremeHorizons.LOG.warn("Big Globe tree growth asked the LOD stand-in world for {}", m);
			}
			throw new UnsupportedOperationException("EH stand-in world: " + n);
		}
	}
}
