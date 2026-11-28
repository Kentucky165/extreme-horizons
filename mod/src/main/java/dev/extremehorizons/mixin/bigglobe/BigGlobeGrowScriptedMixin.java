package dev.extremehorizons.mixin.bigglobe;

import builderb0y.bigglobe.features.ScriptedFeature;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.extremehorizons.compat.bigglobe.BigGlobeGrowFlag;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** BigGlobeGrowNaturalMixin for Big Globe's scripted features (delayed ones run their script at once while growing) */
@Mixin(value = ScriptedFeature.class, remap = false)
public abstract class BigGlobeGrowScriptedMixin {
	@ModifyExpressionValue(method = "place", at = @At(value = "FIELD",
		target = "Lbuilderb0y/bigglobe/features/ScriptedFeature$Config;queueType:Lbuilderb0y/bigglobe/features/ScriptedFeature$QueueType;", ordinal = 0))
	private ScriptedFeature.QueueType eh$growNow(ScriptedFeature.QueueType type) {
		// only the "delay it?" test sees BASIC; the block queue built later reads the field again
		return BigGlobeGrowFlag.growing() && !BigGlobeGrowFlag.decorating() && type == ScriptedFeature.QueueType.DELAYED ? ScriptedFeature.QueueType.BASIC : type;
	}
}
