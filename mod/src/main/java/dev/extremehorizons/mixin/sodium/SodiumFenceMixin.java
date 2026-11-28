package dev.extremehorizons.mixin.sodium;

import dev.extremehorizons.core.EhConfig;
import dev.extremehorizons.core.FramePacer;
import net.caffeinemc.mods.sodium.client.gl.sync.GlFence;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Sodium asks every frame whether the GPU is done with its upload staging memory (glGetSynci on a fence). On NVIDIA
 * that query syncs with the driver thread and waits out its whole backlog: 10-40 ms render-thread stalls while chunks
 * stream in (flying, Big Globe's tall chunks). With frame pacing on, the pacer already waits for frame n-2 every frame,
 * so a fence from a frame up to that one is known done without asking the driver; newer ones count as not done yet
 * (their memory is reused a frame or two later, never too early).
 */
@Mixin(value = GlFence.class, remap = false)
public abstract class SodiumFenceMixin {
	@Unique
	private long eh$frame = -1;

	@Inject(method = "<init>", at = @At("TAIL"))
	private void eh$stamp(long id, CallbackInfo ci) {
		eh$frame = FramePacer.frame();
	}

	@Inject(method = "isCompleted", at = @At("HEAD"), cancellable = true)
	private void eh$fromPacer(CallbackInfoReturnable<Boolean> cir) {
		long done = FramePacer.completedFrame;
		if (EhConfig.get().sodiumFenceFix && EhConfig.get().framePacing > 0 && done >= 0 && eh$frame >= 0) {
			cir.setReturnValue(eh$frame <= done);
		}
	}
}
