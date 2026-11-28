package dev.extremehorizons.mixin.bigglobe;

import dev.extremehorizons.core.EhConfig;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Big Globe's worldgen pool defaults to every core but 4 (20 of 24). Generating its 2048-tall chunks with that many
 * threads starved the game's render thread and the GPU driver's thread (flying 20 b/s at a 60 fps cap: 140-156 late
 * frames per 30 s); it was capped at 8, and real chunks then fell far behind fast flight with the CPU two thirds idle.
 * Now its tasks run inside the CPU budget (BigGlobePoolMixin) and the cap is the budget's size (config bigGlobeThreads).
 * Big Globe re-reads the count every time it hands out work, so capping what it reads resizes the pool. Only ever lowers
 * Big Globe's own setting.
 */
@Mixin(targets = "builderb0y.bigglobe.config.BigGlobeConfig", remap = false)
public abstract class BigGlobeThreadsMixin {
	@Inject(method = "threads", at = @At("RETURN"), cancellable = true)
	private void eh$cap(CallbackInfoReturnable<Integer> cir) {
		int cap = EhConfig.get().bigGlobeThreadCap();
		if (cap > 0 && cir.getReturnValueI() > cap) {
			cir.setReturnValue(cap);
		}
	}
}
