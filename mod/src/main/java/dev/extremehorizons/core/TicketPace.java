package dev.extremehorizons.core;

import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

/**
 * Server thread: where a player's chunk ticket (and the chunks sent to it) is centred. It follows the player while the
 * area around the ticket is at least half loaded; past that the ticket waits for its area and then jumps to the
 * player (or after 10 s whatever is loaded). At elytra speeds real chunks keep up and nothing changes; flying faster
 * than they can be made, the chunks in between are never asked for instead of all being made and saved afterwards.
 */
public final class TicketPace {
	private static final long MAX_HOLD_MS = 10_000;
	private static final java.util.Map<ServerPlayer, long[]> HELD = new java.util.WeakHashMap<>();
	/** harness: moves held back, jumps after a hold */
	public static volatile long held, jumps;

	private TicketPace() {
	}

	public static SectionPos pace(ServerLevel level, ServerPlayer player, SectionPos now, int viewDistance) {
		SectionPos last = player.getLastSectionPos();
		if (!EhConfig.get().ticketPace || last.x() == now.x() && last.z() == now.z()) {
			return now;
		}
		long[] state = HELD.computeIfAbsent(player, p -> new long[1]);
		long ms = System.currentTimeMillis();
		int r = Math.max(2, viewDistance), r2 = r * r, total = 0, missing = 0;
		var chunks = level.getChunkSource();
		for (int dz = -r; dz <= r; dz++) {
			for (int dx = -r; dx <= r; dx++) {
				if (dx * dx + dz * dz <= r2) {
					total++;
					if (chunks.getChunkNow(last.x() + dx, last.z() + dz) == null) {
						missing++;
					}
				}
			}
		}
		if (missing * 2 > total && (state[0] == 0 || ms - state[0] < MAX_HOLD_MS)) {
			if (state[0] == 0) {
				state[0] = ms;
			}
			held++;
			return last;
		}
		if (state[0] != 0) {
			jumps++;
		}
		state[0] = 0;
		return now;
	}
}
