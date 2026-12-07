package dev.extremehorizons.mixin.access;

import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.NoiseChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** a chunk's noise chunk, to let it go once the carvers are done (NoiseChunkReleaseMixin) */
@Mixin(ChunkAccess.class)
public interface ChunkAccessNoiseAccessor {
	@Accessor("noiseChunk")
	void eh$setNoiseChunk(NoiseChunk noiseChunk);
}
