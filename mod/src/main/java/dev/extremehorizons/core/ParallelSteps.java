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
		Supplier<CompletableFuture<ChunkAccess>> work) {
		CompletableFuture<ChunkAccess> result = new CompletableFuture<>();
		Attempt a = new Attempt(step, cache, chunk, work, result, GenOrder.priority(chunk.getPos().pack()), SEQ.getAndIncrement());
		POOL.execute(a);
		return result;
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
		final double prio;
		final long seq;

		Attempt(ChunkStep step, StaticCache2D<GenerationChunkHolder> cache, ChunkAccess chunk, Supplier<CompletableFuture<ChunkAccess>> work,
			CompletableFuture<ChunkAccess> result, double prio, long seq) {
			this.step = step;
			this.cache = cache;
			this.chunk = chunk;
			this.work = work;
			this.result = result;
			this.prio = prio;
			this.seq = seq;
		}

		@Override
		public void run() {
			ChunkPos pos = chunk.getPos();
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
				wake(pos, r);
			}
		}

		/** parks this attempt on a busy chunk; resubmits itself if the chunk freed up before it registered */
		private void waitFor(long busy, ReentrantLock lock) {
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
					POOL.execute(this);
				}
			}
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
				POOL.execute(a);
			}
		}
	}
}
