package dev.extremehorizons.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import java.util.List;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import org.spongepowered.asm.mixin.Mixin;

/**
 * A template palette's per-block filter cache is a plain HashMap filled lazily; jigsaw assembly (structure starts)
 * and template placement (features) both fill it, which vanilla only did from one thread (ParallelSteps)
 */
@Mixin(StructureTemplate.Palette.class)
public abstract class StructurePaletteSyncMixin {
	@WrapMethod(method = "blocks(Lnet/minecraft/world/level/block/Block;)Ljava/util/List;")
	private List<StructureTemplate.StructureBlockInfo> eh$sync(Block block, Operation<List<StructureTemplate.StructureBlockInfo>> original) {
		synchronized (this) {
			return original.call(block);
		}
	}
}
