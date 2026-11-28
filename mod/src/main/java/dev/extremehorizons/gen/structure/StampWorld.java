package dev.extremehorizons.gen.structure;

import dev.extremehorizons.data.MaterialRegistry;
import dev.extremehorizons.gen.SeedContext;
import dev.extremehorizons.gen.SurfacePalette;
import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.Arrays;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.ticks.ProtoChunkTicks;
import org.jspecify.annotations.Nullable;

/**
 * The world one structure is placed into for the LODs: nothing but the blocks its pieces set, kept in sparse maps,
 * over a ground that is not stored at all - a read of a block no piece wrote is answered from the seed sampler's
 * height of that column (the biome's top block, its filler, the dimension's stone, the sea, air), worked out the
 * first time the column is asked about. The old stamps built whole proto chunks of that ground for every chunk a
 * piece touched and a ring around them, then reduced the chunks back to columns: most of a stamp's time.
 *
 * Structure code gets it as a real {@link WorldGenRegion} ({@link Region}) of real chunks ({@link Chunk}), so vanilla
 * and modded pieces, template processors and the features of jigsaw pools see the API they expect. One world per
 * structure, used by one thread.
 */
public final class StampWorld {
	private static final ChunkStep FEATURES_STEP = ChunkPyramid.GENERATION_PYRAMID.getStepTo(ChunkStatus.FEATURES);
	/** on while a thread places a structure for the LODs: no entities are made then (EntityCreateMixin) */
	public static final ThreadLocal<Boolean> PLACING = ThreadLocal.withInitial(() -> false);

	final ServerLevel level;
	final SeedContext seed;
	final FastStructureGen gen;
	final int minY, height, sea;
	final boolean hasFluid;
	final BlockState body, fluid, air = Blocks.AIR.defaultBlockState();
	private final Long2ObjectOpenHashMap<Chunk> chunks = new Long2ObjectOpenHashMap<>();
	private Chunk last;
	/** blocks may be written inside this box only */
	BoundingBox writable;
	/** the piece being placed (index into the start's pieces; their count for the structure's afterPlace) */
	int piece;
	/** blocks written */
	int written;
	/** columns whose ground was worked out, and the time that took */
	int groundColumns;
	long groundNanos;
	/**
	 * every column's ground searched for itself (a structure wanted at level 0: its blocks must sit on the LOD's
	 * terrain to the block). Else between the corners of the terrain's 4-block cells: the terrain is blended between
	 * them, so a column's ground lies within a block of that - and it is one height search for 16 columns. Templates
	 * read the block under or beside every block they place (rules, protected blocks): the searches were 75-90% of
	 * placing a structure
	 */
	final boolean exactGround;
	/**
	 * trees (TreeLayer, R125): a block more than NEAR over the cheap lattice ground is air without a search - a canopy
	 * asks about every block it might fill, mostly far over the ground - and only what lies near the ground (the trunk's
	 * foot, a leaf on a slope) and the heightmaps get the exact ground
	 */
	final boolean exactNear;
	static final int NEAR = 3;
	private final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap lattice = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();

	StampWorld(ServerLevel level, SeedContext seed, FastStructureGen gen, BlockState body, BlockState fluid, BoundingBox writable, boolean exactGround) {
		this(level, seed, gen, body, fluid, writable, exactGround, false);
	}

	StampWorld(ServerLevel level, SeedContext seed, FastStructureGen gen, BlockState body, BlockState fluid, BoundingBox writable, boolean exactGround,
		boolean exactNear) {
		this.exactGround = exactGround || exactNear;
		this.exactNear = exactNear;
		this.lattice.defaultReturnValue(Integer.MAX_VALUE);
		this.level = level;
		this.seed = seed;
		this.gen = gen;
		this.minY = level.getMinY();
		this.height = level.getHeight();
		this.sea = seed.seaLevel;
		this.body = body;
		this.fluid = fluid;
		this.hasFluid = !fluid.isAir();
		this.writable = writable;
	}

	/** the ground at a cell corner (x and z multiples of 4) */
	private int corner(int x, int z) {
		long k = (long) x << 32 | (z & 0xFFFFFFFFL);
		int h = lattice.get(k);
		if (h == Integer.MAX_VALUE) {
			h = gen.ground(x, z);
			lattice.put(k, h);
			groundColumns++;
		}
		return h;
	}

