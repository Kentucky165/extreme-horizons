package dev.extremehorizons.mixin.sodium;

import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.SortedRenderLists;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** both Sodium 0.8 and 0.9; the section lookup differs (v08.RenderSectionManagerSectionsAccessor, SodiumCompat.V09) */
@Mixin(value = RenderSectionManager.class, remap = false)
public interface RenderSectionManagerAccessor {
	@Accessor("renderLists")
	SortedRenderLists eh$renderLists();
}
