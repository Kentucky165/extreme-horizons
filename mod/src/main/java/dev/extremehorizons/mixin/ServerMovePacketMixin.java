package dev.extremehorizons.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Marks the handling of a player's movement packet (see {@link ServerChunkCacheLoadedMixin}): in there, a chunk the
 * server has not generated yet reads as empty instead of making the server thread wait for the generator.
 */
@Mixin(ServerGamePacketListenerImpl.class)
public abstract class ServerMovePacketMixin {
	@WrapMethod(method = "handleMovePlayer")
	private void eh$movementScope(ServerboundMovePlayerPacket packet, Operation<Void> original) {
		dev.extremehorizons.world.MoveScope.enter();
		try {
			original.call(packet);
		} finally {
			dev.extremehorizons.world.MoveScope.exit();
		}
	}
}
