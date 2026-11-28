package dev.extremehorizons.harness;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/**
 * Harness helper: the server generates a side x side patch of full chunks dist blocks east of a point (held by our
 * loading-only ticket: nothing ticks in them), handing each finished chunk to a callback on the server thread.
 */
final class PatchGen {
	private final LongArrayList queue = new LongArrayList();
	private final Long2ObjectOpenHashMap<CompletableFuture<?>> inFlight = new Long2ObjectOpenHashMap<>();
	private final TicketType type;
	private final Consumer<LevelChunk> onChunk;
	private int pos;
	private long start;
	double seconds;
	volatile boolean done;

	PatchGen(int dist, int side, double px, double pz, TicketType type, Consumer<LevelChunk> onChunk) {
		this.type = type;
		this.onChunk = onChunk;
		int cx0 = ((int) Math.floor(px + dist)) >> 4, cz0 = (((int) Math.floor(pz)) >> 4) - side / 2;
		for (int dz = 0; dz < side; dz++) {
			for (int dx = 0; dx < side; dx++) {
				queue.add(ChunkPos.pack(cx0 + dx, cz0 + dz));
			}
		}
	}

	/** server thread, every tick until done */
	void step(ServerLevel level) {
		if (start == 0) {
			start = System.nanoTime();
		}
		var cache = level.getChunkSource();
		var it = inFlight.long2ObjectEntrySet().fastIterator();
		while (it.hasNext()) {
			var e = it.next();
			if (!e.getValue().isDone()) {
				continue;
			}
			int cx = ChunkPos.getX(e.getLongKey()), cz = ChunkPos.getZ(e.getLongKey());
			LevelChunk c = cache.getChunkNow(cx, cz);
			if (c != null) {
				onChunk.accept(c);
			}
			cache.removeTicketWithRadius(type, new ChunkPos(cx, cz), 0);
			it.remove();
		}
		while (inFlight.size() < 160 && pos < queue.size()) {
			long k = queue.getLong(pos++);
			ChunkPos cp = new ChunkPos(ChunkPos.getX(k), ChunkPos.getZ(k));
			cache.addTicketWithRadius(type, cp, 0);
			inFlight.put(k, cache.getChunkFuture(cp.x(), cp.z(), ChunkStatus.FULL, true));
		}
		if (inFlight.isEmpty() && pos >= queue.size()) {
			seconds = (System.nanoTime() - start) / 1e9;
			done = true;
		}
	}
}
