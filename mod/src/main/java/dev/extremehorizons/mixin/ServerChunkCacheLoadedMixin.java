package dev.extremehorizons.mixin;

import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.EmptyLevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Flying faster than the server generates, the player is always in chunks it is still making, and the server thread
 * waited for the generator there - 100-600 ms ticks with spectators, single ticks of 40 s in creative, chunks sent at
 * a crawl, "can't keep up" (with or without LODs). Two holes:
 * - "is this chunk loaded?" answered yes for every chunk with a ticket, also one still being generated; code that
 *   checks before it reads (vanilla's spectator and fall checks, the cat spawner, vaults, Lithostitched's structure
 *   lookup at each player every tick) then read it and waited. On the server thread a chunk is now loaded once it is
 *   there.
 * - a movement packet's physics reads blocks around the new position without asking: while one is handled
 *   ({@link ServerMovePacketMixin}) a chunk that is not there yet reads as empty (air), as an unloaded one does on
 *   the client. Only the player's own movement sees that; everything else still gets real chunks.
 * For chunks that are there, nothing changes.
 */
@Mixin(ServerChunkCache.class)
public abstract class ServerChunkCacheLoadedMixin {
	@Shadow
	@Final
	private Thread mainThread;

	@Shadow
	@Final
	private ServerLevel level;

	@Unique
	private EmptyLevelChunk eh$empty;

	@Inject(method = "hasChunk", at = @At("HEAD"), cancellable = true)
	private void eh$onlyIfThere(int x, int z, CallbackInfoReturnable<Boolean> cir) {
		if (Thread.currentThread() == mainThread) {
			cir.setReturnValue(((ServerChunkCache) (Object) this).getChunkNow(x, z) != null);
		}
	}

	@Inject(method = "getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;", at = @At("HEAD"),
		cancellable = true)
	private void eh$noWaitWhileMoving(int x, int z, ChunkStatus status, boolean load, CallbackInfoReturnable<ChunkAccess> cir) {
		if (status != ChunkStatus.FULL || Thread.currentThread() != mainThread || !dev.extremehorizons.world.MoveScope.active()) {
			return;
		}
		if (((ServerChunkCache) (Object) this).getChunkNow(x, z) == null) {
			cir.setReturnValue(load ? eh$emptyAt(x, z) : null);
		}
	}

	@Unique
	private EmptyLevelChunk eh$emptyAt(int x, int z) {
		EmptyLevelChunk e = eh$empty;
		if (e == null || e.getPos().x() != x || e.getPos().z() != z) {
			Holder<Biome> plains = level.registryAccess().lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS);
			e = new EmptyLevelChunk(level, new ChunkPos(x, z), plains);
			eh$empty = e;
		}
		return e;
	}
}
