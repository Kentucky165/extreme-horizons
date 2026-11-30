package dev.extremehorizons.core;

import java.util.concurrent.Executor;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;

/**
 * The order real chunks are generated in: by when the player needs them. Big Globe's worker pool took its tasks newest
 * first, whatever chunk they were for; with the chunk loading throttle lifted (DistanceManagerThrottleMixin) a whole
 * view's worth of chunks was in generation at once and flying fast none of them finished before the player had passed
 * it. Each task Big Globe hands its pool now carries the chunk it works for (set per generating thread by
 * BigGlobeGenContextMixin) and runs by that chunk's need: around the player and ahead along its way first, chunks it
 * has left behind last.
 */
public final class GenOrder {
	/** px, pz, vx, vz (blocks, blocks per second) of the player, or null */
	private static volatile double[] mover;
	/** R152: the level the player is in (ParallelSteps orders the features of that level only) */
	private static volatile @org.jspecify.annotations.Nullable Object moverLevel;

	public static @org.jspecify.annotations.Nullable Object moverLevel() {
		return moverLevel;
	}
	private static double lastX = Double.NaN, lastZ, velX, velZ;
	private static long lastNanos;
	/** chunk, step kind (STEP_*) of the step the thread runs */
	private static final ThreadLocal<long[]> CHUNK = ThreadLocal.withInitial(() -> new long[] {Long.MIN_VALUE, 0});
	public static final int STEP_NOISE = 0, STEP_BIOMES = 1, STEP_DECORATION = 2, STEP_OTHER = 3;
	/** stats per step kind: steps entered, nanoseconds of pool tasks */
	private static final java.util.concurrent.atomic.AtomicLongArray STEPS = new java.util.concurrent.atomic.AtomicLongArray(4),
		TASK_NANOS = new java.util.concurrent.atomic.AtomicLongArray(4);
	private static final PriorityBlockingQueue<Task> QUEUE = new PriorityBlockingQueue<>(1024);
	private static final AtomicLong SEQ = new AtomicLong(), KNOWN = new AtomicLong();

	private record Task(Runnable run, double priority, long seq) implements Comparable<Task> {
		@Override
		public int compareTo(Task o) {
			int c = Double.compare(priority, o.priority);
			return c != 0 ? c : Long.compare(seq, o.seq);
		}
	}

	private GenOrder() {
	}

	/** server thread, end of each tick: where the player is and how it moves (velocity smoothed over ~0.5 s) */
	public static void tick(MinecraftServer server) {
		var players = server.getPlayerList().getPlayers();
		if (players.isEmpty()) {
			mover = null;
			moverLevel = null;
			lastX = Double.NaN;
			return;
		}
		ServerPlayer p = players.get(0);
		moverLevel = p.level();
		double x = p.getX(), z = p.getZ();
		long now = System.nanoTime();
		if (!Double.isNaN(lastX)) {
			double dt = (now - lastNanos) / 1e9;
			if (dt > 0.02) {
				double vx = (x - lastX) / dt, vz = (z - lastZ) / dt;
				if (Math.abs(vx) > 2000 || Math.abs(vz) > 2000) {
					vx = 0; // a teleport
					vz = 0;
				}
				velX = velX * 0.7 + vx * 0.3;
				velZ = velZ * 0.7 + vz * 0.3;
				lastX = x;
				lastZ = z;
				lastNanos = now;
			}
		} else {
			lastX = x;
			lastZ = z;
			lastNanos = now;
			velX = 0;
			velZ = 0;
		}
		mover = new double[] {x, z, velX, velZ};
	}

	/** lower = sooner: about how many blocks of travel until the player needs the chunk */
	public static double priority(long chunk) {
		double[] m = mover;
		if (m == null || chunk == Long.MIN_VALUE) {
			return -1;
		}
		double dx = ChunkPos.getX(chunk) * 16 + 8 - m[0], dz = ChunkPos.getZ(chunk) * 16 + 8 - m[1];
		double d = Math.sqrt(dx * dx + dz * dz);
		double speed = Math.sqrt(m[2] * m[2] + m[3] * m[3]);
		if (speed < 6) {
			return d;
		}
		double ux = m[2] / speed, uz = m[3] / speed;
		double along = dx * ux + dz * uz, lateral = Math.abs(dx * uz - dz * ux);
		if (along < -48) {
			return 100_000 + d; // left behind: only if the player turns back
		}
		// a corridor along the way first: at full speed the server makes a band of chunks ~10-13 wide (Big Globe:
		// ~0.2 s of CPU a chunk), so the chunks beside the way wait for the ones on it
		return Math.max(0, along) + 4 * lateral;
	}

	/** a generating thread works for this chunk (Big Globe's step bodies); MIN_VALUE = none */
	public static void enter(ChunkPos pos, int step) {
		long[] c = CHUNK.get();
		c[0] = pos.pack();
		c[1] = step;
		STEPS.incrementAndGet(step);
	}

	public static void exit() {
		CHUNK.get()[0] = Long.MIN_VALUE;
	}

	/**
	 * Big Globe's pool executor, ordered: the task waits in the priority queue, the pool gets a "run the most needed
	 * waiting task" in its place (one per task, so each runs exactly once). Inside the CPU budget (CpuBudget.urgentTask)
	 */
	public static Executor ordered(Executor pool) {
		return r -> {
			long[] ctx = CHUNK.get();
			long chunk = ctx[0];
			int step = chunk == Long.MIN_VALUE ? STEP_OTHER : (int) ctx[1];
			Runnable timed = () -> {
				long t0 = System.nanoTime();
				try {
					r.run();
				} finally {
					TASK_NANOS.addAndGet(step, System.nanoTime() - t0);
				}
			};
			Runnable budgeted = CpuBudget.urgentTask(timed);
			if (!EhConfig.get().genOrder) {
				pool.execute(budgeted); // as Big Globe hands them out (newest first)
				return;
			}
			if (chunk != Long.MIN_VALUE) {
				KNOWN.incrementAndGet();
			}
			// decoration runs inside Minecraft's serial step executor, which waits for these tasks: every chunk's
			// features queue behind it, so they go first (behind noise they held the whole pipeline at ~20 chunks/s)
			double prio = step == STEP_DECORATION ? -2 : priority(chunk);
			QUEUE.add(new Task(budgeted, prio, SEQ.incrementAndGet()));
			pool.execute(GenOrder::runNext);
		};
	}

	private static void runNext() {
		Task t = QUEUE.poll();
		if (t != null) {
			t.run.run();
		}
	}

	public static int queued() {
		return QUEUE.size();
	}

	/** stats: tasks ordered, how many knew their chunk */
	public static String stats() {
		StringBuilder sb = new StringBuilder("gen order: " + SEQ.get() + " tasks, " + KNOWN.get() + " with their chunk; pool ms per step:");
		String[] names = {"noise", "biomes", "decoration", "other"};
		for (int i = 0; i < 4; i++) {
			long n = STEPS.get(i);
			sb.append(String.format(java.util.Locale.ROOT, " %s %.1f (%d steps)", names[i], TASK_NANOS.get(i) / 1e6 / Math.max(1, n), n));
		}
		return sb.toString();
	}
}
