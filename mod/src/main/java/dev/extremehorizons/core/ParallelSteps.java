package dev.extremehorizons.core;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;

/**
 * Runs the generation steps vanilla executes inline on its single serial "worldgen" executor (structure starts and
 * references, surface, carvers, features, spawn) on a pool instead (ported from an earlier mod). With Big Globe that
 * executor was the wall: its decoration (features, ~20 ms a chunk) and structure references (~7 ms) one chunk at a
 * time, ~27 chunks a second whatever the CPU had free. Exclusion keeps every execution equal to a serial one: a step
 * holds the lock of every chunk it may write (its blockStateWriteRadius neighbourhood, at least itself) for its whole
 * run. Locks are only ever tried, never waited for: a step that finds a chunk busy registers on that chunk and is
 * resubmitted when the holder releases it, so workers never block on each other and nothing spins. Shared structure
 * bookkeeping is synchronized separately (StructureCheckSyncMixin, StructurePaletteSyncMixin). Order: GenOrder (the
 * chunks the player needs first).
 */
public final class ParallelSteps {
	private static final AtomicInteger THREAD_IDS = new AtomicInteger();
	/** the steps mostly wait for Big Globe's pool (inside the CPU budget): a few threads keep it fed */
	public static final int THREADS = Math.max(2, Math.min(10, Runtime.getRuntime().availableProcessors() / 2));
	private static final AtomicLong SEQ = new AtomicLong();
	private static final ThreadPoolExecutor POOL = new ThreadPoolExecutor(THREADS, THREADS, 30, TimeUnit.SECONDS,
		new PriorityBlockingQueue<>(1024, (a, b) -> {
			Attempt pa = (Attempt) a, pb = (Attempt) b;
			int c = Double.compare(pa.prio, pb.prio);
			return c != 0 ? c : Long.compare(pa.seq, pb.seq);
		}), r -> {
			Thread t = new Thread(r, "EH Gen Step " + THREAD_IDS.incrementAndGet());
			t.setDaemon(true);
			t.setPriority(Thread.MIN_PRIORITY + 1);
			t.setUncaughtExceptionHandler((th, e) -> dev.extremehorizons.ExtremeHorizons.LOG.error("generation step worker died", e));
			return t;
		});
	/** steps waiting for a busy chunk, keyed by that chunk. guarded by itself */
	private static final Long2ObjectOpenHashMap<List<Attempt>> WAITING = new Long2ObjectOpenHashMap<>();
	/** R152 (orderedFeatures): the FEATURES steps handed in and not done yet, per level, by chunk */
	private static final java.util.concurrent.ConcurrentHashMap<Object, java.util.concurrent.ConcurrentHashMap<Long, Attempt>> FEATURES_PENDING =
		new java.util.concurrent.ConcurrentHashMap<>();

	private static java.util.concurrent.ConcurrentHashMap<Long, Attempt> pending(Object level) {
		return FEATURES_PENDING.computeIfAbsent(level, k -> new java.util.concurrent.ConcurrentHashMap<>());
	}

	/** R152: chunks whose FEATURES step finished here lately (when; pruned past 60 s), per level */
	private static final java.util.concurrent.ConcurrentHashMap<Object, java.util.concurrent.ConcurrentHashMap<Long, Long>> FEATURES_DONE =
		new java.util.concurrent.ConcurrentHashMap<>();

	private static java.util.concurrent.ConcurrentHashMap<Long, Long> done(Object level) {
		return FEATURES_DONE.computeIfAbsent(level, k -> new java.util.concurrent.ConcurrentHashMap<>());
	}

	private static void markDone(Object level, long chunk) {
		var d = done(level);
		long now = System.nanoTime();
		d.put(chunk, now);
		if (d.size() > 40_000) {
			d.values().removeIf(t -> now - t > 60_000_000_000L);
		}
	}

	/**
	 * harness (ordercoming): also wait for a nearer chunk whose features are not handed in yet but will be (its ticket asks
	 * for FEATURES or more, it is not decorated): its own neighbours were not there yet when this one was ready - the
	 * way an outer chunk still went first now and then (dbg9: 2-13 of 144 neighbour pairs farther-first)
	 */
	public static volatile boolean ORDER_COMING = true;
	public static final LongAdder ORDER_WAITS_COMING = new LongAdder();

