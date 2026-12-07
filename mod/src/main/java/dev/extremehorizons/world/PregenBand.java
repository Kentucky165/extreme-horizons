package dev.extremehorizons.world;

import dev.extremehorizons.ExtremeHorizons;
import dev.extremehorizons.core.EhConfig;
import dev.extremehorizons.ingest.ChunkIngestor;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;

/**
 * The real world, ahead of the player. Minecraft's tree placement depends on the order chunks are generated in (a
 * tree blocked by a neighbour's leaves shifts every later tree of the chunk), so no prediction - not even the world's
 * own generator run privately - matches the chunks the server will make: exact generation agreed with the real top
 * block in only half of the columns. So in a band from the view distance out to {@code pregenRadiusChunks} the
 * integrated server generates (and saves) the real chunks itself, nearest to where the player is heading first, and
 * the LODs are built from those: what the LOD shows there is what loads later, tree for tree.
 *
 * Server thread only. A ticket of our own type (loading, no simulation, no timeout) holds each chunk at FULL until
 * it is done; it is then read (a cheap copy of its sections and light, converted off-thread) and released, so the
 * server unloads and saves it. Few chunks at a time, fewer while moving, none while the server falls behind.
 */
public final class PregenBand {
	private static TicketType ticket;
	private static final Long2ObjectOpenHashMap<CompletableFuture<?>> inFlight = new Long2ObjectOpenHashMap<>();
	/** chunks requested this session (done or failed): not asked for again */
	private static final LongOpenHashSet done = new LongOpenHashSet();
	private static final LongArrayList queue = new LongArrayList();
	private static int queuePos;
	/**
	 * finished chunks whose ticket is still held, oldest first (and the tick each finished at). Releasing a chunk the
	 * moment it was done let the half-generated chunks around it unload - each of them saved - while the next chunks
	 * of the band, right beside it, loaded them again from the save, took them a step further and dropped them again:
	 * about nine saves per generated chunk, 20,000 of them waiting to be encoded and written after a minute, every
	 * worker thread of the game busy encoding. Held for a while, the neighbourhood stays loaded until the band has
	 * moved on, and each chunk is saved once.
	 */
	private static final it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue held = new it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue();
	private static final it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue heldAt = new it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue();
	private static final int HOLD_TICKS = 600, MAX_HELD = 1600;
	/** the server's saves not written yet (ChunkMap.activeChunkWrites): the band waits while they pile up */
	private static java.lang.reflect.Field activeWrites;
	private static boolean savesBehind;
	public static volatile int savesPending;
	private static long lastPlanTick = -1000;
	private static int planCx = Integer.MIN_VALUE, planCz;
	private static ServerLevel lastLevel;
	private static double lastX = Double.NaN, lastZ, velX, velZ;
	private static boolean busy;
	private static long tick;
	// stats (any thread)
	public static volatile int lastCap, generated, failed;
	/**
	 * The player's own chunks are behind: inside the view distance, chunks near the player not loaded yet (after
	 * flying faster than the server generates, a teleport, joining). Every bit of our world generation (the band,
	 * exact tiles, structure stamps) waits then: it runs the same generator on the same cores and only slowed the
	 * chunks the player is waiting for. Any thread may read it.
	 */
	public static volatile boolean playerChunksBehind;
	public static volatile int viewMissing, viewTotal;
	/** set by the client (render thread, singleplayer): view chunks it has not received yet */
	public static volatile int clientViewMissing;
	/** harness A/B: never behind (the generation gate off) */
	public static volatile boolean debugNoGate;

	private PregenBand() {
	}

	/** mod init: our ticket type (built-in registries take entries until mod initialisation is over) */
	public static void registerTicket() {
		try {
			ticket = Registry.register(BuiltInRegistries.TICKET_TYPE, Identifier.fromNamespaceAndPath(ExtremeHorizons.MOD_ID, "pregen"),
				new TicketType(0L, TicketType.FLAG_LOADING));
		} catch (RuntimeException e) {
			ExtremeHorizons.LOG.warn("pregen ticket type could not be registered; real chunks ahead of the player are off", e);
			ticket = null;
		}
	}

	/** our ticket type (harness benchmarks hold chunks with it too); null if it could not be registered */
	public static TicketType ticketType() {
		return ticket;
	}

	private static boolean lodLoading;

	public static String stats() {
		return "pregen in flight " + inFlight.size() + "/" + lastCap + ", generated " + generated + ", failed " + failed + ", queued "
			+ Math.max(0, queue.size() - queuePos) + ", held " + held.size() + ", saves pending " + savesPending;
	}

	private static int activeWrites(ServerLevel level) {
		try {
			if (activeWrites == null) {
				java.lang.reflect.Field f = net.minecraft.server.level.ChunkMap.class.getDeclaredField("activeChunkWrites");
				f.setAccessible(true);
				activeWrites = f;
			}
			return ((java.util.concurrent.atomic.AtomicInteger) activeWrites.get(level.getChunkSource().chunkMap)).get();
		} catch (ReflectiveOperationException | RuntimeException e) {
			return 0;
		}
	}

