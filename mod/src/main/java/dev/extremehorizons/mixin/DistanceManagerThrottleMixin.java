package dev.extremehorizons.mixin;

import net.minecraft.server.level.DistanceManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * Vanilla lets only 4 chunks be between "player ticket queued" and "entity ticking" at a time. With Big Globe a chunk
 * takes ~0.3 s to generate, so real chunks arrived at ~12 a second whatever the CPU had free (flying 100 b/s needs
 * ~150): the server stayed two thirds idle while the player flew over nothing. This only orders when tickets land;
 * ticket levels, ranges and what ends up loaded are unchanged (config chunkLoadingThrottle, read when a world opens).
 */
@Mixin(DistanceManager.class)
public abstract class DistanceManagerThrottleMixin {
	@ModifyArg(method = "<init>", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/server/level/ThrottlingChunkTaskDispatcher;<init>(Lnet/minecraft/util/thread/TaskScheduler;Ljava/util/concurrent/Executor;I)V"), index = 2)
	private int eh$unthrottle(int max) {
		int v = dev.extremehorizons.core.EhConfig.get().chunkLoadingThrottle;
		return v <= 0 ? Integer.MAX_VALUE : Math.max(max, v);
	}
}
