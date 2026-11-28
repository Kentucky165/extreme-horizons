package dev.extremehorizons.compat;

import net.fabricmc.loader.api.FabricLoader;

/** Iris is optional: every call is guarded, the API classes are only touched when Iris is loaded. */
public final class IrisCompat {
	public static final boolean LOADED = FabricLoader.getInstance().isModLoaded("iris");

	private IrisCompat() {
	}

	public static boolean packInUse() {
		return LOADED && Impl.packInUse();
	}

	/** the active pack's name (bug reports) */
	public static String packName() {
		if (!LOADED) {
			return "none";
		}
		try {
			return String.valueOf(net.irisshaders.iris.Iris.getCurrentPackName());
		} catch (Throwable t) {
			return "?";
		}
	}

	public static boolean shadowPass() {
		return LOADED && Impl.shadowPass();
	}

	/**
	 * the active pack's block ids (its block.properties) - which block states it treats specially, the light sources
	 * it makes glow among them; null without a pack in use or when the pack lists none
	 */
	public static it.unimi.dsi.fastutil.objects.Object2IntMap<net.minecraft.world.level.block.state.BlockState> blockIds() {
		return LOADED && packInUse() ? Impl.blockIds() : null;
	}

	/** harness / settings helper: select a shaderpack (file name in shaderpacks/) or "off", and reload Iris */
	public static String setPack(String pack) {
		if (!LOADED) {
			return "iris not installed";
		}
		return Impl.setPack(pack);
	}

	/** recompile the current pack (the DISTANT_HORIZONS define follows the LOD switch) */
	public static void reloadPack() {
		if (LOADED && packInUse()) {
			try {
				net.irisshaders.iris.Iris.reload();
			} catch (Throwable t) {
				dev.extremehorizons.ExtremeHorizons.LOG.warn("Iris reload failed", t);
			}
		}
	}

	private static final class Impl {
		static String setPack(String pack) {
			try {
				var cfg = net.irisshaders.iris.Iris.getIrisConfig();
				if (pack.equalsIgnoreCase("off")) {
					cfg.setShadersEnabled(false);
				} else {
					cfg.setShaderPackName(pack);
					cfg.setShadersEnabled(true);
				}
				cfg.save();
				net.irisshaders.iris.Iris.reload();
				return "shaders " + pack + " -> in use: " + packInUse();
			} catch (Throwable t) {
				return "shaders failed: " + t;
			}
		}

		static boolean packInUse() {
			try {
				return net.irisshaders.iris.api.v0.IrisApi.getInstance().isShaderPackInUse();
			} catch (Throwable t) {
				return false;
			}
		}

		static it.unimi.dsi.fastutil.objects.Object2IntMap<net.minecraft.world.level.block.state.BlockState> blockIds() {
			try {
				var ids = net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings.INSTANCE.getBlockStateIds();
				return ids == null || ids.isEmpty() ? null : ids;
			} catch (Throwable t) {
				return null;
			}
		}

		static boolean shadowPass() {
			try {
				return net.irisshaders.iris.api.v0.IrisApi.getInstance().isRenderingShadowPass();
			} catch (Throwable t) {
				return false;
			}
		}
	}
}
