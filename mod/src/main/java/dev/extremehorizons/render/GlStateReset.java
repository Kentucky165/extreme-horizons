package dev.extremehorizons.render;

import dev.extremehorizons.mixin.access.GlCommandEncoderAccessor;
import dev.extremehorizons.mixin.access.GpuDeviceAccessor;

import com.mojang.blaze3d.systems.GpuDeviceBackend;
import com.mojang.blaze3d.systems.RenderSystem;

/** After raw GL work, make blaze3d re-apply its program and pipeline state on its next draw. */
public final class GlStateReset {
	private GlStateReset() {
	}

	public static void afterForeignGl() {
		GpuDeviceBackend backend = ((GpuDeviceAccessor) (Object) RenderSystem.getDevice()).eh$backend();
		if (backend.createCommandEncoder() instanceof GlCommandEncoderAccessor enc) {
			enc.eh$setLastPipeline(null);
			enc.eh$setLastProgram(null);
		}
	}
}
