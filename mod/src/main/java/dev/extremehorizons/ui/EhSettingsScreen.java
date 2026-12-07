package dev.extremehorizons.ui;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.platform.cursor.CursorTypes;
import dev.extremehorizons.ExtremeHorizons;
import dev.extremehorizons.core.EhConfig;
import dev.extremehorizons.ui.SettingsPainter.Ctx;
import dev.extremehorizons.ui.SettingsPainter.Sprite;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.IntFunction;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;
import org.joml.Matrix3x2fStack;

/**
 * Settings screen (F7, or Mod Menu): the "Accent Frame" mockup (R131), made smooth to use (R132).
 * <p>
 * The still parts - the panel with its frame, logo and title, each tab's labels and info box - are painted once, at
 * the screen's own resolution, by {@link SettingsPainter} on a worker thread; everything that moves is a small sprite
 * (the tab pill, switch tracks and knobs, slider fills and knobs, the button, hover boxes, focus rings, texts that
 * change). Each frame only puts these on screen, at whole screen pixels, with time-based easing: the panel fades and
 * grows in, the tab pill slides and the tabs' contents cross-fade, switches slide, slider knobs follow the mouse and
 * settle on their notch, hovers fade, the button sinks while pressed, values cross-fade. Keyboard: Tab / Shift+Tab move
 * a focus ring, arrows / Home / End change, Space / Enter toggle or press, 1-3 pick a tab. Changes apply on close.
 */
public final class EhSettingsScreen extends Screen {
	private static final String[] TABS = {"Distance", "Look", "Performance"};
	/** the tab shown (kept while the game runs; harness "screen settings <tab>") */
	public static int openTab = 0;

	private static @Nullable BufferedImage logo;
	private static boolean logoTried;
	private static int textureSerial;

	private final @Nullable Screen parent;
	private final Set<String> changed = new LinkedHashSet<>();
	@SuppressWarnings("unchecked")
	private final List<Row>[] rows = new List[TABS.length];
	private final SettingsPainter.State[] states = new SettingsPainter.State[TABS.length];
	private int tab;

	// geometry: screen pixels per GUI unit, pixels per design pixel, where design 0,0 is (pixels)
	private int gs;
	private double s, ox, oy;
	private Ctx ctx = new Ctx(0, 0, 1);
	private List<SettingsPainter.Hit> hits = List.of();

	// interaction
	private int hover = -1, pressed = -1, dragging = -1, focus = -1;
	private boolean focusVisible, closing, closed;

	// animations (time based)
	private long lastNanos;
	private final Anim open = new Anim(0), pillX = new Anim(0), masterOn = new Anim(0), masterHot = new Anim(0), doneHot = new Anim(0),
		donePress = new Anim(0), focusAlpha = new Anim(0), subtitleFade = new Anim(1);
	private final Anim[] tabSel = new Anim[TABS.length], tabHot = new Anim[TABS.length], content = new Anim[TABS.length];

