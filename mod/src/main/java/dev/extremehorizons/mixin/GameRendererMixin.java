package dev.extremehorizons.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import dev.extremehorizons.core.FrameStats;
import dev.extremehorizons.core.LodHooks;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.GameRenderer;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
public abstract class GameRendererMixin {
	@Inject(method = "render", at = @At("HEAD"))
	private void eh$frameStart(DeltaTracker deltaTracker, boolean advanceGameTime, CallbackInfo ci) {
		FrameStats.onFrameStart();
	}

	@Inject(method = "render", at = @At("TAIL"))
	private void eh$frameEnd(DeltaTracker deltaTracker, boolean advanceGameTime, CallbackInfo ci) {
		FrameStats.onFrameEnd();
		dev.extremehorizons.core.FramePacer.afterFrame();
	}

	/** harness "bobforce <bob> <walk distance>": the view bob a walking player has, held still (R128 cull checks) */
	@Inject(method = "bobView", at = @At("HEAD"))
	private void eh$forceBob(net.minecraft.client.renderer.state.level.CameraRenderState cameraState, com.mojang.blaze3d.vertex.PoseStack poseStack, CallbackInfo ci) {
		float[] b = dev.extremehorizons.harness.Harness.forceBob;
		if (b != null) {
			cameraState.entityRenderState.isPlayer = true;
			cameraState.entityRenderState.bob = b[0];
			cameraState.entityRenderState.backwardsInterpolatedWalkDistance = b[1];
		}
	}

	/** the level projection with view bobbing / nausea applied, exactly as vanilla will use it */
	@Inject(method = "renderLevel", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/RenderSystem;setProjectionMatrix(Lcom/mojang/blaze3d/buffers/GpuBufferSlice;Lcom/mojang/blaze3d/ProjectionType;)V", ordinal = 0))
	private void eh$captureProjection(DeltaTracker deltaTracker, CallbackInfo ci, @Local Matrix4f projectionMatrix) {
		LodHooks.captureProjection(projectionMatrix);
	}

	/** shaderpack path: after the pack's composite + final passes, before the hand depth clear and the GUI */
	@Inject(method = "renderLevel", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/LevelRenderer;renderLevel", shift = At.Shift.AFTER))
	private void eh$afterLevel(DeltaTracker deltaTracker, CallbackInfo ci) {
		LodHooks.afterLevel();
	}
}
