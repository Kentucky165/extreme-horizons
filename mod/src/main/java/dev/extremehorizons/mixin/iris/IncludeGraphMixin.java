package dev.extremehorizons.mixin.iris;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import dev.extremehorizons.compat.iris.ShaderPackFixes;
import java.nio.file.Path;
import net.irisshaders.iris.shaderpack.include.IncludeGraph;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * R137: every file of a shaderpack passes here as Iris reads it (before includes, options and the preprocessor): the
 * mod's fixes for the pack go in (ShaderPackFixes) - the stock pack works, no special version to download.
 */
@Mixin(value = IncludeGraph.class, remap = false)
public abstract class IncludeGraphMixin {
	@ModifyReturnValue(method = "readFile", at = @At("RETURN"))
	private static String eh$packFixes(String source, Path path) {
		try {
			return ShaderPackFixes.apply(path.toString(), source);
		} catch (RuntimeException e) {
			ShaderPackFixes.log.accept("shaderpack fixes failed on " + path + ": " + e);
			return source;
		}
	}
}
