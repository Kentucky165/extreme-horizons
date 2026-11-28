package dev.extremehorizons.mixin;

import dev.extremehorizons.core.FogBridge;
import net.minecraft.client.Camera;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Cave darkness for the sky: the fog already turns the sky dome black (FogBridge), this fades out what is drawn on top
 * of it - sun, moon, stars and the sunrise glow - so none of them show through a cave past the real chunks.
 */
@Mixin(SkyRenderer.class)
public abstract class SkyRendererMixin {
	@Inject(method = "extractRenderState", at = @At("TAIL"))
	private void eh$caveSky(ClientLevel level, float partialTicks, Camera camera, SkyRenderState state, CallbackInfo ci) {
		float k = 1f - FogBridge.skyDarkness();
		if (k >= 1f) {
			return;
		}
		state.rainBrightness *= k;
		state.starBrightness *= k;
		int c = state.sunriseAndSunsetColor;
		state.sunriseAndSunsetColor = (Math.round((c >>> 24) * k) << 24) | (c & 0xFFFFFF);
	}
}
