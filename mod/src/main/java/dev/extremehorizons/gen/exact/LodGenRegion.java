package dev.extremehorizons.gen.exact;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;
import org.jspecify.annotations.Nullable;

/**
 * The world generation view Minecraft's own generator steps get while building LOD tiles. It is a real
 * {@link WorldGenRegion} (every feature, carver and surface rule - vanilla or modded - sees the API it expects), but
 * backed by the tile's private proto chunks instead of the server's chunk map:
 * <ul>
 * <li>reads and writes reach any chunk of the tile; outside it reads see empty chunks and writes are dropped</li>
 * <li>nothing touches the live world: no POI updates, no entities, no block entities, no light engine</li>
 * </ul>
 */
public final class LodGenRegion extends WorldGenRegion {
	private static final ChunkStep FEATURES_STEP = ChunkPyramid.GENERATION_PYRAMID.getStepTo(ChunkStatus.FEATURES);
	private final TileChunks chunks;

	public LodGenRegion(ServerLevel level, TileChunks chunks, ChunkAccess center) {
		super(level, StaticCache2D.create(center.getPos().x(), center.getPos().z(), 0, (x, z) -> null), FEATURES_STEP, center);
		this.chunks = chunks;
	}

	@Override
	public @Nullable ChunkAccess getChunk(int chunkX, int chunkZ, ChunkStatus targetStatus, boolean loadOrGenerate) {
		ChunkAccess c = chunks.get(chunkX, chunkZ);
		if (c != null) {
			return c;
		}
		return loadOrGenerate ? chunks.outside(chunkX, chunkZ) : null;
	}

	/** a biome outside the tile, by quart position (immutable: a racing reader sees a whole entry or none) */
	private record OutsideBiome(long key, Holder<Biome> biome) {
	}

	private OutsideBiome[] outsideBiomes;
	/** harness A/B */
	public static volatile boolean cacheOutsideBiomes = true;

	/**
	 * The biome of a quart outside the tile's chunks: computed from the climate functions, as the game does for a chunk
	 * it does not have. The surface rules ask for the biome of every block they look at, through the biome manager's
	 * fuzzy lookup, which reaches two blocks past a chunk's edge - so the columns along the tile's border asked for the
	 * same outside quarts again and again, each time six uncached router functions (5 % of all exact generation
	 * time). Kept per quart: the same answer, once.
	 */
	@Override
	public Holder<Biome> getUncachedNoiseBiome(int quartX, int quartY, int quartZ) {
		if (!cacheOutsideBiomes) {
			return super.getUncachedNoiseBiome(quartX, quartY, quartZ);
		}
		OutsideBiome[] table = outsideBiomes;
		if (table == null) {
			table = outsideBiomes = new OutsideBiome[1024];
		}
		long key = ((long) (quartX & 0x3FFFFFF) << 38) | ((long) (quartZ & 0x3FFFFFF) << 12) | (quartY & 0xFFF);
		int i = (int) ((key * 0x9E3779B97F4A7C15L) >>> 54);
		OutsideBiome o = table[i];
		if (o != null && o.key == key) {
			return o.biome;
		}
		Holder<Biome> b = super.getUncachedNoiseBiome(quartX, quartY, quartZ);
		table[i] = new OutsideBiome(key, b);
		return b;
	}

	@Override
	public boolean hasChunk(int chunkX, int chunkZ) {
		return chunks.get(chunkX, chunkZ) != null;
	}

	@Override
	public boolean ensureCanWrite(BlockPos pos) {
		return chunks.get(pos.getX() >> 4, pos.getZ() >> 4) != null && !isOutsideBuildHeight(pos.getY());
	}

	@Override
	public boolean setBlock(BlockPos pos, BlockState state, int updateFlags, int updateLimit) {
		if (!ensureCanWrite(pos)) {
			return false;
		}
		getChunk(pos).setBlockState(pos, state, updateFlags);
		chunks.markDirty(pos.getX() >> 4, pos.getZ() >> 4);
		return true;
	}

	/** a throwaway block entity: features configure it (spawner mob, bees) and it is dropped with the tile */
	@Override
	public @Nullable BlockEntity getBlockEntity(BlockPos pos) {
		BlockState state = getBlockState(pos);
		return state.getBlock() instanceof EntityBlock eb ? eb.newBlockEntity(pos.immutable(), state) : null;
	}

	@Override
	public boolean addFreshEntity(Entity entity) {
		return true;
	}
}
