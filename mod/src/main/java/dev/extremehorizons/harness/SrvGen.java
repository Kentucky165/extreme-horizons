package dev.extremehorizons.harness;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.concurrent.CompletableFuture;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/**
 * harness "srvgen <status> <side> <cap> [offsetChunks]": the server's own generation of a side x side square of
 * chunks never loaded before (offset chunks east of the player) up to {@code status} (features / full), at most
 * {@code cap} chunks in flight, each held by a ticket of exactly that status' level. Reports chunks per second and the
 * server tick while it ran: how fast the real world can be made when nothing waits for full chunks.
 */
final class SrvGen {
	private final ChunkStatus status;
	private final int cap;
	private final LongArrayList queue = new LongArrayList();
	private final Long2ObjectOpenHashMap<CompletableFuture<?>> inFlight = new Long2ObjectOpenHashMap<>();
	private final TicketType type;
	private final int radius;
	private int pos, done, failed;
	private long start;
	private double tickSum;
	private int ticks;
	private float tickMax;
	volatile String result;
	/** srvgen ... hash: a digest of what was generated (two mod sets made the same chunks when the digests match) */
	boolean hash;
	private long digest;
	private int hashed;
	private final StringBuilder perChunk = new StringBuilder();
	private final java.util.IdentityHashMap<Object, Long> names = new java.util.IdentityHashMap<>();

	SrvGen(String statusName, int side, int cap, int offset, ServerLevel level, double px, double pz, TicketType type) {
		this.status = switch (statusName) {
			case "features" -> ChunkStatus.FEATURES;
			case "carvers" -> ChunkStatus.CARVERS;
			case "noise" -> ChunkStatus.NOISE;
			case "light" -> ChunkStatus.LIGHT;
			default -> ChunkStatus.FULL;
		};
		this.cap = cap;
		this.type = type;
		// addTicketWithRadius(type, pos, r) holds the chunk at level 33 - r: a negative radius is a lower status
		this.radius = 33 - ChunkLevel.byStatus(status);
		int cx0 = ((int) Math.floor(px) >> 4) + offset, cz0 = ((int) Math.floor(pz) >> 4) - side / 2;
		// nearest first in rows, like a band filling outwards
		for (int dz = 0; dz < side; dz++) {
			for (int dx = 0; dx < side; dx++) {
				queue.add(ChunkPos.pack(cx0 + dx, cz0 + dz));
			}
		}
	}

	/** server thread, once per server tick until it returns true */
	boolean step(MinecraftServer server, ServerLevel level) {
		if (start == 0) {
			start = System.nanoTime();
		}
		float t = server.getCurrentSmoothedTickTime();
		tickSum += t;
		ticks++;
		tickMax = Math.max(tickMax, t);
		var cache = level.getChunkSource();
		var it = inFlight.long2ObjectEntrySet().fastIterator();
		while (it.hasNext()) {
			var e = it.next();
			if (!e.getValue().isDone()) {
				continue;
			}
			if (e.getValue().isCompletedExceptionally()) {
				failed++;
			} else {
				done++;
				if (hash && e.getValue().getNow(null) instanceof net.minecraft.server.level.ChunkResult<?> cr
					&& cr.orElse(null) instanceof net.minecraft.world.level.chunk.ChunkAccess ca) {
					long h = chunkHash(ca);
					// (order-free: chunks finish in any order)
					digest += h;
					hashed++;
					perChunk.append(ca.getPos().x()).append(' ').append(ca.getPos().z()).append(' ').append(Long.toHexString(h)).append('\n');
				}
			}
			cache.removeTicketWithRadius(type, new ChunkPos(ChunkPos.getX(e.getLongKey()), ChunkPos.getZ(e.getLongKey())), radius);
			it.remove();
		}
		while (inFlight.size() < cap && pos < queue.size()) {
			long k = queue.getLong(pos++);
			ChunkPos cp = new ChunkPos(ChunkPos.getX(k), ChunkPos.getZ(k));
			cache.addTicketWithRadius(type, cp, radius);
			inFlight.put(k, cache.getChunkFuture(cp.x(), cp.z(), status, true));
		}
		if (inFlight.isEmpty() && pos >= queue.size()) {
			double s = (System.nanoTime() - start) / 1e9;
			result = String.format(java.util.Locale.ROOT, "srvgen %s: %d chunks (%d failed) in %.1f s = %.1f chunks/s, cap %d, server tick avg %.1f max %.1f ms",
				status, done, failed, s, done / s, cap, tickSum / Math.max(1, ticks), tickMax)
				+ (hash ? String.format(java.util.Locale.ROOT, " | digest %016x over %d chunks (blocks + biomes; per chunk in srvgen-%s.txt)", digest, hashed,
					status.toString().replace(':', '_')) : "");
			if (hash) {
				// (no ':' in a Windows file name)
				Harness.dump("srvgen-" + status.toString().replace(':', '_') + ".txt", perChunk.toString());
			}
			return true;
		}
		return false;
	}

	/** every block state and noise biome of the chunk by name (ids differ between mod sets), and its position */
	private long chunkHash(net.minecraft.world.level.chunk.ChunkAccess ca) {
		long h = ca.getPos().x() * 0x9E3779B97F4A7C15L + ca.getPos().z() * 0xC2B2AE3D27D4EB4FL;
		var sections = ca.getSections();
		for (var sec : sections) {
			for (int y = 0; y < 16; y++) {
				for (int z = 0; z < 16; z++) {
					for (int x = 0; x < 16; x++) {
						h = h * 0x100000001B3L + names.computeIfAbsent(sec.getBlockState(x, y, z), st -> (long) st.toString().hashCode());
					}
				}
			}
			for (int y = 0; y < 4; y++) {
				for (int z = 0; z < 4; z++) {
					for (int x = 0; x < 4; x++) {
						h = h * 0x100000001B3L + names.computeIfAbsent(sec.getNoiseBiome(x, y, z),
							b -> (long) ((net.minecraft.core.Holder<?>) b).unwrapKey().map(k -> k.identifier().toString()).orElse("?").hashCode() * 31);
					}
				}
			}
		}
		h ^= h >>> 29;
		h *= 0xBF58476D1CE4E5B9L;
		return h ^ (h >>> 32);
	}
}
