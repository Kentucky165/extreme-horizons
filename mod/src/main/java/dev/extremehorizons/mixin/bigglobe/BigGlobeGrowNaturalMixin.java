package dev.extremehorizons.mixin.bigglobe;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.extremehorizons.compat.bigglobe.BigGlobeGrowFlag;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * While Extreme Horizons grows a Big Globe tree for the LODs (BigGlobeGrowFlag), Big Globe's natural trees grow at once
 * - with the random their delayed-generation marker would grow them with - instead of leaving the marker. The flag is
 * only ever set on LOD threads: the real world is not touched.
 */
@Mixin(value = builderb0y.bigglobe.features.NaturalTreeFeature.class, remap = false)
public abstract class BigGlobeGrowNaturalMixin {
	@ModifyExpressionValue(method = "place", at = @At(value = "FIELD",
		target = "Lbuilderb0y/bigglobe/features/NaturalTreeFeature$Config;delay_generation:Z", ordinal = 0))
	private boolean eh$growNow(boolean delay) {
		// decorating (NetherDecor): delayed as in the real feature step, its marker recorded
		return delay && (!BigGlobeGrowFlag.growing() || BigGlobeGrowFlag.decorating());
	}
}