	/** the nearer chunk on its way to its features (not pending: not handed in yet) that should go first, or MIN_VALUE */
	private static long coming(Attempt self, ChunkPos pos) {
		if (!ORDER_COMING || self.level != GenOrder.moverLevel()) {
			return Long.MIN_VALUE;
		}
		double p = GenOrder.priority(pos.pack());
		if (p < 0) {
			return Long.MIN_VALUE;
		}
		var pend = pending(self.level);
		var d = done(self.level);
		for (int dz = -ORDER_RADIUS; dz <= ORDER_RADIUS; dz++) {
			for (int dx = -ORDER_RADIUS; dx <= ORDER_RADIUS; dx++) {
				if ((dx | dz) == 0) {
					continue;
				}
				int nx = pos.x() + dx, nz = pos.z() + dz;
				long k = ChunkPos.pack(nx, nz);
				if (pend.containsKey(k) || d.containsKey(k) || !self.cache.contains(nx, nz)) {
					continue;
				}
				GenerationChunkHolder h;
				try {
					h = self.cache.get(nx, nz);
				} catch (RuntimeException e) {
					continue;
				}
				if (h == null) {
					continue;
				}
				ChunkStatus st = h.getPersistedStatus();
				if (st != null && !st.isBefore(ChunkStatus.FEATURES)) {
					continue; // (decorated)
				}
				ChunkStatus target = net.minecraft.server.level.ChunkLevel.generationStatus(h.getTicketLevel());
				if (target == null || target.isBefore(ChunkStatus.FEATURES)) {
					continue; // (not to be decorated now: the edge of what is loaded)
				}
				// generated up to its carvers: only its features are to come (its neighbours still on their way). Not one
				// further back, and not one being read from disk (an old chunk shows no status until it is in: no features
				// step will ever wake this one - the whole time limit, on the edge of every explored area)
				ChunkStatus latest = h.getLatestStatus();
				if (latest == null || latest.isBefore(ChunkStatus.CARVERS)) {
					continue;
				}
				if (decoratedBefore(GenOrder.priority(k), nx, nz, p, pos.x(), pos.z())) {
					return k;
				}
			}
		}
		return Long.MIN_VALUE;
	}

	/** R152: the FEATURES steps parked for a nearer chunk's features, keyed by that chunk (guarded by itself) */
	private static final Long2ObjectOpenHashMap<List<Attempt>> ORDER_WAITING = new Long2ObjectOpenHashMap<>();
	public static final LongAdder ORDER_WAITS = new LongAdder(), ORDER_TIMEOUTS = new LongAdder();
	static final int QUEUED = 0, RUNNING_STATE = 1, PARKED = 2;
	/** harness: nanoseconds FEATURES steps spent parked for the order, the longest one, waits on a neighbour / one 2 off */
	public static final LongAdder ORDER_PARKED_NANOS = new LongAdder(), ORDER_WAITS_NEAR = new LongAdder(), ORDER_WAITS_FAR = new LongAdder();
	public static final java.util.concurrent.atomic.AtomicLong ORDER_PARKED_MAX = new java.util.concurrent.atomic.AtomicLong();
	/** harness (orderradius): how far the nearer chunks a FEATURES step waits for may be */
	public static volatile int ORDER_RADIUS = 1;
	/** how long a chunk's features wait for nearer ones at most (a priority that turned round, a stalled neighbour) */
	public static volatile long ORDER_TIMEOUT_NANOS = 1_500_000_000L;
	/**
	 * harness (ordersoft): a chunk 2 off is waited for only while its step is queued or running (one about to run), not
	 * while it is parked itself - the neighbours always
	 */
	public static volatile boolean ORDER_SOFT = false;
	private static final java.util.concurrent.ScheduledThreadPoolExecutor TIMER = new java.util.concurrent.ScheduledThreadPoolExecutor(1, r -> {
		Thread t = new Thread(r, "EH Gen Order Timer");
		t.setDaemon(true);
		return t;
	});
	public static final LongAdder DEFERRED = new LongAdder(), RUN = new LongAdder();
	/** steps running right now (CpuBudget: threads of the game's world generation, outside its permits) */
	private static final AtomicInteger RUNNING = new AtomicInteger();

	public static int running() {
		return RUNNING.get();
	}

	static {
		POOL.allowCoreThreadTimeOut(true);
	}

	private ParallelSteps() {
	}

	public interface HolderLock {
		ReentrantLock eh$genLock();
	}

	public static boolean isParallel(ChunkStatus s) {
		return s == ChunkStatus.STRUCTURE_STARTS || s == ChunkStatus.STRUCTURE_REFERENCES || s == ChunkStatus.SURFACE
			|| s == ChunkStatus.CARVERS || s == ChunkStatus.FEATURES || s == ChunkStatus.SPAWN;
	}

