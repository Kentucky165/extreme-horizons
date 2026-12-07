package dev.extremehorizons.core;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * How many background threads may compute at once. LOD workers and exact generation each have their own pool, sized
 * for the machine; running both flat out (a zoom streaming in while exact generation works) put ~30 busy threads on
 * 32 hardware threads and starved the render thread (frames went from 2 ms to 25-35 ms). The budget leaves a quarter
 * of the hardware threads to the render thread, the driver and the integrated server.
 *
 * Two classes of work share it. The game's own (urgent): Big Globe generating real chunks (each task of its worker
 * pool, BigGlobePoolMixin) and the trees its markers wait for - these come first and may use the whole budget, also
 * while the camera moves. LOD work (LOD workers, exact generation): what is left, and while the camera moves at most
 * MOVING_PERMITS. Big Globe's pool used to be capped at 8 threads instead (20 starved the render thread): real chunks
 * then fell minutes behind a 100 b/s flight with two thirds of the CPU idle.
 */
public final class CpuBudget {
	/**
	 * the budget: R138 the "Compute" setting (EhConfig.compute, 0-100 %) of the most - 3/4 of the hardware threads, or
	 * cpuThreads when set - down to 1 at 0 %. Changes live (reconfigure): threads holding more finish their task first
	 */
	public static volatile int PERMITS = permitsFor(EhConfig.get().compute);
	/**
	 * while the camera moves the game loads, generates and meshes chunks on its own thread pools: the LOD threads
	 * step back to this many (measured in flight: 3/4 of the cores on LODs + exact generation ~22 hitches of 6+ ms per 20 s, 4 threads 9, no LODs 7)
	 */
	public static volatile int MOVING_PERMITS = movingFor(PERMITS);

	/** the budget at 100 % compute */
	public static int maxPermits() {
		int ct = EhConfig.get().cpuThreads;
		return ct > 0 ? ct : Math.max(2, Runtime.getRuntime().availableProcessors() * 3 / 4);
	}

	/** the budget at {@code compute} % (0 = one thread at a time, 100 = maxPermits) */
	public static int permitsFor(int compute) {
		int max = maxPermits();
		return Math.max(1, (int) Math.round(1 + (max - 1) * Math.max(0, Math.min(100, compute)) / 100.0));
	}

	private static int movingFor(int permits) {
		return Math.max(1, Math.min(permits, Math.max(2, Runtime.getRuntime().availableProcessors() / 8)));
	}

	/** EhConfig.compute changed: the budget follows at once */
	public static void reconfigure() {
		int p = permitsFor(EhConfig.get().compute);
		PERMITS = p;
		MOVING_PERMITS = movingFor(p);
		lodLimit = Math.min(lodLimit, p);
		lodReserve = Math.min(lodReserve, p / 2);
	}
	/** the LOD class's share: MOVING_PERMITS while moving, else all */
	private static volatile int lodLimit = PERMITS;
	/**
	 * what the LOD class keeps even while the game's own work waits: half the budget standing (after a teleport Big
	 * Globe had a whole view to generate and the LODs crawled for half a minute), MOVING_PERMITS while moving
	 */
	private static volatile int lodReserve = PERMITS / 2;
	private static final AtomicInteger IN_USE = new AtomicInteger();
	private static final AtomicInteger LOD_IN_USE = new AtomicInteger();
	private static final AtomicInteger LOD_WAITING = new AtomicInteger();
	/**
	 * the game's own work waiting: LOD workers let it go first. With equal turns 18 LOD workers took nearly every permit
	 * from the 4 forest threads and real trees popped in a minute late, a band of bare chunks at the render distance
	 */
	private static final AtomicInteger URGENT_WAITING = new AtomicInteger();

	/** permits held by the current thread (exact steps can nest; work it hands to Big Globe's pool runs on them) */
	private static final ThreadLocal<int[]> DEPTH = ThreadLocal.withInitial(() -> new int[1]);

	private CpuBudget() {
	}

