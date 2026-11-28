package dev.extremehorizons.mixin.iris;

import com.google.common.collect.ImmutableList;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import dev.extremehorizons.compat.iris.IrisDhPath;
import net.irisshaders.iris.gl.shader.StandardMacros;
import net.irisshaders.iris.helpers.StringPair;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** shaderpacks switch their fog, depth handling and DH programs on with this define */
@Mixin(value = StandardMacros.class, remap = false)
public abstract class StandardMacrosMixin {
	@ModifyReturnValue(method = "createStandardEnvironmentDefines", at = @At("RETURN"))
	private static ImmutableList<StringPair> eh$distantHorizonsDefine(ImmutableList<StringPair> defines) {
		if (!IrisDhPath.claimed()) {
			return defines;
		}
		for (StringPair p : defines) {
			if (p.key().equals("DISTANT_HORIZONS")) {
				return defines;
			}
		}
		return ImmutableList.<StringPair>builder().addAll(defines).add(new StringPair("DISTANT_HORIZONS", "")).build();
	}
}
