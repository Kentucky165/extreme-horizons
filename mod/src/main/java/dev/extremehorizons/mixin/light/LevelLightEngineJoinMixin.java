package dev.extremehorizons.mixin.light;

import dev.extremehorizons.light.ClientLightWorker;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Anything that changes the light engine's state from another thread while the light thread works on it waits for the
 * light thread first (normally nothing does: the render thread joins it at the start of each frame).
 */
@Mixin(LevelLightEngine.class)
public abstract class LevelLightEngineJoinMixin {
	@Unique
	private void eh$exclusive() {
		if (ClientLightWorker.busyWith(this) && !ClientLightWorker.isWorker()) {
			ClientLightWorker.join();
		}
	}

	@Inject(method = "checkBlock", at = @At("HEAD"))
	private void eh$checkBlock(net.minecraft.core.BlockPos pos, CallbackInfo ci) {
		eh$exclusive();
	}

	@Inject(method = "updateSectionStatus", at = @At("HEAD"))
	private void eh$updateSectionStatus(net.minecraft.core.SectionPos pos, boolean empty, CallbackInfo ci) {
		eh$exclusive();
	}

	@Inject(method = "setLightEnabled", at = @At("HEAD"))
	private void eh$setLightEnabled(net.minecraft.world.level.ChunkPos pos, boolean enable, CallbackInfo ci) {
		eh$exclusive();
	}

	@Inject(method = "queueSectionData", at = @At("HEAD"))
	private void eh$queueSectionData(net.minecraft.world.level.LightLayer layer, net.minecraft.core.SectionPos pos,
		net.minecraft.world.level.chunk.DataLayer data, CallbackInfo ci) {
		eh$exclusive();
	}

	@Inject(method = "retainData", at = @At("HEAD"))
	private void eh$retainData(net.minecraft.world.level.ChunkPos pos, boolean retain, CallbackInfo ci) {
		eh$exclusive();
	}

	@Inject(method = "runLightUpdates", at = @At("HEAD"))
	private void eh$runLightUpdates(CallbackInfoReturnable<Integer> cir) {
		eh$exclusive();
	}
}