	/**
	 * render thread: is the camera moving (the game's chunk loading busy)? Also stays low while the player's own
	 * chunks are behind (after flying faster than the server generates): stopping used to put every permit back to
	 * work on the LOD backlog right when the server had a view's worth of chunks to generate (25 s until they were
	 * all in instead of 15 without the mod)
	 */
	public static void setMoving(boolean moving) {
		EhConfig cfg = EhConfig.get();
		gameBusy = moving || dev.extremehorizons.world.PregenBand.playerChunksBehind;
		int moveCap = cfg.lodMovingThreads > 0 ? Math.min(PERMITS, cfg.lodMovingThreads) : PERMITS;
		lodLimit = moving || dev.extremehorizons.world.PregenBand.playerChunksBehind ? moveCap : PERMITS;
		int reserve = cfg.lodReserveThreads >= 0 ? cfg.lodReserveThreads : PERMITS / 2;
		lodReserve = Math.min(lodLimit, Math.max(Math.min(MOVING_PERMITS, lodLimit), reserve));
	}

	private static volatile boolean gameBusy;

	/**
	 * threads of the game's own world generation busy right now (Minecraft's worker pool, the generation steps): they
	 * hold no permit, but they run on the same cores. With the LOD class on all its permits next to them (arriving
	 * somewhere new: 18 LOD threads + ~10 generating the band's chunks on 24 hardware threads) there were more busy
	 * threads than cores, and every time the JVM needed all threads to check in - three times per garbage collection,
	 * at every class load that invalidates compiled code - it waited for one that the system had not scheduled: the
	 * render thread stood still for 40-100 ms. The LOD class's share shrinks by them.
	 */
	private static volatile int external;

	/** render thread, every frame: the game's own busy world generation threads */
	public static void setExternal(int busy) {
		// falls by one a frame: a pool between two tasks is not idle
		int e = external;
		external = busy >= e ? busy : e - 1;
	}

	public static int external() {
		return external;
	}

	/** the LOD class's share now: its limit less the game's own busy threads, a quarter of the budget at least */
	private static int lodLimitNow() {
		int limit = Math.min(lodLimit, GcGovernor.cap());
		if (!EhConfig.get().cpuAdaptive) {
			return limit;
		}
		return Math.max(Math.min(limit, Math.max(2, PERMITS / 4)), limit - external);
	}

	/** is the game busy with the player's own chunks (the camera moves, or its chunks fell behind)? */
	public static boolean gameBusy() {
		return gameBusy;
	}

	/** the LOD class's current share */
	public static int limit() {
		return lodLimit;
	}

	/** does this thread hold a permit (its work handed to another pool runs on it)? */
	public static boolean held() {
		return DEPTH.get()[0] > 0;
	}

	private static boolean tryTake() {
		int u = IN_USE.get();
		return u < PERMITS && IN_USE.compareAndSet(u, u + 1);
	}

	private static boolean tryTakeLod() {
		if (LOD_IN_USE.incrementAndGet() > lodLimitNow()) {
			LOD_IN_USE.decrementAndGet();
			return false;
		}
		if (!tryTake()) {
			LOD_IN_USE.decrementAndGet();
			return false;
		}
		return true;
	}

	/**
	 * LOD worker, before building a node. The game's work goes first, but the LODs keep lodReserve of their own: after a
	 * flight or a teleport Big Globe had the whole view to generate, took every permit for half a minute and the LODs
	 * stood still (a few hundred nodes in a minute)
	 */
	/**
	 * what the LODs keep while the game's work waits: their reserve for LODs near the camera, MOVING_PERMITS for far
	 * ones. The CPU is the limit flying (40 b/s, chunks missing within 4 of the player / chunks a second / LODs 2-8 km at
	 * their final detail: LODs capped at 3 always 13 / 33 / 2%, half kept for any LOD 20 / 26 / 99.7%, 3 kept 17 / 30 / 54%)
	 */
	private static int reserveFor(boolean near) {
		return near ? lodReserve : Math.min(lodReserve, MOVING_PERMITS);
	}

