import dev.extremehorizons.ui.SettingsPainter;
public class Bench {
	public static void main(String[] a) throws Exception {
		double scale = Double.parseDouble(a[0]);
		SettingsPainter.State s = new SettingsPainter.State();
		s.subtitle = "8,192 chunks \u00b7 131 km \u00b7 detail 64";
		for (int i = 0; i < 3; i++) { SettingsPainter.Row r = new SettingsPainter.Row(); r.kind = 0; r.label = "Distance"; r.desc = "How far LOD terrain reaches"; r.valueA = "8,192 chunks"; r.valueB = "131 km"; r.fraction = 0.6; s.rows.add(r); }
		s.info = "Each notch doubles the distance, up to 131,072 chunks (2^17).\nFar rings cost little; detail is what the GPU pays for.";
		int w = (int) Math.ceil((670 + 28) * scale), h = (int) Math.ceil((413 + 28) * scale);
		for (int i = 0; i < 15; i++) {
			long t0 = System.nanoTime();
			java.awt.image.BufferedImage img = SettingsPainter.paint(s, scale, w, h);
			long t1 = System.nanoTime();
			int[] px = ((java.awt.image.DataBufferInt) img.getRaster().getDataBuffer()).getData();
			long sum = 0; for (int p : px) sum += p;
			if (i >= 10) System.out.printf("paint %.1f ms (%dx%d)%n", (t1 - t0) / 1e6, w, h);
		}
	}
}
