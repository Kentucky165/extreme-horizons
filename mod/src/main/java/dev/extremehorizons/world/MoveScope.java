package dev.extremehorizons.world;

/**
 * The server handling a player's movement packet on this thread (set by ServerMovePacketMixin): chunks it has not
 * generated yet read as empty there instead of making the server thread wait (ServerChunkCacheLoadedMixin).
 */
public final class MoveScope {
	private static final ThreadLocal<int[]> DEPTH = ThreadLocal.withInitial(() -> new int[1]);

	private MoveScope() {
	}

	public static void enter() {
		DEPTH.get()[0]++;
	}

	public static void exit() {
		DEPTH.get()[0]--;
	}

	public static boolean active() {
		return DEPTH.get()[0] > 0;
	}
}
