package dev.extremehorizons.mixin.bigglobe;

import builderb0y.bigglobe.blockEntities.DelayedGenerationBlockEntity;
import dev.extremehorizons.compat.bigglobe.BigGlobeForest;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Big Globe's tree markers grow from the fixed-order forest (BigGlobeForest) */
@Mixin(value = DelayedGenerationBlockEntity.class, remap = false)
public abstract class BigGlobeMarkerTickMixin {
	@Inject(method = "tick", at = @At("HEAD"), cancellable = true)
	private void eh$fromForest(CallbackInfo ci) {
		DelayedGenerationBlockEntity self = (DelayedGenerationBlockEntity) (Object) this;
		if (self.getLevel() instanceof ServerLevel level && BigGlobeForest.tick(self, level)) {
			ci.cancel();
		}
	}
}
