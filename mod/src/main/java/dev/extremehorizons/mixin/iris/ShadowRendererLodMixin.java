package dev.extremehorizons.mixin.iris;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * LODs into the shaderpack's shadow map, right after Iris drew the solid terrain there (before it resets the viewport
 * for entities): IrisDhPath.renderShadow.
 */
@Pseudo
@Mixin(targets = "net.irisshaders.iris.shadows.ShadowRenderer", remap = false)
public abstract class ShadowRendererLodMixin {
	@Inject(method = "renderShadows", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/opengl/GlStateManager;_viewport(IIII)V", ordinal = 0),
		require = 0)
	private void eh$lodShadows(CallbackInfo ci) {
		dev.extremehorizons.core.GpuMarks.mark(dev.extremehorizons.core.GpuMarks.SHADOW_TERRAIN);
		try {
			dev.extremehorizons.compat.iris.IrisDhPath.renderShadow();
		} catch (Throwable e) {
			dev.extremehorizons.ExtremeHorizons.LOG.error("LOD shadows failed", e);
		}
		dev.extremehorizons.core.GpuMarks.mark(dev.extremehorizons.core.GpuMarks.SHADOW_LODS);
	}
}
