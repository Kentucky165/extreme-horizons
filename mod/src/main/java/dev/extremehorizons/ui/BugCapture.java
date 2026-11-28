package dev.extremehorizons.ui;

import com.mojang.blaze3d.platform.NativeImage;
import dev.extremehorizons.ExtremeHorizons;
import dev.extremehorizons.core.EhConfig;
import dev.extremehorizons.core.LodHooks;
import dev.extremehorizons.render.LodRenderer;
import dev.extremehorizons.render.VanillaCoverage;
import dev.extremehorizons.world.LodManager;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * J (rebindable): a bug report of what is on screen. Into {@code <game>/extremehorizons/bugs/<time>/}: the frame as it was
 * (as_is.png), then - shaders off and night vision on, so nothing is too dark to see - 12 consecutive frames (flicker
 * shows between them) and one with the LODs tinted by level (LOD faces vs real ones), and info.txt - camera, light, cave mode, coverage around, the LOD nodes and sections under the camera, the
 * settings and the last 300 frames' history. Render thread only.
 */
public final class BugCapture {
	private static final int HIST = 300;
	private static final int FRAMES = 12;
	private static final double[] hx = new double[HIST], hy = new double[HIST], hz = new double[HIST];
	private static final float[] hyaw = new float[HIST], hpitch = new float[HIST], hms = new float[HIST];
	private static final int[] hmode = new int[HIST], hdraw = new int[HIST], hquads = new int[HIST], hocc = new int[HIST], hcov = new int[HIST],
		hpart = new int[HIST], hplants = new int[HIST];
	private static final long[] htime = new long[HIST];
	private static long frames;
	private static long lastNanos;

	private static Path dir;
	private static final int IDLE = 0, AS_IS = 1, SWITCH = 2, WARMUP = 3, SHOTS = 4, LEVELS = 5, RESTORE = 6;
	private static int phase = IDLE;
	private static int count;
	private static boolean levelsWas, addedNightVision;
	/** the shaderpack switched off for the capture, to switch back on after (null: none was on) */
	private static String packWas;

