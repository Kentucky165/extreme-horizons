package dev.extremehorizons.gen.structure;

import com.mojang.serialization.MapCodec;
import dev.extremehorizons.gen.SeedContext;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;

/**
 * The dimension's chunk generator as structures see it while they are laid out and placed for the LODs: every height
 * and biome question (a village asks for the ground under each of its houses, a monument for the biomes around it) is
 * answered by the seed sampler - the same heights the LOD terrain is made of - instead of the generator building a
 * noise column for each. With Tectonic's density graph that was most of a structure's cost. Everything else is the
 * real generator's.
 */
public final class FastStructureGen extends ChunkGenerator {
	private final ChunkGenerator real;
	private final SeedContext seed;
	private final BlockState body, fluid;

	public FastStructureGen(ChunkGenerator real, SeedContext seed, BlockState body, BlockState fluid) {
		super(new Biomes(real.getBiomeSource(), seed));
		this.real = real;
		this.seed = seed;
		this.body = body;
		this.fluid = fluid;
	}

	/** the world y of the highest solid block of the column (minY - 1: none) */
	public int ground(int x, int z) {
		SeedContext.ColumnSampler s = seed.sampler();
		s.setSampleSpacing(1);
		return s.surface(x, z, 1);
	}

	@Override
	public int getBaseHeight(int x, int z, Heightmap.Types type, LevelHeightAccessor heightAccessor, RandomState randomState) {
		int h = ground(x, z);
		// the *_WG and client types that count fluids: the sea's surface over a sea floor
		boolean fluids = type != Heightmap.Types.OCEAN_FLOOR_WG && type != Heightmap.Types.OCEAN_FLOOR;
		if (fluids && !fluid.isAir() && h < seed.seaLevel - 1) {
			h = seed.seaLevel - 1;
		}
		return Math.max(heightAccessor.getMinY(), h + 1);
	}

	@Override
	public NoiseColumn getBaseColumn(int x, int z, LevelHeightAccessor heightAccessor, RandomState randomState) {
		int minY = heightAccessor.getMinY();
		BlockState[] column = new BlockState[heightAccessor.getHeight()];
		int h = ground(x, z);
		BlockState air = Blocks.AIR.defaultBlockState();
		for (int i = 0; i < column.length; i++) {
			int y = minY + i;
			column[i] = y <= h ? body : y < seed.seaLevel && !fluid.isAir() ? fluid : air;
		}
		return new NoiseColumn(minY, column);
	}

	@Override
	public int getSeaLevel() {
		return real.getSeaLevel();
	}

	@Override
	public int getMinY() {
		return real.getMinY();
	}

	@Override
	public int getGenDepth() {
		return real.getGenDepth();
	}

	@Override
	public int getSpawnHeight(LevelHeightAccessor heightAccessor) {
		return real.getSpawnHeight(heightAccessor);
	}

	@Override
	public Optional<Identifier> getTypeNameForDataFixer() {
		return real.getTypeNameForDataFixer();
	}

	@Override
	protected MapCodec<? extends ChunkGenerator> codec() {
		throw new UnsupportedOperationException("the LODs' structure generator is never saved");
	}

	@Override
	public void applyCarvers(WorldGenRegion region, long seed, RandomState randomState, BiomeManager biomeManager, StructureManager structureManager, ChunkAccess chunk) {
	}

	@Override
	public void buildSurface(WorldGenRegion level, StructureManager structureManager, RandomState randomState, ChunkAccess protoChunk) {
	}

	@Override
	public void spawnOriginalMobs(WorldGenRegion worldGenRegion) {
	}

	@Override
	public CompletableFuture<ChunkAccess> fillFromNoise(Blender blender, RandomState randomState, StructureManager structureManager, ChunkAccess centerChunk) {
		return CompletableFuture.completedFuture(centerChunk);
	}

	@Override
	public void addDebugScreenInfo(List<String> result, RandomState randomState, BlockPos feetPos) {
	}

	/** the dimension's biomes from the seed sampler's climate (the world's own sampler walks the whole density graph) */
	private static final class Biomes extends BiomeSource {
		private final BiomeSource real;
		private final SeedContext seed;

		Biomes(BiomeSource real, SeedContext seed) {
			this.real = real;
			this.seed = seed;
		}

		@Override
		protected MapCodec<? extends BiomeSource> codec() {
			throw new UnsupportedOperationException("the LODs' biome source is never saved");
		}

		@Override
		protected Stream<Holder<Biome>> collectPossibleBiomes() {
			return real.possibleBiomes().stream();
		}

		@Override
		public Holder<Biome> getNoiseBiome(int quartX, int quartY, int quartZ, Climate.Sampler sampler) {
			return seed.sampler().biome(quartX << 2, quartY << 2, quartZ << 2);
		}
	}
}