	public static CompletableFuture<ChunkAccess> run(ChunkStep step, StaticCache2D<GenerationChunkHolder> cache, ChunkAccess chunk,
		Supplier<CompletableFuture<ChunkAccess>> work, Object level) {
		CompletableFuture<ChunkAccess> result = new CompletableFuture<>();
		Attempt a = new Attempt(step, cache, chunk, work, result, GenOrder.priority(chunk.getPos().pack()), SEQ.getAndIncrement(), level);
		if (a.features) {
			pending(level).put(chunk.getPos().pack(), a);
		}
		a.state = QUEUED;
		POOL.execute(a);
		return result;
	}

	/**
	 * R152: whether chunk a (ax, az) is decorated before chunk b in the order the LOD trees assume: by GenOrder's
	 * priority (nearer the player / along its way first), ties by position (TreeLayer.before's rule)
	 */
	public static boolean decoratedBefore(double pa, int ax, int az, double pb, int bx, int bz) {
		return pa != pb ? pa < pb : ax != bx ? ax < bx : az < bz;
	}

	/**
	 * the FEATURES step pending within ORDER_RADIUS of pos that should run before it, or null. The 8 neighbours (1): with
	 * the chunks not handed in yet waited for as well (coming), the same trees as within 2 at the same spots (dbg9w /
	 * dbg9r1: trunks 57%, leaves 65% both) for less load (+13% real chunks against +23%)
	 */
	private static @org.jspecify.annotations.Nullable Attempt blocker(Attempt self, ChunkPos pos) {
		if (self.level != GenOrder.moverLevel()) {
			return null; // (the player is in another level: no order there)
		}
		var pendingHere = pending(self.level);
		if (pendingHere.size() <= 1) {
			return null;
		}
		double p = GenOrder.priority(pos.pack());
		if (p < 0) {
			return null; // (no player: no order)
		}
		for (int dz = -ORDER_RADIUS; dz <= ORDER_RADIUS; dz++) {
			for (int dx = -ORDER_RADIUS; dx <= ORDER_RADIUS; dx++) {
				if ((dx | dz) == 0) {
					continue;
				}
				int nx = pos.x() + dx, nz = pos.z() + dz;
				long k = ChunkPos.pack(nx, nz);
				Attempt n = pendingHere.get(k);
				if (n != null && n.result.isDone()) {
					pendingHere.remove(k, n); // (done another way: not pending)
					continue;
				}
				if (n != null && n != self && decoratedBefore(GenOrder.priority(k), nx, nz, p, pos.x(), pos.z())
					&& (!ORDER_SOFT || (Math.abs(dx) <= 1 && Math.abs(dz) <= 1) || n.state == QUEUED || n.state == RUNNING_STATE)) {
					return n;
				}
			}
		}
		return null;
	}

	/** server stopped: no FEATURES step of its is pending any more (a next world must not wait for them) */
	public static void clearOrder() {
		FEATURES_PENDING.clear();
		FEATURES_DONE.clear();
		synchronized (ORDER_WAITING) {
			ORDER_WAITING.clear();
		}
	}

	public static String orderStats() {
		int n = 0;
		for (var m : FEATURES_PENDING.values()) {
			n += m.size();
		}
		return "ordered features: " + ORDER_WAITS.sum() + " waits (" + ORDER_WAITS_NEAR.sum() + " on a neighbour, " + ORDER_WAITS_FAR.sum() + " on one 2 off, "
			+ ORDER_WAITS_COMING.sum() + " on one not handed in yet), "
			+ ORDER_TIMEOUTS.sum() + " timed out, " + BOOSTS.sum() + " boosted, parked " + ORDER_PARKED_NANOS.sum() / 1_000_000 + " ms in all, longest "
			+ ORDER_PARKED_MAX.get() / 1_000_000 + " ms, pending " + n;
	}

	public static String stats() {
		return "parallel steps: " + RUN.sum() + " run, " + DEFERRED.sum() + " deferred, active " + POOL.getActiveCount() + ", queued " + POOL.getQueue().size();
	}

