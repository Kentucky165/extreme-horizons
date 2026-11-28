package dev.extremehorizons.mixin.bigglobe;

import dev.extremehorizons.core.CpuBudget;
import java.util.concurrent.Executor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Every task Big Globe hands its worker pool (generating real chunks: columns, decoration) runs inside the CPU budget as
 * the game's own work (CpuBudget.urgentTask): its pool keeps its configured size, the budget keeps the busy threads
 * under three quarters of the hardware threads, and LOD workers step back while it has work. And in the order the
 * player needs the chunks (GenOrder).
 */
@Mixin(targets = "builderb0y.bigglobe.util.BigGlobeThreadPool", remap = false)
public abstract class BigGlobePoolMixin {
	@Unique
	private static volatile Executor eh$main, eh$mainFrom, eh$lod, eh$lodFrom;

	@Inject(method = "mainExecutor", at = @At("RETURN"), cancellable = true)
	private static void eh$budgetMain(CallbackInfoReturnable<Executor> cir) {
		Executor e = cir.getReturnValue();
		if (eh$mainFrom != e) {
			eh$main = dev.extremehorizons.core.GenOrder.ordered(e);
			eh$mainFrom = e;
		}
		cir.setReturnValue(eh$main);
	}

	@Inject(method = "lodExecutor", at = @At("RETURN"), cancellable = true)
	private static void eh$budgetLod(CallbackInfoReturnable<Executor> cir) {
		Executor e = cir.getReturnValue();
		if (eh$lodFrom != e) {
			eh$lod = dev.extremehorizons.core.GenOrder.ordered(e);
			eh$lodFrom = e;
		}
		cir.setReturnValue(eh$lod);
	}
}
