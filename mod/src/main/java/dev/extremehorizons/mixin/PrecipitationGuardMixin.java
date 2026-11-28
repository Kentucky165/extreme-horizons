package dev.extremehorizons.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * One random snow / ice tick throwing took the whole world down (2026-10-16: NullPointerException in
 * Biome.shouldFreeze, "pos" null, from ServerLevel.tickPrecipitation - a position vanilla never makes null, no mod
 * hooks that path; the server was 7 s behind just before). A failed tick is skipped and logged once instead.
 */
@Mixin(ServerLevel.class)
public abstract class PrecipitationGuardMixin {
	@Unique
	private static boolean eh$logged;

	@WrapOperation(method = "tickChunk", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/server/level/ServerLevel;tickPrecipitation(Lnet/minecraft/core/BlockPos;)V"), require = 0)
	private void eh$guardPrecipitation(ServerLevel level, BlockPos pos, Operation<Void> original) {
		try {
			original.call(level, pos);
		} catch (RuntimeException e) {
			if (!eh$logged) {
				eh$logged = true;
				dev.extremehorizons.ExtremeHorizons.LOG.warn("a snow / ice tick at {} failed and was skipped (it crashed the world once)", pos, e);
			}
		}
	}
}
