package dev.extremehorizons.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.extremehorizons.core.GenStepStats;
import dev.extremehorizons.core.ParallelSteps;
import java.util.concurrent.CompletableFuture;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStatusTask;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.chunk.status.WorldGenContext;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Generation (not loading) of the steps vanilla runs inline on its serial executor goes to ParallelSteps (config
 * parallelSteps); the server thread keeps its synchronous semantics (blocking loads). Also the harness stats
 * (genstats): per status, the time a step runs inline and until its result is there.
 */
@Mixin(value = ChunkStep.class, priority = 1100)
public abstract class ChunkStepTimingMixin {
	@Shadow @Final private ChunkStatus targetStatus;

	@WrapOperation(method = "apply", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/world/level/chunk/status/ChunkStatusTask;doWork(Lnet/minecraft/world/level/chunk/status/WorldGenContext;Lnet/minecraft/world/level/chunk/status/ChunkStep;Lnet/minecraft/util/StaticCache2D;Lnet/minecraft/world/level/chunk/ChunkAccess;)Ljava/util/concurrent/CompletableFuture;"))
	private CompletableFuture<ChunkAccess> eh$parallelAndTime(ChunkStatusTask task, WorldGenContext ctx, ChunkStep step, StaticCache2D<GenerationChunkHolder> cache,
		ChunkAccess chunk, Operation<CompletableFuture<ChunkAccess>> original) {
		int i = this.targetStatus.getIndex();
		if (dev.extremehorizons.core.EhConfig.get().parallelSteps && ParallelSteps.isParallel(this.targetStatus)
			&& chunk.getPersistedStatus().isBefore(this.targetStatus) && !ctx.level().getServer().isSameThread()) {
			long q = System.nanoTime();
			CompletableFuture<ChunkAccess> f = ParallelSteps.run(step, cache, chunk, () -> {
				long t0 = System.nanoTime();
				if (dev.extremehorizons.gen.structure.TreeLayer.recordOrder && this.targetStatus == ChunkStatus.FEATURES) {
					dev.extremehorizons.gen.structure.TreeLayer.recordDecorated(chunk.getPos().x(), chunk.getPos().z());
				}
				CompletableFuture<ChunkAccess> w = original.call(task, ctx, step, cache, chunk);
				GenStepStats.inline(i, System.nanoTime() - t0, Thread.currentThread().getName());
				return w;
			}, ctx.level());
			return f.whenComplete((c, e) -> GenStepStats.done(i, System.nanoTime() - q));
		}
		long t0 = System.nanoTime();
		if (dev.extremehorizons.gen.structure.TreeLayer.recordOrder && this.targetStatus == ChunkStatus.FEATURES
			&& chunk.getPersistedStatus().isBefore(ChunkStatus.FEATURES)) {
			dev.extremehorizons.gen.structure.TreeLayer.recordDecorated(chunk.getPos().x(), chunk.getPos().z());
		}
		CompletableFuture<ChunkAccess> f = original.call(task, ctx, step, cache, chunk);
		long t1 = System.nanoTime();
		GenStepStats.inline(i, t1 - t0, Thread.currentThread().getName());
		if (f.isDone()) {
			GenStepStats.done(i, t1 - t0);
			return f;
		}
		return f.whenComplete((c, e) -> GenStepStats.done(i, System.nanoTime() - t0));
	}
}