	private static final class Attempt implements Runnable {
		final ChunkStep step;
		final StaticCache2D<GenerationChunkHolder> cache;
		final ChunkAccess chunk;
		final Supplier<CompletableFuture<ChunkAccess>> work;
		final CompletableFuture<ChunkAccess> result;
		/** the pool's order (lower first); lowered when a FEATURES step waits for this one (boost) */
		volatile double prio;
		final long seq;
		/** R152: the FEATURES step this one is parked behind (boost follows the chain), or null */
		volatile @org.jspecify.annotations.Nullable Attempt waitingFor;
		/** R152: QUEUED (in the pool), RUNNING_STATE, PARKED (waiting for a lock or for a nearer chunk) */
		volatile int state = QUEUED;
		/** when it last parked for the order (0: not parked for it) */
		long orderParkedAt;
		/** a FEATURES step (ordered nearest first, R152) and when it was first tried; the level it generates for */
		final boolean features;
		long firstTry;
		final Object level;

		Attempt(ChunkStep step, StaticCache2D<GenerationChunkHolder> cache, ChunkAccess chunk, Supplier<CompletableFuture<ChunkAccess>> work,
			CompletableFuture<ChunkAccess> result, double prio, long seq, Object level) {
			this.level = level;
			this.step = step;
			this.cache = cache;
			this.chunk = chunk;
			this.work = work;
			this.result = result;
			this.prio = prio;
			this.seq = seq;
			this.features = step.targetStatus() == ChunkStatus.FEATURES;
		}

		@Override
		public void run() {
			state = RUNNING_STATE;
			if (orderParkedAt != 0) {
				long d = System.nanoTime() - orderParkedAt;
				orderParkedAt = 0;
				ORDER_PARKED_NANOS.add(d);
				ORDER_PARKED_MAX.accumulateAndGet(d, Math::max);
			}
			ChunkPos pos = chunk.getPos();
			if (features && EhConfig.get().orderedFeatures) {
				long now = System.nanoTime();
				if (firstTry == 0) {
					firstTry = now;
				}
				Attempt b = blocker(this, pos);
				long c = b == null ? coming(this, pos) : Long.MIN_VALUE;
				if (b != null || c != Long.MIN_VALUE) {
					if (now - firstTry < ORDER_TIMEOUT_NANOS) {
						if (b != null) {
							waitForOrder(b.chunk.getPos().pack(), b);
						} else {
							waitForComing(c);
						}
						return;
					}
					ORDER_TIMEOUTS.increment();
				}
			}
			int r = Math.max(0, step.blockStateWriteRadius());
			List<ReentrantLock> locks = new ArrayList<>((2 * r + 1) * (2 * r + 1));
			for (int x = pos.x() - r; x <= pos.x() + r; x++) {
				for (int z = pos.z() - r; z <= pos.z() + r; z++) {
					ReentrantLock l = ((HolderLock) cache.get(x, z)).eh$genLock();
					if (!l.tryLock()) {
						for (int i = locks.size() - 1; i >= 0; i--) {
							locks.get(i).unlock();
						}
						waitFor(ChunkPos.pack(x, z), l);
						return;
					}
					locks.add(l);
				}
			}
			RUNNING.incrementAndGet();
			try {
				RUN.increment();
				result.complete(work.get().join());
			} catch (Throwable t) {
				result.completeExceptionally(t);
			} finally {
				RUNNING.decrementAndGet();
				for (int i = locks.size() - 1; i >= 0; i--) {
					locks.get(i).unlock();
				}
				if (features) {
					markDone(level, pos.pack());
					pending(level).remove(pos.pack(), this);
					wakeOrder(pos.pack());
				}
				wake(pos, r);
			}
		}

		/**
		 * parks this FEATURES step until the nearer chunk's features are done (or the timeout: TIMER resubmits it once the
		 * time is up, if it is still parked)
		 */
		private void waitForOrder(long nearer, Attempt b) {
			state = PARKED;
			ORDER_WAITS.increment();
			ChunkPos bp = b.chunk.getPos(), mp = chunk.getPos();
			(Math.abs(bp.x() - mp.x()) <= 1 && Math.abs(bp.z() - mp.z()) <= 1 ? ORDER_WAITS_NEAR : ORDER_WAITS_FAR).increment();
			orderParkedAt = System.nanoTime();
			waitingFor = b;
			synchronized (ORDER_WAITING) {
				ORDER_WAITING.computeIfAbsent(nearer, k -> new ArrayList<>(2)).add(this);
			}
			if (pending(level).get(nearer) != b) {
				// (it finished before this one registered)
				if (unpark(nearer)) {
					waitingFor = null;
					this.state = QUEUED;
					POOL.execute(this);
				}
				return;
			}
			// the one waited for goes first now: its place in the pool was given when it was handed in - flying, when it
			// was far off, behind everything handed in since (650 of 1563 waits ran into the time limit)
			boost(b, prio, 0);
			long left = ORDER_TIMEOUT_NANOS - (System.nanoTime() - firstTry);
			TIMER.schedule(() -> {
				if (unpark(nearer)) {
					waitingFor = null;
					this.state = QUEUED;
					POOL.execute(this);
				}
			}, Math.max(1, left), java.util.concurrent.TimeUnit.NANOSECONDS);
		}

