package dev.extremehorizons.mixin.light;

import dev.extremehorizons.core.EhConfig;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.lighting.LayerLightSectionStorage;
import net.minecraft.world.level.lighting.LightEngine;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * The client's light engine works through a large batch of changed blocks (light checks) within a time budget per
 * frame: up to 512 checks at a time, each batch propagated to the end (the light stays consistent), the rest of the batch
 * next frame. Vanilla does them all in one frame: when Big Globe's freshly generated water and sand settle around a
 * moving player that was 5-20 ms. The budget grows with the backlog (up to 2x) so the queue keeps up; small batches (64 or
 * fewer, a placed torch) run exactly as before.
 */
@Mixin(LightEngine.class)
public abstract class LightCheckBudgetMixin {
	@Shadow
	@Final
	protected LightChunkGetter chunkSource;
	@Shadow
	@Final
	protected LayerLightSectionStorage<?> storage;
	@Shadow
	@Final
	private LongOpenHashSet blockNodesToCheck;

	@Shadow
	protected abstract void checkNode(long blockNode);

	@Shadow
	private int propagateDecreases() {
		throw new AssertionError();
	}

	@Shadow
	private int propagateIncreases() {
		throw new AssertionError();
	}

	@Shadow
	private void clearChunkCache() {
		throw new AssertionError();
	}

	/** checks propagated together (see the batch loop) */
	private static final int CHECK_BATCH = 512;

	@Inject(method = "runLightUpdates", at = @At("HEAD"), cancellable = true)
	private void eh$budgetedChecks(CallbackInfoReturnable<Integer> cir) {
		boolean worker = dev.extremehorizons.light.ClientLightWorker.isWorker();
		// on the light thread (in parallel with rendering) a bigger budget, outside the render thread's frame budget
		float ms = worker ? EhConfig.get().lightWorkerBudgetMs : EhConfig.get().lightCheckBudgetMs;
		int queued = blockNodesToCheck.size();
		if (!(chunkSource instanceof ClientChunkCache)) {
			return;
		}
		dev.extremehorizons.light.LightStats.checksQueued(queued);
		if (ms <= 0 || queued <= 64) {
			return;
		}
		long own = (long) (Math.min(2f, 1f + queued / 8192f) * ms * 1e6);
		long budget = worker ? Math.max(0, dev.extremehorizons.light.ClientLightWorker.deadlineNanos - System.nanoTime())
			: dev.extremehorizons.core.FrameWork.allowance(own);
		long start = System.nanoTime();
		int count = 0;
		LongIterator it = blockNodesToCheck.iterator();
		while (it.hasNext()) {
			long b0 = System.nanoTime();
			// big batches: changes close together (a tree's leaves) propagate in one pass, as vanilla does with a whole
			// frame's checks; 16 at a time re-propagated the same regions over and over (worse than vanilla in a flood)
			for (int i = 0; i < CHECK_BATCH && it.hasNext(); i++) {
				long node = it.nextLong();
				it.remove();
				checkNode(node);
			}
			count += propagateDecreases();
			count += propagateIncreases();
			long now = System.nanoTime();
			dev.extremehorizons.light.LightStats.checkBatch(now - b0);
			if (now - start > budget) {
				dev.extremehorizons.light.LightStats.checksDeferred();
				break;
			}
		}
		if (!worker) {
			dev.extremehorizons.core.FrameWork.spend(System.nanoTime() - start);
		}
		if (blockNodesToCheck.isEmpty()) {
			blockNodesToCheck.trim(512);
		}
		clearChunkCache();
		LayerLightSectionStorageInvoker s = (LayerLightSectionStorageInvoker) storage;
		s.eh$markNewInconsistencies((LightEngine<?, ?>) (Object) this);
		s.eh$swapSectionMap();
		cir.setReturnValue(count);
	}
}
