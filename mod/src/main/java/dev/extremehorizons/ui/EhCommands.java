package dev.extremehorizons.ui;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import dev.extremehorizons.core.EhConfig;
import dev.extremehorizons.core.FrameStats;
import dev.extremehorizons.render.LodRenderer;
import dev.extremehorizons.world.LodManager;
import java.util.Locale;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

/**
 * /eh               status
 * /eh toggle        LODs on/off
 * /eh set k v       change a setting (saved)
 * /eh get [k]       show settings
 * /eh reload        rebuild every LOD of this dimension
 */
public final class EhCommands {
	private EhCommands() {
	}

	public static void register() {
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, registry) -> dispatcher.register(
			ClientCommands.literal("eh")
				.executes(EhCommands::status)
				.then(ClientCommands.literal("toggle").executes(c -> {
					boolean on = !EhConfig.get().enabled;
					EhConfig.get().set("enabled", Boolean.toString(on));
					EhConfig.get().save();
					LodManager.onLevelChange(Minecraft.getInstance().level);
					dev.extremehorizons.compat.IrisCompat.reloadPack();
					c.getSource().sendFeedback(Component.literal("Extreme Horizons " + (on ? "on" : "off")));
					return 1;
				}))
				.then(ClientCommands.literal("reload").executes(c -> {
					LodManager.onLevelChange(Minecraft.getInstance().level);
					c.getSource().sendFeedback(Component.literal("Extreme Horizons: rebuilding LODs"));
					return 1;
				}))
				.then(ClientCommands.literal("get")
					.executes(c -> {
						StringBuilder b = new StringBuilder("Extreme Horizons settings:");
						for (String k : EhConfig.get().keys()) {
							b.append("\n ").append(k).append(" = ").append(EhConfig.get().getString(k));
						}
						c.getSource().sendFeedback(Component.literal(b.toString()));
						return 1;
					})
					.then(ClientCommands.argument("key", StringArgumentType.word())
						.suggests((c, s) -> {
							for (String k : EhConfig.get().keys()) {
								s.suggest(k);
							}
							return s.buildFuture();
						})
						.executes(c -> {
							String k = StringArgumentType.getString(c, "key");
							c.getSource().sendFeedback(Component.literal(k + " = " + EhConfig.get().getString(k)));
							return 1;
						})))
				.then(ClientCommands.literal("set")
					.then(ClientCommands.argument("key", StringArgumentType.word())
						.suggests((c, s) -> {
							for (String k : EhConfig.get().keys()) {
								s.suggest(k);
							}
							return s.buildFuture();
						})
						.then(ClientCommands.argument("value", StringArgumentType.greedyString())
							.executes(EhCommands::set))))));
	}

	private static int set(CommandContext<FabricClientCommandSource> c) {
		String k = StringArgumentType.getString(c, "key");
		String v = StringArgumentType.getString(c, "value");
		if (!EhConfig.get().set(k, v)) {
			c.getSource().sendError(Component.literal("unknown setting or bad value: " + k + " = " + v));
			return 0;
		}
		EhConfig.get().save();
		applySideEffects(k);
		c.getSource().sendFeedback(Component.literal(k + " = " + EhConfig.get().getString(k)));
		return 1;
	}

	/** settings that need more than a field write: rebuild the LOD world and/or recompile the shaderpack */
	public static void applySideEffects(String k) {
		if (k.equals("threads") || k.equals("seedGeneration") || k.equals("ingestChunks") || k.equals("trees") || k.equals("enabled")
			|| k.equals("saveLods") || k.equals("bigGlobeTints") || k.equals("tintStep") || k.equals("canopyDither") || k.equals("structureLayer")
			|| k.equals("structureMaxLevel") || k.equals("exactTrees") || k.equals("exactTreeChunks")) {
			LodManager.onLevelChange(Minecraft.getInstance().level);
		}
		if (k.equals("enabled") || k.equals("shaderIntegration") || k.equals("lodDistanceChunks") || k.equals("lodDistanceRoofChunks")) {
			dev.extremehorizons.compat.IrisCompat.reloadPack();
		}
	}

	private static int status(CommandContext<FabricClientCommandSource> c) {
		LodManager m = LodManager.get();
		LodRenderer r = LodRenderer.getIfCreated();
		String s = m == null ? "Extreme Horizons: no LOD world (disabled or not in a world)" : "Extreme Horizons: " + m.statsLine();
		if (r != null) {
			// GPU timing costs driver syncs: only from the first /eh stats on (this session)
			boolean timing = LodRenderer.gpuTiming;
			LodRenderer.gpuTiming = true;
			s += !timing ? String.format(Locale.ROOT, "\nCPU %.2f ms, quads drawn %d (GPU timing starts now: /eh stats again for it)", FrameStats.lastLodCpuMs,
				r.quadsDrawn()) : String.format(Locale.ROOT, "\nGPU %.2f ms, CPU %.2f ms, quads drawn %d", FrameStats.lastLodGpuMs, FrameStats.lastLodCpuMs, r.quadsDrawn());
		}
		c.getSource().sendFeedback(Component.literal(s));
		return 1;
	}
}
