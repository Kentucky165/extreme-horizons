package dev.extremehorizons.ui;

import dev.extremehorizons.core.HookCheck;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * R150: the mod could not run with the installed game / Sodium / Iris (HookCheck): instead of a crash at startup the game
 * opens on this screen - what is installed, what this version works with, what to do - and no world can be played (the
 * mod's hooks are off: it would show nothing, and part of it could still fail in a world). Copy details for a bug report,
 * or quit.
 */
public final class StartupProblemScreen extends Screen {
	/** R151: the world generation mods this version supports officially */
	static final String[] SUPPORTED_WORLDGEN = {"Big Globe", "Tectonic"};

	/** what this build was made and tested with (update with every release) */
	static final String[] WORKS_WITH = {
		"Minecraft 26.1 with Sodium 0.8.9 and Iris 1.10.9",
		"Minecraft 26.1.2 with Sodium 0.9.2 and Iris 1.11.4",
	};

	private static boolean installed;

	/** client init, first thing: from then on, whenever a problem is known, this screen and no world */
	public static void install() {
		if (installed) {
			return;
		}
		installed = true;
		ClientTickEvents.END_CLIENT_TICK.register(mc -> {
			if (!HookCheck.blocked()) {
				return;
			}
			if (mc.level != null) {
				// (a world joined anyway: quick play, a server link)
				mc.disconnectFromWorld(Component.literal("Extreme Horizons can't run with these mods"));
				return;
			}
			if (!(mc.screen instanceof StartupProblemScreen) && mc.getOverlay() == null) {
				mc.setScreen(new StartupProblemScreen());
			}
		});
	}

	public StartupProblemScreen() {
		super(Component.literal(notYet() != null ? notYet() + " isn't supported yet" : "Extreme Horizons can't run with these mods"));
	}

	/** the first world generation mod installed that is not supported yet (its name), else null */
	static String notYet() {
		synchronized (HookCheck.unsupported) {
			if (HookCheck.unsupported.isEmpty()) {
				return null;
			}
			String u = HookCheck.unsupported.get(0);
			return u.contains(" ") ? u.substring(0, u.indexOf(' ')) : u;
		}
	}

	static String version(String id) {
		return FabricLoader.getInstance().getModContainer(id).map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse(null);
	}

	static String installed() {
		String mc = version("minecraft"), sodium = version("sodium"), iris = version("iris"), eh = version("extremehorizons");
		return "Minecraft " + mc + ", Sodium " + (sodium != null ? sodium : "not installed") + ", Iris " + (iris != null ? iris : "not installed")
			+ ", Extreme Horizons " + eh;
	}

	static String details() {
		StringBuilder sb = new StringBuilder("Extreme Horizons turned itself off at startup.\nInstalled: ").append(installed()).append('\n');
		synchronized (HookCheck.unsupported) {
			for (String u : HookCheck.unsupported) {
				sb.append("Not supported yet: ").append(u).append('\n');
			}
		}
		sb.append("What did not fit:\n");
		synchronized (HookCheck.problems) {
			for (String p : HookCheck.problems) {
				sb.append(" - ").append(p).append('\n');
			}
		}
		return sb.toString();
	}

	@Override
	protected void init() {
		int bw = 150, gap = 8, y = this.height - 32;
		addRenderableWidget(Button.builder(Component.literal("Copy details"), b -> {
			Minecraft.getInstance().keyboardHandler.setClipboard(details());
			b.setMessage(Component.literal("Copied"));
		}).bounds(this.width / 2 - bw - gap / 2, y, bw, 20).build());
		addRenderableWidget(Button.builder(Component.literal("Quit game"), b -> Minecraft.getInstance().stop())
			.bounds(this.width / 2 + gap / 2, y, bw, 20).build());
	}

	@Override
	public boolean shouldCloseOnEsc() {
		return false;
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float a) {
		super.extractRenderState(g, mouseX, mouseY, a);
		int w = Math.min(440, this.width - 40), x = (this.width - w) / 2;
		int y = Math.max(12, this.height / 2 - 120);
		g.centeredText(this.font, this.title, this.width / 2, y, 0xFFFFD75E);
		y += 18;
		List<String> lines = new ArrayList<>();
		String nm = notYet();
		if (nm != null) {
			lines.add("Extreme Horizons doesn't support " + nm + " yet - support is almost finished and comes in a future update.");
			lines.add("It turned itself off so the game could still start - worlds can't be opened while " + nm + " is installed.");
			lines.add("");
			lines.add("Officially supported world generation mods:");
			for (String s : SUPPORTED_WORLDGEN) {
				lines.add("   " + s);
			}
			lines.add("   (and normal Minecraft worlds)");
			lines.add("");
			lines.add("To play now, do one of these:");
			lines.add("   1. Remove " + nm + " from your mods");
			lines.add("   2. Remove Extreme Horizons until " + nm + " support is out");
			lines.add("");
			lines.add("You have: " + installed() + ", " + String.join(", ", HookCheck.unsupported));
			drawLines(g, lines, x, y, w);
			return;
		}
		lines.add("It turned itself off so the game could still start - nothing of the mod runs, and worlds can't be opened until this is fixed.");
		lines.add("");
		lines.add("You have: " + installed());
		lines.add("It works with:");
		for (String s : WORKS_WITH) {
			lines.add("   " + s);
		}
		lines.add("");
		lines.add("To fix it, do one of these:");
		lines.add("   1. Install the Sodium and Iris versions above for your Minecraft version");
		lines.add("   2. Update Extreme Horizons - a newer version may support what you have");
		lines.add("   3. Remove Extreme Horizons to play without it");
		lines.add("");
		String first;
		synchronized (HookCheck.problems) {
			first = HookCheck.problems.isEmpty() ? "?" : HookCheck.problems.get(0);
			if (HookCheck.problems.size() > 1) {
				first += "  (+" + (HookCheck.problems.size() - 1) + " more - Copy details)";
			}
		}
		lines.add("What didn't fit: " + first);
		drawLines(g, lines, x, y, w);
	}

	private void drawLines(GuiGraphicsExtractor g, List<String> lines, int x, int y, int w) {
		for (String s : lines) {
			if (s.isEmpty()) {
				y += 6;
				continue;
			}
			int color = s.startsWith("   ") ? 0xFFCFE8FF : 0xFFE0E0E0;
			g.textWithWordWrap(this.font, Component.literal(s), x, y, w, color);
			y += this.font.wordWrapHeight(Component.literal(s), w) + 2;
		}
	}
}
