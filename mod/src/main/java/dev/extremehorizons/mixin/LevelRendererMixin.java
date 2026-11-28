package dev.extremehorizons.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.framegraph.FrameGraphBuilder;
import com.mojang.blaze3d.framegraph.FramePass;
import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import dev.extremehorizons.core.LodHooks;
import dev.extremehorizons.render.LodRenderer;
import dev.extremehorizons.world.LodManager;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LevelTargetBundle;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.joml.Matrix4fc;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelRenderer.class)
public abstract class LevelRendererMixin {
	@Shadow
	@Final
	private LevelTargetBundle targets;

	/** harness GPU marks: the level's rendering begins */
	@Inject(method = "renderLevel", at = @At("HEAD"))
	private void eh$levelStart(CallbackInfo ci) {
		dev.extremehorizons.core.GpuMarks.mark(dev.extremehorizons.core.GpuMarks.LEVEL_START);
		dev.extremehorizons.core.FramePacer.flushPoint(1);
	}

	/** harness GPU marks: the main pass begins */
	@Inject(method = "lambda$addMainPass$0", at = @At("HEAD"))
	private void eh$mainStart(CallbackInfo ci) {
		dev.extremehorizons.core.GpuMarks.mark(dev.extremehorizons.core.GpuMarks.MAIN_START);
	}

	/** LODs get their own frame-graph pass between the sky and the main (terrain) pass. */
	@Inject(method = "renderLevel", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/LevelRenderer;addMainPass"))
	private void eh$addLodPass(GraphicsResourceAllocator resourceAllocator, DeltaTracker deltaTracker, boolean renderOutline,
		CameraRenderState cameraState, Matrix4fc modelViewMatrix, GpuBufferSlice terrainFog, Vector4f fogColor, boolean shouldRenderSky,
		ChunkSectionsToRender chunkSectionsToRender, CallbackInfo ci, @Local FrameGraphBuilder frame) {
		LodHooks.captureCamera(cameraState, modelViewMatrix);
		if (!LodHooks.vanillaPathActive()) {
			return;
		}
		LodRenderer.Frame f = LodHooks.frame();
		FramePass pass = frame.addPass("extremehorizons_lod");
		this.targets.main = pass.readsAndWrites(this.targets.main);
		pass.executes(() -> LodHooks.renderVanillaPath(f));
	}

	@Inject(method = "lambda$addMainPass$0", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender;renderGroup(Lnet/minecraft/client/renderer/chunk/ChunkSectionLayerGroup;Lcom/mojang/blaze3d/textures/GpuSampler;)V", ordinal = 0, shift = At.Shift.AFTER))
	private void eh$afterOpaqueTerrain(CallbackInfo ci) {
		LodHooks.afterOpaqueTerrain();
	}

	@Inject(method = "lambda$addMainPass$0", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender;renderGroup(Lnet/minecraft/client/renderer/chunk/ChunkSectionLayerGroup;Lcom/mojang/blaze3d/textures/GpuSampler;)V", ordinal = 1))
	private void eh$beforeTranslucentTerrain(CallbackInfo ci) {
		LodHooks.beforeTranslucentTerrain();
	}

	/** harness GPU marks: the real translucent terrain drawn */
	@Inject(method = "lambda$addMainPass$0", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender;renderGroup(Lnet/minecraft/client/renderer/chunk/ChunkSectionLayerGroup;Lcom/mojang/blaze3d/textures/GpuSampler;)V", ordinal = 1, shift = At.Shift.AFTER))
	private void eh$afterTranslucentTerrain(CallbackInfo ci) {
		dev.extremehorizons.core.GpuMarks.mark(dev.extremehorizons.core.GpuMarks.TRANSLUCENT_DONE);
	}

	/** a block changed: re-read its chunk into the LOD a little later (coalesced) */
	@Inject(method = "blockChanged", at = @At("HEAD"))
	private void eh$blockChanged(net.minecraft.world.level.BlockGetter level, net.minecraft.core.BlockPos pos, net.minecraft.world.level.block.state.BlockState old,
		net.minecraft.world.level.block.state.BlockState current, int flags, CallbackInfo ci) {
		LodManager m = LodManager.get();
		if (m != null && old != current) {
			m.scheduleIngest(pos.getX() >> 4, pos.getZ() >> 4, 6000); // after the light engine settled
			dev.extremehorizons.compat.SodiumCompat.blockChanged(pos.getX() >> 4, pos.getZ() >> 4);
		}
	}

	@Inject(method = "setLevel", at = @At("RETURN"))
	private void eh$setLevel(ClientLevel level, CallbackInfo ci) {
		LodManager.onLevelChange(level);
	}
}
