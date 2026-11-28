package dev.extremehorizons.mixin;

import dev.extremehorizons.gen.exact.LodGenRegion;
import net.minecraft.core.BlockPos;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.ServerLevelAccessor;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Exact LOD generation places structure templates into its private region; their entities (village cats, ...) were
 * created and finalized there, and a cat picking its variant asks the real server level which structure it stands in:
 * a synchronous chunk request from the LOD thread that made the server's main thread wait for worldgen (4-5 s
 * "can't keep up" stalls). LODs show no entities, so templates placed into an LOD region skip them.
 */
@Mixin(StructureTemplate.class)
public abstract class StructureTemplateEntitiesMixin {
	@Inject(method = "placeEntities", at = @At("HEAD"), cancellable = true)
	private void eh$noEntitiesInLods(ServerLevelAccessor level, BlockPos position, Mirror mirror, Rotation rotation, BlockPos pivot,
		BoundingBox boundingBox, boolean finalizeEntities, ProblemReporter problemReporter, CallbackInfo ci) {
		if (level instanceof LodGenRegion || level instanceof dev.extremehorizons.gen.structure.StampWorld.Region) {
			ci.cancel();
		}
	}
}
