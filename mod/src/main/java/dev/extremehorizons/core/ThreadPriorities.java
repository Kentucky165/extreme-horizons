package dev.extremehorizons.core;

/**
 * Background thread pools of the game and of world generation mods never set their threads' priority, so each thread
 * inherits it from whichever thread happened to start it: Big Globe's worldgen threads ran at 10 (Windows HIGHEST,
 * started by the render thread), Minecraft's own worldgen pool (Worker-Main, 23 threads, ~80 in Big Globe worlds) at 5,
 * the same as the GPU driver's own thread, its file I/O threads at 5, 8 or 10. While they generate chunks they leave the
 * driver thread too little CPU: the render thread then waits in its draw calls for the driver to catch up (10-40 ms
 * frames, more or fewer depending on which thread started which worker).
 * <p>
 * This puts the pools just below normal priority (they still get every idle core - only when cores are contested do the
 * render thread, the driver and the server thread go first). Checked once a second; enumerating thread groups needs no
 * safepoint, so it costs the render thread nothing.
 */
public final class ThreadPriorities {
	private static volatile boolean started;

	private ThreadPriorities() {
	}

	public static void start() {
		if (started) {
			return;
		}
		started = true;
		Thread t = new Thread(ThreadPriorities::loop, "EH Thread Priorities");
		t.setDaemon(true);
		t.setPriority(Thread.NORM_PRIORITY);
		t.start();
	}

	/** wanted priority for a thread by its name, 0 = leave it */
	static int wanted(String name) {
		if (name.startsWith("Worker-Main-") || name.startsWith("Worker-Bootstrap-") || name.startsWith("Big Globe Worker Thread")
			|| name.startsWith("Big Globe Structure Thread")) {
			return 4; // below normal
		}
		if (name.startsWith("IO-Worker-")) {
			return Thread.NORM_PRIORITY;
		}
		return 0;
	}

	private static void loop() {
		Thread[] buf = new Thread[512];
		while (true) {
			try {
				Thread.sleep(1000);
			} catch (InterruptedException e) {
				return;
			}
			if (!EhConfig.get().threadPriorities) {
				continue;
			}
			ThreadGroup root = Thread.currentThread().getThreadGroup();
			while (root.getParent() != null) {
				root = root.getParent();
			}
			int n = root.enumerate(buf, true);
			if (n >= buf.length) {
				buf = new Thread[buf.length * 2];
				continue;
			}
			for (int i = 0; i < n; i++) {
				Thread th = buf[i];
				int w = wanted(th.getName());
				if (w > 0 && th.getPriority() != w) {
					try {
						th.setPriority(w);
					} catch (RuntimeException ignored) {
						// group maximum or a thread that just ended
					}
				}
				buf[i] = null;
			}
		}
	}
}
