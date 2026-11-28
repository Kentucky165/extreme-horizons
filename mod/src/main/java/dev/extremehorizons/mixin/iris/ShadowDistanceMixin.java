package dev.extremehorizons.mixin.iris;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.extremehorizons.compat.iris.IrisDhPath;
import net.irisshaders.iris.uniforms.MatrixUniforms;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** the shadow map's depth range keeps using the vanilla distance (the LOD distance would wreck its precision) */
@Mixin(value = MatrixUniforms.class, remap = false)
public abstract class ShadowDistanceMixin {
	@WrapOperation(method = "*", at = @At(value = "INVOKE", target = "Lnet/irisshaders/iris/compat/dh/DHCompat;getRenderDistance()I"), require = 0)
	private static int eh$vanillaShadowRange(Operation<Integer> original) {
		if (IrisDhPath.claimed()) {
			return net.minecraft.client.Minecraft.getInstance().options.getEffectiveRenderDistance();
		}
		return original.call();
	}
}
