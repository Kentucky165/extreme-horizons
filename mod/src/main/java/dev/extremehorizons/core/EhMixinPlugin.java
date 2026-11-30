package dev.extremehorizons.core;

import java.util.List;
import java.util.Set;
import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/**
 * Mixins into optional mods only apply when that mod is installed; the Sodium hooks whose targets changed between
 * Sodium 0.8 and 0.9 sit in sodium.v08 / sodium.v09 and only the installed version's set applies.
 */
public final class EhMixinPlugin implements IMixinConfigPlugin {
	/** R150: a hook does not fit the installed game / Sodium / Iris (HookCheck): none of this mod's mixins apply */
	private static boolean off;

	@Override
	public void onLoad(String mixinPackage) {
		try {
			org.spongepowered.asm.mixin.Mixins.registerErrorHandlerClass(EhMixinErrors.class.getName());
		} catch (Throwable t) {
			// (an older Mixin: hooks that fail crash as before)
		}
		HookCheck.run(EhMixinPlugin.class.getClassLoader(), EhMixinPlugin::applies);
		off = HookCheck.blocked();
	}

	@Override
	public String getRefMapperConfig() {
		return null;
	}

	@Override
	public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
		return !off && applies(mixinClassName);
	}

	/** the mixin is for this setup: its mod is installed, the right Sodium version's set */
	static boolean applies(String mixinClassName) {
		if (mixinClassName.contains(".mixin.sodium.")) {
			if (!FabricLoader.getInstance().isModLoaded("sodium")) {
				return false;
			}
			if (mixinClassName.contains(".mixin.sodium.v08.")) {
				return !ModVersions.SODIUM_09;
			}
			if (mixinClassName.contains(".mixin.sodium.v09.")) {
				return ModVersions.SODIUM_09;
			}
			return true;
		}
		if (mixinClassName.contains(".mixin.iris.")) {
			return FabricLoader.getInstance().isModLoaded("iris");
		}
		if (mixinClassName.contains(".mixin.bigglobe.")) {
			return FabricLoader.getInstance().isModLoaded("bigglobe");
		}
		return true;
	}

	@Override
	public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
	}

	@Override
	public List<String> getMixins() {
		return null;
	}

	@Override
	public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
	}

	@Override
	public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
	}
}
