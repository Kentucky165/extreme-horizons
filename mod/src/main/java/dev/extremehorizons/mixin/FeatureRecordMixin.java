package dev.extremehorizons.mixin;

import dev.extremehorizons.harness.FeatureRecord;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** harness featrec (R152): each top-level feature's placements, real and LOD (FeatureRecord); nothing while off */
@Mixin(ConfiguredFeature.class)
public abstract class FeatureRecordMixin {
	@Inject(method = "place", at = @At("HEAD"), require = 0)
	private void eh$recordEnter(WorldGenLevel level, ChunkGenerator generator, RandomSource random, BlockPos origin, CallbackInfoReturnable<Boolean> cir) {
		if (FeatureRecord.on) {
			FeatureRecord.enter();
		}
		if (FeatureRecord.tracing()) {
			FeatureRecord.traceEnter();
		}
	}

	@Inject(method = "place", at = @At("RETURN"), require = 0)
	private void eh$recordExit(WorldGenLevel level, ChunkGenerator generator, RandomSource random, BlockPos origin, CallbackInfoReturnable<Boolean> cir) {
		if (FeatureRecord.on) {
			FeatureRecord.exit(level, origin, cir.getReturnValueZ());
		}
		if (FeatureRecord.tracing()) {
			FeatureRecord.trace((ConfiguredFeature<?, ?>) (Object) this, origin, cir.getReturnValueZ());
		}
	}
}
