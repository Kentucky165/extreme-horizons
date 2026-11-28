package dev.extremehorizons.mixin.iris;

import dev.extremehorizons.compat.iris.IrisDhPath;
import net.irisshaders.iris.compat.dh.DHCompat;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Iris asks DHCompat about "the LOD renderer" for its DH uniforms (dhFarPlane, dhNearPlane, dhRenderDistance,
 * dhProjection) and samplers (dhDepthTex, dhDepthTex1). Without Distant Horizons it answers with dummies; while
 * Extreme Horizons drives a shaderpack's DH programs it answers for us. With real DH installed nothing changes.
 */
@Mixin(value = DHCompat.class, remap = false)
public abstract class DHCompatMixin {
	@Inject(method = "getFarPlane", at = @At("HEAD"), cancellable = true)
	private static void eh$far(CallbackInfoReturnable<Float> cir) {
		if (IrisDhPath.claimed()) {
			cir.setReturnValue(IrisDhPath.farPlane());
		}
	}

	@Inject(method = "getNearPlane", at = @At("HEAD"), cancellable = true)
	private static void eh$near(CallbackInfoReturnable<Float> cir) {
		if (IrisDhPath.claimed()) {
			cir.setReturnValue(IrisDhPath.nearPlane());
		}
	}

	@Inject(method = "getRenderDistance", at = @At("HEAD"), cancellable = true)
	private static void eh$distance(CallbackInfoReturnable<Integer> cir) {
		if (IrisDhPath.claimed()) {
			cir.setReturnValue(IrisDhPath.renderDistanceBlocks());
		}
	}

	@Inject(method = "getProjection", at = @At("HEAD"), cancellable = true)
	private static void eh$projection(CallbackInfoReturnable<Matrix4f> cir) {
		if (IrisDhPath.claimed()) {
			cir.setReturnValue(IrisDhPath.projection());
		}
	}

	@Inject(method = "hasRenderingEnabled", at = @At("HEAD"), cancellable = true)
	private static void eh$enabled(CallbackInfoReturnable<Boolean> cir) {
		if (IrisDhPath.claimed()) {
			cir.setReturnValue(true);
		}
	}

	@Inject(method = "getDepthTex", at = @At("HEAD"), cancellable = true)
	private void eh$depth(CallbackInfoReturnable<Integer> cir) {
		if (IrisDhPath.claimed()) {
			cir.setReturnValue(IrisDhPath.depthTexture());
		}
	}

	@Inject(method = "getDepthTexNoTranslucent", at = @At("HEAD"), cancellable = true)
	private void eh$depthOpaque(CallbackInfoReturnable<Integer> cir) {
		if (IrisDhPath.claimed()) {
			cir.setReturnValue(IrisDhPath.depthTextureOpaque());
		}
	}
}
