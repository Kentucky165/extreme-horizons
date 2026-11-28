package dev.extremehorizons.mixin.iris;

import dev.extremehorizons.core.GpuMarks;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** harness GPU marks: the shaderpack's composite passes start (the rest of the level - translucents, particles - is done) */
@Mixin(value = IrisRenderingPipeline.class, remap = false)
public abstract class CompositeMarkMixin {
	@Inject(method = "finalizeLevelRendering", at = @At("HEAD"), require = 0)
	private void eh$compositeStart(CallbackInfo ci) {
		GpuMarks.mark(GpuMarks.COMPOSITE_START);
	}
}
