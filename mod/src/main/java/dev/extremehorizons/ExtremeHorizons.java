package dev.extremehorizons;

import dev.extremehorizons.core.EhConfig;
import dev.extremehorizons.harness.Harness;
import dev.extremehorizons.world.LodManager;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ExtremeHorizons implements ClientModInitializer {
	public static final String MOD_ID = "extremehorizons";
	public static final Logger LOG = LoggerFactory.getLogger("ExtremeHorizons");

	@Override
	public void onInitializeClient() {
		// R150: a setup this version cannot run with opens the game on a screen saying what to do, not a crash
		dev.extremehorizons.ui.StartupProblemScreen.install();
		LOG.info("hook check: {} mixins, {} members, {} calls into Sodium / Iris in {} ms - {}", dev.extremehorizons.core.HookCheck.mixins,
			dev.extremehorizons.core.HookCheck.members, dev.extremehorizons.core.HookCheck.links, dev.extremehorizons.core.HookCheck.nanos / 1_000_000,
			dev.extremehorizons.core.HookCheck.failed != null ? "could not run (" + dev.extremehorizons.core.HookCheck.failed + "), hooks left on"
				: !dev.extremehorizons.core.HookCheck.problems.isEmpty() ? dev.extremehorizons.core.HookCheck.problems.size() + " do not fit: the mod is off" : "all fit");
		for (String u : dev.extremehorizons.core.HookCheck.unsupported) {
			LOG.error("not supported yet: {} - the mod is off (only Big Globe and Tectonic are supported world generation mods)", u);
		}
		for (String w : dev.extremehorizons.core.HookCheck.warnings) {
			LOG.info("hook check (version-guarded code, not blocking): {}", w);
		}
		if (dev.extremehorizons.core.HookCheck.blocked()) {
			for (String p : dev.extremehorizons.core.HookCheck.problems) {
				LOG.error("does not fit: {}", p);
			}
			Harness.init(); // (the harness can still take its pictures)
			return;
		}
		try {
			init();
		} catch (Throwable t) {
			LOG.error("Extreme Horizons failed to start", t);
			dev.extremehorizons.core.HookCheck.add("startup: " + t);
		}
	}

	private void init() {
		dev.extremehorizons.compat.iris.ShaderPackFixes.log = s -> LOG.info(s);
		EhConfig.get().load();
		dev.extremehorizons.core.ThreadPriorities.start();
		dev.extremehorizons.core.GcGovernor.start();
		// real chunks: read each loaded chunk once its light has arrived, convert it off-thread
		ClientChunkEvents.CHUNK_UNLOAD.register((level, chunk) -> {
			LodManager lm = LodManager.get();
			if (lm != null && lm.level() == level) {
				lm.ingestBeforeUnload(chunk); // (a read still waiting is dropped: no light to read any more)
			}
			dev.extremehorizons.render.VanillaCoverage.chunkUnloaded(chunk.getPos().x(), chunk.getPos().z());
			dev.extremehorizons.compat.SodiumCompat.chunkUnloaded(chunk.getPos().x(), chunk.getPos().z());
		});
		ClientChunkEvents.CHUNK_LOAD.register((level, chunk) -> {
			dev.extremehorizons.render.VanillaCoverage.chunkLoaded(chunk.getPos().x(), chunk.getPos().z());
			LodManager m = LodManager.get();
			if (m != null && m.level() == level) {
				m.chunkLoaded(chunk.getPos().x(), chunk.getPos().z());
			}
		});
		dev.extremehorizons.world.PregenBand.registerTicket();
		dev.extremehorizons.compat.bigglobe.BigGlobeCompat.registerServerHooks();
		net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.START_SERVER_TICK.register(dev.extremehorizons.core.ServerTickWatch::start);
		net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.END_SERVER_TICK.register(dev.extremehorizons.core.ServerTickWatch::end);
		net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.END_SERVER_TICK.register(dev.extremehorizons.world.PregenBand::tick);
		net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.END_SERVER_TICK.register(dev.extremehorizons.core.GenOrder::tick);
		net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STOPPING.register(s -> dev.extremehorizons.world.PregenBand.releaseAll());
		net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STOPPED.register(s -> dev.extremehorizons.core.ParallelSteps.clearOrder());
		dev.extremehorizons.ui.EhCommands.register();
		dev.extremehorizons.ui.EhKeys.register();
		Harness.init();
		LOG.info("Extreme Horizons loaded");
	}
}
