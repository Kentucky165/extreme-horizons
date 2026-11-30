package dev.extremehorizons.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.extremehorizons.gen.SurfaceRuleSampler;
import net.minecraft.world.level.levelgen.NoiseChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * R152: the world's surface rules run for the LOD trees' ground (SurfaceRuleSampler) without a noise chunk - the rules
 * read it only for the preliminary surface height (above_preliminary_surface, which guards the whole overworld rule),
 * and that comes from the seed sampler then. A real chunk's context always has its noise chunk: untouched.
 */
@Mixin(targets = "net.minecraft.world.level.levelgen.SurfaceRules$Context")
public abstract class SurfaceRulesPreliminaryMixin {
	@WrapOperation(method = "getMinSurfaceLevel", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/world/level/levelgen/NoiseChunk;preliminarySurfaceLevel(II)I"), require = 0)
	private int eh$preliminary(NoiseChunk noiseChunk, int x, int z, Operation<Integer> original) {
		if (noiseChunk == null) {
			return SurfaceRuleSampler.preliminary(x, z);
		}
		return original.call(noiseChunk, x, z);
	}
}
