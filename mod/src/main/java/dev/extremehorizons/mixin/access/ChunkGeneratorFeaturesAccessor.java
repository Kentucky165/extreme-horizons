package dev.extremehorizons.mixin.access;

import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.FeatureSorter;
import net.minecraft.world.level.chunk.ChunkGenerator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * The generator's features per decoration step, in the order (and with the indices) it seeds them by - what the
 * world's own trees are placed from in the LODs (TreeLayer, R125) - and the biome settings it reads them through.
 */
@Mixin(ChunkGenerator.class)
public interface ChunkGeneratorFeaturesAccessor {
	@Accessor("featuresPerStep")
	Supplier<List<FeatureSorter.StepFeatureData>> eh$featuresPerStep();

	@Accessor("generationSettingsGetter")
	Function<Holder<Biome>, BiomeGenerationSettings> eh$generationSettings();
}
