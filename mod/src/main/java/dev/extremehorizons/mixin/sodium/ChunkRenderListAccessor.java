package dev.extremehorizons.mixin.sodium;

import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = ChunkRenderList.class, remap = false)
public interface ChunkRenderListAccessor {
	@Accessor("sectionsWithGeometryMap")
	long[] eh$geometryMap();
}
