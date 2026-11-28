package dev.extremehorizons.mixin.bigglobe;

import dev.extremehorizons.core.GenOrder;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Which chunk the thread running a step of Big Globe's generator works for (GenOrder: the tasks it hands its worker
 * pool are ordered by that chunk's need). The noise and biome bodies run asynchronously (Util.backgroundExecutor), the
 * decoration inside the step.
 */
@Mixin(targets = "builderb0y.bigglobe.chunkgen.BigGlobeScriptedChunkGenerator", remap = false)
public abstract class BigGlobeGenContextMixin {
	@Inject(method = "lambda$fillFromNoise$0", at = @At("HEAD"), require = 0)
	private void eh$noiseEnter(ChunkAccess chunk, boolean distantHorizons, builderb0y.bigglobe.columns.scripted.ScriptedColumn.Params params,
		builderb0y.bigglobe.structures.ScriptStructures[] structures, net.minecraft.core.Holder<?>[] holders,
		builderb0y.bigglobe.columns.scripted.ScriptedColumn.Hints hints, StructureManager manager, CallbackInfo ci) {
		GenOrder.enter(chunk.getPos(), GenOrder.STEP_NOISE);
	}

	@Inject(method = "lambda$fillFromNoise$0", at = @At("RETURN"), require = 0)
	private void eh$noiseExit(ChunkAccess chunk, boolean distantHorizons, builderb0y.bigglobe.columns.scripted.ScriptedColumn.Params params,
		builderb0y.bigglobe.structures.ScriptStructures[] structures, net.minecraft.core.Holder<?>[] holders,
		builderb0y.bigglobe.columns.scripted.ScriptedColumn.Hints hints, StructureManager manager, CallbackInfo ci) {
		GenOrder.exit();
	}

	@Inject(method = "lambda$createBiomes$0", at = @At("HEAD"), require = 0)
	private void eh$biomesEnter(ChunkAccess chunk, boolean distantHorizons, builderb0y.bigglobe.chunkgen.ScriptedColumnBiomeSource source, CallbackInfo ci) {
		GenOrder.enter(chunk.getPos(), GenOrder.STEP_BIOMES);
	}

	@Inject(method = "lambda$createBiomes$0", at = @At("RETURN"), require = 0)
	private void eh$biomesExit(ChunkAccess chunk, boolean distantHorizons, builderb0y.bigglobe.chunkgen.ScriptedColumnBiomeSource source, CallbackInfo ci) {
		GenOrder.exit();
	}

	@Inject(method = "applyBiomeDecoration", at = @At("HEAD"), require = 0)
	private void eh$decorationEnter(WorldGenLevel level, ChunkAccess chunk, StructureManager manager, CallbackInfo ci) {
		GenOrder.enter(chunk.getPos(), GenOrder.STEP_DECORATION);
	}

	@Inject(method = "applyBiomeDecoration", at = @At("RETURN"), require = 0)
	private void eh$decorationExit(WorldGenLevel level, ChunkAccess chunk, StructureManager manager, CallbackInfo ci) {
		GenOrder.exit();
	}
}
