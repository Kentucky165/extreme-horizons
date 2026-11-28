package dev.extremehorizons.mixin.bigglobe;

import builderb0y.bigglobe.features.dispatch.FeatureDispatcher;
import builderb0y.bigglobe.features.dispatch.ScriptedFeatureDispatcher;
import builderb0y.bigglobe.noise.Permuter;
import builderb0y.bigglobe.scripting.wrappers.WorldWrapper;
import builderb0y.bigglobe.util.UnregisteredObjectException;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.extremehorizons.core.EhConfig;
import net.minecraft.core.Holder;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Big Globe's trees, reproducible. In a chunk's feature step its dispatchers share one random, and the small-dungeon
 * dispatcher (every 4th chunk) draws from it as long as it finds cave air over a floor - blocks that neighbouring
 * chunks' features may or may not have changed yet, depending on which chunk the server happened to generate first. So
 * how far it advanced the random decided where that chunk's trees went, and the same seed gave different trees from
 * one world to the next (measured: 188 / 201 / 210 / 226 tree markers in the same 144 chunks). The dungeon dispatcher
 * now hands the random back as it found it: dungeons are placed exactly as before, and every chunk's trees follow from
 * the seed alone - which is what lets the LODs show them exactly (BigGlobeExactTrees). New chunks only.
 *
 * The cave decorators hand it back too: what they draw follows from column values alone, but those are its caves'
 * (30 ms a chunk to compute), and the foliage after them (bamboo, cacti, sugar cane) would need them for the LODs to
 * know where it goes. Cave decorations are placed exactly as before; the foliage after them follows another, equally
 * random, draw.
 */
@Mixin(value = ScriptedFeatureDispatcher.class, remap = false)
public abstract class BigGlobeTreeOrderMixin {
	private static final java.util.Set<Holder<?>> eh$isolated = java.util.concurrent.ConcurrentHashMap.newKeySet();
	private static final java.util.Set<Holder<?>> eh$shared = java.util.concurrent.ConcurrentHashMap.newKeySet();

	@WrapMethod(method = "generate")
	private void eh$isolateDungeonRandom(WorldWrapper world, Permuter permuter, long seed, Holder<FeatureDispatcher> holder, Operation<Void> original) {
		if (EhConfig.get().bigGlobeExactTrees && world.random instanceof Permuter shared && isolated(holder)) {
			long state = shared.seed;
			try {
				original.call(world, permuter, seed, holder);
			} finally {
				shared.seed = state;
			}
			return;
		}
		original.call(world, permuter, seed, holder);
	}

	private static boolean isolated(Holder<FeatureDispatcher> holder) {
		if (eh$isolated.contains(holder)) {
			return true;
		}
		if (eh$shared.contains(holder)) {
			return false;
		}
		boolean iso = false;
		try {
			iso = dev.extremehorizons.compat.bigglobe.BigGlobeGrowFlag.ISOLATED.contains(UnregisteredObjectException.getID(holder).toString());
		} catch (RuntimeException ignored) {
			// unnamed
		}
		(iso ? eh$isolated : eh$shared).add(holder);
		return iso;
	}

}
