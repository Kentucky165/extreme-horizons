package dev.extremehorizons.mixin.sodium.v08;

import dev.extremehorizons.core.LodHooks;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * Sodium fades new chunks in from the fog colour. With LODs behind them that reads as a flash of fog over finished
 * terrain, so while LODs are shown new sections are uploaded with fade time -1 ("no fade", what Sodium itself uses
 * for sections next to the player); Extreme Horizons' own hand-over fade dissolves the LOD instead.
 *
 * The value has to be written, not skipped: the per-section fade time lives in a GPU buffer slot that is reused, and
 * a skipped write left the previous (or never initialised) time there - sections then came in pale or half
 * transparent, e.g. right after a render distance change.
 */
@Mixin(value = RenderRegionManager.class, remap = false)
public abstract class SodiumRegionManagerMixin {
	private static final String UPLOAD = "uploadResults(Lnet/caffeinemc/mods/sodium/client/gl/device/CommandList;Lnet/caffeinemc/mods/sodium/client/render/chunk/region/RenderRegion;Ljava/util/Collection;)V";

	@ModifyArg(method = UPLOAD, at = @At(value = "INVOKE",
		target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/RenderSection;setFadeTime(I)V"))
	private int eh$noFadeSection(int relativeBuiltTime) {
		return LodHooks.suppressChunkFade() ? -1 : relativeBuiltTime;
	}

	@ModifyArg(method = UPLOAD, at = @At(value = "INVOKE",
		target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/region/RenderRegion$DeviceResources;writeMeshTimes(II)V"), index = 1)
	private int eh$noFadeGpu(int relativeBuiltTime) {
		return LodHooks.suppressChunkFade() ? -1 : relativeBuiltTime;
	}
}