	/** the ground between the corners of its 4-block cell (within a block or so of the exact one) */
	int lattice(int x, int z) {
		long t0 = System.nanoTime();
		int x0 = x & ~3, z0 = z & ~3;
		int a = corner(x0, z0), b = corner(x0 + 4, z0), c = corner(x0, z0 + 4), d = corner(x0 + 4, z0 + 4);
		int g;
		if (Math.min(Math.min(a, b), Math.min(c, d)) < minY) {
			g = Integer.MIN_VALUE; // an island's edge, a hole: no estimate
		} else {
			float fx = (x - x0) / 4f, fz = (z - z0) / 4f;
			float top = a + (b - a) * fx, bottom = c + (d - c) * fx;
			g = Math.round(top + (bottom - top) * fz);
		}
		groundNanos += System.nanoTime() - t0;
		return g;
	}

	/** the highest solid block of column (x, z) */
	int ground(int x, int z) {
		long t0 = System.nanoTime();
		int g;
		if (exactGround) {
			g = gen.ground(x, z);
			groundColumns++;
		} else {
			int x0 = x & ~3, z0 = z & ~3;
			int a = corner(x0, z0), b = corner(x0 + 4, z0), c = corner(x0, z0 + 4), d = corner(x0 + 4, z0 + 4);
			if (Math.min(Math.min(a, b), Math.min(c, d)) < minY) {
				// the edge of an island (the End), a hole in the world: no slope to follow
				g = gen.ground(x, z);
				groundColumns++;
			} else {
				float fx = (x - x0) / 4f, fz = (z - z0) / 4f;
				float top = a + (b - a) * fx, bottom = c + (d - c) * fx;
				g = Math.round(top + (bottom - top) * fz);
			}
		}
		groundNanos += System.nanoTime() - t0;
		return g;
	}

	Chunk chunk(int cx, int cz) {
		Chunk c = last;
		if (c != null && c.cx == cx && c.cz == cz) {
			return c;
		}
		long k = ChunkPos.pack(cx, cz);
		c = chunks.get(k);
		if (c == null) {
			c = new Chunk(this, cx, cz);
			chunks.put(k, c);
		}
		last = c;
		return c;
	}

	Iterable<Chunk> chunks() {
		return chunks.values();
	}

	Region region(int centreCx, int centreCz) {
		return new Region(this, chunk(centreCx, centreCz));
	}

	private static volatile LevelChunkSection[] empty;
	private static volatile ServerLevel emptyFor;

	/** sections nothing is ever written into, shared by every chunk of every stamp world of the level */
	private static LevelChunkSection[] emptySections(ServerLevel level) {
		LevelChunkSection[] e = empty;
		if (e == null || emptyFor != level) {
			e = new LevelChunkSection[level.getSectionsCount()];
			for (int i = 0; i < e.length; i++) {
				e[i] = new LevelChunkSection(level.palettedContainerFactory());
			}
			empty = e;
			emptyFor = level;
		}
		return e;
	}

	/** one chunk's written blocks and the predicted ground under them */
	public static final class Chunk extends ProtoChunk {
		private static final int UNKNOWN = Integer.MAX_VALUE, NONE = Integer.MIN_VALUE;
		final StampWorld world;
		final int cx, cz;
		/** ((y - minY) << 8 | z << 4 | x) -> piece << 32 | block state id */
		final Int2LongOpenHashMap blocks = new Int2LongOpenHashMap();
		/** predicted ground per column (the highest solid block; UNKNOWN until asked) */
		private final int[] ground = new int[256];
		/** exactNear: the lattice estimate per column (UNKNOWN until asked; MIN_VALUE: none) */
		private int @Nullable [] approx;
		/** floating islands: the island's underside per column */
		private int @Nullable [] bottom;
		private final BlockState[] top = new BlockState[256], filler = new BlockState[256];
		private final byte[] depth = new byte[256];
		/** the highest written block that is not air / that blocks motion, per column (NONE: nothing written) */
		private final int[] topNotAir = new int[256], topMotion = new int[256];

		Chunk(StampWorld world, int cx, int cz) {
			super(new ChunkPos(cx, cz), UpgradeData.EMPTY, emptySections(world.level), new ProtoChunkTicks<>(), new ProtoChunkTicks<>(), world.level,
				world.level.palettedContainerFactory(), null);
			this.world = world;
			this.cx = cx;
			this.cz = cz;
			blocks.defaultReturnValue(-1L);
			Arrays.fill(ground, UNKNOWN);
			Arrays.fill(topNotAir, NONE);
			Arrays.fill(topMotion, NONE);
			setPersistedStatus(ChunkStatus.SURFACE);
		}

