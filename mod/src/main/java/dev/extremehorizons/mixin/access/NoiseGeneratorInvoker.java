package dev.extremehorizons.mixin.access;

import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import java.util.function.Supplier;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * The synchronous halves of createBiomes / fillFromNoise. The public methods hand the work to Minecraft's worldgen
 * executor; exact LOD generation runs them on its own low-priority threads instead, so it never queues ahead of the
 * server generating the chunks the player is about to enter.
 */
@Mixin(NoiseBasedChunkGenerator.class)
public interface NoiseGeneratorInvoker {
	@Invoker("doCreateBiomes")
	void eh$doCreateBiomes(Blender blender, RandomState randomState, StructureManager structureManager, ChunkAccess chunk);

	@Accessor("globalFluidPicker")
	Supplier<Aquifer.FluidPicker> eh$fluidPicker();

	@Invoker("doFill")
	ChunkAccess eh$doFill(Blender blender, StructureManager structureManager, RandomState randomState, ChunkAccess chunk, int cellMinY, int cellCountY);
}
