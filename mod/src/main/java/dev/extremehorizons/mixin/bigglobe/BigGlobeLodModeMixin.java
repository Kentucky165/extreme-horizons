package dev.extremehorizons.mixin.bigglobe;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Big Globe draws LODs of its own unless Distant Horizons or Voxy is installed ("AUTO"). Extreme Horizons is an LOD
 * mod too: two systems would draw the same far terrain over each other, so AUTO counts it like those two. ON (set by
 * hand in Big Globe's config) is left alone.
 */
@Mixin(targets = "builderb0y.bigglobe.config.BigGlobeConfig$LodRendering$EnabledMode", remap = false)
public abstract class BigGlobeLodModeMixin {
	@Inject(method = "isEnabled", at = @At("HEAD"), cancellable = true)
	private void eh$autoOffWithExtremeHorizons(CallbackInfoReturnable<Boolean> cir) {
		if (((Enum<?>) (Object) this).name().equals("AUTO")) {
			cir.setReturnValue(false);
		}
	}
}
