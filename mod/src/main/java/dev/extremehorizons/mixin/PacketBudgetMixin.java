package dev.extremehorizons.mixin;

import dev.extremehorizons.core.EhConfig;
import java.util.Queue;
import net.minecraft.client.Minecraft;
import net.minecraft.network.PacketProcessor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The client handles its queued packets within a time budget per frame instead of all at once: a burst of chunk
 * packets (Big Globe's 128-section chunks, block updates) took 10-30 ms of one frame. The rest stays queued, in order,
 * for the next frame (a frame later, invisible). The integrated server's own queue is left alone.
 */
@Mixin(PacketProcessor.class)
public abstract class PacketBudgetMixin {
	@Unique
	private long eh$deadline = Long.MAX_VALUE;
	@Unique
	private long eh$start;
	@Unique
	private boolean eh$client;
	@Unique
	private int eh$handled;

	@Inject(method = "processQueuedPackets", at = @At("HEAD"))
	private void eh$budget(CallbackInfo ci) {
		float ms = EhConfig.get().packetBudgetMs;
		float tickMs = EhConfig.get().tickPacketBudgetMs;
		if (ms > 0 && tickMs > 0 && dev.extremehorizons.core.FramePacer.ticksThisFrame > 0) {
			ms = Math.min(ms, tickMs); // a frame with a client tick: less of the packets, the rest next frame
		}
		Minecraft mc = Minecraft.getInstance();
		eh$client = ms > 0 && mc != null && mc.packetProcessor() == (Object) this;
		eh$start = System.nanoTime();
		eh$handled = 0;
		eh$deadline = eh$client ? eh$start + dev.extremehorizons.core.FrameWork.allowance((long) (ms * 1e6)) : Long.MAX_VALUE;
	}

	@Inject(method = "processQueuedPackets", at = @At("RETURN"))
	private void eh$spent(CallbackInfo ci) {
		if (eh$client) {
			dev.extremehorizons.core.FrameWork.spend(System.nanoTime() - eh$start);
		}
	}

	@Redirect(method = "processQueuedPackets", at = @At(value = "INVOKE", target = "Ljava/util/Queue;isEmpty()Z"))
	private boolean eh$emptyOrOverBudget(Queue<?> queue) {
		if (queue.isEmpty()) {
			return true;
		}
		// at least one packet a frame, so the queue always moves
		return eh$handled++ > 0 && System.nanoTime() > eh$deadline;
	}
}
