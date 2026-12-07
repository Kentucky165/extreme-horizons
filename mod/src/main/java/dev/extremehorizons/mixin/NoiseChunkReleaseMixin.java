package dev.extremehorizons.mixin;

import dev.extremehorizons.core.EhConfig;
import dev.extremehorizons.mixin.access.ChunkAccessNoiseAccessor;
import java.util.concurrent.CompletableFuture;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatusTasks;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.chunk.status.WorldGenContext;
import net.minecraft.server.level.GenerationChunkHolder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * A chunk keeps the noise chunk it was generated with (density functions wrapped for it, their caches, the aquifer:
 * a few hundred KB) until it is fully generated, but only the biome, noise, surface and carver steps use it. Chunks
 * wait at the later steps for a long time (the generation border around the loaded area, the pregen band's
 * neighbours: ~2700 in a flight), so the garbage collector copied every new one again and again: with G1 that was a
 * good part of the 20-40 ms pauses (a stutter about once a second while flying). Let go once the carvers are done.
 * Nothing reads it after that; if anything asked, getOrCreateNoiseChunk would make the same one again.
 */
@Mixin(ChunkStatusTasks.class)
public abstract class NoiseChunkReleaseMixin {
	@Inject(method = "generateCarvers", at = @At("RETURN"), require = 0)
	private static void eh$releaseNoiseChunk(WorldGenContext context, ChunkStep step, StaticCache2D<GenerationChunkHolder> cache, ChunkAccess chunk,
		CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir) {
		if (EhConfig.get().releaseNoiseChunks) {
			((ChunkAccessNoiseAccessor) chunk).eh$setNoiseChunk(null);
		}
	}
}
