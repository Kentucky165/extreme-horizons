package dev.extremehorizons.mixin;

import dev.extremehorizons.gen.structure.StampWorld;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Structure pieces make their mobs as they are placed (a swamp hut's witch and cat, a mansion's illagers, an end
 * city's shulkers, a monument's elder guardians). Placed for the LODs (StampWorld) nothing of them is kept - and a cat
 * choosing its coat asks the real server level which structure it stands in: a chunk request from an LOD worker that
 * the server's main thread then has to answer by generating that chunk, kilometres away. While a thread places a
 * structure for the LODs no entity is made at all (every caller checks for null: creation fails for disabled types).
 */
@Mixin(EntityType.class)
public abstract class EntityCreateMixin {
	@Inject(method = "create(Lnet/minecraft/world/level/Level;Lnet/minecraft/world/entity/EntitySpawnReason;)Lnet/minecraft/world/entity/Entity;",
		at = @At("HEAD"), cancellable = true)
	private void eh$noEntitiesForLodStructures(Level level, EntitySpawnReason reason, CallbackInfoReturnable<Entity> cir) {
		if (StampWorld.PLACING.get()) {
			cir.setReturnValue(null);
		}
	}
}