	// textures: the still layers and fixed sprites (painted on the worker), texts made when they change
	private static final ExecutorService PAINTER = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "EH settings painter");
		t.setDaemon(true);
		return t;
	});
	private final AtomicReference<Map<String, Pending>> built = new AtomicReference<>();
	private volatile int generation;
	private final Map<String, Tex> tex = new HashMap<>();
	private final LinkedHashMap<String, Tex> texts = new LinkedHashMap<>(64, 0.75f, true);
	private boolean ready;
	private volatile @Nullable String failure;
	private @Nullable Tex subtitle, subtitleOld;
	private String subtitleText = "";

	public EhSettingsScreen(@Nullable Screen parent) {
		super(Component.literal("Extreme Horizons"));
		this.parent = parent;
		for (int i = 0; i < TABS.length; i++) {
			tabSel[i] = new Anim(0);
			tabHot[i] = new Anim(0);
			content[i] = new Anim(0);
		}
	}

	/** a value easing towards its target (exponential, time constant per call) */
	private static final class Anim {
		double v, t;

		Anim(double v) {
			this.v = v;
			this.t = v;
		}

		void to(double target) {
			t = target;
		}

		void set(double value) {
			v = t = value;
		}

		void step(double dt, double tau) {
			v += (t - v) * (1 - Math.exp(-dt / tau));
			if (Math.abs(t - v) < 0.002) {
				v = t;
			}
		}
	}

	/** a texture on screen: its id, its pixel size and resting position */
	private record Tex(Identifier id, DynamicTexture texture, int w, int h, int px, int py) {
	}

	private record Pending(NativeImage img, int px, int py) {
	}

	/** a row: a slider over a list of values, or a switch */
	private final class Row {
		final int kind;
		final String label, desc, key;
		int[] steps = {};
		int index, shown;
		IntFunction<String[]> text = v -> new String[] {Integer.toString(v), ""};
		BooleanSupplier get = () -> false;
		final Anim knob = new Anim(0), hot = new Anim(0), on = new Anim(0), valueFade = new Anim(1);
		@Nullable Tex value, valueOld;
		String valueKey = "";

		Row(int kind, String label, String desc, String key) {
			this.kind = kind;
			this.label = label;
			this.desc = desc;
			this.key = key;
		}

		double fraction() {
			return steps.length > 1 ? index / (double) (steps.length - 1) : 0;
		}

		void setIndex(int i, boolean ease) {
			i = Math.max(0, Math.min(steps.length - 1, i));
			if (i != index || steps[i] != shown) {
				index = i;
				shown = steps[i];
				set(key, Integer.toString(shown));
			}
			if (ease) {
				knob.to(fraction());
			}
		}
	}

	private Row slider(String label, String desc, String key, int[] steps, int current, IntFunction<String[]> text) {
		Row r = new Row(SettingsPainter.SLIDER, label, desc, key);
		r.steps = steps;
		r.text = text;
		int best = 0;
		for (int i = 1; i < steps.length; i++) {
			if (steps[0] <= 0 ? Math.abs(steps[i] - current) < Math.abs(steps[best] - current)
				: Math.abs(Math.log(steps[i]) - Math.log(current)) < Math.abs(Math.log(steps[best]) - Math.log(current))) {
				best = i;
			}
		}
		r.index = best;
		r.shown = current;
		r.knob.set(r.fraction());
		return r;
	}

	private Row toggle(String label, String desc, String key, BooleanSupplier get) {
		Row r = new Row(SettingsPainter.SWITCH, label, desc, key);
		r.get = get;
		r.on.set(get.getAsBoolean() ? 1 : 0);
		return r;
	}

	// ------------------------------------------------------------------ setup

	@Override
	protected void init() {
		EhConfig c = EhConfig.get();
		if (rows[0] == null) {
			buildRows(c);
			tab = Math.max(0, Math.min(TABS.length - 1, openTab));
			pillX.set(SettingsPainter.pillX(SettingsPainter.TAB_CX[tab]));
			for (int i = 0; i < TABS.length; i++) {
				tabSel[i].set(i == tab ? 1 : 0);
				content[i].set(i == tab ? 1 : 0);
			}
			masterOn.set(c.enabled ? 1 : 0);
		}
		// the panel 440 GUI units wide where it fits (as before), smaller on small windows; everything in screen pixels
		gs = this.minecraft.getWindow().getGuiScale();
		double sdg = Math.min(440 / SettingsPainter.W, Math.min((this.width - 8) / (SettingsPainter.W + 2 * SettingsPainter.MARGIN),
			(this.height - 4) / (SettingsPainter.H + 2 * SettingsPainter.MARGIN)));
		s = sdg * gs;
		ox = (this.width * gs - SettingsPainter.W * s) / 2;
		oy = (this.height * gs - SettingsPainter.H * s) / 2;
		ctx = new Ctx(ox, oy, s);
		hits = SettingsPainter.layout(states[tab]);
		releaseAll();
		ready = false;
		paintStill();
	}

	private void buildRows(EhConfig c) {
		for (int t = 0; t < TABS.length; t++) {
			List<Row> list = new ArrayList<>();
			String info = null;
			switch (t) {
				case 0 -> {
					list.add(slider("Distance", "How far LOD terrain reaches", "lodDistanceChunks", powers(64, EhConfig.MAX_LOD_CHUNKS), c.lodDistanceChunks,
						EhSettingsScreen::chunksText));
					int[] q = new int[(EhConfig.MAX_QUALITY - 8) / 4 + 1];
					for (int i = 0; i < q.length; i++) {
						q[i] = 8 + i * 4;
					}
					list.add(slider("Detail", "Sharper far terrain, more work", "quality", q, c.quality,
						v -> new String[] {v + (v >= 64 ? " ultra" : v >= 40 ? " high" : v >= 24 ? " medium" : " low"), ""}));
					list.add(slider("Nether distance", "LOD reach under the nether’s roof", "lodDistanceRoofChunks", powers(64, 16384),
						c.lodDistanceRoofChunks, EhSettingsScreen::chunksText));
					info = "Each notch doubles the distance, up to the whole world.\nFar rings cost little; detail is what the GPU pays for.";
				}
				case 1 -> {
					list.add(toggle("Block textures", "Real block textures on the LODs, not flat colours", "textures", () -> EhConfig.get().textures));
					list.add(toggle("Trees", "Trees and plants in the LODs", "trees", () -> EhConfig.get().trees));
					list.add(toggle("Accurate trees nearby", "The world’s own trees out to ~256 chunks", "exactTrees", () -> EhConfig.get().exactTrees));
					list.add(toggle("Distance fog", "Fog at the far edge, matched to the game’s own", "fog", () -> EhConfig.get().fog));
					list.add(toggle("Cave darkness", "Underground the fog closes in, far terrain hidden", "caveDarkness", () -> EhConfig.get().caveDarkness));
				}
				default -> {
					// R138: one "Compute" slider instead of thread counts (CpuBudget.permitsFor)
					int[] pct = new int[11];
					for (int i = 0; i < pct.length; i++) {
						pct[i] = i * 10;
					}
					list.add(slider("Compute", "Lower runs smoother, LODs load slower", "compute", pct, c.compute,
						v -> new String[] {v + "%", v == 0 ? "lowest" : v == 100 ? "max" : ""}));
					list.add(toggle("Zoom detail", "Zooming in sharpens what you look at", "zoomDetail", () -> EhConfig.get().zoomDetail));
					list.add(toggle("Mountain detail", "Extra detail where far terrain looks blocky", "adaptiveDetail",
						() -> EhConfig.get().adaptiveDetail));
					list.add(toggle("Shaderpack support", "LODs drawn through the pack’s own lighting", "shaderIntegration",
						() -> EhConfig.get().shaderIntegration));
					info = "LODs are built in the background.\nIf the game stutters while they build, lower the compute.";
				}
			}
			rows[t] = list;
			SettingsPainter.State st = new SettingsPainter.State();
			st.tab = t;
			st.tabs = TABS;
			st.info = info;
			st.logo = logo();
			for (Row r : list) {
				SettingsPainter.Row p = new SettingsPainter.Row();
				p.kind = r.kind;
				p.label = r.label;
				p.desc = r.desc;
				st.rows.add(p);
			}
			states[t] = st;
		}
	}

	private static int[] powers(int lo, int hi) {
		int n = Integer.numberOfTrailingZeros(Integer.highestOneBit(hi)) - Integer.numberOfTrailingZeros(lo) + 1;
		int[] out = new int[n];
		for (int i = 0; i < n; i++) {
			out[i] = lo << i;
		}
		return out;
	}

	private static String[] chunksText(int chunks) {
		long blocks = (long) chunks * 16;
		String far = blocks >= 10_000 ? String.format(Locale.ROOT, "%,d km", Math.round(blocks / 1000.0))
			: String.format(Locale.ROOT, "%.1f km", blocks / 1000.0);
		return new String[] {String.format(Locale.ROOT, "%,d chunks", chunks), far};
	}

	private void set(String key, String value) {
		if (EhConfig.get().set(key, value)) {
			changed.add(key);
		}
	}

	private static @Nullable BufferedImage logo() {
		if (!logoTried) {
			logoTried = true;
			try (var in = EhSettingsScreen.class.getResourceAsStream("/assets/extremehorizons/icon.png")) {
				logo = in != null ? javax.imageio.ImageIO.read(in) : null;
			} catch (Exception e) {
				logo = null;
			}
		}
		return logo;
	}

	// ------------------------------------------------------------------ textures

	/** the still layers and every fixed sprite, painted on the worker (~60 ms) */
	private void paintStill() {
		int gen = ++generation;
		Ctx c = ctx;
		SettingsPainter.State[] st = states.clone();
		double[] firstBase = new double[TABS.length];
		PAINTER.execute(() -> {
			Map<String, Pending> out = new LinkedHashMap<>();
			try {
				put(out, "chrome", SettingsPainter.chrome(c, st[0]));
				for (int t = 0; t < st.length; t++) {
					put(out, "content" + t, SettingsPainter.content(c, st[t]));
				}
				double px0 = SettingsPainter.pillX(SettingsPainter.TAB_CX[0]);
				put(out, "pill", SettingsPainter.pill(c, px0));
				put(out, "hoverPill", SettingsPainter.hoverPill(c, px0));
				for (int i = 0; i < TABS.length; i++) {
					double cx = SettingsPainter.TAB_CX[i], base = SettingsPainter.TABS_Y + 26;
					put(out, "tab" + i, SettingsPainter.text(c, TABS[i], SettingsPainter.MEDIUM, 16.2f, SettingsPainter.C_TAB, cx, base, 1));
					put(out, "tabSel" + i, SettingsPainter.text(c, TABS[i], SettingsPainter.BOLD, 16.7f, SettingsPainter.C_WHITE, cx, base, 1));
				}
				put(out, "lods", SettingsPainter.text(c, "LODs", SettingsPainter.MEDIUM, 16.8f, SettingsPainter.C_WHITE, SettingsPainter.MASTER_X - 18,
					SettingsPainter.MASTER_Y + 18, 2));
				double mx = SettingsPainter.MASTER_X, my = SettingsPainter.MASTER_Y;
				put(out, "trackOff", SettingsPainter.track(c, mx, my, false, false));
				put(out, "trackOffHot", SettingsPainter.track(c, mx, my, false, true));
				put(out, "trackOn", SettingsPainter.track(c, mx, my, true, false));
				put(out, "trackOnHot", SettingsPainter.track(c, mx, my, true, true));
				put(out, "knob", SettingsPainter.knob(c, mx, my));
				double b0 = SettingsPainter.ROWS_TOP;
				put(out, "rowBox", SettingsPainter.rowBox(c, b0));
				put(out, "fill", SettingsPainter.fill(c, b0));
				put(out, "sKnob", SettingsPainter.sliderKnob(c, b0, false));
				put(out, "sKnobHot", SettingsPainter.sliderKnob(c, b0, true));
				put(out, "done", SettingsPainter.done(c, false));
				put(out, "doneHot", SettingsPainter.done(c, true));
				put(out, "ringTab", SettingsPainter.ring(c, px0, SettingsPainter.TABS_Y + 2, SettingsPainter.TAB_SEL_W, SettingsPainter.TAB_SEL_H, 8));
				put(out, "ringMaster", SettingsPainter.ring(c, mx, my, SettingsPainter.TOGGLE_W, SettingsPainter.TOGGLE_H, SettingsPainter.TOGGLE_H / 2));
				put(out, "ringRow", SettingsPainter.ring(c, SettingsPainter.ROW_BOX_X, b0 + SettingsPainter.ROW_BOX_DY, SettingsPainter.ROW_BOX_W,
					SettingsPainter.ROW_BOX_H, 9));
				put(out, "ringDone", SettingsPainter.ring(c, SettingsPainter.DONE_X, SettingsPainter.DONE_Y, SettingsPainter.DONE_W, SettingsPainter.DONE_H, 8));
				if (gen == generation) {
					Map<String, Pending> old = built.getAndSet(out);
					closePending(old);
				} else {
					closePending(out);
				}
			} catch (Throwable t) {
				closePending(out);
				failure = t.toString();
				ExtremeHorizons.LOG.warn("settings panel could not be painted", t);
			}
		});
	}

	private static void put(Map<String, Pending> out, String name, Sprite s) {
		out.put(name, new Pending(toNative(s.img()), s.px(), s.py()));
	}

	private static void closePending(@Nullable Map<String, Pending> m) {
		if (m != null) {
			for (Pending p : m.values()) {
				p.img().close();
			}
		}
	}

	private static NativeImage toNative(BufferedImage b) {
		int w = b.getWidth(), h = b.getHeight();
		int[] px = ((DataBufferInt) b.getRaster().getDataBuffer()).getData();
		NativeImage img = new NativeImage(w, h, false);
		for (int y = 0, i = 0; y < h; y++) {
			for (int x = 0; x < w; x++, i++) {
				int p = px[i];
				img.setPixelABGR(x, y, p & 0xFF00FF00 | (p & 0xFF) << 16 | (p >> 16) & 0xFF); // ARGB -> ABGR
			}
		}
		return img;
	}

	private Tex upload(NativeImage img, int px, int py) {
		Identifier id = Identifier.fromNamespaceAndPath("extremehorizons", "dynamic/settings/" + (textureSerial++));
		DynamicTexture t = new DynamicTexture(() -> "Extreme Horizons settings", img);
		this.minecraft.getTextureManager().register(id, t);
		return new Tex(id, t, img.getWidth(), img.getHeight(), px, py);
	}

	private void release(@Nullable Tex t) {
		if (t != null) {
			this.minecraft.getTextureManager().release(t.id());
		}
	}

	private void releaseAll() {
		for (Tex t : tex.values()) {
			release(t);
		}
		tex.clear();
		for (Tex t : texts.values()) {
			release(t);
		}
		texts.clear();
		subtitle = subtitleOld = null;
		subtitleText = "";
		for (List<Row> list : rows) {
			if (list != null) {
				for (Row r : list) {
					r.value = r.valueOld = null;
					r.valueKey = "";
				}
			}
		}
	}

	/** a text sprite, made on the render thread when first needed (small: well under a millisecond) */
	private Tex text(String key, java.util.function.Supplier<Sprite> make) {
		Tex t = texts.get(key);
		if (t == null) {
			Sprite sp = make.get();
			t = upload(toNative(sp.img()), sp.px(), sp.py());
			texts.put(key, t);
			if (texts.size() > 48) {
				// the least recently made text nothing shows any more
				for (var it = texts.entrySet().iterator(); it.hasNext(); ) {
					Tex e = it.next().getValue();
					if (e != t && !inUse(e)) {
						it.remove();
						release(e);
						break;
					}
				}
			}
		}
		return t;
	}

	private boolean inUse(Tex e) {
		if (e == subtitle || e == subtitleOld) {
			return true;
		}
		for (List<Row> list : rows) {
			if (list != null) {
				for (Row r : list) {
					if (e == r.value || e == r.valueOld) {
						return true;
					}
				}
			}
		}
		return false;
	}

	// ------------------------------------------------------------------ frame

	@Override
	public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float a) {
		super.extractRenderState(g, mouseX, mouseY, a);
		Map<String, Pending> b = built.getAndSet(null);
		if (b != null) {
			for (Tex t : tex.values()) {
				release(t);
			}
			tex.clear();
			for (var e : b.entrySet()) {
				tex.put(e.getKey(), upload(e.getValue().img(), e.getValue().px(), e.getValue().py()));
			}
			ready = true;
		}
		if (!ready) {
			if (failure != null) {
				String msg = "Extreme Horizons settings could not be drawn: " + failure;
				g.text(this.font, msg, (this.width - this.font.width(msg)) / 2, this.height / 2, 0xFFFF8080, true);
			}
			lastNanos = System.nanoTime();
			return;
		}
		long now = System.nanoTime();
		double dt = lastNanos == 0 ? 0 : Math.min(0.05, (now - lastNanos) / 1e9);
		lastNanos = now;
		if (!closing) {
			int h = hitAt(mouseX, mouseY);
			hover = h;
		}
		animate(dt);
		if (closing && open.v < 0.02) {
			finishClose();
			return;
		}
		cursor(g);
		draw(g);
	}

	private void animate(double dt) {
		open.to(closing ? 0 : 1);
		open.step(dt, closing ? 0.035 : 0.055);
		pillX.to(SettingsPainter.pillX(SettingsPainter.TAB_CX[tab]));
		pillX.step(dt, 0.055);
		for (int i = 0; i < TABS.length; i++) {
			tabSel[i].to(i == tab ? 1 : 0);
			tabSel[i].step(dt, 0.06);
			tabHot[i].to(hover == SettingsPainter.HIT_TAB + i && i != tab ? 1 : 0);
			tabHot[i].step(dt, 0.05);
			content[i].to(i == tab ? 1 : 0);
			content[i].step(dt, i == tab ? 0.06 : 0.025);
		}
		masterOn.to(EhConfig.get().enabled ? 1 : 0);
		masterOn.step(dt, 0.045);
		masterHot.to(hover == SettingsPainter.HIT_MASTER ? 1 : 0);
		masterHot.step(dt, 0.05);
		doneHot.to(hover == SettingsPainter.HIT_DONE ? 1 : 0);
		doneHot.step(dt, 0.05);
		donePress.to(pressed == SettingsPainter.HIT_DONE && hover == SettingsPainter.HIT_DONE ? 1 : 0);
		donePress.step(dt, 0.03);
		focusAlpha.to(focusVisible && focus >= 0 ? 1 : 0);
		focusAlpha.step(dt, 0.05);
		subtitleFade.v = Math.min(1, subtitleFade.v + dt / 0.16);
		for (int t = 0; t < TABS.length; t++) {
			List<Row> list = rows[t];
			for (int i = 0; i < list.size(); i++) {
				Row r = list.get(i);
				boolean hot = t == tab && (hover == SettingsPainter.HIT_ROW + i && r.kind == SettingsPainter.SWITCH || hover == SettingsPainter.HIT_TRACK + i
					|| dragging == i);
				r.hot.to(hot ? 1 : 0);
				r.hot.step(dt, 0.05);
				if (r.kind == SettingsPainter.SWITCH) {
					r.on.to(r.get.getAsBoolean() ? 1 : 0);
					r.on.step(dt, 0.045);
				} else if (!(t == tab && dragging == i)) {
					r.knob.to(r.fraction());
					r.knob.step(dt, 0.045);
				}
				r.valueFade.v = Math.min(1, r.valueFade.v + dt / 0.16);
			}
		}
	}

	private void cursor(GuiGraphicsExtractor g) {
		if (dragging >= 0) {
			g.requestCursor(CursorTypes.RESIZE_EW);
			return;
		}
		int k = hover / 100 * 100, i = hover % 100;
		boolean clickable = hover >= 0 && (k != SettingsPainter.HIT_ROW || i < rows[tab].size() && rows[tab].get(i).kind == SettingsPainter.SWITCH)
			&& !(k == SettingsPainter.HIT_TAB && i == tab);
		if (clickable) {
			g.requestCursor(CursorTypes.POINTING_HAND);
		}
	}

	/** a swap's outgoing half: gone by 45% */
	private static float out(float t) {
		return Math.max(0, 1 - t / 0.45f);
	}

	/** a swap's incoming half: from 35% */
	private static float in(float t) {
		return ease(Math.max(0, (t - 0.35f) / 0.65f));
	}

	private static float ease(double t) {
		t = Math.max(0, Math.min(1, t));
		return (float) (1 - Math.pow(1 - t, 3));
	}

	private void draw(GuiGraphicsExtractor g) {
		Matrix3x2fStack pose = g.pose();
		pose.pushMatrix();
		pose.scale(1f / gs, 1f / gs);
		// the panel grows from 96% and fades in (and back out when closing)
		float A = ease(open.v);
		float k = 0.96f + 0.04f * A;
		float cx = (float) (ox + SettingsPainter.W * s / 2), cy = (float) (oy + SettingsPainter.H * s / 2);
		pose.translate(cx, cy);
		pose.scale(k, k);
		pose.translate(-cx, -cy);

		blit(g, tex.get("chrome"), 0, 0, A, 0xFFFFFF);
		// tabs: hover pills, the sliding pill, the names cross-fading between plain and bold
		double px0 = SettingsPainter.pillX(SettingsPainter.TAB_CX[0]);
		for (int i = 0; i < TABS.length; i++) {
			double dx = (SettingsPainter.pillX(SettingsPainter.TAB_CX[i]) - px0) * s;
			blit(g, tex.get("hoverPill"), dx, 0, A * (float) tabHot[i].v, 0xFFFFFF);
		}
		blit(g, tex.get("pill"), (pillX.v - px0) * s, 0, A, 0xFFFFFF);
		for (int i = 0; i < TABS.length; i++) {
			float sel = (float) tabSel[i].v;
			blit(g, tex.get("tab" + i), 0, 0, A * (1 - sel) * (0.92f + 0.08f * (float) tabHot[i].v), 0xFFFFFF);
			blit(g, tex.get("tabSel" + i), 0, 0, A * sel, 0xFFFFFF);
		}
		// header: what is set (cross-fades when it changes), the master switch
		EhConfig c = EhConfig.get();
		String[] d = chunksText(c.lodDistanceChunks);
		String sub = c.enabled ? d[0] + " · " + d[1] + " · detail " + c.quality : "LODs off";
		if (!sub.equals(subtitleText)) {
			subtitleOld = subtitle;
			subtitleText = sub;
			subtitle = text("sub:" + sub, () -> SettingsPainter.text(ctx, sub, SettingsPainter.REGULAR, 15.1f, SettingsPainter.C_SUB,
				SettingsPainter.TITLE_X - 0.5, SettingsPainter.SUB_BASE, 0));
			subtitleFade.set(subtitleOld == null ? 1 : 0);
			subtitleFade.to(1);
		}
		float sf = (float) subtitleFade.v;
		blit(g, subtitleOld, 0, -3 * s * sf, A * out(sf), 0xFFFFFF);
		blit(g, subtitle, 0, 3 * s * (1 - in(sf)), A * in(sf), 0xFFFFFF);
		float mOn = (float) masterOn.v;
		blit(g, tex.get("lods"), 0, 0, A * (0.6f + 0.4f * mOn), 0xFFFFFF);
		toggle(g, 0, 0, mOn, (float) masterHot.v, A);
		// the tabs' contents: the one shown fading in from a little lower, the one left fading out
		float leaving = 0;
		for (int t = 0; t < TABS.length; t++) {
			if (t != tab) {
				leaving = Math.max(leaving, (float) content[t].v);
			}
		}
		for (int t = 0; t < TABS.length; t++) {
			float ca = (float) content[t].v;
			if (ca < 0.004f) {
				continue;
			}
			// the new tab's rows wait until the old ones are mostly gone (no two sets of text over each other)
			float al = A * (t == tab ? ca * Math.max(0, 1 - leaving * 1.6f) : ca * ca);
			double dy = (1 - ca) * (t == tab ? 7 : -4) * s;
			blit(g, tex.get("content" + t), 0, dy, al, 0xFFFFFF);
			drawRows(g, t, dy, al);
		}
		// Done: lighter when hovered, sinks a little while held
		float press = (float) donePress.v;
		float dcx = (float) (ox + (SettingsPainter.DONE_X + SettingsPainter.DONE_W / 2) * s), dcy = (float) (oy + (SettingsPainter.DONE_Y + SettingsPainter.DONE_H / 2) * s);
		pose.pushMatrix();
		pose.translate(dcx, dcy);
		pose.scale(1 - 0.035f * press, 1 - 0.035f * press);
		pose.translate(-dcx, -dcy);
		float dh = (float) doneHot.v;
		blit(g, tex.get("done"), 0, 0, A * (1 - dh), press > 0.01f ? 0xE6E6E6 : 0xFFFFFF);
		blit(g, tex.get("doneHot"), 0, 0, A * dh, press > 0.01f ? 0xE6E6E6 : 0xFFFFFF);
		pose.popMatrix();
		drawFocus(g, A);
		pose.popMatrix();
	}

	/** a switch at an offset (pixels) from the master switch: track cross-faded off / on and plain / hovered, the knob sliding */
	private void toggle(GuiGraphicsExtractor g, double dx, double dy, float on, float hot, float alpha) {
		blit(g, tex.get("trackOff"), dx, dy, alpha * (1 - on) * (1 - hot), 0xFFFFFF);
		blit(g, tex.get("trackOffHot"), dx, dy, alpha * (1 - on) * hot, 0xFFFFFF);
		blit(g, tex.get("trackOn"), dx, dy, alpha * on * (1 - hot), 0xFFFFFF);
		blit(g, tex.get("trackOnHot"), dx, dy, alpha * on * hot, 0xFFFFFF);
		int tint = mixRgb(0xCED2DE, 0xFFFFFF, on);
		blit(g, tex.get("knob"), dx + SettingsPainter.TOGGLE_TRAVEL * on * s, dy, alpha, tint);
	}

	private void drawRows(GuiGraphicsExtractor g, int t, double dy, float alpha) {
		List<Row> list = rows[t];
		SettingsPainter.State st = states[t];
		for (int i = 0; i < list.size(); i++) {
			Row r = list.get(i);
			double base = SettingsPainter.rowBase(st, i), ry = (base - SettingsPainter.ROWS_TOP) * s + dy;
			float hot = (float) r.hot.v;
			if (r.kind == SettingsPainter.SWITCH) {
				blit(g, tex.get("rowBox"), 0, ry, alpha * hot, 0xFFFFFF);
				double tx = (SettingsPainter.ROW_TOGGLE_X - SettingsPainter.MASTER_X) * s;
				double ty = (base + SettingsPainter.ROW_TOGGLE_DY - SettingsPainter.MASTER_Y) * s + dy;
				toggle(g, tx, ty, (float) r.on.v, hot, alpha);
				continue;
			}
			// the fill up to the knob, the knob, the value over the track
			double kx = r.knob.v * (SettingsPainter.ROW_RIGHT - SettingsPainter.TRACK_X) * s;
			Tex fill = tex.get("fill");
			if (fill != null) {
				double knobPx = ox + SettingsPainter.TRACK_X * s + kx;
				int crop = (int) Math.round(knobPx - fill.px());
				blitCropped(g, fill, 0, ry, Math.max(0, Math.min(fill.w(), crop)), alpha);
			}
			blit(g, tex.get("sKnob"), kx, ry, alpha * (1 - hot), 0xFFFFFF);
			blit(g, tex.get("sKnobHot"), kx, ry, alpha * hot, 0xFFFFFF);
			String[] v = r.text.apply(r.shown);
			String key = v[0] + "|" + v[1];
			if (!key.equals(r.valueKey)) {
				r.valueOld = r.value;
				r.valueKey = key;
				r.value = text("val:" + key, () -> SettingsPainter.value(ctx, v[0], v[1], SettingsPainter.ROWS_TOP));
				r.valueFade.set(r.valueOld == null ? 1 : 0);
				r.valueFade.to(1);
			}
			float vf = (float) r.valueFade.v;
			blit(g, r.valueOld, 0, ry - 3 * s * vf, alpha * out(vf), 0xFFFFFF);
			blit(g, r.value, 0, ry + 3 * s * (1 - in(vf)), alpha * in(vf), 0xFFFFFF);
		}
	}

	private void drawFocus(GuiGraphicsExtractor g, float alpha) {
		float f = (float) focusAlpha.v * alpha;
		if (f < 0.004f || focus < 0) {
			return;
		}
		int k = focus / 100 * 100, i = focus % 100;
		switch (k) {
			case SettingsPainter.HIT_TAB -> blit(g, tex.get("ringTab"), (pillX.v - SettingsPainter.pillX(SettingsPainter.TAB_CX[0])) * s, 0, f, 0xFFFFFF);
			case SettingsPainter.HIT_MASTER -> blit(g, tex.get("ringMaster"), 0, 0, f, 0xFFFFFF);
			case SettingsPainter.HIT_ROW -> {
				if (i < rows[tab].size()) {
					blit(g, tex.get("ringRow"), 0, (SettingsPainter.rowBase(states[tab], i) - SettingsPainter.ROWS_TOP) * s, f, 0xFFFFFF);
				}
			}
			case SettingsPainter.HIT_DONE -> blit(g, tex.get("ringDone"), 0, 0, f, 0xFFFFFF);
			default -> {
			}
		}
	}

	private static int mixRgb(int a, int b, float t) {
		int r = Math.round((a >> 16 & 255) + ((b >> 16 & 255) - (a >> 16 & 255)) * t);
		int gr = Math.round((a >> 8 & 255) + ((b >> 8 & 255) - (a >> 8 & 255)) * t);
		int bl = Math.round((a & 255) + ((b & 255) - (a & 255)) * t);
		return r << 16 | gr << 8 | bl;
	}

	/** a texture at its resting pixel plus an offset (rounded to whole pixels: no resampling) */
	private void blit(GuiGraphicsExtractor g, @Nullable Tex t, double dx, double dy, float alpha, int rgb) {
		if (t == null || alpha < 0.004f) {
			return;
		}
		int col = Math.round(Math.min(1, alpha) * 255) << 24 | rgb & 0xFFFFFF;
		g.blit(RenderPipelines.GUI_TEXTURED, t.id(), t.px() + (int) Math.round(dx), t.py() + (int) Math.round(dy), 0f, 0f, t.w(), t.h(), t.w(), t.h(),
			t.w(), t.h(), col);
	}

	private void blitCropped(GuiGraphicsExtractor g, Tex t, double dx, double dy, int w, float alpha) {
		if (w <= 0 || alpha < 0.004f) {
			return;
		}
		int col = Math.round(Math.min(1, alpha) * 255) << 24 | 0xFFFFFF;
		g.blit(RenderPipelines.GUI_TEXTURED, t.id(), t.px() + (int) Math.round(dx), t.py() + (int) Math.round(dy), 0f, 0f, w, t.h(), w, t.h(),
			t.w(), t.h(), col);
	}

	// ------------------------------------------------------------------ input

	private double dx(double guiX) {
		return (guiX * gs - ox) / s;
	}

	private double dy(double guiY) {
		return (guiY * gs - oy) / s;
	}

	private int hitAt(double guiX, double guiY) {
		double x = dx(guiX), y = dy(guiY);
		for (SettingsPainter.Hit h : hits) {
			if (h.contains(x, y)) {
				return h.id();
			}
		}
		return -1;
	}

	/** the knob under the mouse (not snapped), the value the nearest notch */
	private void dragTo(Row r, double guiX) {
		double f = Math.max(0, Math.min(1, (dx(guiX) - SettingsPainter.TRACK_X) / (SettingsPainter.ROW_RIGHT - SettingsPainter.TRACK_X)));
		r.knob.set(f);
		r.setIndex((int) Math.round(f * (r.steps.length - 1)), false);
	}

	private void click() {
		net.minecraft.client.gui.components.AbstractWidget.playButtonClickSound(this.minecraft.getSoundManager());
	}

	private void selectTab(int t) {
		t = Math.max(0, Math.min(TABS.length - 1, t));
		if (t != tab) {
			tab = t;
			openTab = t;
			hits = SettingsPainter.layout(states[tab]);
			dragging = -1;
			if (focus / 100 * 100 == SettingsPainter.HIT_ROW) {
				focus = SettingsPainter.HIT_TAB + tab;
			}
			click();
		}
	}

	private void toggleKey(String key, boolean now) {
		set(key, Boolean.toString(!now));
		click();
	}

	@Override
	public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
		if (closing || !ready) {
			return true;
		}
		if (event.button() != 0) {
			return super.mouseClicked(event, doubleClick);
		}
		focusVisible = false;
		int h = hitAt(event.x(), event.y());
		if (h < 0) {
			return super.mouseClicked(event, doubleClick);
		}
		int k = h / 100 * 100, i = h % 100;
		switch (k) {
			case SettingsPainter.HIT_TAB -> selectTab(i);
			case SettingsPainter.HIT_MASTER -> toggleKey("enabled", EhConfig.get().enabled);
			case SettingsPainter.HIT_TRACK -> {
				dragging = i;
				dragTo(rows[tab].get(i), event.x());
			}
			case SettingsPainter.HIT_ROW -> {
				Row r = rows[tab].get(i);
				if (r.kind == SettingsPainter.SWITCH) {
					toggleKey(r.key, r.get.getAsBoolean());
				}
			}
			case SettingsPainter.HIT_DONE -> pressed = h;
			default -> {
			}
		}
		return true;
	}

	@Override
	public boolean mouseDragged(MouseButtonEvent event, double dragX, double dragY) {
		if (dragging >= 0 && dragging < rows[tab].size()) {
			dragTo(rows[tab].get(dragging), event.x());
			return true;
		}
		return super.mouseDragged(event, dragX, dragY);
	}

	@Override
	public boolean mouseReleased(MouseButtonEvent event) {
		boolean done = pressed == SettingsPainter.HIT_DONE && hitAt(event.x(), event.y()) == SettingsPainter.HIT_DONE;
		pressed = -1;
		dragging = -1; // the knob eases onto its notch
		if (done) {
			click();
			onClose();
			return true;
		}
		return super.mouseReleased(event);
	}

	@Override
	public boolean mouseScrolled(double x, double y, double scrollX, double scrollY) {
		int h = hitAt(x, y), k = h / 100 * 100, i = h % 100;
		if (h >= 0 && (k == SettingsPainter.HIT_TRACK || k == SettingsPainter.HIT_ROW) && i < rows[tab].size()
			&& rows[tab].get(i).kind == SettingsPainter.SLIDER && scrollY != 0) {
			Row r = rows[tab].get(i);
			r.setIndex(r.index + (scrollY > 0 ? 1 : -1), true);
			return true;
		}
		if (h >= 0 && k == SettingsPainter.HIT_TAB && scrollY != 0) {
			selectTab(tab + (scrollY > 0 ? -1 : 1));
			return true;
		}
		return super.mouseScrolled(x, y, scrollX, scrollY);
	}

	/** keyboard focus order: the tab bar, the master switch, the rows, Done */
	private List<Integer> focusOrder() {
		List<Integer> out = new ArrayList<>();
		out.add(SettingsPainter.HIT_TAB + tab);
		out.add(SettingsPainter.HIT_MASTER);
		for (int i = 0; i < rows[tab].size(); i++) {
			out.add(SettingsPainter.HIT_ROW + i);
		}
		out.add(SettingsPainter.HIT_DONE);
		return out;
	}

	@Override
	public boolean keyPressed(KeyEvent event) {
		if (closing || !ready) {
			return super.keyPressed(event);
		}
		int key = event.key();
		if (key == 258) { // Tab
			List<Integer> order = focusOrder();
			int at = order.indexOf(focus / 100 * 100 == SettingsPainter.HIT_TAB ? SettingsPainter.HIT_TAB + tab : focus);
			at = at < 0 ? (event.hasShiftDown() ? order.size() - 1 : 0) : Math.floorMod(at + (event.hasShiftDown() ? -1 : 1), order.size());
			focus = order.get(at);
			focusVisible = true;
			return true;
		}
		if (key >= 49 && key < 49 + TABS.length) { // 1..3
			selectTab(key - 49);
			return true;
		}
		// the control to act on: the focused one, else the one under the mouse
		int target = focusVisible && focus >= 0 ? focus : hover;
		int k = target / 100 * 100, i = target % 100;
		if (target >= 0 && (k == SettingsPainter.HIT_ROW || k == SettingsPainter.HIT_TRACK) && i < rows[tab].size()) {
			Row r = rows[tab].get(i);
			if (r.kind == SettingsPainter.SLIDER) {
				if (event.isLeft() || event.isRight()) {
					r.setIndex(r.index + (event.isLeft() ? -1 : 1), true);
					return true;
				}
				if (key == 268 || key == 269) { // Home, End
					r.setIndex(key == 268 ? 0 : r.steps.length - 1, true);
					return true;
				}
			} else if (event.isSelection() || event.isConfirmation() || event.isLeft() || event.isRight()) {
				boolean on = r.get.getAsBoolean();
				if (event.isLeft() && !on || event.isRight() && on) {
					return true;
				}
				toggleKey(r.key, on);
				return true;
			}
		}
		if (k == SettingsPainter.HIT_TAB && (event.isLeft() || event.isRight())) {
			selectTab(tab + (event.isLeft() ? -1 : 1));
			focus = SettingsPainter.HIT_TAB + tab;
			return true;
		}
		if (k == SettingsPainter.HIT_MASTER && (event.isSelection() || event.isConfirmation() || event.isLeft() || event.isRight())) {
			boolean on = EhConfig.get().enabled;
			if (!(event.isLeft() && !on || event.isRight() && on)) {
				toggleKey("enabled", on);
			}
			return true;
		}
		if (k == SettingsPainter.HIT_DONE && focusVisible && (event.isSelection() || event.isConfirmation())) {
			click();
			onClose();
			return true;
		}
		return super.keyPressed(event);
	}

	// ------------------------------------------------------------------ closing

	/** fades out first (the settings apply once it is gone) */
	@Override
	public void onClose() {
		if (!ready) {
			finishClose();
			return;
		}
		closing = true;
		pressed = -1;
		dragging = -1;
	}

	private void finishClose() {
		if (closed) {
			return;
		}
		closed = true;
		applyChanges();
		this.minecraft.setScreen(parent);
	}

	private void applyChanges() {
		EhConfig.get().save();
		for (String key : changed) {
			EhCommands.applySideEffects(key);
		}
		changed.clear();
	}

	@Override
	public void removed() {
		super.removed();
		if (!closed) {
			// left some other way (the game changed screens): the settings still apply
			closed = true;
			applyChanges();
		}
		generation++;
		closePending(built.getAndSet(null));
		releaseAll();
	}
}
