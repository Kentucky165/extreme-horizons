package dev.extremehorizons.mixin;

import com.mojang.logging.LogUtils;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.thread.BlockableEventLoop;
import net.minecraft.util.thread.ReentrantBlockableEventLoop;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Once the server is stopping, execute() runs a task inline on whatever thread submits it. Generation does that
 * (structure pieces update POIs through the server), and with steps on many threads (ParallelSteps) such a task can
 * run at the same moment as one on the server thread: both update the server's unsynchronized reentrancy counter, a
 * lost update leaves it at -1 and the shutdown loop spins forever (seen in an earlier mod: the world exit hung about every other
 * time). A task run off the server thread runs exactly as vanilla would, minus the counter, which only describes the
 * server thread.
 */
@Mixin(ReentrantBlockableEventLoop.class)
public abstract class ServerTaskOffThreadMixin {
	@Unique
	private static final Logger EH_LOG = LogUtils.getLogger();

	@Inject(method = "doRunTask", at = @At("HEAD"), cancellable = true)
	private void eh$offThread(Runnable task, CallbackInfo ci) {
		if (!((Object) this instanceof MinecraftServer server) || server.isSameThread()) {
			return;
		}
		ci.cancel();
		try {
			task.run();
		} catch (Exception e) {
			EH_LOG.error(LogUtils.FATAL_MARKER, "Error executing task on {}", server.name(), e);
			if (BlockableEventLoop.isNonRecoverable(e)) {
				throw e;
			}
		}
	}
}