		int ground(int col) {
			int g = ground[col];
			if (g == UNKNOWN) {
				g = world.ground((cx << 4) + (col & 15), (cz << 4) + (col >> 4));
				ground[col] = g;
			}
			return g;
		}

		private void palette(int col, int g) {
			int x = (cx << 4) + (col & 15), z = (cz << 4) + (col >> 4);
			SurfacePalette pal = SurfacePalette.of(world.seed.sampler().biome(x, Math.max(g, world.sea - 1), z));
			MaterialRegistry mats = MaterialRegistry.get();
			boolean under = world.hasFluid && g < world.sea - 1;
			top[col] = mats.stateOf(under ? pal.floor : pal.top);
			filler[col] = mats.stateOf(under ? pal.floor : pal.filler);
			depth[col] = (byte) Math.max(1, Math.min(100, pal.fillerDepth));
		}

		/** the block the predicted terrain has at (col, y) */
		private BlockState terrain(int col, int y) {
			if (world.exactNear) {
				int[] ap = approx;
				if (ap == null) {
					ap = approx = new int[256];
					Arrays.fill(ap, UNKNOWN);
				}
				int a = ap[col];
				if (a == UNKNOWN) {
					a = ground[col] != UNKNOWN ? ground[col] : world.lattice((cx << 4) + (col & 15), (cz << 4) + (col >> 4));
					ap[col] = a;
				}
				if (a != NONE && y > a + NEAR) {
					return world.hasFluid && y < world.sea ? world.fluid : world.air;
				}
			}
			int g = ground(col);
			if (y > g) {
				return world.hasFluid && y < world.sea ? world.fluid : world.air;
			}
			if (world.seed.floatingIslands && y < g - 4) {
				int[] b = bottom;
				if (b == null) {
					b = bottom = new int[256];
					Arrays.fill(b, UNKNOWN);
				}
				if (b[col] == UNKNOWN) {
					b[col] = world.seed.sampler().bottom((cx << 4) + (col & 15), (cz << 4) + (col >> 4), g, 1);
				}
				if (y < b[col]) {
					return world.air;
				}
			}
			if (top[col] == null) {
				palette(col, g);
			}
			return y == g ? top[col] : y >= g - depth[col] ? filler[col] : world.body;
		}

		@Override
		public BlockState getBlockState(BlockPos pos) {
			int y = pos.getY() - world.minY;
			if (y < 0 || y >= world.height) {
				return Blocks.VOID_AIR.defaultBlockState();
			}
			int col = (pos.getZ() & 15) << 4 | (pos.getX() & 15);
			long v = blocks.get(y << 8 | col);
			return v != -1L ? Block.stateById((int) v) : terrain(col, pos.getY());
		}

		/**
		 * a template asks for the fluid at every block it places (waterlogging). Above the sea there is none whatever
		 * the ground is: no need to work the column's ground out for that - it was a height search for every column
		 * of every house, most of a village's time
		 */
		@Override
		public FluidState getFluidState(BlockPos pos) {
			int y = pos.getY() - world.minY;
			if (y < 0 || y >= world.height) {
				return net.minecraft.world.level.material.Fluids.EMPTY.defaultFluidState();
			}
			int col = (pos.getZ() & 15) << 4 | (pos.getX() & 15);
			long v = blocks.get(y << 8 | col);
			if (v != -1L) {
				return Block.stateById((int) v).getFluidState();
			}
			if (!world.hasFluid || pos.getY() >= world.sea) {
				return net.minecraft.world.level.material.Fluids.EMPTY.defaultFluidState();
			}
			return terrain(col, pos.getY()).getFluidState();
		}

		@Override
		public @Nullable BlockState setBlockState(BlockPos pos, BlockState state, int flags) {
			int y = pos.getY() - world.minY;
			if (y < 0 || y >= world.height) {
				return null;
			}
			int col = (pos.getZ() & 15) << 4 | (pos.getX() & 15);
			long old = blocks.put(y << 8 | col, (long) world.piece << 32 | Block.getId(state));
			world.written++;
			int wy = pos.getY();
			if (!state.isAir()) {
				if (wy > topNotAir[col]) {
					topNotAir[col] = wy;
				}
				if (state.blocksMotion() && wy > topMotion[col]) {
					topMotion[col] = wy;
				}
			} else {
				if (wy == topNotAir[col]) {
					topNotAir[col] = rescan(col, wy - 1, false);
				}
				if (wy == topMotion[col]) {
					topMotion[col] = rescan(col, wy - 1, true);
				}
			}
			return old != -1L ? Block.stateById((int) old) : terrain(col, wy);
		}

