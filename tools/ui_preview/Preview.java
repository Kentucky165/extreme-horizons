import dev.extremehorizons.ui.SettingsPainter;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import javax.imageio.ImageIO;

/** R131: the settings panel painted over a mockup image (args: mockup png, logo png, out png, scale, tab) */
public class Preview {
	public static void main(String[] a) throws Exception {
		BufferedImage mock = ImageIO.read(new File(a[0]));
		double scale = a.length > 3 ? Double.parseDouble(a[3]) : 1;
		int tab = a.length > 4 ? Integer.parseInt(a[4]) : 0;
		SettingsPainter.State s = new SettingsPainter.State();
		s.tab = tab;
		s.subtitle = "8,192 chunks \u00b7 131 km \u00b7 detail 64";
		s.logo = ImageIO.read(new File(a[1]));
		if (tab == 0) {
			s.rows.add(slider("Distance", "How far LOD terrain reaches", "8,192 chunks", "131 km", 7 / 11.0));
			s.rows.add(slider("Detail", "Sharper far terrain, more work", "64 ultra", "", 14 / 18.0));
			s.rows.add(slider("Nether distance", "LOD reach under the nether\u2019s roof", "16,384 chunks", "262 km", 1.0));
			s.info = "Each notch doubles the distance, up to 131,072 chunks (2^17).\nFar rings cost little; detail is what the GPU pays for.";
		} else if (tab == 1) {
			s.rows.add(sw("Block textures", "Real block textures on the LODs, not flat colours", 1));
			s.rows.add(sw("Trees", "Trees and plants in the LODs", 1));
			s.rows.add(sw("Accurate trees nearby", "The world\u2019s own trees out to ~64 chunks", 1));
			s.rows.add(sw("Distance fog", "Fog at the far edge, matched to the game\u2019s own", 0));
			s.rows.add(sw("Cave darkness", "Underground the fog closes in, far terrain hidden", 1));
		} else {
			s.rows.add(slider("Worker threads", "CPU threads building LODs (24 here)", "16", "", 15 / 23.0));
			s.rows.add(sw("Zoom detail", "Zooming in sharpens what you look at", 1));
			s.rows.add(sw("Shaderpack support", "LODs drawn through the pack\u2019s own lighting", 1));
			s.info = "LODs are built in the background. If the game stutters while they build, give them fewer threads.";
		}
		int w = (int) Math.ceil((SettingsPainter.W + 2 * SettingsPainter.MARGIN) * scale), h = (int) Math.ceil((SettingsPainter.H + 2 * SettingsPainter.MARGIN) * scale);
		BufferedImage p = SettingsPainter.paint(s, scale, w, h);
		if (scale == 1) {
			BufferedImage out = new BufferedImage(mock.getWidth(), mock.getHeight(), BufferedImage.TYPE_INT_RGB);
			Graphics2D g = out.createGraphics();
			g.drawImage(mock, 0, 0, null);
			g.drawImage(p, (int) Math.round(49 - SettingsPainter.MARGIN), (int) Math.round(56 - SettingsPainter.MARGIN), null);
			g.dispose();
			ImageIO.write(out, "png", new File(a[2]));
		} else {
			ImageIO.write(p, "png", new File(a[2]));
		}
	}

	static SettingsPainter.Row slider(String l, String d, String va, String vb, double f) {
		SettingsPainter.Row r = new SettingsPainter.Row();
		r.kind = SettingsPainter.SLIDER; r.label = l; r.desc = d; r.valueA = va; r.valueB = vb; r.fraction = f;
		return r;
	}

	static SettingsPainter.Row sw(String l, String d, double on) {
		SettingsPainter.Row r = new SettingsPainter.Row();
		r.kind = SettingsPainter.SWITCH; r.label = l; r.desc = d; r.fraction = on;
		return r;
	}
}
