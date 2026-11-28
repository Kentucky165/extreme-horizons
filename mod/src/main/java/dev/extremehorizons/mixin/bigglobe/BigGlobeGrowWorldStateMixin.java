package dev.extremehorizons.mixin.bigglobe;

import builderb0y.bigglobe.features.BlockQueueStructureWorldAccess;
import dev.extremehorizons.compat.bigglobe.BigGlobeGrowFlag;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Big Globe's block queue reads the world's blocks straight from its chunks. While Extreme Horizons grows a tree for
 * the LODs (BigGlobeGrowFlag) the world is its stand-in, which has no chunks: ask it for the block instead.
 */
@Mixin(value = BlockQueueStructureWorldAccess.class, remap = false)
public abstract class BigGlobeGrowWorldStateMixin {
	@Shadow
	@Final
	public WorldGenLevel world;

	@Inject(method = "getWorldState", at = @At("HEAD"), cancellable = true)
	private void eh$standIn(BlockPos pos, CallbackInfoReturnable<BlockState> cir) {
		if (BigGlobeGrowFlag.growing()) {
			cir.setReturnValue(world.getBlockState(pos));
		}
	}
}
