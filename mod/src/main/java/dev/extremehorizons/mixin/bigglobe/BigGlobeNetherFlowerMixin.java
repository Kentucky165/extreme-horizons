package dev.extremehorizons.mixin.bigglobe;

import builderb0y.bigglobe.features.NetherFlowerFeature;
import builderb0y.bigglobe.features.SingleBlockFeature;
import builderb0y.bigglobe.math.BigGlobeMath;
import builderb0y.bigglobe.noise.Permuter;
import builderb0y.bigglobe.versions.BlockStateVersions;
import dev.extremehorizons.compat.bigglobe.BigGlobeGrowFlag;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Big Globe's nether flowers, grass and fire read the ground through the chunk of the world (getChunk). While Extreme
 * Horizons decorates the nether for the LODs (BigGlobeGrowFlag) the world is its stand-in, which has no chunks: the
 * same placement - the same draws from the same random, the same searches - through the stand-in's blocks.
 */
@Mixin(value = NetherFlowerFeature.class, remap = false)
public abstract class BigGlobeNetherFlowerMixin {
	@Inject(method = "generate(Lnet/minecraft/world/level/levelgen/feature/FeaturePlaceContext;Lbuilderb0y/bigglobe/noise/Permuter;Lbuilderb0y/bigglobe/features/NetherFlowerFeature$Entry;DLnet/minecraft/core/BlockPos$MutableBlockPos;)V",
		at = @At("HEAD"), cancellable = true)
	private void eh$standIn(FeaturePlaceContext<NetherFlowerFeature.Config> context, Permuter permuter, NetherFlowerFeature.Entry entry, double radius,
		BlockPos.MutableBlockPos mutablePos, CallbackInfo ci) {
		if (!BigGlobeGrowFlag.growing()) {
			return;
		}
		ci.cancel();
		WorldGenLevel level = context.level();
		double r = permuter.nextDouble(radius);
		double theta = permuter.nextDouble(Math.PI * 2);
		double x = Math.cos(theta) * r + context.origin().getX() + 0.5;
		double z = Math.sin(theta) * r + context.origin().getZ() + 0.5;
		mutablePos.set(BigGlobeMath.floorI(x), context.origin().getY(), BigGlobeMath.floorI(z));
		while (BlockStateVersions.isReplaceable(level.getBlockState(mutablePos))) {
			mutablePos.setY(mutablePos.getY() - 1);
			if (r * r + BigGlobeMath.squareD(mutablePos.getY() - context.origin().getY()) > radius * radius) {
				return;
			}
		}
		while (!BlockStateVersions.isReplaceable(level.getBlockState(mutablePos))) {
			mutablePos.setY(mutablePos.getY() + 1);
			if (r * r + BigGlobeMath.squareD(mutablePos.getY() - context.origin().getY()) > radius * radius) {
				return;
			}
		}
		if (entry.under != null) {
			mutablePos.setY(mutablePos.getY() - 1);
			BlockState revert = level.getBlockState(mutablePos);
			if (SingleBlockFeature.place(level, mutablePos, permuter, entry.under)) {
				mutablePos.setY(mutablePos.getY() + 1);
				if (!SingleBlockFeature.place(level, mutablePos, permuter, entry.state)) {
					mutablePos.setY(mutablePos.getY() - 1);
					level.setBlock(mutablePos, revert, 3);
				}
			}
		} else {
			SingleBlockFeature.place(level, mutablePos, permuter, entry.state);
		}
	}
}
