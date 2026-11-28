package dev.extremehorizons.mixin;

import com.mojang.blaze3d.platform.FramerateLimitTracker;
import dev.extremehorizons.core.EhConfig;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * R134 (menus run at the fps limit set in the settings): vanilla caps every menu outside a world (title
 * screen, world list, options, Mod Menu, the mod's settings opened from there) at 60 fps whatever the video settings
 * say. Those menus run at the player's own limit instead. Minimized and AFK limits stay (the player's "Reduce FPS
 * when" setting).
 */
@Mixin(FramerateLimitTracker.class)
public abstract class FramerateLimitTrackerMixin {
	@Shadow
	private int framerateLimit;

	@Shadow
	public abstract FramerateLimitTracker.FramerateThrottleReason getThrottleReason();

	@Inject(method = "getFramerateLimit", at = @At("HEAD"), cancellable = true)
	private void eh$menusAtTheLimit(CallbackInfoReturnable<Integer> cir) {
		if (EhConfig.get().menusAtFpsLimit && getThrottleReason() == FramerateLimitTracker.FramerateThrottleReason.OUT_OF_LEVEL_MENU) {
			cir.setReturnValue(this.framerateLimit);
		}
	}
}
