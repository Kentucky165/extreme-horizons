package dev.extremehorizons.mixin;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * A structure template palette caches its blocks per block type in a plain HashMap, filled on first use. Exact LOD
 * generation assembles and places structures on its own threads while the server's worldgen threads do the same with
 * the same templates: concurrent computeIfAbsent threw ConcurrentModificationException (structure starts and feature
 * placement failed, the structure went missing from the LOD). A concurrent map makes the cache safe for everyone.
 */
@Mixin(StructureTemplate.Palette.class)
public abstract class StructurePaletteMixin {
	@Shadow
	@Final
	@Mutable
	private Map<Block, List<StructureTemplate.StructureBlockInfo>> cache;

	@Inject(method = "<init>", at = @At("RETURN"))
	private void eh$concurrentCache(List<StructureTemplate.StructureBlockInfo> blocks, CallbackInfo ci) {
		this.cache = new ConcurrentHashMap<>();
	}
}
