package dev.extremehorizons.mixin.light;

import dev.extremehorizons.core.EhConfig;
import dev.extremehorizons.light.ClientLightWorker;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** the client light engine's per-frame update on the light thread, in parallel with rendering (ClientLightWorker) */
@Mixin(ClientLevel.class)
public abstract class ClientLightOffThreadMixin {
	@Redirect(method = "update", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/lighting/LevelLightEngine;runLightUpdates()I"))
	private int eh$runOnLightThread(LevelLightEngine engine) {
		if (!EhConfig.get().lightOffThread) {
			return engine.runLightUpdates();
		}
		// light data that arrived this frame (chunk packets, server light updates) goes into the engine and is published
		// here, before the light thread starts: otherwise it would leave the engine's incoming queue on the light thread
		// and show up in the published copy only at its end - in between, a chunk meshed by Sodium found no light data
		// at all and got full daylight (lit waterfalls and cave walls underground)
		publishIncoming(((LevelLightEngineAccessor) engine).eh$blockEngine());
		publishIncoming(((LevelLightEngineAccessor) engine).eh$skyEngine());
		ClientLightWorker.submit(engine);
		return 0;
	}

	@org.spongepowered.asm.mixin.Unique
	private static void publishIncoming(net.minecraft.world.level.lighting.LightEngine<?, ?> layer) {
		if (layer == null) {
			return;
		}
		LayerLightSectionStorageInvoker storage = (LayerLightSectionStorageInvoker) ((LightEngineAccessor) layer).eh$storage();
		storage.eh$markNewInconsistencies(layer);
		storage.eh$swapSectionMap();
	}
}
