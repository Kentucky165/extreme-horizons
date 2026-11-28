package dev.extremehorizons.mixin;

import dev.extremehorizons.core.FramePacer;
import dev.extremehorizons.core.PreciseLimiter;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Frame pacing: wait for the GPU before the frame's time is taken (FramePacer); with an fps cap, the frame's clock is
 * its presentation slot and the swap waits for that slot (PreciseLimiter).
 */
@Mixin(Minecraft.class)
public abstract class MinecraftPacingMixin {
	@Inject(method = "runTick", at = @At("HEAD"))
	private void eh$pace(boolean advanceGameTime, CallbackInfo ci) {
		FramePacer.beforeFrame();
		PreciseLimiter.frameStart();
		dev.extremehorizons.core.GpuMarks.mark(dev.extremehorizons.core.GpuMarks.RUN_TICK);
	}

	// harness marks through the frame's start: packets, scheduled tasks, the ticks, sound/mouse/level update, extract
	@Inject(method = "runTick", at = @At(value = "INVOKE", target = "Lnet/minecraft/network/PacketProcessor;processQueuedPackets()V", shift = At.Shift.AFTER), require = 0)
	private void eh$markPackets(boolean advanceGameTime, CallbackInfo ci) {
		dev.extremehorizons.core.GpuMarks.mark(dev.extremehorizons.core.GpuMarks.PACKETS);
	}

	@Inject(method = "runTick", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;runAllTasks()V", shift = At.Shift.AFTER), require = 0)
	private void eh$markTasks(boolean advanceGameTime, CallbackInfo ci) {
		dev.extremehorizons.core.GpuMarks.mark(dev.extremehorizons.core.GpuMarks.TASKS);
	}

	@Inject(method = "runTick", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/texture/TextureManager;tick()V", shift = At.Shift.AFTER), require = 0)
	private void eh$markTextures(boolean advanceGameTime, CallbackInfo ci) {
		dev.extremehorizons.core.GpuMarks.mark(dev.extremehorizons.core.GpuMarks.TEXTURES);
	}

	@Inject(method = "runTick", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/Window;setErrorSection(Ljava/lang/String;)V", ordinal = 1), require = 0)
	private void eh$markTicked(boolean advanceGameTime, CallbackInfo ci) {
		dev.extremehorizons.core.GpuMarks.mark(dev.extremehorizons.core.GpuMarks.TICKED);
	}

	@Inject(method = "renderFrame", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/GameRenderer;update(Lnet/minecraft/client/DeltaTracker;Z)V"), require = 0)
	private void eh$markPreUpdate(boolean advanceGameTime, CallbackInfo ci) {
		dev.extremehorizons.core.GpuMarks.mark(dev.extremehorizons.core.GpuMarks.PRE_UPDATE);
	}

	@Inject(method = "renderFrame", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/RenderSystem;executePendingTasks()V"), require = 0)
	private void eh$markExtracted(boolean advanceGameTime, CallbackInfo ci) {
		dev.extremehorizons.core.GpuMarks.mark(dev.extremehorizons.core.GpuMarks.EXTRACTED);
	}

	/** R128: how many client ticks this frame runs (the packet budget of a tick frame: PacketBudgetMixin) */
	@com.llamalad7.mixinextras.injector.ModifyExpressionValue(method = "runTick", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/DeltaTracker$Timer;advanceGameTime(J)I"))
	private int eh$ticks(int ticks) {
		FramePacer.ticksThisFrame = ticks;
		return ticks;
	}

	@ModifyArg(method = "runTick", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/DeltaTracker$Timer;advanceGameTime(J)I"))
	private long eh$gameClock(long millis) {
		return PreciseLimiter.contentMillis(millis);
	}

	@ModifyArg(method = "renderFrame", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/DeltaTracker$Timer;advanceRealTime(J)V"))
	private long eh$realClock(long millis) {
		return PreciseLimiter.contentMillis(millis);
	}

	@Inject(method = "renderFrame", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/RenderSystem;flipFrame(Lcom/mojang/blaze3d/TracyFrameCapture;)V"))
	private void eh$present(boolean advanceGameTime, CallbackInfo ci) {
		PreciseLimiter.beforeSwap();
	}
}
