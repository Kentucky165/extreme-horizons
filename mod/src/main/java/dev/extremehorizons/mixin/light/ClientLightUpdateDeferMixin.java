package dev.extremehorizons.mixin.light;

import dev.extremehorizons.light.ClientLightWorker;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** light changes found on the light thread reach the renderer (re-meshing) on the render thread */
@Mixin(ClientChunkCache.class)
public abstract class ClientLightUpdateDeferMixin {
	@Inject(method = "onLightUpdate", at = @At("HEAD"), cancellable = true)
	private void eh$deferToRenderThread(LightLayer layer, SectionPos pos, CallbackInfo ci) {
		if (ClientLightWorker.isWorker()) {
			ClientLightWorker.defer((ClientChunkCache) (Object) this, layer, pos);
			ci.cancel();
		}
	}
}
