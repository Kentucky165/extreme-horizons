package dev.extremehorizons.mixin.sodium.v09;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.extremehorizons.core.LodHooks;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Sodium 0.9's version of v08.SodiumRegionManagerMixin: new sections fade in from the fog colour, which over finished
 * LODs reads as a flash of fog. 0.9 asks the section whether it should fade (consumeFade, which also clears the
 * request) and otherwise writes its own "no fade" time; while LODs are shown the answer is no. The call still runs, so
 * the request is consumed either way.
 */
@Mixin(value = RenderRegionManager.class, remap = false)
public abstract class SodiumFadeMixin {
	/** the per-region overload (a bare name selects only the first method of that name: the public one) */
	private static final String UPLOAD = "uploadResults(Lnet/caffeinemc/mods/sodium/client/gl/device/CommandList;"
		+ "Lnet/caffeinemc/mods/sodium/client/render/chunk/region/RenderRegion;Ljava/util/Collection;"
		+ "Lnet/caffeinemc/mods/sodium/client/render/chunk/UniformBufferManager;)V";

	@ModifyExpressionValue(method = UPLOAD, at = @At(value = "INVOKE",
		target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/RenderSection;consumeFade()Z"))
	private boolean eh$noFade(boolean fade) {
		return fade && !LodHooks.suppressChunkFade();
	}
}
