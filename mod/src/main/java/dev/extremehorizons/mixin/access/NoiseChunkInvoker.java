package dev.extremehorizons.mixin.access;

import java.util.List;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseRouter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** the noise chunk's cached climate sampler, for filling biomes of only the sections exact generation needs */
@Mixin(NoiseChunk.class)
public interface NoiseChunkInvoker {
	@Invoker("cachedClimateSampler")
	Climate.Sampler eh$cachedClimateSampler(NoiseRouter router, List<Climate.ParameterPoint> spawnTarget);
}
