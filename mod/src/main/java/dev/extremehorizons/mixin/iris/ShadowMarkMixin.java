package dev.extremehorizons.mixin.iris;

import dev.extremehorizons.core.GpuMarks;
import net.irisshaders.iris.shadows.ShadowRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** harness GPU marks: the end of the shaderpack's shadow pass */
@Mixin(value = ShadowRenderer.class, remap = false)
public abstract class ShadowMarkMixin {
	@Inject(method = "renderShadows", at = @At("HEAD"), require = 0)
	private void eh$shadowStart(CallbackInfo ci) {
		GpuMarks.mark(GpuMarks.SHADOW_START);
	}

	@Inject(method = "renderShadows", at = @At("RETURN"), require = 0)
	private void eh$shadowDone(CallbackInfo ci) {
		GpuMarks.mark(GpuMarks.SHADOW_DONE);
		dev.extremehorizons.core.FramePacer.flushPoint(2);
	}
}
