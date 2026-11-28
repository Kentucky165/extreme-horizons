package dev.extremehorizons.mixin;

import dev.extremehorizons.core.EhConfig;
import java.util.Deque;
import net.minecraft.client.multiplayer.ClientLevel;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Queued light tasks (a received chunk's light data and enabling its light) within a time budget per frame. Vanilla
 * runs at least 10 per frame and all of them once 1000 are queued: with Big Globe's 2048-block-tall chunks one task is
 * ~130 sections per light layer, 10 of them a 5-15 ms frame. The budget grows with the backlog (up to 2x) so the queue keeps up;
 * the order is kept, a chunk's light is ready a frame or two later.
 */
@Mixin(ClientLevel.class)
public abstract class LightQueueBudgetMixin {
	@Shadow
	@Final
	private Deque<Runnable> lightUpdateQueue;

	@Inject(method = "pollLightUpdates", at = @At("HEAD"), cancellable = true)
	private void eh$budgetedLightUpdates(CallbackInfo ci) {
		float ms = EhConfig.get().lightTaskBudgetMs;
		if (ms <= 0) {
			return;
		}
		ci.cancel();
		int size = lightUpdateQueue.size();
		long budget = dev.extremehorizons.core.FrameWork.allowance((long) (Math.min(2 * ms, ms + size * 0.01f) * 1e6));
		long start = System.nanoTime();
		int done = 0;
		Runnable r;
		dev.extremehorizons.light.LightStats.tasksQueued(size);
		while ((done == 0 || System.nanoTime() - start < budget) && (r = lightUpdateQueue.poll()) != null) {
			long t0 = System.nanoTime();
			r.run();
			dev.extremehorizons.light.LightStats.task(System.nanoTime() - t0);
			done++;
		}
		dev.extremehorizons.core.FrameWork.spend(System.nanoTime() - start);
	}
}
