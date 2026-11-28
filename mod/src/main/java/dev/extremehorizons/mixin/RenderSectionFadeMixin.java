package dev.extremehorizons.mixin;

import dev.extremehorizons.core.LodHooks;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** vanilla's chunk fade-in blends from fog colour too: off while LODs are shown (see SodiumRegionManagerMixin) */
@Mixin(SectionRenderDispatcher.RenderSection.class)
public abstract class RenderSectionFadeMixin {
	@Inject(method = "getVisibility", at = @At("HEAD"), cancellable = true)
	private void eh$noFade(long now, CallbackInfoReturnable<Float> cir) {
		if (LodHooks.suppressChunkFade()) {
			cir.setReturnValue(1.0F);
		}
	}
}
