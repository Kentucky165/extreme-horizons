package dev.extremehorizons.mixin;

import com.mojang.blaze3d.opengl.GlFence;
import dev.extremehorizons.core.EhConfig;
import dev.extremehorizons.core.FramePacer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * The game's own fences (its ring buffers for per-frame uniforms, fog, clouds, GUI and particle vertices each check
 * the fence of three frames ago every frame; fenced async tasks poll theirs) ask the driver whether the GPU got there.
 * On NVIDIA that is a round trip to the driver thread that waits out its backlog even when the fence is long done. With
 * frame pacing on, the pacer already waited for frame n-2: a fence from that frame or older is done, no question asked.
 * Newer ones go to the driver as before.
 */
@Mixin(GlFence.class)
public abstract class VanillaFenceMixin {
	@Unique
	private long eh$frame = -1;

	@Inject(method = "<init>", at = @At("TAIL"))
	private void eh$stamp(CallbackInfo ci) {
		eh$frame = FramePacer.frame();
	}

	@Inject(method = "awaitCompletion", at = @At("HEAD"), cancellable = true)
	private void eh$fromPacer(long timeoutMs, CallbackInfoReturnable<Boolean> cir) {
		long done = FramePacer.completedFrame;
		if (EhConfig.get().vanillaFenceFix && EhConfig.get().framePacing > 0 && done >= 0 && eh$frame >= 0 && eh$frame <= done) {
			cir.setReturnValue(true);
		}
	}
}
