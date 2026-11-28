package dev.extremehorizons.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.platform.Window;
import org.lwjgl.glfw.GLFW;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * 26.1 asks GLFW for a 3.3 core context and NVIDIA hands out exactly 3.3, which hides the 4.x features the LOD
 * renderer needs (compute, SSBOs, multi-draw-indirect-count, clip control, DSA). Ask for 4.6 core first; a 4.6 core
 * context is a strict superset for vanilla. If the driver refuses, fall back to vanilla's own 3.3 request.
 */
@Mixin(Window.class)
public abstract class WindowMixin {
	@WrapOperation(method = "createGlfwWindow", at = @At(value = "INVOKE", target = "Lorg/lwjgl/glfw/GLFW;glfwCreateWindow(IILjava/lang/CharSequence;JJ)J"))
	private static long eh$requestGl46(int width, int height, CharSequence title, long monitor, long share, Operation<Long> original) {
		harnessPlacement();
		GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR, 4);
		GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR, 6);
		long handle = original.call(width, height, title, monitor, share);
		if (handle != 0L) {
			return handle;
		}
		GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR, 3);
		GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR, 3);
		return original.call(width, height, title, monitor, share);
	}

	/**
	 * harness runs (tools/run.ps1 writes eh-harness/window.txt: "x y"): the test window opens at that spot (the second
	 * monitor) and never takes the focus - the first one stays free for other use
	 */
	private static void harnessPlacement() {
		java.nio.file.Path f = java.nio.file.Path.of("eh-harness", "window.txt");
		if (!java.nio.file.Files.isRegularFile(f)) {
			return;
		}
		try {
			String[] xy = java.nio.file.Files.readString(f).trim().split("\\s+");
			GLFW.glfwWindowHint(GLFW.GLFW_POSITION_X, Integer.parseInt(xy[0]));
			GLFW.glfwWindowHint(GLFW.GLFW_POSITION_Y, Integer.parseInt(xy[1]));
			GLFW.glfwWindowHint(GLFW.GLFW_FOCUSED, GLFW.GLFW_FALSE);
			GLFW.glfwWindowHint(GLFW.GLFW_FOCUS_ON_SHOW, GLFW.GLFW_FALSE);
		} catch (Exception | LinkageError ignored) {
			// no placement: the default
		}
	}
}
