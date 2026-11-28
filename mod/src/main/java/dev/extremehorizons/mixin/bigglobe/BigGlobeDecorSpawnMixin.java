package dev.extremehorizons.mixin.bigglobe;

import builderb0y.bigglobe.features.ScriptedFeature;
import dev.extremehorizons.compat.bigglobe.BigGlobeGrowFlag;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * While Extreme Horizons runs Big Globe's nether decoration for the LODs (BigGlobeGrowFlag.decorating), every delayed
 * feature's marker - wherever in the nest of scripted features it is placed - is recorded: the tree that grows there
 * later comes from the fixed-order nether forest (NetherForest).
 */
@Mixin(value = ScriptedFeature.class, remap = false)
public abstract class BigGlobeDecorSpawnMixin {
	@Inject(method = "delay", at = @At("HEAD"))
	private static void eh$record(FeaturePlaceContext<?> context, CallbackInfoReturnable<Boolean> cir) {
		if (BigGlobeGrowFlag.decorating() && context.topFeature().isPresent()) {
			BigGlobeGrowFlag.spawn(context.origin(), context.topFeature().get(), context.level().getBlockState(context.origin()));
		}
	}
}
