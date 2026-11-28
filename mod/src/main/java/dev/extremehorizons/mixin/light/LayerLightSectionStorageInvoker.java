package dev.extremehorizons.mixin.light;

import net.minecraft.world.level.lighting.LayerLightSectionStorage;
import net.minecraft.world.level.lighting.LightEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(LayerLightSectionStorage.class)
public interface LayerLightSectionStorageInvoker {
	@Invoker("markNewInconsistencies")
	void eh$markNewInconsistencies(LightEngine<?, ?> engine);

	@Invoker("swapSectionMap")
	void eh$swapSectionMap();
}
