package dev.extremehorizons.mixin;

import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.entity.EntityAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * The player's chunk ticket follows it only while the area around the ticket is mostly loaded (TicketPace): flying
 * faster than chunks can be made (2000 b/s), every chunk along the way was asked for, generated half way, unloaded and
 * saved - 20k chunk tasks after 20 s, the server ticking once in seconds and the heap full. Held, the ticket jumps to
 * the player once its area is done, so at most about one view of chunks is in the works.
 */
@Mixin(ChunkMap.class)
public abstract class PlayerTicketPaceMixin {
	@Shadow
	@Final
	ServerLevel level;

	@Shadow
	private int getPlayerViewDistance(ServerPlayer player) {
		throw new AssertionError();
	}

	@Redirect(method = "move", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/core/SectionPos;of(Lnet/minecraft/world/level/entity/EntityAccess;)Lnet/minecraft/core/SectionPos;"))
	private SectionPos eh$paceTicket(EntityAccess entity) {
		SectionPos now = SectionPos.of(entity);
		if (!(entity instanceof ServerPlayer player)) {
			return now;
		}
		return dev.extremehorizons.core.TicketPace.pace(level, player, now, getPlayerViewDistance(player));
	}
}