		/** parks this FEATURES step until the nearer chunk's features (not handed in yet) are done, or the time is up */
		private void waitForComing(long nearer) {
			state = PARKED;
			ORDER_WAITS.increment();
			ORDER_WAITS_COMING.increment();
			orderParkedAt = System.nanoTime();
			waitingFor = null;
			synchronized (ORDER_WAITING) {
				ORDER_WAITING.computeIfAbsent(nearer, k -> new ArrayList<>(2)).add(this);
			}
			if (done(level).containsKey(nearer) || pending(level).containsKey(nearer)) {
				// (it was handed in or done before this one registered: look again now)
				if (unpark(nearer)) {
					this.state = QUEUED;
					POOL.execute(this);
				}
				return;
			}
			long left = ORDER_TIMEOUT_NANOS - (System.nanoTime() - firstTry);
			TIMER.schedule(() -> {
				if (unpark(nearer)) {
					this.state = QUEUED;
					POOL.execute(this);
				}
			}, Math.max(1, left), java.util.concurrent.TimeUnit.NANOSECONDS);
		}

		private boolean unpark(long nearer) {
			synchronized (ORDER_WAITING) {
				List<Attempt> l = ORDER_WAITING.get(nearer);
				boolean mine = l != null && l.remove(this);
				if (l != null && l.isEmpty()) {
					ORDER_WAITING.remove(nearer);
				}
				return mine;
			}
		}

		/** parks this attempt on a busy chunk; resubmits itself if the chunk freed up before it registered */
		private void waitFor(long busy, ReentrantLock lock) {
			state = PARKED;
			DEFERRED.increment();
			synchronized (WAITING) {
				WAITING.computeIfAbsent(busy, k -> new ArrayList<>(2)).add(this);
			}
			if (!lock.isLocked()) {
				boolean mine;
				synchronized (WAITING) {
					List<Attempt> l = WAITING.get(busy);
					mine = l != null && l.remove(this);
					if (l != null && l.isEmpty()) {
						WAITING.remove(busy);
					}
				}
				if (mine) {
					this.state = QUEUED;
					POOL.execute(this);
				}
			}
		}
	}

	/** R152: resubmits the FEATURES steps that waited for this chunk's features */
	private static void wakeOrder(long chunk) {
		List<Attempt> l;
		synchronized (ORDER_WAITING) {
			if (ORDER_WAITING.isEmpty()) {
				return;
			}
			l = ORDER_WAITING.remove(chunk);
		}
		if (l != null) {
			for (Attempt a : l) {
				a.waitingFor = null;
				a.state = QUEUED;
				POOL.execute(a);
			}
		}
	}

	public static final LongAdder BOOSTS = new LongAdder();

	/**
	 * R152: a step a FEATURES step waits for runs at that one's priority at least: taken out of the pool's queue and
	 * put back with it (its key must not change while it is queued), and whatever it waits for in turn
	 */
	private static void boost(Attempt a, double p, int depth) {
		if (depth > 8 || a.prio <= p) {
			return;
		}
		double np = Math.nextDown(p);
		if (POOL.getQueue().remove(a)) {
			a.prio = np;
			BOOSTS.increment();
			a.state = QUEUED;
			POOL.execute(a);
		} else {
			a.prio = np; // (running or parked: the next submission takes it)
		}
		Attempt w = a.waitingFor;
		if (w != null) {
			boost(w, p, depth + 1);
		}
	}

	/** resubmits everything that waited for any chunk this step held */
	private static void wake(ChunkPos pos, int r) {
		List<Attempt> ready = null;
		synchronized (WAITING) {
			if (WAITING.isEmpty()) {
				return;
			}
			for (int x = pos.x() - r; x <= pos.x() + r; x++) {
				for (int z = pos.z() - r; z <= pos.z() + r; z++) {
					List<Attempt> l = WAITING.remove(ChunkPos.pack(x, z));
					if (l != null) {
						if (ready == null) {
							ready = new ArrayList<>();
						}
						ready.addAll(l);
					}
				}
			}
		}
		if (ready != null) {
			for (Attempt a : ready) {
				a.state = QUEUED;
				POOL.execute(a);
			}
		}
	}
}
