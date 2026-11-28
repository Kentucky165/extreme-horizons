package dev.extremehorizons.core;

import net.minecraft.server.MinecraftServer;

/**
 * How long the server's current tick has been running (0 between ticks). Background work that queues on the same
 * resources the server thread is waiting for (Big Globe's one structure thread: Lithostitched asks it for the
 * structure at every player each tick) holds back while a tick overruns - a join into the nether stalled the server
 * 3 s without the LODs and 6 s with their structure lookups queued ahead of it.
 */
public final class ServerTickWatch {
	private static volatile long tickStart;

	private ServerTickWatch() {
	}

	public static void start(MinecraftServer server) {
		tickStart = System.nanoTime();
	}

	public static void end(MinecraftServer server) {
		tickStart = 0;
	}

	/** milliseconds the server's current tick has been running, 0 between ticks */
	public static long runningMs() {
		long t = tickStart;
		return t == 0 ? 0 : (System.nanoTime() - t) / 1_000_000L;
	}
}
