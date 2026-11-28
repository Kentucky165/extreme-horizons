package dev.extremehorizons.mixin;

import dev.extremehorizons.core.PreciseLimiter;
import net.minecraft.client.FramerateLimiter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** vanilla's after-swap sleep is skipped while the precise limiter already waited for the frame's slot */
@Mixin(FramerateLimiter.class)
public abstract class FramerateLimiterMixin {
	@Inject(method = "limitDisplayFPS", at = @At("HEAD"), cancellable = true)
	private static void eh$preciseLimit(int framerateLimit, CallbackInfo ci) {
		if (PreciseLimiter.active()) {
			ci.cancel();
		}
	}
}
