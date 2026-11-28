package dev.extremehorizons.mixin.bigglobe;

import builderb0y.bigglobe.scripting.ClientPrintSink;
import dev.extremehorizons.compat.bigglobe.BigGlobeGrowFlag;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Big Globe posts its scripts' errors (and print() output) to the player's chat. Its scripts also run on Extreme
 * Horizons' LOD threads (BigGlobeGrowFlag: trees, foliage, the nether's decoration, against a stand-in world): what
 * they print there goes to the log, never into the player's chat.
 */
@Mixin(value = ClientPrintSink.class, remap = false)
public abstract class BigGlobePrintSinkMixin {
	private static final java.util.Set<String> EH_SEEN = java.util.concurrent.ConcurrentHashMap.newKeySet();

	@Inject(method = "println(Ljava/lang/String;)V", at = @At("HEAD"), cancellable = true)
	private void eh$notFromLods(String value, CallbackInfo ci) {
		if (BigGlobeGrowFlag.growing()) {
			ci.cancel();
			String key = value.length() > 160 ? value.substring(0, 160) : value;
			if (EH_SEEN.size() < 256 && EH_SEEN.add(key)) {
				dev.extremehorizons.ExtremeHorizons.LOG.warn("Big Globe script output on an LOD thread (not shown in chat): {}", value);
			}
		}
	}
}