	private static int reserveNow() {
		return lodReserve;
	}

	public static void lodAcquire() {
		lodAcquire(true);
	}

	/** @param near the node is near the camera (LodManager.NEAR_LOD_BLOCKS) */
	public static void lodAcquire(boolean near) {
		int reserve = reserveFor(near);
		if ((URGENT_WAITING.get() == 0 || LOD_IN_USE.get() < reserve) && tryTakeLod()) {
			DEPTH.get()[0]++;
			return;
		}
		LOD_WAITING.incrementAndGet();
		try {
			while ((URGENT_WAITING.get() > 0 && LOD_IN_USE.get() >= reserve) || !tryTakeLod()) {
				LockSupport.parkNanos(500_000L);
			}
		} finally {
			LOD_WAITING.decrementAndGet();
		}
		DEPTH.get()[0]++;
	}

	/** the game's own work may take a permit: all but the LODs' own share while LOD workers wait for one */
	private static boolean tryTakeUrgent() {
		int u = IN_USE.get();
		int cap = LOD_WAITING.get() > 0 ? PERMITS - Math.max(0, reserveNow() - LOD_IN_USE.get()) : PERMITS;
		return u < cap && IN_USE.compareAndSet(u, u + 1);
	}

	public static void lodRelease() {
		DEPTH.get()[0]--;
		LOD_IN_USE.decrementAndGet();
		IN_USE.decrementAndGet();
	}

	/** the game's own work (a chunk Big Globe generates, a tree a marker waits for): the next free permit, before LOD workers */
	public static void urgentAcquire() {
		if (!tryTakeUrgent()) {
			URGENT_WAITING.incrementAndGet();
			try {
				while (!tryTakeUrgent()) {
					LockSupport.parkNanos(100_000L);
				}
			} finally {
				URGENT_WAITING.decrementAndGet();
			}
		}
		DEPTH.get()[0]++;
	}

	public static void urgentRelease() {
		DEPTH.get()[0]--;
		IN_USE.decrementAndGet();
	}

	/** exact generation, before one chunk step: waits for a spare permit (throws when the thread is interrupted) */
	public static void exactAcquire() {
		int[] d = DEPTH.get();
		if (d[0]++ > 0) {
			return;
		}
		while (true) {
			if (LOD_WAITING.get() == 0 && URGENT_WAITING.get() == 0 && tryTakeLod()) {
				return;
			}
			if (Thread.interrupted()) {
				d[0]--;
				Thread.currentThread().interrupt();
				throw new java.util.concurrent.CancellationException("interrupted while waiting for CPU");
			}
			LockSupport.parkNanos(2_000_000L);
		}
	}

	public static void exactRelease() {
		int[] d = DEPTH.get();
		if (--d[0] == 0) {
			LOD_IN_USE.decrementAndGet();
			IN_USE.decrementAndGet();
		}
	}

	/** runs one exact-generation step inside the budget */
	public static void exactStep(Runnable r) {
		exactAcquire();
		try {
			r.run();
		} finally {
			exactRelease();
		}
	}

	/**
	 * a task for a worker pool of the game's own (Big Globe's): runs inside the budget as urgent work - unless the
	 * thread handing it out holds a permit itself (it waits for the task on that permit: taking another could deadlock)
	 */
	public static Runnable urgentTask(Runnable r) {
		if (held()) {
			return r;
		}
		return () -> {
			urgentAcquire();
			try {
				r.run();
			} finally {
				urgentRelease();
			}
		};
	}

	/** stats: permits in use (all, LOD class), the LOD class's share */
	public static String stats() {
		return IN_USE.get() + "/" + PERMITS + " (lod " + LOD_IN_USE.get() + "/" + lodLimitNow() + " of " + lodLimit + ", keeps " + reserveNow() + ", game " + external + ", " + GcGovernor.stats() + ")";
	}
}
