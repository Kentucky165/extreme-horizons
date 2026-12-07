package dev.extremehorizons.core;

import dev.extremehorizons.ExtremeHorizons;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import javax.management.NotificationEmitter;

/**
 * Keeps the LOD work's garbage within what the collector can take. A collector that runs beside the game (ZGC) has to
 * finish its cycle before the heap fills. When it doesn't, every thread that allocates waits for it: an "allocation
 * stall". The render thread then stands still for 100+ ms, a big stutter now and then while flying or walking.
 * <p>
 * Java 21's default ZGC is the non-generational one: each cycle marks the whole heap (2-4 s with a few GB of LODs
 * and chunks live while the CPU is busy), and LOD building next to world generation allocates gigabytes a second. In
 * the harness nearly every cycle of a flight began with a stall (99 of 105), and the render thread waited 112 and
 * 133 ms. Java 25 (26.1) has only the generational ZGC, which keeps up.
 * <p>
 * This watches the heap while a stalling collector is in use (ZGC, either mode; Shenandoah). With the non-generational
 * kinds it predicts the fill while the camera moves: the heap's growth rate against the time a cycle takes. When the
 * rest of the heap would be gone before a cycle could finish (or the heap is nearly full, standing too), the LOD
 * class's share of the CPU budget (LOD workers, exact generation) and the pregen band shrink, so the world's own
 * generation and the render thread keep the headroom. The share comes back step by step when the heap has room. A stall that happens anyway halves the share at once (all ZGC modes). Collectors with
 * pauses instead of stalls (G1, Parallel, Serial) are left alone. Only the speed of LOD building changes, never what is
 * built.
 */
public final class GcGovernor {
	/** the LOD class gets only MIN_CAP when the heap would fill within this many cycles, half its share within HALF_CYCLES */
	private static final double LOW_CYCLES = 1.0, HALF_CYCLES = 1.5;
	/** ... and grows back (a permit per step) once the heap lasts this many cycles */
	private static final double GROW_CYCLES = 2.2;
	/** a backstop on the level alone (of the maximum): half from HALF_AT, MIN_CAP from LOW_AT */
	private static final double HALF_AT = 0.82, LOW_AT = 0.90;
	/** standing still: the share grows back below this level */
	private static final double GROW_BELOW = 0.70;
	/** "full": a stall starts before the last bytes are taken (pages) */
	private static final double FULL_AT = 0.97;
	private static final int MIN_CAP = 2;
	private static final long STEP_MS = 25, GROW_EVERY_MS = 150, HOLD_AFTER_STALL_MS = 1500;

	private static volatile int cap = Integer.MAX_VALUE;
	private static volatile boolean started;
	private static volatile boolean active;
	private static volatile boolean watchLevel;
	private static volatile long stalls;
	private static volatile long stallAt;
	private static volatile long throttledMs;
	/** the collector's cycle time (ms, moving average of its cycles) and the heap's growth (bytes a second) */
	private static volatile double cycleMs = 1000, growth;
	private static volatile String collector = "?";

	private GcGovernor() {
	}

	/** the most permits the LOD class may hold now (Integer.MAX_VALUE: no limit) */
	public static int cap() {
		return active && EhConfig.get().gcGovernor ? cap : Integer.MAX_VALUE;
	}

	/** the pregen band: nothing while the heap is short (its chunks are big garbage) */
	public static boolean pregenHeld() {
		return active && EhConfig.get().gcGovernor && cap < CpuBudget.PERMITS / 2;
	}

	public static String stats() {
		if (!active) {
			return "gc governor off (" + collector + ")";
		}
		return String.format(Locale.ROOT, "gc governor %s, cap %s, stalls %d, throttled %d s, cycle %.0f ms, growth %.1f GB/s", collector,
			cap == Integer.MAX_VALUE ? "-" : String.valueOf(cap), stalls, throttledMs / 1000, cycleMs, growth / 1e9);
	}

