package dev.extremehorizons.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.extremehorizons.gen.FastNoise;
import dev.extremehorizons.gen.SeedContext;
import net.minecraft.world.level.levelgen.DensityFunction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Night 2: the game's End island function through DensityWrap.FastEndIslands - vanilla's getHeightValue in vanilla's
 * order (the same bits: harness endcheck, which runs the original with this off), with whether a chunk cell holds an
 * island kept per cell and the cells too far away to matter skipped. The End's own chunk generation samples it at every
 * noise column. The kept cells are per thread: one per thread that samples (ThreadLocal), built on first use; the
 * original where it cannot be built.
 */
@Mixin(targets = "net.minecraft.world.level.levelgen.DensityFunctions$EndIslandDensityFunction")
public abstract class EndIslandsFastMixin {
	@Unique
	private ThreadLocal<DensityFunction> eh$fast;
	@Unique
	private boolean eh$failed;

	@WrapMethod(method = "compute")
	private double eh$fastCompute(DensityFunction.FunctionContext c, Operation<Double> original) {
		if (!FastNoise.vanillaEndOn || eh$failed) {
			return original.call(c);
		}
		ThreadLocal<DensityFunction> tl = eh$fast;
		if (tl == null) {
			// (two threads may each make one: one is lost, its instances rebuilt on that thread - harmless)
			tl = eh$fast = new ThreadLocal<>();
		}
		DensityFunction f = tl.get();
		if (f == null) {
			f = SeedContext.fastEndFor((DensityFunction) (Object) this);
			if (f == null) {
				eh$failed = true;
				return original.call(c);
			}
			tl.set(f);
		}
		return f.compute(c);
	}
}
