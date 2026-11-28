package dev.extremehorizons.mixin.bigglobe;

import builderb0y.bigglobe.util.WorldUtil;
import builderb0y.bigglobe.versions.BlockStateVersions;
import dev.extremehorizons.compat.bigglobe.BigGlobeGrowFlag;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Big Globe's flowers look for the ground through the chunk of the world they are placed in. While Extreme Horizons
 * places them for the LODs (BigGlobeGrowFlag) the world is its stand-in, which has no chunks: the same search, through
 * the stand-in.
 */
@Mixin(value = WorldUtil.class, remap = false)
public abstract class BigGlobeGrowGroundMixin {
	@Inject(method = "findNonReplaceableGroundMutable", at = @At("HEAD"), cancellable = true)
	private static void eh$standIn(BlockGetter world, BlockPos.MutableBlockPos pos, CallbackInfoReturnable<BlockPos.MutableBlockPos> cir) {
		if (!BigGlobeGrowFlag.growing()) {
			return;
		}
		while (true) {
			if (world.isOutsideBuildHeight(pos)) {
				cir.setReturnValue(null);
				return;
			}
			if (!BlockStateVersions.isReplaceable(world.getBlockState(pos))) {
				cir.setReturnValue(pos);
				return;
			}
			pos.setY(pos.getY() - 1);
		}
	}
}
