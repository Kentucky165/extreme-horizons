package dev.extremehorizons.harness;

import dev.extremehorizons.core.EhConfig;
import dev.extremehorizons.data.Levels;
import dev.extremehorizons.data.NodeVolume;
import dev.extremehorizons.gen.SeedContext;
import dev.extremehorizons.gen.SeedNodeGenerator;
import dev.extremehorizons.mesh.GreedyMesher;
import dev.extremehorizons.mesh.SectionMesh;
import dev.extremehorizons.world.Rings;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.client.Minecraft;
import net.minecraft.server.level.ServerLevel;

/** Offline-style benchmark: seed-generate and mesh every node of the full LOD radius, report wall time. */
final class GenBench {
	private GenBench() {
	}

	static String run(Minecraft mc, int threads) throws InterruptedException {
		ServerLevel level = mc.getSingleplayerServer().getLevel(mc.level.dimension());
		SeedContext ctx = SeedContext.create(level);
		if (ctx == null) {
			return "genbench: no seed context";
		}
		EhConfig cfg = EhConfig.get();
		LongArrayList keys = new LongArrayList();
		int[] perLevel = new int[Levels.MAX_LEVELS];
		Rings.compute(mc.player.getX(), mc.player.getZ(), cfg.quality, (long) cfg.lodDistanceChunks * 16, keys, perLevel);
		AtomicLong quads = new AtomicLong(), sections = new AtomicLong(), nanosGen = new AtomicLong(), nanosMesh = new AtomicLong();
		AtomicLong columns = new AtomicLong(), evals = new AtomicLong();
		java.util.concurrent.atomic.AtomicLongArray levelNanos = new java.util.concurrent.atomic.AtomicLongArray(Levels.MAX_LEVELS);
		java.util.concurrent.atomic.AtomicLongArray levelEvals = new java.util.concurrent.atomic.AtomicLongArray(Levels.MAX_LEVELS);
		ThreadLocal<NodeVolume> vols = ThreadLocal.withInitial(NodeVolume::new);
		ThreadLocal<GreedyMesher> meshers = ThreadLocal.withInitial(GreedyMesher::new);
		ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
			Thread t = new Thread(r, "eh-bench");
			t.setDaemon(true);
			t.setPriority(Thread.MIN_PRIORITY);
			return t;
		});
		long t0 = System.nanoTime();
		// coarse levels first, like the real scheduler's bootstrap
		for (int i = keys.size() - 1; i >= 0; i--) {
			long k = keys.getLong(i);
			pool.execute(() -> {
				NodeVolume v = vols.get();
				SeedContext.ColumnSampler s = ctx.sampler();
				long e0 = s.densityEvals;
				long a = System.nanoTime();
				SeedNodeGenerator.generate(ctx, Levels.keyLevel(k), Levels.keyX(k), Levels.keyZ(k), v);
				long b = System.nanoTime();
				GreedyMesher m = meshers.get();
				for (int sy = 0; sy < v.sections; sy++) {
					SectionMesh sm = m.mesh(v, sy);
					if (sm != null) {
						quads.addAndGet(sm.quadCount());
						sections.incrementAndGet();
					}
				}
				long c = System.nanoTime();
				nanosGen.addAndGet(b - a);
				levelNanos.addAndGet(Levels.keyLevel(k), b - a);
				levelEvals.addAndGet(Levels.keyLevel(k), s.densityEvals - e0);
				nanosMesh.addAndGet(c - b);
				columns.addAndGet(NodeVolume.PLANE);
				evals.addAndGet(s.densityEvals - e0);
			});
		}
		pool.shutdown();
		pool.awaitTermination(10, TimeUnit.MINUTES);
		double wall = (System.nanoTime() - t0) / 1e9;
		StringBuilder lv = new StringBuilder();
		for (int l = 0; l < perLevel.length && perLevel[l] > 0; l++) {
			lv.append(" L").append(l).append('=').append(perLevel[l]).append(String.format(Locale.ROOT, " (%.1f ms, %.1f evals/col)",
				levelNanos.get(l) / 1e6 / perLevel[l], levelEvals.get(l) / (double) perLevel[l] / (34 * 34)));
		}
		lv.append(SeedContext.blendEnabled ? " blend on" : " blend off");
		return String.format(Locale.ROOT,
			"genbench threads=%d nodes=%d [%s ] wall=%.2f s | gen %.1f ms/node cpu, mesh %.2f ms/node cpu | %.1f us/column, %.1f evals/column | sections=%d quads=%d (%.0f/section)",
			threads, keys.size(), lv, wall, nanosGen.get() / 1e6 / keys.size(), nanosMesh.get() / 1e6 / keys.size(),
			nanosGen.get() / 1e3 / columns.get(), evals.get() / (double) columns.get(), sections.get(), quads.get(),
			quads.get() / (double) Math.max(1, sections.get()));
	}
}