	/** server thread, end of every server tick */
	public static void tick(MinecraftServer server) {
		tick++;
		EhConfig cfg = EhConfig.get();
		LodManager m = LodManager.get();
		ServerPlayer player = null;
		if (m != null) {
			for (ServerPlayer p : server.getPlayerList().getPlayers()) {
				if (p.level().dimension() == m.level().dimension()) {
					player = p;
					break;
				}
			}
		}
		ServerLevel level = player != null ? player.level() : null;
		if (level != null && tick % 5 == 0) {
			checkView(level, player, server.getPlayerList().getViewDistance());
		} else if (level == null) {
			playerChunksBehind = false;
		}
		if (ticket == null || level == null || !cfg.pregen || !cfg.enabled || !m.acceptsRealChunks() || !m.pregenAllowed()) {
			releaseAll();
			return;
		}
		if (level != lastLevel) {
			releaseAll();
			done.clear();
			queue.clear();
			queuePos = 0;
			lastLevel = level;
			lastX = Double.NaN;
		}
		// finished chunks: copy (sections and light; only this thread may read them), convert elsewhere, release
		if (!inFlight.isEmpty()) {
			var it = inFlight.long2ObjectEntrySet().fastIterator();
			while (it.hasNext()) {
				var e = it.next();
				if (!e.getValue().isDone()) {
					continue;
				}
				long k = e.getLongKey();
				int cx = ChunkPos.getX(k), cz = ChunkPos.getZ(k);
				LevelChunk c = level.getChunkSource().getChunkNow(cx, cz);
				if (c != null) {
					m.acceptRealChunk(ChunkIngestor.capture(level, c));
					generated++;
				} else {
					failed++;
				}
				if (cfg.pregenHoldTickets) {
					held.enqueue(k);
					heldAt.enqueue(tick);
				} else {
					level.getChunkSource().removeTicketWithRadius(ticket, new ChunkPos(cx, cz), 0);
				}
				done.add(k);
				it.remove();
			}
		}
		// held tickets: let go after a while (the band has moved on), or when there are many
		while (!held.isEmpty() && (held.size() > MAX_HELD || tick - heldAt.firstLong() >= HOLD_TICKS)) {
			long k = held.dequeueLong();
			heldAt.dequeueLong();
			level.getChunkSource().removeTicketWithRadius(ticket, new ChunkPos(ChunkPos.getX(k), ChunkPos.getZ(k)), 0);
		}
		// saves the server has not written yet: generating more only adds to them (and to the heap they sit in)
		int pending = activeWrites(level);
		savesPending = pending;
		savesBehind = savesBehind ? pending > 96 : pending > 512;
		// where the player is heading (blocks per second, smoothed)
		double x = player.getX(), z = player.getZ();
		if (!Double.isNaN(lastX)) {
			double vx = (x - lastX) * 20, vz = (z - lastZ) * 20;
			velX += (vx - velX) * 0.2;
			velZ += (vz - velZ) * 0.2;
		}
		lastX = x;
		lastZ = z;
		double speed = Math.sqrt(velX * velX + velZ * velZ);
		float tickMs = server.getCurrentSmoothedTickTime();
		busy = busy ? tickMs > 25f : tickMs > 35f;
		// flying faster than the server can generate the player's own chunks (Terralith: around 40 b/s) the band
		// would only add to its backlog: nothing then, the predictions fill in
		int cap = busy || playerChunksBehind || savesBehind || speed > 40 ? 0 : speed > 25 ? cfg.pregenMoving / 2 : speed > 4 ? cfg.pregenMoving : cfg.pregenStill;
		// the view's LODs still loading: they come first (pregenLoading)
		int backlog = m.queuedNodes();
		lodLoading = lodLoading ? backlog > 300 : backlog > 2000;
		if (lodLoading) {
			cap = Math.min(cap, cfg.pregenLoading);
		}
		// the heap running short under a stalling collector: the band's chunks wait (GcGovernor)
		if (dev.extremehorizons.core.GcGovernor.pregenHeld()) {
			cap = 0;
		}
		lastCap = cap;
		int want = cap - inFlight.size();
		if (want <= 0) {
			return;
		}
		int pcx = ((int) Math.floor(x)) >> 4, pcz = ((int) Math.floor(z)) >> 4;
		if (queuePos >= queue.size() || tick - lastPlanTick >= 10 || Math.abs(pcx - planCx) > 1 || Math.abs(pcz - planCz) > 1) {
			plan(cfg, server, m, x, z, pcx, pcz, speed);
		}
		int vd = server.getPlayerList().getViewDistance();
		while (want > 0 && queuePos < queue.size()) {
			long k = queue.getLong(queuePos++);
			int cx = ChunkPos.getX(k), cz = ChunkPos.getZ(k);
			// the game sends these itself (and they are ingested from the client)
			if (Math.max(Math.abs(cx - pcx), Math.abs(cz - pcz)) <= vd + 1 || done.contains(k) || inFlight.containsKey(k)) {
				continue;
			}
			try {
				CompletableFuture<?> f = level.getChunkSource().addTicketAndLoadWithRadius(ticket, new ChunkPos(cx, cz), 0);
				inFlight.put(k, f);
				want--;
			} catch (RuntimeException e) {
				done.add(k);
				failed++;
			}
		}
	}

