package dev.extremehorizons.ui;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.LinearGradientPaint;
import java.awt.RenderingHints;
import java.awt.Shape;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Path2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * The settings panel drawn with Java2D at the screen's own resolution (R131, the "Accent Frame" mockup 1:1):
 * anti-aliased Inter text, gradients, round corners, glows - what the game's pixel GUI cannot draw. Pure AWT, no game
 * classes: EhSettingsScreen fills a {@link State}, gets a picture back and puts it on screen as a texture, and hit-tests
 * with the same layout ({@link #layout}). Coordinates are the mockup's pixels, the frame's outer corner at 0,0
 * (670 x 413); {@link #MARGIN} more on every side for the glow.
 */
public final class SettingsPainter {
	public static final double W = 670, H = 413, MARGIN = 14;

	/** row kinds */
	public static final int SLIDER = 0, SWITCH = 1;

	public static final class Row {
		public int kind;
		public String label = "", desc = "";
		/** slider: the value, in one or two parts (the second drawn after a gap, as "8,192 chunks   131 km") */
		public String valueA = "", valueB = "";
		/** slider position 0..1, switch state 0..1 (animated) */
		public double fraction;
	}

	public static final class State {
		public int tab;
		public String[] tabs = {"Distance", "Look", "Performance"};
		public String title = "Extreme Horizons", subtitle = "";
		public double lodsOn = 1;
		public final List<Row> rows = new ArrayList<>();
		public String info;
		public BufferedImage logo;
		/** hover / press targets: see {@link Hit} ids */
		public int hover = -1, pressed = -1;
	}

	/** what the mouse can hit: id = kind * 100 + index */
	public record Hit(int id, double x, double y, double w, double h) {
		public boolean contains(double px, double py) {
			return px >= x && py >= y && px < x + w && py < y + h;
		}
	}

	public static final int HIT_TAB = 100, HIT_ROW = 200, HIT_TRACK = 300, HIT_MASTER = 400, HIT_DONE = 500;

	// ------------------------------------------------------------------ layout (mockup pixels)

	public static final double LOGO_X = 28, LOGO_Y = 12, LOGO = 42;
	public static final double TITLE_X = 89, TITLE_BASE = 31, SUB_BASE = 50.5;
	public static final double MASTER_X = 596, MASTER_Y = 22, TOGGLE_W = 46, TOGGLE_H = 24;
	public static final double TABS_X = 53, TABS_Y = 66, TABS_W = 566, TABS_H = 41;
	/** the tabs' centres and the selected tab's width (the mockup's: not equal thirds) */
	public static final double[] TAB_CX = {144, 335, 533};
	public static final double TAB_SEL_W = 180, TAB_SEL_H = 36;
	public static final double ROW_X = 41, ROW_RIGHT = 628, TRACK_X = 359;
	public static final double ROWS_TOP = 140, SLIDER_PITCH = 55.5, SWITCH_PITCH = 45;
	public static final double INFO_X = 34, INFO_Y = 290, INFO_W = 603, INFO_H = 58;
	public static final double DONE_X = 225, DONE_Y = 361, DONE_W = 221, DONE_H = 35;
	/** a row's toggle: its x, and its y from the row's baseline; the knob's travel; a slider's track below its baseline */
	public static final double ROW_TOGGLE_X = ROW_RIGHT - TOGGLE_W, ROW_TOGGLE_DY = -6.5, KNOB_D = 20, TOGGLE_TRAVEL = TOGGLE_W - 4 - KNOB_D,
		TRACK_DY = 16.5, TRACK_TH = 5.6;
	/** a row's hover / focus box from its baseline */
	public static final double ROW_BOX_X = ROW_X - 10, ROW_BOX_DY = -19, ROW_BOX_W = ROW_RIGHT - ROW_X + 20, ROW_BOX_H = 44;

	/** the selected tab's pill left edge for a tab centre (kept inside the bar) */
	public static double pillX(double cx) {
		return Math.max(TABS_X + 1, Math.min(TABS_X + TABS_W - 1 - TAB_SEL_W, cx - TAB_SEL_W / 2));
	}

	/** the label baseline of row i (the Look tab's switch rows are closer together: five of them) */
	public static double rowBase(State s, int i) {
		boolean allSwitches = true;
		for (Row r : s.rows) {
			allSwitches &= r.kind == SWITCH;
		}
		return ROWS_TOP + i * (allSwitches && s.rows.size() > 3 ? SWITCH_PITCH : SLIDER_PITCH);
	}

	/** every hit area of the panel, in mockup pixels */
	public static List<Hit> layout(State s) {
		List<Hit> out = new ArrayList<>();
		for (int i = 0; i < s.tabs.length; i++) {
			double x0 = i == 0 ? TABS_X : (TAB_CX[i - 1] + TAB_CX[i]) / 2, x1 = i == s.tabs.length - 1 ? TABS_X + TABS_W : (TAB_CX[i] + TAB_CX[i + 1]) / 2;
			out.add(new Hit(HIT_TAB + i, x0, TABS_Y, x1 - x0, TABS_H));
		}
		out.add(new Hit(HIT_MASTER, MASTER_X - 60, MASTER_Y - 4, TOGGLE_W + 64, TOGGLE_H + 8));
		for (int i = 0; i < s.rows.size(); i++) {
			Row r = s.rows.get(i);
			double base = rowBase(s, i);
			if (r.kind == SLIDER) {
				out.add(new Hit(HIT_TRACK + i, TRACK_X - 10, base + 6, ROW_RIGHT - TRACK_X + 20, 22));
			}
			out.add(new Hit(HIT_ROW + i, ROW_X - 10, base - 18, ROW_RIGHT - ROW_X + 20, 44));
		}
		out.add(new Hit(HIT_DONE, DONE_X, DONE_Y, DONE_W, DONE_H));
		return out;
	}

	/** slider row i: the track's ends (x) */
	public static double trackX0() {
		return TRACK_X;
	}

	public static double trackX1() {
		return ROW_RIGHT;
	}

	// ------------------------------------------------------------------ fonts

	private static Font regular, medium, bold;

	private static Font load(String name, String fallback, int style) {
		try (InputStream in = SettingsPainter.class.getResourceAsStream("/assets/extremehorizons/font/inter/" + name)) {
			if (in != null) {
				return Font.createFont(Font.TRUETYPE_FONT, in);
			}
		} catch (Exception e) {
			// the system's sans below
		}
		return new Font(fallback, style, 12);
	}

	private static synchronized void fonts() {
		if (regular == null) {
			if (System.getProperty("java.awt.headless") == null) {
				System.setProperty("java.awt.headless", "true"); // fonts and images only: no window toolkit next to GLFW
			}
			regular = load("Inter-Regular.ttf", "Segoe UI", Font.PLAIN);
			medium = load("Inter-Medium.ttf", "Segoe UI", Font.PLAIN);
			bold = load("Inter-Bold.ttf", "Segoe UI", Font.BOLD);
		}
	}

	// ------------------------------------------------------------------ colours

	private static final Color WHITE = new Color(255, 255, 255), SUB = new Color(203, 210, 225), DESC = new Color(190, 198, 214),
		INFO_TEXT = new Color(222, 229, 240), FRAME = new Color(128, 119, 240),
		TAB_BG = new Color(38, 37, 54), INFO_BG = new Color(36, 37, 50), TRACK = new Color(79, 84, 111), KNOB = new Color(247, 247, 251),
		ICON = new Color(185, 141, 241);

	private static Color a(Color c, double alpha) {
		return new Color(c.getRed(), c.getGreen(), c.getBlue(), (int) Math.round(Math.max(0, Math.min(1, alpha)) * 255));
	}

	private static Color mix(Color x, Color y, double t) {
		return new Color((int) Math.round(x.getRed() + (y.getRed() - x.getRed()) * t), (int) Math.round(x.getGreen() + (y.getGreen() - x.getGreen()) * t),
			(int) Math.round(x.getBlue() + (y.getBlue() - x.getBlue()) * t), (int) Math.round(x.getAlpha() + (y.getAlpha() - x.getAlpha()) * t));
	}

	// ------------------------------------------------------------------ painting

	/**
	 * The panel at {@code scale} screen pixels per mockup pixel, into an image of {@code w} x {@code h} pixels whose
	 * 0,0 is the frame's corner minus {@link #MARGIN} (scaled).
	 */
	public static BufferedImage paint(State s, double scale, int w, int h) {
		fonts();
		BufferedImage img = new BufferedImage(Math.max(1, w), Math.max(1, h), BufferedImage.TYPE_INT_ARGB);
		Graphics2D g = img.createGraphics();
		try {
			g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
			g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
			g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON);
			g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
			g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
			g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
			g.setRenderingHint(RenderingHints.KEY_COLOR_RENDERING, RenderingHints.VALUE_COLOR_RENDER_QUALITY);
			g.scale(scale, scale);
			g.translate(MARGIN, MARGIN);
			paintPanel(g, s);
		} finally {
			g.dispose();
		}
		return img;
	}

	private static void paintPanel(Graphics2D g, State s) {
		frame(g);
		header(g, s);
		tabs(g, s);
		for (int i = 0; i < s.rows.size(); i++) {
			row(g, s, i);
		}
		if (s.info != null) {
			info(g, s.info);
		}
		done(g, s.hover == HIT_DONE, s.pressed == HIT_DONE);
	}

	private static RoundRectangle2D rr(double x, double y, double w, double h, double r) {
		return new RoundRectangle2D.Double(x, y, w, h, r * 2, r * 2);
	}

	/** a soft glow around a round rectangle: rings of fading colour outwards */
	private static void glow(Graphics2D g, double x, double y, double w, double h, double r, Color c, double alpha, double spread) {
		int n = 10;
		for (int i = n; i >= 1; i--) {
			double d = spread * i / n;
			double t = 1 - (i - 0.5) / n;
			g.setColor(a(c, alpha * t * t / n * 3));
			g.setStroke(new BasicStroke((float) (spread / n + 0.6)));
			g.draw(rr(x - d, y - d, w + 2 * d, h + 2 * d, r + d));
		}
	}

	private static void frame(Graphics2D g) {
		double r = 11;
		// the purple glow outside, the panel, a faint purple glow inside along the frame
		glow(g, 0, 0, W, H, r, new Color(140, 112, 248), 0.55, MARGIN - 2);
		g.setPaint(new GradientPaint(0, 0, new Color(31, 30, 45, 251), 0, (float) H, new Color(24, 24, 35, 251)));
		g.fill(rr(0, 0, W, H, r));
		Shape old = g.getClip();
		g.clip(rr(0, 0, W, H, r));
		for (int i = 1; i <= 8; i++) {
			g.setColor(a(new Color(110, 84, 230), 0.10 * (1 - i / 9.0)));
			g.setStroke(new BasicStroke(1.6f));
			g.draw(rr(FRAME_W - 1 + i, FRAME_W - 1 + i, W - 2 * (FRAME_W - 1 + i), H - 2 * (FRAME_W - 1 + i), Math.max(2, r - FRAME_W / 2 - i)));
		}
		g.setClip(old);
		// the frame line (R133: thicker - 3.2 read as too thin), a lighter line along its middle, a dark hairline
		// along its inner edge so it reads against the panel
		double h = FRAME_W / 2;
		g.setColor(FRAME);
		g.setStroke(new BasicStroke((float) FRAME_W));
		g.draw(rr(h, h, W - FRAME_W, H - FRAME_W, r - h));
		g.setColor(a(new Color(170, 160, 255), 0.55));
		g.setStroke(new BasicStroke((float) (FRAME_W * 0.32)));
		g.draw(rr(h, h, W - FRAME_W, H - FRAME_W, r - h));
		g.setColor(new Color(12, 10, 24, 120));
		g.setStroke(new BasicStroke(0.9f));
		g.draw(rr(FRAME_W + 0.4, FRAME_W + 0.4, W - 2 * FRAME_W - 0.8, H - 2 * FRAME_W - 0.8, Math.max(2, r - FRAME_W)));
		// (R133: no corner brackets - dropped from the design)
	}

	/** the frame's stroke width (design pixels) */
	static final double FRAME_W = 5.4;

	private static void text(Graphics2D g, String s, Font f, double x, double base, Color c) {
		g.setFont(f);
		g.setColor(c);
		g.drawString(s, (float) x, (float) base);
	}

	private static double width(Graphics2D g, String s, Font f) {
		return f.getStringBounds(s, g.getFontRenderContext()).getWidth();
	}

	private static void header(Graphics2D g, State s) {
		// logo: the mod's icon in a round square
		Shape logo = rr(LOGO_X, LOGO_Y, LOGO, LOGO, 8);
		if (s.logo != null) {
			Shape old = g.getClip();
			g.clip(logo);
			g.drawImage(s.logo, (int) LOGO_X, (int) LOGO_Y, (int) LOGO, (int) LOGO, null);
			g.setClip(old);
		} else {
			g.setPaint(new GradientPaint((float) LOGO_X, (float) LOGO_Y, new Color(240, 120, 90), (float) LOGO_X, (float) (LOGO_Y + LOGO), new Color(110, 90, 200)));
			g.fill(logo);
		}
		g.setColor(new Color(255, 255, 255, 30));
		g.setStroke(new BasicStroke(0.8f));
		g.draw(logo);
		text(g, s.title, bold.deriveFont(18.9f), TITLE_X - 1, TITLE_BASE, WHITE);
		text(g, s.subtitle, regular.deriveFont(15.1f), TITLE_X - 0.5, SUB_BASE, SUB);
		// master switch
		Font lf = medium.deriveFont(16.8f);
		text(g, "LODs", lf, MASTER_X - 18 - width(g, "LODs", lf), MASTER_Y + 18, a(WHITE, 0.6 + 0.4 * s.lodsOn));
		toggle(g, MASTER_X, MASTER_Y, s.lodsOn, s.hover == HIT_MASTER);
	}

	private static void toggle(Graphics2D g, double x, double y, double on, boolean hot) {
		track(g, x, y, on, hot);
		double d = KNOB_D, kx = x + 2 + (TOGGLE_W - 4 - d) * on, ky = y + (TOGGLE_H - d) / 2;
		knob(g, kx, ky, mix(new Color(206, 210, 222), WHITE, on));
	}

	private static void knob(Graphics2D g, double kx, double ky, Color c) {
		double d = KNOB_D;
		g.setColor(new Color(40, 20, 90, 70));
		g.fill(new Ellipse2D.Double(kx - 0.5, ky + 0.8, d + 1, d + 1));
		g.setColor(c);
		g.fill(new Ellipse2D.Double(kx, ky, d, d));
	}

	private static void track(Graphics2D g, double x, double y, double on, boolean hot) {
		double w = TOGGLE_W, h = TOGGLE_H, r = h / 2;
		if (on > 0.01) {
			glow(g, x, y, w, h, r, new Color(150, 120, 250), (hot ? 0.75 : 0.5) * on, 6);
		}
		Color offL = new Color(64, 66, 88), offR = new Color(58, 60, 80);
		Color l = mix(offL, new Color(166, 154, 240), on), rgt = mix(offR, new Color(138, 114, 233), on);
		if (hot) {
			l = mix(l, WHITE, 0.08);
			rgt = mix(rgt, WHITE, 0.08);
		}
		g.setPaint(new GradientPaint((float) x, 0, l, (float) (x + w), 0, rgt));
		g.fill(rr(x, y, w, h, r));
		g.setColor(a(WHITE, 0.10));
		g.setStroke(new BasicStroke(0.8f));
		g.draw(rr(x + 0.4, y + 0.4, w - 0.8, h - 0.8, r - 0.4));
	}

	private static void tabsBg(Graphics2D g) {
		g.setColor(TAB_BG);
		g.fill(rr(TABS_X, TABS_Y, TABS_W, TABS_H, 9));
		g.setColor(new Color(255, 255, 255, 10));
		g.setStroke(new BasicStroke(0.8f));
		g.draw(rr(TABS_X + 0.4, TABS_Y + 0.4, TABS_W - 0.8, TABS_H - 0.8, 8.6));
	}

	private static void pill(Graphics2D g, double x) {
		double w = TAB_SEL_W, h = TAB_SEL_H, y = TABS_Y + 2;
		glow(g, x, y, w, h, 8, new Color(124, 96, 236), 0.35, 5);
		g.setPaint(new GradientPaint(0, (float) y, new Color(122, 100, 215), 0, (float) (y + h), new Color(98, 71, 187)));
		g.fill(rr(x, y, w, h, 8));
		g.setColor(new Color(176, 156, 248, 150));
		g.setStroke(new BasicStroke(1.1f));
		g.draw(rr(x + 0.55, y + 0.55, w - 1.1, h - 1.1, 7.5));
	}

	private static void hoverPill(Graphics2D g, double x) {
		g.setColor(new Color(255, 255, 255, 14));
		g.fill(rr(x, TABS_Y + 2, TAB_SEL_W, TAB_SEL_H, 8));
	}

	private static void tabs(Graphics2D g, State s) {
		g.setColor(TAB_BG);
		g.fill(rr(TABS_X, TABS_Y, TABS_W, TABS_H, 9));
		g.setColor(new Color(255, 255, 255, 10));
		g.setStroke(new BasicStroke(0.8f));
		g.draw(rr(TABS_X + 0.4, TABS_Y + 0.4, TABS_W - 0.8, TABS_H - 0.8, 8.6));
		for (int i = 0; i < s.tabs.length; i++) {
			double cx = TAB_CX[i];
			boolean sel = i == s.tab, hot = s.hover == HIT_TAB + i;
			Font f = sel ? bold.deriveFont(16.7f) : medium.deriveFont(16.2f);
			if (sel) {
				double w = TAB_SEL_W, h = 36, y = TABS_Y + 2;
				double x = Math.max(TABS_X + 1, Math.min(TABS_X + TABS_W - 1 - w, cx - w / 2));
				glow(g, x, y, w, h, 8, new Color(124, 96, 236), 0.35, 5);
				g.setPaint(new GradientPaint(0, (float) y, new Color(122, 100, 215), 0, (float) (y + h), new Color(98, 71, 187)));
				g.fill(rr(x, y, w, h, 8));
				g.setColor(new Color(176, 156, 248, 150));
				g.setStroke(new BasicStroke(1.1f));
				g.draw(rr(x + 0.55, y + 0.55, w - 1.1, h - 1.1, 7.5));
				cx = x + w / 2;
			} else if (hot) {
				g.setColor(new Color(255, 255, 255, 14));
				g.fill(rr(cx - TAB_SEL_W / 2, TABS_Y + 2, TAB_SEL_W, 36, 8));
			}
			String t = s.tabs[i];
			text(g, t, f, cx - width(g, t, f) / 2, TABS_Y + 26, sel || hot ? WHITE : new Color(238, 240, 246));
		}
	}

	private static void row(Graphics2D g, State s, int i) {
		Row r = s.rows.get(i);
		double base = rowBase(s, i);
		boolean hot = s.hover == HIT_ROW + i || s.hover == HIT_TRACK + i, drag = s.pressed == HIT_TRACK + i;
		if (hot && r.kind == SWITCH) {
			g.setColor(new Color(255, 255, 255, 9));
			g.fill(rr(ROW_X - 10, base - 19, ROW_RIGHT - ROW_X + 20, 44, 9));
		}
		Font lab = bold.deriveFont(16.8f), desc = regular.deriveFont(14.6f);
		double right = r.kind == SLIDER ? TRACK_X - 14 : ROW_RIGHT - TOGGLE_W - 16;
		text(g, fit(g, r.label, lab, right - ROW_X), lab, ROW_X - 1, base, WHITE);
		text(g, fit(g, r.desc, desc, right - ROW_X), desc, ROW_X - 0.5, base + 19, DESC);
		if (r.kind == SWITCH) {
			toggle(g, ROW_RIGHT - TOGGLE_W, base - 6.5, r.fraction, hot);
			return;
		}
		// value over the track, right-aligned: "8,192 chunks   131 km"
		Font vf = medium.deriveFont(16.4f);
		double vx = ROW_RIGHT + 0.5;
		if (!r.valueB.isEmpty()) {
			vx -= width(g, r.valueB, vf);
			text(g, r.valueB, vf, vx, base - 3, WHITE);
			vx -= 17;
		}
		text(g, r.valueA, vf, vx - width(g, r.valueA, vf), base - 3, WHITE);
		// the track
		double ty = base + TRACK_DY, kx = TRACK_X + (ROW_RIGHT - TRACK_X) * r.fraction;
		emptyTrack(g, ty);
		if (kx > TRACK_X) {
			fill(g, ty, kx);
		}
		sliderKnob(g, kx, ty, hot || drag);
	}

	private static void emptyTrack(Graphics2D g, double ty) {
		double th = TRACK_TH;
		g.setColor(TRACK);
		g.fill(rr(TRACK_X - th / 2, ty - th / 2, ROW_RIGHT - TRACK_X + th, th, th / 2));
	}

	/** the filled part up to kx (the gradient over the fill's own length) */
	private static void fill(Graphics2D g, double ty, double kx) {
		double th = TRACK_TH, x0 = TRACK_X;
		g.setPaint(new LinearGradientPaint((float) x0, 0f, (float) Math.max(x0 + 1, kx), 0f, new float[] {0f, 0.55f, 1f},
			new Color[] {new Color(150, 94, 246), new Color(196, 150, 248), new Color(176, 126, 247)}));
		g.fill(rr(x0 - th / 2, ty - th / 2, kx - x0 + th, th, th / 2));
	}

	private static void sliderKnob(Graphics2D g, double kx, double ty, boolean hot) {
		double d = hot ? 17.5 : 15.6;
		if (hot) {
			g.setColor(new Color(170, 130, 250, 60));
			g.fill(new Ellipse2D.Double(kx - d / 2 - 3, ty - d / 2 - 3, d + 6, d + 6));
		}
		g.setColor(new Color(20, 10, 50, 80));
		g.fill(new Ellipse2D.Double(kx - d / 2 - 0.4, ty - d / 2 + 0.9, d + 0.8, d + 0.8));
		g.setColor(KNOB);
		g.fill(new Ellipse2D.Double(kx - d / 2, ty - d / 2, d, d));
	}

	/** the text cut to a width, with an ellipsis */
	private static String fit(Graphics2D g, String s, Font f, double w) {
		if (width(g, s, f) <= w) {
			return s;
		}
		String e = "…";
		int n = s.length();
		while (n > 1 && width(g, s.substring(0, n) + e, f) > w) {
			n--;
		}
		return s.substring(0, n).stripTrailing() + e;
	}

	private static void info(Graphics2D g, String info) {
		g.setColor(INFO_BG);
		g.fill(rr(INFO_X, INFO_Y, INFO_W, INFO_H, 10));
		g.setColor(new Color(255, 255, 255, 8));
		g.setStroke(new BasicStroke(0.8f));
		g.draw(rr(INFO_X + 0.4, INFO_Y + 0.4, INFO_W - 0.8, INFO_H - 0.8, 9.6));
		// the "i" in a ring
		double cx = 64.5, cy = INFO_Y + 30.5, rad = 11.2;
		g.setColor(ICON);
		g.setStroke(new BasicStroke(2.1f));
		g.draw(new Ellipse2D.Double(cx - rad, cy - rad, rad * 2, rad * 2));
		g.fill(new Ellipse2D.Double(cx - 1.55, cy - 6.6, 3.1, 3.1));
		g.fill(new RoundRectangle2D.Double(cx - 1.3, cy - 2.2, 2.6, 8.6, 1.3, 1.3));
		// the text, wrapped into the box: as much room on the right as the ring has on the left (14 had it touch the
		// edge), and two lines at most - the box is 58 tall - smaller type before a third line
		double x = 96, maxW = INFO_X + INFO_W - x - 30;
		Font f = regular.deriveFont(15.2f);
		List<String> lines = wrap(g, info, f, maxW);
		for (float size = 14.8f; lines.size() > 2 && size >= 13f; size -= 0.4f) {
			f = regular.deriveFont(size);
			lines = wrap(g, info, f, maxW);
		}
		double lh = 19.5, first = INFO_Y + 29 - (lines.size() - 1) * lh / 2 + 5;
		for (int i = 0; i < lines.size(); i++) {
			text(g, lines.get(i), f, x, first + i * lh, INFO_TEXT);
		}
	}

	private static List<String> wrap(Graphics2D g, String s, Font f, double w) {
		List<String> out = new ArrayList<>();
		for (String para : s.split("\n")) {
			StringBuilder line = new StringBuilder();
			for (String word : para.split(" ")) {
				String t = line.isEmpty() ? word : line + " " + word;
				if (width(g, t, f) > w && !line.isEmpty()) {
					out.add(line.toString());
					line = new StringBuilder(word);
				} else {
					line = new StringBuilder(t);
				}
			}
			out.add(line.toString());
		}
		return out;
	}

	private static void done(Graphics2D g, boolean hot, boolean pressed) {
		double x = DONE_X, y = DONE_Y, w = DONE_W, h = DONE_H;
		glow(g, x, y, w, h, 8, new Color(124, 96, 236), hot ? 0.55 : 0.32, 6);
		Color top = new Color(124, 91, 205), bot = new Color(92, 62, 172);
		if (hot) {
			top = mix(top, WHITE, 0.10);
			bot = mix(bot, WHITE, 0.08);
		}
		if (pressed) {
			top = mix(top, Color.BLACK, 0.10);
			bot = mix(bot, Color.BLACK, 0.10);
		}
		g.setPaint(new GradientPaint(0, (float) y, top, 0, (float) (y + h), bot));
		g.fill(rr(x, y, w, h, 8));
		g.setColor(new Color(172, 150, 245, 170));
		g.setStroke(new BasicStroke(1.1f));
		g.draw(rr(x + 0.55, y + 0.55, w - 1.1, h - 1.1, 7.5));
		g.setColor(new Color(205, 175, 250, 150));
		g.setStroke(new BasicStroke(1f));
		g.draw(new java.awt.geom.Line2D.Double(x + 7, y + 1.2, x + w - 7, y + 1.2));
		Font f = bold.deriveFont(18f);
		text(g, "Done", f, x + (w - width(g, "Done", f)) / 2, y + 23.5, WHITE);
	}

	// ------------------------------------------------------------------ layers and sprites (R132)

	/** where the design's 0,0 lands on screen in pixels, and pixels per design pixel */
	public record Ctx(double ox, double oy, double scale) {
		public double px(double dx) {
			return ox + dx * scale;
		}

		public double py(double dy) {
			return oy + dy * scale;
		}
	}

	/** a picture and the screen pixel its top-left corner goes to (at rest) */
	public record Sprite(BufferedImage img, int px, int py) {
	}

	public static final int REGULAR = 0, MEDIUM = 1, BOLD = 2;
	public static final Color C_WHITE = WHITE, C_SUB = SUB, C_TAB = new Color(238, 240, 246);

	private static void hints(Graphics2D g) {
		g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
		g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
		g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON);
		g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
		g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
		g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
		g.setRenderingHint(RenderingHints.KEY_COLOR_RENDERING, RenderingHints.VALUE_COLOR_RENDER_QUALITY);
	}

	/**
	 * Whatever {@code f} draws (in design coordinates) inside the design box x,y,w,h grown by pad, as a picture whose
	 * pixels line up with the screen's: the sub-pixel part of the box's position is painted in, the whole part is the
	 * sprite's position.
	 */
	public static Sprite sprite(Ctx c, double x, double y, double w, double h, double pad, java.util.function.Consumer<Graphics2D> f) {
		fonts();
		double ex = c.px(x - pad), ey = c.py(y - pad);
		int ix = (int) Math.floor(ex), iy = (int) Math.floor(ey);
		int iw = Math.max(1, (int) Math.ceil(ex - ix + (w + 2 * pad) * c.scale()) + 1);
		int ih = Math.max(1, (int) Math.ceil(ey - iy + (h + 2 * pad) * c.scale()) + 1);
		BufferedImage img = new BufferedImage(iw, ih, BufferedImage.TYPE_INT_ARGB);
		Graphics2D g = img.createGraphics();
		try {
			hints(g);
			g.translate(ex - ix, ey - iy);
			g.scale(c.scale(), c.scale());
			g.translate(-(x - pad), -(y - pad));
			f.accept(g);
		} finally {
			g.dispose();
		}
		return new Sprite(img, ix, iy);
	}

	/** the panel without anything that changes: frame, corners, logo, title, the tab bar's background */
	public static Sprite chrome(Ctx c, State s) {
		return sprite(c, -MARGIN, -MARGIN, W + 2 * MARGIN, H + 2 * MARGIN, 0, g -> {
			frame(g);
			Shape logo = rr(LOGO_X, LOGO_Y, LOGO, LOGO, 8);
			if (s.logo != null) {
				Shape old = g.getClip();
				g.clip(logo);
				g.drawImage(s.logo, (int) LOGO_X, (int) LOGO_Y, (int) LOGO, (int) LOGO, null);
				g.setClip(old);
			}
			g.setColor(new Color(255, 255, 255, 30));
			g.setStroke(new BasicStroke(0.8f));
			g.draw(logo);
			text(g, s.title, bold.deriveFont(18.9f), TITLE_X - 1, TITLE_BASE, WHITE);
			tabsBg(g);
		});
	}

	/** a tab's still part: the rows' labels and lines, the sliders' empty tracks, the info box */
	public static Sprite content(Ctx c, State s) {
		return sprite(c, 20, 108, W - 40, 252, 2, g -> {
			for (int i = 0; i < s.rows.size(); i++) {
				Row r = s.rows.get(i);
				double base = rowBase(s, i);
				Font lab = bold.deriveFont(16.8f), desc = regular.deriveFont(14.6f);
				double right = r.kind == SLIDER ? TRACK_X - 14 : ROW_RIGHT - TOGGLE_W - 16;
				text(g, fit(g, r.label, lab, right - ROW_X), lab, ROW_X - 1, base, WHITE);
				text(g, fit(g, r.desc, desc, right - ROW_X), desc, ROW_X - 0.5, base + 19, DESC);
				if (r.kind == SLIDER) {
					emptyTrack(g, base + TRACK_DY);
				}
			}
			if (s.info != null) {
				info(g, s.info);
			}
		});
	}

	public static Sprite pill(Ctx c, double x) {
		return sprite(c, x, TABS_Y + 2, TAB_SEL_W, TAB_SEL_H, 6, g -> pill(g, x));
	}

	public static Sprite hoverPill(Ctx c, double x) {
		return sprite(c, x, TABS_Y + 2, TAB_SEL_W, TAB_SEL_H, 1, g -> hoverPill(g, x));
	}

	private static Font font(int kind, float size) {
		fonts();
		return (kind == BOLD ? bold : kind == MEDIUM ? medium : regular).deriveFont(size);
	}

	private static final java.awt.font.FontRenderContext FRC = new java.awt.font.FontRenderContext(null, true, true);

	/** text at a baseline, anchored left (0), centred (1) or right (2) on x */
	public static Sprite text(Ctx c, String t, int kind, float size, Color col, double x, double base, int align) {
		Font f = font(kind, size);
		double w = f.getStringBounds(t, FRC).getWidth();
		java.awt.font.LineMetrics lm = f.getLineMetrics(t, FRC);
		double x0 = align == 0 ? x : align == 1 ? x - w / 2 : x - w;
		return sprite(c, x0, base - lm.getAscent(), w, lm.getAscent() + lm.getDescent(), 2, g -> text(g, t, f, x0, base, col));
	}

	/** a slider's value, right-aligned over its track: one or two parts ("8,192 chunks   131 km") */
	public static Sprite value(Ctx c, String va, String vb, double base) {
		Font f = font(MEDIUM, 16.4f);
		double wb = vb.isEmpty() ? 0 : f.getStringBounds(vb, FRC).getWidth() + 17, wa = f.getStringBounds(va, FRC).getWidth();
		java.awt.font.LineMetrics lm = f.getLineMetrics(va + vb, FRC);
		double right = ROW_RIGHT + 0.5, y = base - 3;
		return sprite(c, right - wa - wb, y - lm.getAscent(), wa + wb, lm.getAscent() + lm.getDescent(), 2, g -> {
			if (!vb.isEmpty()) {
				text(g, vb, f, right - (wb - 17), y, WHITE);
			}
			text(g, va, f, right - wb - wa, y, WHITE);
		});
	}

	/** a switch's track, off or on, plain or hovered (on: with its glow) */
	public static Sprite track(Ctx c, double x, double y, boolean on, boolean hot) {
		return sprite(c, x, y, TOGGLE_W, TOGGLE_H, 8, g -> track(g, x, y, on ? 1 : 0, hot));
	}

	/** a switch's knob where "off" puts it (white: tinted by the screen when off) */
	public static Sprite knob(Ctx c, double x, double y) {
		double kx = x + 2, ky = y + (TOGGLE_H - KNOB_D) / 2;
		return sprite(c, kx, ky, KNOB_D, KNOB_D, 2, g -> knob(g, kx, ky, WHITE));
	}

	public static Sprite rowBox(Ctx c, double base) {
		return sprite(c, ROW_BOX_X, base + ROW_BOX_DY, ROW_BOX_W, ROW_BOX_H, 1, g -> {
			g.setColor(new Color(255, 255, 255, 9));
			g.fill(rr(ROW_BOX_X, base + ROW_BOX_DY, ROW_BOX_W, ROW_BOX_H, 9));
		});
	}

	/** a slider's whole fill (the screen shows it up to the knob) */
	public static Sprite fill(Ctx c, double base) {
		double ty = base + TRACK_DY, th = TRACK_TH;
		return sprite(c, TRACK_X - th / 2, ty - th / 2, ROW_RIGHT - TRACK_X + th, th, 1, g -> fill(g, ty, ROW_RIGHT));
	}

	/** a slider's knob at the track's start */
	public static Sprite sliderKnob(Ctx c, double base, boolean hot) {
		double ty = base + TRACK_DY;
		return sprite(c, TRACK_X - 12, ty - 12, 24, 24, 1, g -> sliderKnob(g, TRACK_X, ty, hot));
	}

	public static Sprite done(Ctx c, boolean hot) {
		return sprite(c, DONE_X, DONE_Y, DONE_W, DONE_H, 7, g -> done(g, hot, false));
	}

	/** the keyboard focus ring around a box */
	public static Sprite ring(Ctx c, double x, double y, double w, double h, double r) {
		return sprite(c, x, y, w, h, 6, g -> {
			g.setColor(new Color(190, 170, 255, 60));
			g.setStroke(new BasicStroke(4.5f));
			g.draw(rr(x - 3, y - 3, w + 6, h + 6, r + 3));
			g.setColor(new Color(214, 200, 255, 235));
			g.setStroke(new BasicStroke(1.7f));
			g.draw(rr(x - 3, y - 3, w + 6, h + 6, r + 3));
		});
	}

	private SettingsPainter() {
	}
}