	/** key press (client tick) */
	public static void start(Minecraft mc) {
		if (phase != IDLE || mc.player == null) {
			return;
		}
		try {
			dir = mc.gameDirectory.toPath().resolve("extremehorizons").resolve("bugs")
				.resolve(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")));
			Files.createDirectories(dir);
			Files.writeString(dir.resolve("info.txt"), info(mc), StandardCharsets.UTF_8);
		} catch (Exception e) {
			ExtremeHorizons.LOG.warn("bug capture failed", e);
			mc.gui.setOverlayMessage(Component.literal("Extreme Horizons: bug capture failed (" + e + ")"), false);
			return;
		}
		phase = AS_IS;
		mc.gui.setOverlayMessage(Component.literal("Extreme Horizons: capturing (shaders off + fullbright for a second)..."), false);
	}

	/**
	 * client tick: what cannot happen mid-frame - shaders off and night vision on for the burst (dark frames show
	 * nothing), everything back after
	 */
	public static void tick(Minecraft mc) {
		if (phase == SWITCH) {
			packWas = dev.extremehorizons.compat.IrisCompat.packInUse() ? dev.extremehorizons.compat.IrisCompat.packName() : null;
			if (packWas != null) {
				dev.extremehorizons.compat.IrisCompat.setPack("off");
			}
			addedNightVision = false;
			if (mc.player != null && !mc.player.hasEffect(net.minecraft.world.effect.MobEffects.NIGHT_VISION)) {
				mc.player.addEffect(new net.minecraft.world.effect.MobEffectInstance(net.minecraft.world.effect.MobEffects.NIGHT_VISION, 20 * 600, 0, false, false));
				addedNightVision = true;
			}
			phase = WARMUP;
			count = 20;
		} else if (phase == RESTORE) {
			if (addedNightVision && mc.player != null) {
				mc.player.removeEffect(net.minecraft.world.effect.MobEffects.NIGHT_VISION);
			}
			if (packWas != null) {
				dev.extremehorizons.compat.IrisCompat.setPack(packWas);
			}
			appendHistory();
			phase = IDLE;
			if (mc.player != null) {
				mc.gui.setOverlayMessage(Component.literal("Extreme Horizons: bug captured -> " + mc.gameDirectory.toPath().relativize(dir)), false);
			}
		}
	}

	/** render thread, end of every frame */
	public static void frameEnd() {
		Minecraft mc = Minecraft.getInstance();
		record(mc);
		switch (phase) {
			case AS_IS -> {
				shot(mc, "as_is"); // what was on screen, the player's own settings
				phase = SWITCH;
			}
			case WARMUP -> {
				if (--count <= 0) {
					phase = SHOTS;
					count = 0;
				}
			}
			case SHOTS -> {
				shot(mc, String.format(Locale.ROOT, "frame%02d", count++));
				if (count >= FRAMES) {
					// next: LOD faces tinted by their level (real terrain keeps its colours)
					levelsWas = EhConfig.get().debugLevels;
					EhConfig.get().debugLevels = true;
					phase = LEVELS;
					count = 2;
				}
			}
			case LEVELS -> {
				if (--count <= 0) {
					shot(mc, "lod_levels");
					EhConfig.get().debugLevels = levelsWas;
					phase = RESTORE;
				}
			}
			default -> {
			}
		}
	}

	/** PNG encoding off the render thread: on it, each 2560x1440 frame took ~0.4 s and the "consecutive" frames were not */
	private static final java.util.concurrent.ExecutorService WRITER = java.util.concurrent.Executors.newFixedThreadPool(4, r -> {
		Thread t = new Thread(r, "EH bug capture writer");
		t.setDaemon(true);
		return t;
	});

	private static void shot(Minecraft mc, String name) {
		Path file = dir.resolve(name + ".png");
		Screenshot.takeScreenshot(mc.getMainRenderTarget(), image -> WRITER.execute(() -> {
			try (NativeImage img = image) {
				img.writeToFile(file);
			} catch (IOException e) {
				ExtremeHorizons.LOG.warn("bug capture screenshot failed", e);
			}
		}));
	}

	private static void record(Minecraft mc) {
		long now = System.nanoTime();
		int i = (int) (frames % HIST);
		var cam = mc.gameRenderer.getMainCamera();
		hx[i] = cam.position().x;
		hy[i] = cam.position().y;
		hz[i] = cam.position().z;
		hyaw[i] = cam.yRot();
		hpitch[i] = cam.xRot();
		hms[i] = lastNanos == 0 ? 0 : (now - lastNanos) / 1e6f;
		hmode[i] = LodHooks.lastCaveMode();
		LodRenderer r = LodRenderer.getIfCreated();
		hdraw[i] = r != null ? r.drawCount() : -1;
		hquads[i] = r != null ? r.quadsDrawn() : -1;
		hocc[i] = r != null ? r.occludedSections() : -1;
		hplants[i] = r != null ? r.lastCounters[LodRenderer.PLANT_REGION] : -1;
		hcov[i] = VanillaCoverage.statCovered;
		hpart[i] = VanillaCoverage.statPartial;
		htime[i] = System.currentTimeMillis();
		lastNanos = now;
		frames++;
	}

	private static void appendHistory() {
		StringBuilder sb = new StringBuilder("\n== last frames (oldest first; the capture started near the end). mode: 0 outside, 1 cave, 2 deep\n");
		sb.append("ms_ago frame_ms x y z yaw pitch mode drawList quads occludedSections plantDraws coveredSections partialSections\n");
		long n = Math.min(frames, HIST);
		long end = System.currentTimeMillis();
		for (long f = frames - n; f < frames; f++) {
			int i = (int) (f % HIST);
			sb.append(String.format(Locale.ROOT, "%6d %6.2f %.2f %.2f %.2f %.1f %.1f %d %d %d %d %d %d %d%n", end - htime[i], hms[i], hx[i], hy[i], hz[i], hyaw[i],
				hpitch[i], hmode[i], hdraw[i], hquads[i], hocc[i], hplants[i], hcov[i], hpart[i]));
		}
		try {
			Files.writeString(dir.resolve("info.txt"), sb.toString(), StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
		} catch (IOException e) {
			ExtremeHorizons.LOG.warn("bug capture history failed", e);
		}
	}

	private static String info(Minecraft mc) {
		StringBuilder sb = new StringBuilder();
		var cam = mc.gameRenderer.getMainCamera();
		var level = mc.level;
		sb.append("Extreme Horizons bug capture ").append(LocalDateTime.now()).append('\n');
		sb.append("build ").append(LodManager.buildIdForReport()).append(", shaderpack ").append(dev.extremehorizons.compat.IrisCompat.packInUse() ? dev.extremehorizons.compat.IrisCompat.packName() : "none")
			.append(", window ").append(mc.getWindow().getWidth()).append('x').append(mc.getWindow().getHeight())
			.append(", fps ").append(mc.getFps()).append(", render distance ").append(mc.options.getEffectiveRenderDistance())
			.append(", fov ").append(mc.options.fov().get()).append('\n');
		sb.append(String.format(Locale.ROOT, "camera %.3f %.3f %.3f yaw %.2f pitch %.2f%n", cam.position().x, cam.position().y, cam.position().z, cam.yRot(), cam.xRot()));
		if (level != null) {
			BlockPos p = BlockPos.containing(cam.position());
			var chunk = level.getChunkSource().getChunk(p.getX() >> 4, p.getZ() >> 4, false);
			sb.append("dimension ").append(level.dimension().identifier()).append(", min y ").append(level.getMinY()).append(", height ").append(level.getHeight()).append('\n');
			sb.append("at eye: ").append(level.getBlockState(p)).append(", fluid ").append(level.getFluidState(p)).append(", sky light ")
				.append(level.getBrightness(LightLayer.SKY, p)).append(", block light ").append(level.getBrightness(LightLayer.BLOCK, p))
				.append(", camera chunk loaded ").append(chunk != null).append('\n');
			if (chunk != null) {
				sb.append("heightmaps here: world surface ").append(chunk.getHeight(Heightmap.Types.WORLD_SURFACE, p.getX() & 15, p.getZ() & 15))
					.append(", motion blocking no leaves ").append(chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, p.getX() & 15, p.getZ() & 15)).append('\n');
			}
			sb.append("cave mode ").append(LodHooks.lastCaveMode()).append(" (").append(LodHooks.caveDebug()).append(")\n");
		}
		LodManager m = LodManager.get();
		LodRenderer r = LodRenderer.getIfCreated();
		sb.append("\n== LOD\n");
		if (m != null) {
			sb.append(m.statsLine()).append('\n');
		}
		if (r != null) {
			sb.append("draw list ").append(r.drawCount()).append(" sections, quads drawn ").append(r.quadsDrawn()).append(", occluded sections ")
				.append(r.occludedSections()).append("\ncounters (level*3 + 0 open, 1 masked, 2 water; 24 plants; 25 quads; 26 occluded): ")
				.append(java.util.Arrays.toString(r.lastCounters)).append('\n');
		}
		sb.append("coverage active ").append(VanillaCoverage.active).append(", origin ").append(VanillaCoverage.originX).append(',').append(VanillaCoverage.originZ)
			.append(", columns ").append(VanillaCoverage.statColumns).append(", sections covered ").append(VanillaCoverage.statCovered)
			.append(", partial ").append(VanillaCoverage.statPartial).append(", fading ").append(VanillaCoverage.fadingColumns).append('\n');
		int ccx = (int) Math.floor(cam.position().x) >> 4, ccz = (int) Math.floor(cam.position().z) >> 4;
		sb.append("coverage mask around the camera chunk (rows = z from -3, columns = x from -3; 0 none, 255 drawn, 253 water, 1-252 fading):\n");
		for (int dz = -3; dz <= 3; dz++) {
			for (int dx = -3; dx <= 3; dx++) {
				sb.append(String.format(Locale.ROOT, "%4d", VanillaCoverage.debugMask(ccx + dx, ccz + dz)));
			}
			sb.append('\n');
		}
		sb.append("Sodium sections per chunk around the camera (top to bottom; d = drawn this frame, b = built, u = not built, - = none):\n");
		for (int dz = -1; dz <= 1; dz++) {
			for (int dx = -1; dx <= 1; dx++) {
				sb.append("chunk ").append(ccx + dx).append(',').append(ccz + dz).append(": ").append(dev.extremehorizons.compat.SodiumCompat.debugColumn(ccx + dx, ccz + dz)).append('\n');
			}
		}
		if (m != null) {
			sb.append("\n== LOD nodes over the camera (per level; sections: y, kind 0 main 1 cave 2 cap, flags 1 covered 2 partial, quads per face, water, plants)\n");
			sb.append(m.describeAt(cam.position().x, cam.position().z));
		}
		if (dev.extremehorizons.compat.bigglobe.BigGlobeCompat.LOADED) {
			sb.append("\n").append(dev.extremehorizons.compat.bigglobe.BigGlobeCompat.growthStats()).append('\n');
		}
		sb.append("\n== settings\n").append(EhConfig.get().describe());
		return sb.toString();
	}
}
