package dev.extremehorizons.mixin.sodium;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.LayerLightEventListener;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * harness diagnostics: sections Sodium meshed while the light engine had no light data for them (Sodium then uses full
 * daylight) - checked later against the engine (harness "meshlight report")
 */
@Mixin(targets = "net.caffeinemc.mods.sodium.client.world.cloned.ClonedChunkSection", remap = false)
public abstract class SodiumMeshLightProbeMixin {
	@WrapOperation(method = "copyLightArray", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/world/level/lighting/LayerLightEventListener;getDataLayerData(Lnet/minecraft/core/SectionPos;)Lnet/minecraft/world/level/chunk/DataLayer;"),
		require = 0)
	private static DataLayer eh$probe(LayerLightEventListener listener, SectionPos pos, Operation<DataLayer> original, net.minecraft.world.level.Level level,
		LightLayer type, SectionPos pos2) {
		DataLayer d = original.call(listener, pos);
		var probe = dev.extremehorizons.harness.Harness.meshLightMissing;
		if (d == null && probe != null) {
			probe.merge(pos.asLong(), 1 << type.ordinal(), (x, y) -> x | y);
		}
		return d;
	}
}
