package dev.extremehorizons.core;

import org.spongepowered.asm.mixin.extensibility.IMixinConfig;
import org.spongepowered.asm.mixin.extensibility.IMixinErrorHandler;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/**
 * R150: a hook of this mod that fails anyway (HookCheck could not tell) is a warning, not a crash: the game starts, the
 * mod blocks play with the screen that says what to do (HookCheck.add, ui/StartupProblemScreen). Other mods' mixins are
 * left as Mixin decided.
 */
public final class EhMixinErrors implements IMixinErrorHandler {
	@Override
	public ErrorAction onPrepareError(IMixinConfig config, Throwable th, IMixinInfo mixin, ErrorAction action) {
		if (ours(mixin)) {
			HookCheck.add(simple(mixin) + ": " + th.getMessage());
			return ErrorAction.WARN;
		}
		return action;
	}

	@Override
	public ErrorAction onApplyError(String targetClassName, Throwable th, IMixinInfo mixin, ErrorAction action) {
		if (ours(mixin)) {
			HookCheck.add(simple(mixin) + " into " + targetClassName + ": " + th.getMessage());
			return ErrorAction.WARN;
		}
		return action;
	}

	private static boolean ours(IMixinInfo mixin) {
		return mixin != null && mixin.getClassName() != null && mixin.getClassName().startsWith("dev.extremehorizons.");
	}

	private static String simple(IMixinInfo mixin) {
		String n = mixin.getClassName();
		return n.substring(n.lastIndexOf('.') + 1);
	}
}
