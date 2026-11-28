package dev.extremehorizons.mixin.access;

import com.mojang.blaze3d.opengl.GlProgram;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(targets = "com.mojang.blaze3d.opengl.GlCommandEncoder")
public interface GlCommandEncoderAccessor {
	@Accessor("lastPipeline")
	void eh$setLastPipeline(RenderPipeline pipeline);

	@Accessor("lastProgram")
	void eh$setLastProgram(GlProgram program);
}