	public static void start() {
		if (started) {
			return;
		}
		started = true;
		List<String> names = new ArrayList<>();
		boolean stalling = false;
		for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
			names.add(gc.getName());
			if (gc.getName().startsWith("ZGC") || gc.getName().startsWith("Shenandoah")) {
				stalling = true;
			}
		}
		collector = String.join(" / ", names);
		if (!stalling) {
			ExtremeHorizons.LOG.info("gc governor: {} - not needed", collector);
			return;
		}
		// the fill only matters to the collectors that mark the whole heap every cycle (ZGC as Java 21 runs it by
		// default, non-generational; Shenandoah): generational ZGC lets its old generation fill on purpose - there only
		// stalls count
		watchLevel = names.stream().noneMatch(n -> n.contains("Minor") || n.contains("Major"));
		listen();
		active = true;
		Thread t = new Thread(GcGovernor::loop, "EH GC Governor");
		t.setDaemon(true);
		t.setPriority(Thread.NORM_PRIORITY + 1);
		t.start();
		ExtremeHorizons.LOG.info("gc governor: {} - watching {}", collector, watchLevel ? "the heap's fill and stalls" : "stalls");
	}

	/**
	 * the collector's notifications: each cycle's time (non-generational ZGC: "ZGC Cycles"), and cycles a stall
	 * started - the heap filled before the collector was done: half the share at once
	 */
	private static void listen() {
		for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
			if (!(gc instanceof NotificationEmitter em)) {
				continue;
			}
			boolean cycles = gc.getName().endsWith("Cycles");
			try {
				em.addNotificationListener((n, hb) -> {
					if (!"com.sun.management.gc.notification".equals(n.getType())) {
						return;
					}
					try {
						var info = com.sun.management.GarbageCollectionNotificationInfo.from((javax.management.openmbean.CompositeData) n.getUserData());
						if (cycles && info.getGcInfo() != null && !info.getGcName().contains("Minor")) {
							long d = info.getGcInfo().getDuration();
							if (d > 0) {
								cycleMs += (Math.min(d, 20_000) - cycleMs) * 0.3;
							}
						}
						if (info.getGcCause() != null && info.getGcCause().contains("Allocation Stall")) {
							stalls++;
							stallAt = System.currentTimeMillis();
							int c = Math.min(cap, CpuBudget.PERMITS);
							cap = Math.max(MIN_CAP, c / 2);
						}
					} catch (RuntimeException ignored) {
						// another collector's notification format
					}
				}, null, null);
			} catch (RuntimeException e) {
				ExtremeHorizons.LOG.debug("gc governor: no notifications from {}", gc.getName(), e);
			}
		}
	}

	private static void loop() {
		var mem = ManagementFactory.getMemoryMXBean();
		long lastGrow = 0, last = System.currentTimeMillis();
		long lastUsed = -1;
		while (true) {
			try {
				Thread.sleep(STEP_MS);
			} catch (InterruptedException e) {
				return;
			}
			long now = System.currentTimeMillis();
			var u = mem.getHeapMemoryUsage();
			long used = u.getUsed(), max = u.getMax();
			if (max <= 0) {
				continue;
			}
			// the growth: rising steps only (a cycle's end frees memory; the allocation goes on), ~0.5 s average
			if (lastUsed >= 0 && now > last) {
				double rate = Math.max(0, used - lastUsed) * 1000.0 / (now - last);
				growth += (rate - growth) * 0.05;
			}
			lastUsed = used;
			int permits = CpuBudget.PERMITS;
			int c = Math.min(cap, permits);
			double f = (double) used / max;
			// how many of the collector's cycles the rest of the heap lasts at this growth
			double lasts = growth <= 1 ? Double.MAX_VALUE : (max * FULL_AT - used) / growth * 1000.0 / Math.max(50, cycleMs);
			// the prediction only while the camera moves (the game generates the player's chunks next to the LODs: in a
			// Tectonic world they filled the last GB past the level backstop). Standing (a view's LODs loading) the
			// backstop was enough, and the prediction cost a sixth of the load time
			boolean predict = CpuBudget.gameBusy();
			boolean low = f >= LOW_AT || predict && lasts < LOW_CYCLES;
			boolean half = f >= HALF_AT || predict && lasts < HALF_CYCLES;
			boolean room = predict ? lasts > GROW_CYCLES : f < GROW_BELOW;
			if (watchLevel && low) {
				c = MIN_CAP;
			} else if (watchLevel && half) {
				c = Math.min(c, Math.max(MIN_CAP, permits / 2));
			} else if ((!watchLevel || room) && now - stallAt > HOLD_AFTER_STALL_MS && now - lastGrow >= GROW_EVERY_MS) {
				c = Math.min(permits, c + 1);
				lastGrow = now;
			}
			cap = c >= permits ? Integer.MAX_VALUE : c;
			if (c < permits) {
				throttledMs += now - last;
			}
			last = now;
		}
	}
}
