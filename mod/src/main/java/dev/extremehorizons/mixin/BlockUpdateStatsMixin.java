package dev.extremehorizons.mixin;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** harness diagnostics: block changes the server sends, counted by old -> new block (light-heavy floods) */
@Mixin(ClientLevel.class)
public abstract class BlockUpdateStatsMixin {
	@Inject(method = "setServerVerifiedBlockState", at = @At("HEAD"))
	private void eh$count(BlockPos pos, BlockState state, int flags, CallbackInfo ci) {
		if (dev.extremehorizons.harness.Harness.blockStats != null) {
			BlockState old = ((ClientLevel) (Object) this).getBlockState(pos);
			String k = old.getBlock().getDescriptionId().replace("block.minecraft.", "") + " -> " + state.getBlock().getDescriptionId().replace("block.minecraft.", "")
				+ (net.minecraft.world.level.lighting.LightEngine.hasDifferentLightProperties(old, state) ? " [light]" : "");
			dev.extremehorizons.harness.Harness.blockStats.merge(k, 1, Integer::sum);
		}
	}
}
