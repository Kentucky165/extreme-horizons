package dev.extremehorizons.harness;

import dev.extremehorizons.core.FrameStats;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Locale;
import net.minecraft.client.Minecraft;

/** Records frame times for a fixed wall-clock window and reports avg / 1% low / max / spike counts. */
final class PerfStep implements Harness.StepAccess {
	private final Harness h;
	private final double sec;
	private final String label;
	private long t0;

	PerfStep(Harness h, double sec, String label) {
		this.h = h;
		this.sec = sec;
		this.label = label;
	}

	@Override
	public boolean step(Minecraft mc) {
		if (t0 == 0) {
			t0 = System.nanoTime();
			FrameStats.start();
			return false;
		}
		if ((System.nanoTime() - t0) / 1e9 < sec) {
			return false;
		}
		FrameStats.stop();
		float[] f = FrameStats.frames();
		float[] g = FrameStats.lodGpu();
		float[] c = FrameStats.lodCpu();
		if (f.length == 0) {
			h.result("perf " + label + " no frames");
			return true;
		}
		float[] gf = dev.extremehorizons.core.FrameStats.gpuFrame();
		long[] ep = dev.extremehorizons.core.FrameStats.endEpochMs();
		float[][] seg = FrameStats.segments();
		long[] pr = FrameStats.presents();
		long[] ct = FrameStats.contents();
		long[] ge = FrameStats.gpuEnd();
		StringBuilder raw = new StringBuilder("frame_ms,lod_gpu_ms,lod_cpu_ms,gpu_frame_ms,end_epoch_ms,wait_ms,tick_ms,render_ms,post_ms,present_ms,content_ms,gpu_gap_ms,present_at_ms,gpu_end_at_ms\n");
		for (int i = 0; i < f.length; i++) {
			double pi = i > 0 && pr[i] != 0 && pr[i - 1] != 0 ? (pr[i] - pr[i - 1]) / 1e6 : 0;
			long ci = i > 0 && ct[i] != 0 && ct[i - 1] != 0 ? ct[i] - ct[i - 1] : 0;
			// the GPU's frame-to-frame pace (end of one frame's commands to the next): what reaches the screen when GPU-bound
			double gap = i > 0 && i < ge.length && ge[i] != 0 && ge[i - 1] != 0 ? (ge[i] - ge[i - 1]) / 1e6 : 0;
			// the swap call and the end of the frame's GPU work on one clock (ms since the first swap): a frame is on screen
			// at the later of the two
			double presentAt = pr[i] != 0 && pr[0] != 0 ? (pr[i] - pr[0]) / 1e6 : 0;
			double gpuAt = i < ge.length && ge[i] != 0 && pr[0] != 0 ? (ge[i] - FrameStats.gpuClockOffset - pr[0]) / 1e6 : 0;
			raw.append(String.format(Locale.ROOT, "%.3f,%.3f,%.3f,%.3f,%d,%.3f,%.3f,%.3f,%.3f,%.3f,%d,%.3f,%.3f,%.3f%n", f[i], g[i], c[i], i < gf.length ? gf[i] : 0f,
				i < ep.length ? ep[i] : 0, seg[0][i], seg[1][i], seg[2][i], seg[3][i], pi, ci, gap, presentAt, gpuAt));
		}
		StringBuilder gm = new StringBuilder("frame," + String.join(",", dev.extremehorizons.core.GpuMarks.POINTS) + "\n");
		float[][] gs = FrameStats.gpuSegments;
		for (int i = 0; gs != null && i < gs.length; i++) {
			gm.append(i);
			for (int p = 0; p < dev.extremehorizons.core.GpuMarks.POINTS.length; p++) {
				gm.append(',').append(gs[i] == null ? "" : String.format(Locale.ROOT, "%.3f", gs[i][p]));
			}
			gm.append('\n');
		}
		StringBuilder cm = new StringBuilder("frame," + String.join(",", dev.extremehorizons.core.GpuMarks.POINTS) + "\n");
		float[][] cs = dev.extremehorizons.core.GpuMarks.lastCpu;
		for (int i = 0; cs != null && i < cs.length; i++) {
			cm.append(i);
			for (int p = 0; p < dev.extremehorizons.core.GpuMarks.POINTS.length; p++) {
				cm.append(',').append(cs[i] == null ? "" : String.format(Locale.ROOT, "%.3f", cs[i][p]));
			}
			cm.append('\n');
		}
		try {
			Files.writeString(h.outDir().resolve("gpumarks-" + label + ".csv"), gm, StandardCharsets.UTF_8);
			Files.writeString(h.outDir().resolve("cpumarks-" + label + ".csv"), cm, StandardCharsets.UTF_8);
			Files.writeString(h.outDir().resolve("perf-" + label + ".csv"), raw, StandardCharsets.UTF_8);
			if (FrameStats.profileAll) {
				Files.writeString(h.outDir().resolve("prof-" + label + ".txt"), FrameStats.profileDump(), StandardCharsets.UTF_8);
			}
		} catch (IOException ignored) {
		}
		float[] s = f.clone();
		Arrays.sort(s);
		double sum = 0;
		for (float v : f) {
			sum += v;
		}
		int n = s.length;
		int worst = Math.max(1, n / 100);
		double worstSum = 0;
		for (int i = n - worst; i < n; i++) {
			worstSum += s[i];
		}
		int over33 = 0, over16 = 0, over8 = 0;
		for (float v : f) {
			if (v > 33.3f) over33++;
			if (v > 16.7f) over16++;
			if (v > 8.33f) over8++;
		}
		double gpu = 0, cpu = 0, qd = 0, oc = 0, vs = 0, fs = 0;
		long[] vsi = FrameStats.vsInvocations();
		long[] fsi = FrameStats.fsInvocations();
		int[] qs = FrameStats.quads();
		int[] os = FrameStats.occluded();
		for (int i = 0; i < n; i++) {
			gpu += g[i];
			cpu += c[i];
			qd += qs[i];
			oc += os[i];
			vs += vsi[i];
			fs += fsi[i];
		}
		// the 5 frames with the most LOD render-thread time: which phase, and did a GC pause land in them
		long[][] ph = FrameStats.phases();
		long[] gcs = FrameStats.gcMillis();
		Integer[] idx = new Integer[n];
		for (int i = 0; i < n; i++) {
			idx[i] = i;
		}
		Arrays.sort(idx, (x, y) -> Float.compare(c[y], c[x]));
		StringBuilder worstLines = new StringBuilder();
		for (int k = 0; k < Math.min(5, n); k++) {
			int i = idx[k];
			worstLines.append(String.format(Locale.ROOT, "%n    lodCpu %.2f ms (frame %.1f ms, gc %d ms):", c[i], f[i], gcs[i]));
			if (ph[i] != null) {
				for (int p = 0; p < FrameStats.PHASES.length; p++) {
					if (ph[i][p] > 100_000) {
						worstLines.append(String.format(Locale.ROOT, " %s=%.2f", FrameStats.PHASES[p], ph[i][p] / 1e6));
					}
				}
			}
		}
		long gcTotal = 0;
		for (long v : gcs) {
			gcTotal += v;
		}
		h.result(String.format(Locale.ROOT,
			"perf %s frames=%d avg=%.1f fps (%.2f ms) p50=%.2f ms 1%%low=%.1f fps max=%.1f ms >8.3ms=%d >16.7ms=%d >33ms=%d lodGpu=%.3f ms lodCpu=%.3f ms quads=%.0f occludedSections=%.0f vsInv=%.2fM fsInv=%.2fM gpuSamples=%d",
			label, n, 1000.0 / (sum / n), sum / n, s[n / 2], 1000.0 / (worstSum / worst), s[n - 1], over8, over16, over33, gpu / n, cpu / n, qd / n, oc / n, vs / n / 1e6, fs / n / 1e6, distinct(g)) + " gcMs=" + gcTotal
			+ " fb=" + mc.getMainRenderTarget().width + "x" + mc.getMainRenderTarget().height + worstLines);
		return true;
	}

	/** how many distinct GPU timings the run saw (1 = the timer never updated) */
	private static int distinct(float[] g) {
		java.util.HashSet<Float> set = new java.util.HashSet<>();
		for (float v : g) {
			set.add(v);
		}
		return set.size();
	}
}
