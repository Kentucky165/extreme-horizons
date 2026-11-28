package dev.extremehorizons.mixin.bigglobe;

import builderb0y.bigglobe.chunkgen.BigGlobeScriptedChunkGenerator;
import builderb0y.bigglobe.columns.scripted.ScriptedColumn;
import builderb0y.bigglobe.columns.scripted.ScriptedColumnLookup;
import dev.extremehorizons.compat.bigglobe.BigGlobeGrowFlag;
import net.minecraft.world.level.LevelHeightAccessor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Each Big Globe tree makes its own column lookup (and computes every column it touches again). While Extreme
 * Horizons grows a region's trees for the LODs (BigGlobeGrowFlag) they share one per thread: the same columns, the
 * same values (they only depend on the position), computed once.
 */
@Mixin(value = BigGlobeScriptedChunkGenerator.class, remap = false)
public abstract class BigGlobeGrowLookupMixin {
	@Shadow
	public abstract ScriptedColumn.ConfiguredColumnFactory configuredColumnFactory(LevelHeightAccessor height, ScriptedColumn.Hints hints);

	@Inject(method = "newColumnLookup", at = @At("HEAD"), cancellable = true)
	private void eh$shared(LevelHeightAccessor height, ScriptedColumn.Hints hints, CallbackInfoReturnable<ScriptedColumnLookup.Impl> cir) {
		if (!BigGlobeGrowFlag.growing()) {
			return;
		}
		Object shared = BigGlobeGrowFlag.sharedLookup(hints);
		if (shared == null) {
			shared = new ScriptedColumnLookup.Impl(configuredColumnFactory(height, hints));
			BigGlobeGrowFlag.setSharedLookup(hints, shared);
		}
		cir.setReturnValue((ScriptedColumnLookup.Impl) shared);
	}
}
