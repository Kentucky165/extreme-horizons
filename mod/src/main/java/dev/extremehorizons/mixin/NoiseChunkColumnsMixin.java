package dev.extremehorizons.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.extremehorizons.gen.NoiseColumns;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseRouter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Per-column caches for the y-free parts of the noise router inside the game's NoiseChunk ({@link NoiseColumns}):
 * the chunk wraps the marked router, and its wrap pass makes a column cache of every mark. Each of the three hooks is
 * optional - with any of them missing (another mod rewrote the class) the marks are plain pass-throughs or are never
 * made, and the chunk computes what it always did.
 */
@Mixin(NoiseChunk.class)
public abstract class NoiseChunkColumnsMixin {
	@ModifyExpressionValue(method = "<init>", require = 0,
		at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/levelgen/RandomState;router()Lnet/minecraft/world/level/levelgen/NoiseRouter;"))
	private NoiseRouter eh$markedRouter(NoiseRouter router) {
		return NoiseColumns.marked(router);
	}

	@ModifyVariable(method = "cachedClimateSampler", at = @At("HEAD"), argsOnly = true, require = 0)
	private NoiseRouter eh$markedClimateRouter(NoiseRouter router) {
		return NoiseColumns.marked(router);
	}

	@WrapMethod(method = "wrapNew", require = 0)
	private DensityFunction eh$column(DensityFunction f, Operation<DensityFunction> original) {
		return f instanceof NoiseColumns.Mark m ? m.column() : original.call(f);
	}
}
