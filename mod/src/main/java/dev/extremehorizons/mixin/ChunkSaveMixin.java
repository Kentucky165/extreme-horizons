package dev.extremehorizons.mixin;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ChunkMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** A chunk save's encoding task also writes and compresses it for the region file (ChunkPrecompress) */
@Mixin(ChunkMap.class)
public abstract class ChunkSaveMixin {
	@Redirect(method = "save", at = @At(value = "INVOKE",
		target = "Ljava/util/concurrent/CompletableFuture;supplyAsync(Ljava/util/function/Supplier;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"))
	private <U> CompletableFuture<U> eh$encodeAndPack(Supplier<U> encode, Executor executor) {
		return CompletableFuture.supplyAsync(() -> {
			U tag = encode.get();
			if (tag instanceof CompoundTag c) {
				dev.extremehorizons.core.ChunkPrecompress.pack(c);
			}
			return tag;
		}, executor);
	}
}