		/** the highest written block at or under {@code from} that counts, down to the ground */
		private int rescan(int col, int from, boolean motion) {
			int g = ground(col);
			for (int y = from; y > g && y >= world.minY; y--) {
				long v = blocks.get((y - world.minY) << 8 | col);
				if (v != -1L) {
					BlockState s = Block.stateById((int) v);
					if (motion ? s.blocksMotion() : !s.isAir()) {
						return y;
					}
				}
			}
			return NONE;
		}

		/** the y of the highest block of the kind the heightmap counts (the region adds one) */
		@Override
		public int getHeight(Heightmap.Types type, int x, int z) {
			int col = (z & 15) << 4 | (x & 15);
			int g = ground(col);
			boolean floor = type == Heightmap.Types.OCEAN_FLOOR_WG || type == Heightmap.Types.OCEAN_FLOOR;
			int base = !floor && world.hasFluid && g < world.sea - 1 ? world.sea - 1 : g;
			return Math.max(base, type == Heightmap.Types.WORLD_SURFACE_WG || type == Heightmap.Types.WORLD_SURFACE ? topNotAir[col] : topMotion[col]);
		}

		@Override
		public Holder<Biome> getNoiseBiome(int quartX, int quartY, int quartZ) {
			return world.seed.sampler().biome(quartX << 2, quartY << 2, quartZ << 2);
		}

		@Override
		public @Nullable BlockEntity getBlockEntity(BlockPos pos) {
			return null;
		}

		@Override
		public void setBlockEntity(BlockEntity blockEntity) {
		}

		@Override
		public void removeBlockEntity(BlockPos pos) {
		}

		@Override
		public void markPosForPostprocessing(BlockPos blockPos) {
		}

		@Override
		public void addEntity(Entity entity) {
		}
	}

	/** the world generation view of a stamp world */
	public static final class Region extends WorldGenRegion {
		private final StampWorld world;

		Region(StampWorld world, Chunk center) {
			super(world.level, StaticCache2D.create(center.cx, center.cz, 0, (x, z) -> null), FEATURES_STEP, center);
			this.world = world;
		}

		@Override
		public @Nullable ChunkAccess getChunk(int chunkX, int chunkZ, ChunkStatus targetStatus, boolean loadOrGenerate) {
			return world.chunk(chunkX, chunkZ);
		}

		@Override
		public boolean hasChunk(int chunkX, int chunkZ) {
			return true;
		}

		@Override
		public boolean ensureCanWrite(BlockPos pos) {
			return world.writable.isInside(pos) && !isOutsideBuildHeight(pos.getY());
		}

		@Override
		public boolean setBlock(BlockPos pos, BlockState state, int updateFlags, int updateLimit) {
			if (!ensureCanWrite(pos)) {
				return false;
			}
			world.chunk(pos.getX() >> 4, pos.getZ() >> 4).setBlockState(pos, state, updateFlags);
			return true;
		}

		@Override
		public boolean destroyBlock(BlockPos pos, boolean dropResources, @Nullable Entity breaker, int updateLimit) {
			return !getBlockState(pos).isAir() && setBlock(pos, Blocks.AIR.defaultBlockState(), 3, updateLimit);
		}

		/** a throwaway block entity: pieces fill chests and spawners, and it is dropped */
		@Override
		public @Nullable BlockEntity getBlockEntity(BlockPos pos) {
			BlockState state = getBlockState(pos);
			return state.getBlock() instanceof EntityBlock eb ? eb.newBlockEntity(pos.immutable(), state) : null;
		}

		@Override
		public boolean addFreshEntity(Entity entity) {
			return true;
		}

		@Override
		public Holder<Biome> getUncachedNoiseBiome(int quartX, int quartY, int quartZ) {
			return world.seed.sampler().biome(quartX << 2, quartY << 2, quartZ << 2);
		}

		@Override
		public int getSeaLevel() {
			return world.sea;
		}
	}
}
