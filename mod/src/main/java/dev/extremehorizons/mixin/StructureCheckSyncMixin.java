package dev.extremehorizons.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import java.util.Map;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureCheck;
import net.minecraft.world.level.levelgen.structure.StructureCheckResult;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import org.spongepowered.asm.mixin.Mixin;

/** StructureCheck's maps are plain hash maps; vanilla only touched them from one generation thread (ParallelSteps) */
@Mixin(StructureCheck.class)
public abstract class StructureCheckSyncMixin {
	@WrapMethod(method = "checkStart")
	private StructureCheckResult eh$syncCheck(ChunkPos pos, Structure structure, StructurePlacement placement, boolean bl,
		Operation<StructureCheckResult> original) {
		synchronized (this) {
			return original.call(pos, structure, placement, bl);
		}
	}

	@WrapMethod(method = "onStructureLoad")
	private void eh$syncLoad(ChunkPos pos, Map<Structure, StructureStart> map, Operation<Void> original) {
		synchronized (this) {
			original.call(pos, map);
		}
	}

	@WrapMethod(method = "incrementReference")
	private void eh$syncRef(ChunkPos pos, Structure structure, Operation<Void> original) {
		synchronized (this) {
			original.call(pos, structure);
		}
	}
}
