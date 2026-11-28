package dev.extremehorizons.compat.bigglobe;

import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The threads that compute Big Globe's forest (BigGlobeRegionGrowth), nearest work first. The game's own trees (a
 * marker that is ready to grow) always go before the LODs' regions: an LOD pass over the whole fine range queues
 * hundreds of regions, and the trees next to the player waited behind all of them.
 */
final class ForestPool {
	/** harness: tasks run (urgent, LOD), ns queued before they started and ns running (urgent, LOD) */
	static final java.util.concurrent.atomic.AtomicLongArray STATS = new java.util.concurrent.atomic.AtomicLongArray(6);
	static volatile long urgentWaitMax;

	static String stats() {
		long un = Math.max(1, STATS.get(0)), ln = Math.max(1, STATS.get(1));
		return String.format(java.util.Locale.ROOT, "forest pool: urgent %d (waited %.1f ms avg, %.0f max, ran %.1f ms avg), LOD %d (waited %.0f ms avg, ran %.1f ms avg), queued %d",
			STATS.get(0), STATS.get(2) / 1e6 / un, urgentWaitMax / 1e6, STATS.get(4) / 1e6 / un, STATS.get(1), STATS.get(3) / 1e6 / ln, STATS.get(5) / 1e6 / ln, QUEUE.size());
	}

	private record Task(double priority, long seq, int epoch, Runnable run, long queuedAt, double x, double z, boolean urgent, boolean region)
		implements Comparable<Task> {
		@Override
		public int compareTo(Task o) {
			int c = Double.compare(priority, o.priority);
			return c != 0 ? c : Long.compare(seq, o.seq);
		}
	}

	private static final PriorityBlockingQueue<Task> QUEUE = new PriorityBlockingQueue<>();
	private static final int URGENT_THREADS = 2;
	/** the game's trees only */
	private static final PriorityBlockingQueue<Task> URGENT = new PriorityBlockingQueue<>();
	private static final AtomicLong SEQ = new AtomicLong();
	/** bumped when the world closes: work queued before is dropped */
	private static final java.util.concurrent.atomic.AtomicInteger EPOCH = new java.util.concurrent.atomic.AtomicInteger();
	/** where the player is (blocks), for the LOD's priorities */
	static volatile double playerX, playerZ;

	static {
		// the game's trees wait on these (a band of real chunks without trees at the render distance until they are
		// done): 6 on 24 hardware threads, still inside the CPU budget
		int cfgN = dev.extremehorizons.core.EhConfig.get().forestThreads;
		int n = cfgN > 0 ? cfgN : Math.max(2, Math.min(6, Runtime.getRuntime().availableProcessors() / 4));
		for (int i = 0; i < n; i++) {
			Thread t = new Thread(() -> loop(QUEUE), "EH Big Globe forest " + i);
			t.setDaemon(true);
			t.setPriority(Thread.MIN_PRIORITY);
			t.start();
		}
		// the game's own trees on threads of their own (R83): the shared threads took an LOD region off the queue and
		// then waited for a spare CPU permit with it - all of them at once while the LODs built, and a tree a real chunk
		// was waiting for sat in the queue for 23 s on average (37 s at worst): real chunks without their trees there
		for (int i = 0; i < URGENT_THREADS; i++) {
			Thread t = new Thread(() -> loop(URGENT), "EH Big Globe trees " + i);
			t.setDaemon(true);
			t.setPriority(Thread.NORM_PRIORITY);
			t.start();
		}
	}


	private ForestPool() {
	}

