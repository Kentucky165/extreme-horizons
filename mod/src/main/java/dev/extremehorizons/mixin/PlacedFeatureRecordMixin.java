package dev.extremehorizons.mixin;

import dev.extremehorizons.harness.FeatureRecord;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** harness featrec (R152): a decoration step's feature starts (FeatureRecord.top); nothing while off */
@Mixin(PlacedFeature.class)
public abstract class PlacedFeatureRecordMixin {
	@Inject(method = "placeWithBiomeCheck", at = @At("HEAD"), require = 0)
	private void eh$recordTop(WorldGenLevel level, ChunkGenerator generator, RandomSource random, BlockPos origin, CallbackInfoReturnable<Boolean> cir) {
		if (FeatureRecord.on) {
			FeatureRecord.top((PlacedFeature) (Object) this);
		}
	}
}