	/**
	 * server thread: how many chunks of the player's view are not loaded (full) yet. Behind = more than 1 in 20
	 * missing, or one missing 3 or more chunks inside the view's edge (the edge itself always lags while moving).
	 * Back to normal once the view is complete on the server (1 in 200 may lag) and the client has all of it:
	 * letting go earlier brought every thread back while the last tenth of the view loaded and was sent, which
	 * then took as long as the rest.
	 */
	private static void checkView(ServerLevel level, ServerPlayer player, int vd) {
		int pcx = player.chunkPosition().x(), pcz = player.chunkPosition().z();
		int r = Math.max(1, vd - 1), r2 = r * r, inner = Math.max(0, r - 3), inner2 = inner * inner;
		int total = 0, missing = 0, deep = 0;
		var cache = level.getChunkSource();
		for (int dz = -r; dz <= r; dz++) {
			for (int dx = -r; dx <= r; dx++) {
				int d2 = dx * dx + dz * dz;
				if (d2 > r2) {
					continue;
				}
				total++;
				if (cache.getChunkNow(pcx + dx, pcz + dz) == null) {
					missing++;
					if (d2 < inner2) {
						deep++;
					}
				}
			}
		}
		viewMissing = missing;
		viewTotal = total;
		playerChunksBehind = !debugNoGate && (playerChunksBehind ? missing * 200 > total || clientViewMissing > 0 : missing * 20 > total || deep > 0);
	}

	/** the band's chunks without real data yet, nearest to where the player will be in a few seconds first */
	private static void plan(EhConfig cfg, MinecraftServer server, LodManager m, double x, double z, int pcx, int pcz, double speed) {
		lastPlanTick = tick;
		planCx = pcx;
		planCz = pcz;
		queue.clear();
		queuePos = 0;
		int r = cfg.pregenRadiusChunks;
		int vd = server.getPlayerList().getViewDistance();
		double px = x + velX * 3, pz = z + velZ * 3;
		double dirX = speed > 1 ? velX / speed : 0, dirZ = speed > 1 ? velZ / speed : 0;
		LongArrayList keys = new LongArrayList();
		it.unimi.dsi.fastutil.doubles.DoubleArrayList prio = new it.unimi.dsi.fastutil.doubles.DoubleArrayList();
		for (int cz = pcz - r; cz <= pcz + r; cz++) {
			for (int cx = pcx - r; cx <= pcx + r; cx++) {
				int dx = cx - pcx, dz = cz - pcz;
				if (Math.max(Math.abs(dx), Math.abs(dz)) <= vd + 1 || dx * dx + dz * dz > r * r) {
					continue;
				}
				long k = ChunkPos.pack(cx, cz);
				if (done.contains(k) || inFlight.containsKey(k) || m.hasRealChunk(cx, cz)) {
					continue;
				}
				double mx = cx * 16 + 8, mz = cz * 16 + 8;
				double d = Math.sqrt((mx - px) * (mx - px) + (mz - pz) * (mz - pz));
				double ahead = ((mx - x) * dirX + (mz - z) * dirZ) / Math.max(1, Math.sqrt((mx - x) * (mx - x) + (mz - z) * (mz - z)));
				keys.add(k);
				prio.add(ahead > 0.3 ? d * 0.6 : d);
			}
		}
		int n = keys.size();
		Integer[] idx = new Integer[n];
		for (int i = 0; i < n; i++) {
			idx[i] = i;
		}
		java.util.Arrays.sort(idx, (a, b) -> Double.compare(prio.getDouble(a), prio.getDouble(b)));
		for (int i = 0; i < Math.min(n, 256); i++) {
			queue.add(keys.getLong(idx[i]));
		}
	}

	/** server thread: give every held chunk back (world change, pregen off, shutdown) */
	public static void releaseAll() {
		if ((inFlight.isEmpty() && held.isEmpty()) || lastLevel == null) {
			inFlight.clear();
			held.clear();
			heldAt.clear();
			return;
		}
		for (long k : inFlight.keySet()) {
			try {
				lastLevel.getChunkSource().removeTicketWithRadius(ticket, new ChunkPos(ChunkPos.getX(k), ChunkPos.getZ(k)), 0);
			} catch (RuntimeException ignored) {
			}
		}
		inFlight.clear();
		while (!held.isEmpty()) {
			long k = held.dequeueLong();
			try {
				lastLevel.getChunkSource().removeTicketWithRadius(ticket, new ChunkPos(ChunkPos.getX(k), ChunkPos.getZ(k)), 0);
			} catch (RuntimeException ignored) {
			}
		}
		heldAt.clear();
	}
}
