package dev.extremehorizons.light;

import dev.extremehorizons.ExtremeHorizons;
import java.util.ArrayList;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.lighting.LevelLightEngine;

/**
 * Runs the client light engine's per-frame update (propagating the light of changed blocks) on its own thread, in
 * parallel with the frame's rendering, instead of on the render thread before it.
 * <p>
 * It starts where vanilla runs it (ClientLevel.update, before the frame is drawn) and the render thread waits for it at
 * the start of the next frame, before packets or the game tick can change a block or a chunk: in between, nothing on
 * the client writes world data, so the worker reads blocks undisturbed, and rendering reads light only through the
 * engine's published copies (immutable snapshots, see {@link LayerSnapshot}) and its queued section data (a
 * synchronized map, iterated under its lock). Sections whose light changed are marked for re-meshing on the render
 * thread at that join (a frame later than vanilla). At a 60 fps cap the worker has the frame's pacing wait on another
 * core: a flood of Big Globe's late-placed trees, which took 5-20 ms of the render thread, costs it nothing.
 */
public final class ClientLightWorker {
	private static final Object LOCK = new Object();
	private static Thread thread;
	private static LevelLightEngine pending;
	private static volatile LevelLightEngine busy;
	private static final ArrayList<Object[]> deferred = new ArrayList<>();
	private static boolean logged;
	/** end of this frame's light work on the worker (both light layers share it) */
	public static volatile long deadlineNanos;
	private static long lastSubmitNanos;

	private ClientLightWorker() {
	}

	public static boolean isWorker() {
		return Thread.currentThread() == thread;
	}

	/** is the worker running (or about to run) this engine's update? */
	public static boolean busyWith(Object engine) {
		return busy == engine;
	}

	/** render thread: run the engine's update on the worker */
	public static void submit(LevelLightEngine engine) {
		// at most lightWorkerBudgetMs, and at most 60% of the frame period: the render thread waits for the worker at
		// the next frame's start, so at high frame rates the light gets less time a frame (more frames, same total)
		long now = System.nanoTime();
		long period = lastSubmitNanos == 0 ? 16_666_666L : Math.min(100_000_000L, now - lastSubmitNanos);
		lastSubmitNanos = now;
		long budget = Math.min((long) (dev.extremehorizons.core.EhConfig.get().lightWorkerBudgetMs * 1e6), period * 6 / 10);
		synchronized (LOCK) {
			deadlineNanos = now + Math.max(1_000_000L, budget);
			if (thread == null) {
				thread = new Thread(ClientLightWorker::loop, "EH Client Light");
				thread.setDaemon(true);
				thread.setPriority(Thread.NORM_PRIORITY + 1);
				thread.start();
			}
			pending = engine;
			busy = engine;
			LOCK.notifyAll();
		}
	}

	/** render thread: wait until the worker is done, then mark the sections whose light changed for re-meshing */
	public static void join() {
		if (busy != null) {
			synchronized (LOCK) {
				while (busy != null) {
					try {
						LOCK.wait();
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						break;
					}
				}
			}
		}
		Object[][] todo;
		synchronized (deferred) {
			if (deferred.isEmpty()) {
				return;
			}
			todo = deferred.toArray(new Object[0][]);
			deferred.clear();
		}
		for (Object[] d : todo) {
			((ClientChunkCache) d[0]).onLightUpdate((LightLayer) d[1], (SectionPos) d[2]);
		}
	}

	/** worker: a section's light changed; the renderer is told on the render thread (join) */
	public static void defer(ClientChunkCache cache, LightLayer layer, SectionPos pos) {
		synchronized (deferred) {
			deferred.add(new Object[] {cache, layer, pos});
		}
	}

	private static void loop() {
		while (true) {
			LevelLightEngine job;
			synchronized (LOCK) {
				while (pending == null) {
					try {
						LOCK.wait();
					} catch (InterruptedException e) {
						return;
					}
				}
				job = pending;
				pending = null;
			}
			try {
				job.runLightUpdates();
			} catch (Throwable t) {
				if (!logged) {
					logged = true;
					ExtremeHorizons.LOG.error("client light update failed on the light thread", t);
				}
			} finally {
				synchronized (LOCK) {
					busy = null;
					LOCK.notifyAll();
				}
			}
		}
	}
}
