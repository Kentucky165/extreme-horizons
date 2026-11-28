package dev.extremehorizons.mixin.iris;

import dev.extremehorizons.compat.iris.IrisDhPath;
import java.util.HashMap;
import java.util.Map;
import net.irisshaders.iris.Iris;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * Chocapic-family packs (Bliss) have DH_OVERDRAW_PREVENTION: inside the outer 4 chunks of the render distance their
 * real water turns transparent wherever no real floor is drawn behind it, for the DH water to show through. The
 * coverage mask already decides where the real world and the LODs meet, so that hand-over only made a lighter ring
 * on the sea around the player. It is switched off for the pack while the LODs are on (unless the pack's own settings
 * file says otherwise).
 */
@Mixin(value = Iris.class, remap = false)
public abstract class PackOptionsMixin {
	@ModifyArg(method = "loadExternalShaderpack", at = @At(value = "INVOKE",
		target = "Lnet/irisshaders/iris/shaderpack/ShaderPack;<init>(Ljava/nio/file/Path;Ljava/util/Map;Lcom/google/common/collect/ImmutableList;Z)V"), index = 1)
	private static Map<String, String> eh$noOverdrawHandOver(Map<String, String> changed) {
		if (!IrisDhPath.claimed() || changed.containsKey("DH_OVERDRAW_PREVENTION")) {
			return changed;
		}
		Map<String, String> m = new HashMap<>(changed);
		m.put("DH_OVERDRAW_PREVENTION", "false");
		return m;
	}
}
