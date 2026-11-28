package dev.extremehorizons.mixin.light;

import dev.extremehorizons.core.EhConfig;
import dev.extremehorizons.light.TrackedLayerMap;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.lighting.DataLayerStorageMap;
import net.minecraft.world.level.lighting.LayerLightSectionStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The client's light engine publishes its light map through {@link dev.extremehorizons.light.LayerSnapshot}s (copies
 * that share unchanged chunk columns) instead of cloning every section each frame light changes.
 */
@Mixin(LayerLightSectionStorage.class)
public abstract class LayerLightSectionStorageMixin<M extends DataLayerStorageMap<M>> {
	@Shadow
	@Final
	protected M updatingSectionData;
	@Shadow
	protected volatile M visibleSectionData;
	@Shadow
	@Final
	protected it.unimi.dsi.fastutil.longs.Long2ObjectMap<net.minecraft.world.level.chunk.DataLayer> queuedSections;

	/**
	 * queued section data (light from packets) is a synchronized map the render thread reads while the client light
	 * thread moves it into the engine here: iterated under the map's own lock (ClientLightWorker)
	 */
	@com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod(method = "markNewInconsistencies")
	private void eh$underQueueLock(net.minecraft.world.level.lighting.LightEngine<M, ?> engine,
		com.llamalad7.mixinextras.injector.wrapoperation.Operation<Void> original) {
		synchronized (queuedSections) {
			original.call(engine);
		}
	}

	@Inject(method = "<init>", at = @At("TAIL"))
	private void eh$snapshots(LightLayer layer, LightChunkGetter chunkSource, M initialMap, CallbackInfo ci) {
		if (!(chunkSource instanceof ClientChunkCache) || !EhConfig.get().lightSnapshots) {
			return;
		}
		DataLayerStorageMapAccessor map = (DataLayerStorageMapAccessor) updatingSectionData;
		TrackedLayerMap tracked = new TrackedLayerMap();
		tracked.putAll(map.eh$map());
		map.eh$setMap(tracked);
		M visible = updatingSectionData.copy();
		visible.disableCache();
		visibleSectionData = visible;
	}
}
