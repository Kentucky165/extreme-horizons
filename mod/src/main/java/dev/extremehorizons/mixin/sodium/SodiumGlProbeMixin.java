package dev.extremehorizons.mixin.sodium;

import dev.extremehorizons.core.GlProbe;
import java.nio.ByteBuffer;
import net.caffeinemc.mods.sodium.client.gl.buffer.GlBuffer;
import net.caffeinemc.mods.sodium.client.gl.buffer.GlBufferMapping;
import net.caffeinemc.mods.sodium.client.gl.buffer.GlBufferStorageFlags;
import net.caffeinemc.mods.sodium.client.gl.buffer.GlBufferUsage;
import net.caffeinemc.mods.sodium.client.gl.buffer.GlImmutableBuffer;
import net.caffeinemc.mods.sodium.client.gl.buffer.GlMutableBuffer;
import net.caffeinemc.mods.sodium.client.gl.util.EnumBitField;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** harness diagnostics: Sodium's GL buffer allocations / deletions / unmaps with their call durations (GlProbe) */
@Mixin(targets = "net.caffeinemc.mods.sodium.client.gl.device.GLRenderDevice$ImmediateCommandList", remap = false)
public abstract class SodiumGlProbeMixin {
	@Inject(method = "allocateStorage", at = @At("HEAD"))
	private void eh$allocHead(GlMutableBuffer buffer, long bufferSize, GlBufferUsage usage, CallbackInfo ci) {
		GlProbe.begin();
	}

	@Inject(method = "allocateStorage", at = @At("RETURN"))
	private void eh$allocEnd(GlMutableBuffer buffer, long bufferSize, GlBufferUsage usage, CallbackInfo ci) {
		GlProbe.end("allocateStorage", bufferSize);
	}

	@Inject(method = "createImmutableBuffer", at = @At("HEAD"))
	private void eh$immHead(long bufferSize, EnumBitField<GlBufferStorageFlags> flags, CallbackInfoReturnable<GlImmutableBuffer> ci) {
		GlProbe.begin();
	}

	@Inject(method = "createImmutableBuffer", at = @At("RETURN"))
	private void eh$immEnd(long bufferSize, EnumBitField<GlBufferStorageFlags> flags, CallbackInfoReturnable<GlImmutableBuffer> ci) {
		GlProbe.end("createImmutable", bufferSize);
	}

	@Inject(method = "deleteBuffer", at = @At("HEAD"))
	private void eh$delHead(GlBuffer buffer, CallbackInfo ci) {
		GlProbe.begin();
	}

	@Inject(method = "deleteBuffer", at = @At("RETURN"))
	private void eh$delEnd(GlBuffer buffer, CallbackInfo ci) {
		GlProbe.end("deleteBuffer", 0);
	}

	@Inject(method = "unmap", at = @At("HEAD"))
	private void eh$unmapHead(GlBufferMapping map, CallbackInfo ci) {
		GlProbe.begin();
	}

	@Inject(method = "unmap", at = @At("RETURN"))
	private void eh$unmapEnd(GlBufferMapping map, CallbackInfo ci) {
		GlProbe.end("unmap", 0);
	}

	@Inject(method = "uploadData", at = @At("HEAD"))
	private void eh$upHead(GlMutableBuffer glBuffer, ByteBuffer byteBuffer, GlBufferUsage usage, CallbackInfo ci) {
		GlProbe.begin();
	}

	@Inject(method = "uploadData", at = @At("RETURN"))
	private void eh$upEnd(GlMutableBuffer glBuffer, ByteBuffer byteBuffer, GlBufferUsage usage, CallbackInfo ci) {
		GlProbe.end("uploadData", byteBuffer == null ? 0 : byteBuffer.remaining());
	}
}
