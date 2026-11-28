package dev.extremehorizons.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import dev.extremehorizons.core.LodHooks;
import net.minecraft.client.Camera;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** harness zoom (spyglass-like): narrows the field of view to inspect distant LODs; 1 = untouched */
@Mixin(Camera.class)
public abstract class CameraZoomMixin {
	@ModifyReturnValue(method = "calculateFov", at = @At("RETURN"))
	private float eh$zoom(float fov) {
		return LodHooks.debugZoom > 1f ? fov / LodHooks.debugZoom : fov;
	}
}