	private static void loop(PriorityBlockingQueue<Task> queue) {
		while (true) {
			Task t;
			try {
				resortIfMoved();
				// the shared threads help with the game's trees first (a world's first second queues ~1000 of them at
				// once: 2 threads of their own took ~30 s), then the LODs' work
				t = queue == QUEUE ? URGENT.poll() : null;
				while (t == null) {
					t = queue == QUEUE ? QUEUE.poll(50, java.util.concurrent.TimeUnit.MILLISECONDS) : queue.take();
					if (t == null) {
						t = URGENT.poll();
					}
				}
			} catch (InterruptedException e) {
				return;
			}
			// inside the CPU budget (CpuBudget: a quarter of the hardware threads stays free for the render thread and
			// the server): the game's trees like an LOD worker, the LODs' regions on spare permits only (near ones as
			// near LOD work was tried: ~7 cores of forest work flying and no tree swapped sooner - the nodes also wait
			// for their lakes, looked up only once the player slows down)
			if (t.epoch != EPOCH.get()) {
				continue; // queued for a world that is gone
			}
			boolean urgent = t.priority < 0;
			// an LOD forest region right around the player: near LOD work (its trees go into the nodes the real chunks
			// come in next to, before those come: else stand-in trees there were swapped for the real ones in view).
			// Regions only (64 blocks, ~6 a second at 40 b/s): the per-chunk foliage too was ~7 cores flying
			double nx = t.x - playerX, nz = t.z - playerZ;
			boolean near = !urgent && t.region && nx * nx + nz * nz < NEAR_REGION_BLOCKS * NEAR_REGION_BLOCKS;
			long started = System.nanoTime();
			long waited = started - t.queuedAt;
			STATS.incrementAndGet(urgent ? 0 : 1);
			STATS.addAndGet(urgent ? 2 : 3, waited);
			if (urgent && waited > urgentWaitMax) {
				urgentWaitMax = waited;
			}
			try {
				if (urgent) {
					dev.extremehorizons.core.CpuBudget.urgentAcquire();
				} else if (near) {
					dev.extremehorizons.core.CpuBudget.lodAcquire(false);
				} else {
					dev.extremehorizons.core.CpuBudget.exactAcquire();
				}
			} catch (java.util.concurrent.CancellationException e) {
				return;
			}
			long ran = System.nanoTime();
			try {
				t.run.run();
			} catch (Throwable e) {
				if (t.epoch == EPOCH.get()) {
					dev.extremehorizons.ExtremeHorizons.LOG.warn("Big Globe forest task failed", e);
				}
			} finally {
				STATS.addAndGet(urgent ? 4 : 5, System.nanoTime() - ran);
				if (urgent) {
					dev.extremehorizons.core.CpuBudget.urgentRelease();
				} else if (near) {
					dev.extremehorizons.core.CpuBudget.lodRelease();
				} else {
					dev.extremehorizons.core.CpuBudget.exactRelease();
				}
			}
		}
	}

	/** where the queue's priorities were worked out from */
	private static double sortedX = Double.NaN, sortedZ;
	private static final java.util.concurrent.atomic.AtomicBoolean SORTING = new java.util.concurrent.atomic.AtomicBoolean();

	/**
	 * the player moved 256+ blocks since the priorities were worked out: again from where it is now (they were fixed at
	 * queueing: after a flight the regions left behind, queued when they were near, went before the ones around it)
	 */
	private static void resortIfMoved() {
		double px = playerX, pz = playerZ;
		double dx = px - sortedX, dz = pz - sortedZ;
		if (!dev.extremehorizons.core.EhConfig.get().forestResort || sortedX == sortedX && dx * dx + dz * dz < 256.0 * 256.0) {
			return;
		}
		if (!SORTING.compareAndSet(false, true)) {
			return;
		}
		try {
			sortedX = px;
			sortedZ = pz;
			java.util.ArrayList<Task> all = new java.util.ArrayList<>(QUEUE.size());
			QUEUE.drainTo(all);
			java.util.ArrayList<Task> again = new java.util.ArrayList<>(all.size());
			for (Task t : all) {
				double ex = t.x - px, ez = t.z - pz;
				double p = (t.urgent ? -1e15 : 0) + ex * ex + ez * ez;
				again.add(new Task(p, t.seq, t.epoch, t.run, t.queuedAt, t.x, t.z, t.urgent, t.region));
			}
			QUEUE.addAll(again);
		} finally {
			SORTING.set(false);
		}
	}

	/** a tree the game is waiting for, at (x, z): before anything the LODs asked for, nearest to the player first */
	static void urgent(double x, double z, Runnable r) {
		double dx = x - playerX, dz = z - playerZ;
		URGENT.add(new Task(-1e15 + dx * dx + dz * dz, SEQ.incrementAndGet(), EPOCH.get(), r, System.nanoTime(), x, z, true, false));
	}

	/** LOD work centred at (x, z) (a chunk's foliage): nearest to the player first */
	static void lod(double x, double z, Runnable r) {
		lod(x, z, r, false);
	}

	/** LOD work centred at (x, z), a forest region or not: nearest to the player first */
	static void lod(double x, double z, Runnable r, boolean region) {
		double dx = x - playerX, dz = z - playerZ;
		QUEUE.add(new Task(dx * dx + dz * dz, SEQ.incrementAndGet(), EPOCH.get(), r, System.nanoTime(), x, z, false, region));
	}

	/** forest regions this close to the player (blocks) run as near LOD work */
	private static final double NEAR_REGION_BLOCKS = 320;

	/** the world closes: everything queued is dropped, running work finishes quietly */
	static void stop() {
		EPOCH.incrementAndGet();
		QUEUE.clear();
		URGENT.clear();
	}

	static int queued() {
		return QUEUE.size();
	}
}
