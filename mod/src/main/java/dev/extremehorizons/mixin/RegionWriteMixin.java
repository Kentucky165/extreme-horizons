package dev.extremehorizons.mixin;

import java.io.IOException;
import java.nio.ByteBuffer;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The IO thread writes a chunk a worker already packed (ChunkPrecompress) as it is, instead of writing and deflating it */
@Mixin(RegionFileStorage.class)
public abstract class RegionWriteMixin {
	@Shadow
	private RegionFile getRegionFile(ChunkPos pos) throws IOException {
		throw new AssertionError();
	}

	@Inject(method = "write", at = @At("HEAD"), cancellable = true)
	private void eh$writePacked(ChunkPos pos, CompoundTag value, CallbackInfo ci) throws IOException {
		if (value == null || SharedConstants.DEBUG_DONT_SAVE_WORLD) {
			return;
		}
		RegionFile region = getRegionFile(pos);
		byte[] b = dev.extremehorizons.core.ChunkPrecompress.take(value, ((dev.extremehorizons.mixin.access.RegionFileAccessor) region).eh$version());
		if (b != null) {
			((dev.extremehorizons.mixin.access.RegionFileAccessor) region).eh$write(pos, ByteBuffer.wrap(b));
			ci.cancel();
		}
	}
}
