package dev.extremehorizons.mixin;

import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * The server ticks a player's physics (travel, fluids, pose) every tick; vanilla skips that only for a spectator
 * touching unloaded chunks. A creative or survival player flying into chunks the server is still generating had every
 * block lookup there wait for the generator on the server thread. Every game mode now skips the physics part of the
 * tick until its surroundings are there ({@link ServerChunkCacheLoadedMixin}: "loaded" = generated); the rest of the
 * tick (containers, food, stats) runs as before.
 */
@Mixin(ServerPlayer.class)
public abstract class ServerPlayerTickMixin {
	@Redirect(method = "doTick", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerPlayer;isSpectator()Z", ordinal = 0))
	private boolean eh$anyGameMode(ServerPlayer self) {
		return true;
	}
}
