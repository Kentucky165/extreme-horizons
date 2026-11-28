package dev.extremehorizons.mixin.sodium;

import dev.extremehorizons.core.LodHooks;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.pipeline.DefaultFluidRenderer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * At the edge of the loaded area the neighbour chunk reads as air, so water there gets a side face: a wall from the
 * surface down to the sea floor. Fog used to hide it; with LODs beyond it, it shows as a pale band along the render
 * distance over every ocean. While LODs are shown, fluid faces toward a chunk that is not loaded are not built (the
 * LOD fills that space; Sodium rebuilds the section when the neighbour loads, as it does anyway).
 */
@Mixin(value = DefaultFluidRenderer.class, remap = false)
public abstract class SodiumFluidEdgeMixin {
	@Inject(method = "isFullBlockFluidSideVisible", at = @At("HEAD"), cancellable = true)
	private void eh$noWallAtLoadedEdge(BlockGetter view, BlockPos selfPos, Direction facing, FluidState fluid, CallbackInfoReturnable<Boolean> cir) {
		if (facing.getAxis() == Direction.Axis.Y || !LodHooks.suppressChunkFade()) {
			return;
		}
		int bx = selfPos.getX() + facing.getStepX(), bz = selfPos.getZ() + facing.getStepZ();
		if ((bx >> 4) == (selfPos.getX() >> 4) && (bz >> 4) == (selfPos.getZ() >> 4)) {
			return; // same chunk
		}
		ClientLevel level = Minecraft.getInstance().level;
		if (level != null && !level.getChunkSource().hasChunk(bx >> 4, bz >> 4)) {
			cir.setReturnValue(false);
		}
	}
}
