package dev.extremehorizons.mixin.sodium.v08;

import dev.extremehorizons.compat.IrisCompat;
import dev.extremehorizons.core.EhConfig;
import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.Map;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.TaskQueueType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Sunlight in caves under a shaderpack (R104). Sodium meshes a section the first time the camera can see it; Iris'
 * shadow pass finds the sections its shadow map needs with a search of its own, but keeps their build requests in a
 * list of its own that nothing ever submits (it cancels updateChunks during the shadow pass). The ground over a cave
 * you reached without ever seeing that ground - mined into, teleported to, walked under from far away - is never
 * meshed, the shadow map has nothing above the cave, and the pack lights what its shadow map leaves unshadowed: held
 * items, break particles and stretches of the cave in full sun.
 * Here the main pass also submits the sections the shadow pass asked for (as ordinary first builds: Sodium's own budget).
 * Only those reaching up to the camera's height or above (a section below it): what shades the camera's surroundings
 * lies above them. All of them cost a flight over land 0.5-1.2 ms of GPU a frame at 1440p under Bliss - every cave
 * under the surface meshed and drawn into the shadow map for nothing (R107: 59.7 -> 55.7 fps).
 */
@Mixin(value = RenderSectionManager.class, remap = false)
public abstract class SodiumShadowBuildMixin {
	@Shadow
	private Map<TaskQueueType, ArrayDeque<RenderSection>> taskLists;

	@Unique
	private static Field eh$shadowLists;
	@Unique
	private static boolean eh$looked;
	/** harness: sections handed to the builder for the shadow map */
	@Unique
	private static final java.util.concurrent.atomic.AtomicLong EH_SUBMITTED = dev.extremehorizons.core.LodHooks.SHADOW_BUILDS;

	@Inject(method = "updateChunks", at = @At("HEAD"))
	private void eh$shadowBuilds(boolean updateImmediately, CallbackInfo ci) {
		if (!EhConfig.get().shadowBuilds || !IrisCompat.LOADED || !IrisCompat.packInUse() || IrisCompat.shadowPass()) {
			return;
		}
		if (!eh$looked) {
			eh$looked = true;
			for (Field f : RenderSectionManager.class.getDeclaredFields()) {
				if (f.getName().contains("shadowTaskLists")) {
					f.setAccessible(true);
					eh$shadowLists = f;
				}
			}
		}
		if (eh$shadowLists == null) {
			return;
		}
		Map<?, ?> shadow;
		try {
			shadow = (Map<?, ?>) eh$shadowLists.get(this);
		} catch (IllegalAccessException e) {
			eh$shadowLists = null;
			return;
		}
		if (shadow == null || shadow == taskLists) {
			return;
		}
		ArrayDeque<RenderSection> out = taskLists.get(TaskQueueType.INITIAL_BUILD);
		if (out == null) {
			return;
		}
		int room = 64 - out.size();
		// (sections wholly more than a section under the camera: not needed, dropped from the list)
		int floorY = (int) Math.floor(net.minecraft.client.Minecraft.getInstance().gameRenderer.getMainCamera().position().y) - 16;
		for (Object list : shadow.values()) {
			@SuppressWarnings("unchecked")
			ArrayDeque<RenderSection> q = (ArrayDeque<RenderSection>) list;
			RenderSection s;
			while (room > 0 && (s = q.poll()) != null) {
				if (!s.isDisposed() && s.getPendingUpdate() != 0 && (s.getChunkY() << 4) + 16 > floorY) {
					out.add(s);
					room--;
					EH_SUBMITTED.incrementAndGet();
				}
			}
		}
	}
}
