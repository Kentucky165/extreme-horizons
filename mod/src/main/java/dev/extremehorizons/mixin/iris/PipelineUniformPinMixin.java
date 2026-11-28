package dev.extremehorizons.mixin.iris;

import dev.extremehorizons.compat.iris.IrisDhPath;
import dev.extremehorizons.compat.iris.UniformPin;
import java.util.HashSet;
import java.util.Set;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.shaderpack.programs.ProgramSet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** see {@link UniformPin}: right before Iris drops the uniforms its own programs do not read */
@Mixin(value = IrisRenderingPipeline.class, remap = false)
public abstract class PipelineUniformPinMixin {
	@Inject(method = "<init>", at = @At(value = "INVOKE", target = "Lnet/irisshaders/iris/uniforms/custom/CustomUniforms;optimise()V"))
	private void eh$pinDhUniforms(ProgramSet programSet, CallbackInfo ci) {
		if (!IrisDhPath.claimed()) {
			return;
		}
		IrisRenderingPipeline self = (IrisRenderingPipeline) (Object) this;
		Set<String> names = new HashSet<>();
		UniformPin.collect(self.getDHTerrainShader().orElse(null), names);
		UniformPin.collect(self.getDHWaterShader().orElse(null), names);
		UniformPin.collect(self.getDHShadowShader().orElse(null), names);
		if (!names.isEmpty() && self.getCustomUniforms() instanceof UniformPin pin) {
			pin.eh$pin(names);
		}
	}
}
