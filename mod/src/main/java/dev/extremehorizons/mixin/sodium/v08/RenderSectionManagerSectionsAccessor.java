package dev.extremehorizons.mixin.sodium.v08;

import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Sodium 0.8: sections by packed SectionPos in a map (0.9 keeps them in a SectionStorage: SodiumCompat.V09) */
@Mixin(value = RenderSectionManager.class, remap = false)
public interface RenderSectionManagerSectionsAccessor {
	@Accessor("sectionByPosition")
	it.unimi.dsi.fastutil.longs.Long2ReferenceMap<net.caffeinemc.mods.sodium.client.render.chunk.RenderSection> eh$sections();
}
