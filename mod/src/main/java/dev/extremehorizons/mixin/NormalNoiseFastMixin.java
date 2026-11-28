package dev.extremehorizons.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.extremehorizons.gen.FastNoise;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * The game's noise through FastNoise: the same arithmetic in the same order (the same bits - harness noisecheck), about
 * 1.6 times as fast. Everything that generates the world samples through here: the player's own chunks, the band of
 * real chunks ahead, exact tiles. Built on first use from the noise's own tables; where that cannot be done (another
 * mod changed the classes) the original runs. Night 2: 2D samples (y = 0) through a per-thread FastNoise.FlatMemo.
 */
@Mixin(NormalNoise.class)
public abstract class NormalNoiseFastMixin {
	@Unique
	private FastNoise eh$fast;
	@Unique
	private boolean eh$tried;
	/** night 2: per thread, the 2D samples' memo (FastNoise.FlatMemo) */
	@Unique
	private ThreadLocal<FastNoise.FlatMemo> eh$memo;

	@WrapMethod(method = "getValue")
	private double eh$fastValue(double x, double y, double z, Operation<Double> original) {
		if (!FastNoise.vanillaOn) {
			return original.call(x, y, z);
		}
		FastNoise f = eh$fast;
		if (f == null) {
			if (eh$tried) {
				return original.call(x, y, z);
			}
			f = FastNoise.of((NormalNoise) (Object) this);
			eh$tried = true;
			if (f == null) {
				return original.call(x, y, z);
			}
			eh$fast = f;
		}
		if (y == 0.0 && FastNoise.vanillaMemoOn) {
			ThreadLocal<FastNoise.FlatMemo> tl = eh$memo;
			if (tl == null) {
				tl = eh$memo = new ThreadLocal<>(); // (two threads may each make one: harmless)
			}
			FastNoise.FlatMemo m = tl.get();
			if (m == null) {
				tl.set(m = new FastNoise.FlatMemo(f));
			}
			return m.getValue(x, y, z);
		}
		return f.getValue(x, y, z);
	}
}
