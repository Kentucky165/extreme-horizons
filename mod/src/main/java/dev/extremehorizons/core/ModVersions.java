package dev.extremehorizons.core;

import net.fabricmc.loader.api.FabricLoader;

/**
 * Versions of the optional mods whose internals we hook, read once from the loader (safe to use from the mixin plugin:
 * no other mod's class is touched).
 */
public final class ModVersions {
	/**
	 * Sodium 0.9 or newer (MC 26.1.2; Iris 1.11+ needs it): the section storage, section flags, build task lists and
	 * the upload code changed, so a few hooks have a 0.8 and a 0.9 variant (mixin packages sodium.v08 / sodium.v09).
	 */
	public static final boolean SODIUM_09 = atLeast("sodium", 0, 9);

	private ModVersions() {
	}

	/** the mod is installed and its version's first two numbers are at least major.minor ("0.9.4-beta.1+mc26.1.2") */
	static boolean atLeast(String id, int major, int minor) {
		return FabricLoader.getInstance().getModContainer(id).map(c -> {
			String[] p = c.getMetadata().getVersion().getFriendlyString().split("[.+-]");
			try {
				int a = Integer.parseInt(p[0]), b = p.length > 1 ? Integer.parseInt(p[1]) : 0;
				return a > major || (a == major && b >= minor);
			} catch (NumberFormatException e) {
				return false;
			}
		}).orElse(false);
	}

	public static String sodium() {
		return FabricLoader.getInstance().getModContainer("sodium").map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("none");
	}
}
