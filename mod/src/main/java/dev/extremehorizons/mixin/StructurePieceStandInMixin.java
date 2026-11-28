package dev.extremehorizons.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * A structure piece marks its fences, walls and stairs for the shape update the chunk gets later, through the chunk
 * the block is in. Extreme Horizons places Big Globe's nether structures (fortresses, bastions...) for the LODs into a
 * stand-in world without chunks (BigGlobeGrowFlag): nothing to mark there - the piece's blocks go in as they are.
 */
@Mixin(StructurePiece.class)
public abstract class StructurePieceStandInMixin {
	@WrapOperation(method = "placeBlock", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/world/level/WorldGenLevel;getChunk(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/chunk/ChunkAccess;"), require = 0)
	private ChunkAccess eh$noChunk(WorldGenLevel level, BlockPos pos, Operation<ChunkAccess> original) {
		if (dev.extremehorizons.compat.bigglobe.BigGlobeGrowFlag.standIn()) {
			return null;
		}
		return original.call(level, pos);
	}

	@WrapOperation(method = "placeBlock", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/world/level/chunk/ChunkAccess;markPosForPostprocessing(Lnet/minecraft/core/BlockPos;)V"), require = 0)
	private void eh$noMark(ChunkAccess chunk, BlockPos pos, Operation<Void> original) {
		if (chunk != null) {
			original.call(chunk, pos);
		}
	}
}
