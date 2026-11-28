package dev.extremehorizons.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.extremehorizons.gen.FastNoise;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.synth.BlendedNoise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Night 2: the game's BlendedNoise (base_3d_noise - the nether's and the End's terrain, part of the overworld's) through
 * FastNoise.Blended: BlendedNoise.compute written out over int tables in the game's order of operations, the same bits
 * (harness blendcheck, which runs the original with this off), ~1.3x as fast. The game's own chunk generation samples it
 * for every noise cell (6.5% of the chunk workers' time flying over the overworld). Built on first use; where that
 * cannot be done (another mod changed the class) the original runs. FastNoise.Blended holds no state while computing:
 * shared by every thread like the noise itself.
 */
@Mixin(BlendedNoise.class)
public abstract class BlendedNoiseFastMixin {
	@Unique
	private FastNoise.Blended eh$fast;
	@Unique
	private boolean eh$tried;

	@WrapMethod(method = "compute")
	private double eh$fastCompute(DensityFunction.FunctionContext c, Operation<Double> original) {
		if (!FastNoise.vanillaBlendedOn) {
			return original.call(c);
		}
		FastNoise.Blended f = eh$fast;
		if (f == null) {
			if (eh$tried) {
				return original.call(c);
			}
			f = FastNoise.Blended.of((BlendedNoise) (Object) this);
			eh$tried = true;
			if (f == null) {
				return original.call(c);
			}
			eh$fast = f;
		}
		return f.compute(c.blockX(), c.blockY(), c.blockZ());
	}
}
