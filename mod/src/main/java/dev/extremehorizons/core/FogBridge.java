package dev.extremehorizons.core;

import dev.extremehorizons.compat.IrisCompat;
import dev.extremehorizons.world.LodManager;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.material.FogType;

/**
 * One fog for everything: vanilla (and Sodium, which copies vanilla's FogData) and the LODs use the same values, so
 * there is no fog ring where the real chunks end. The render-distance fog moves to the LOD edge and the
 * atmospheric haze is stretched by the same factor. Water, lava, powder snow, blindness, darkness and boss fog are
 * left exactly as vanilla makes them.
 * <p>
 * Underground the LODs are no use: they hold the surface, never caves, so past the real chunks a cave would open onto
 * the sky and the underside of the terrain. Without sky light at the eye the fog comes back to the real chunks and
 * fades to black (cave darkness), and the sky behind it goes dark too.
 */
public final class FogBridge {
	/** vanilla's default atmospheric fog end, the reference the haze is scaled from */
	private static final float VANILLA_HAZE_END = 1024f;
	/** sky light at the eye at and above which the camera counts as outside */
	private static final float OUTSIDE_SKY_LIGHT = 10f;
	/** time constant of the cave darkness easing in and out, seconds */
	private static final double CAVE_EASE_S = 1.2;

	private FogBridge() {
	}

	/**
	 * harness (foghold): the fog of one frame kept for the following ones - a view of real chunks (LODs off, a larger
	 * render distance) gets the very fog the LOD view it is compared with had; vanilla's at that render distance hid
	 * everything past ~100 blocks in the nether
	 */
	public static volatile float[] held;
	public static volatile boolean holdNext;

	/** last fog seen (harness): vanilla's values and what they became */
	public static volatile String lastFog = "";

	/** smoothed underground amount, 0 outside .. 1 deep in a cave */
	private static float cave;
	private static long caveNanos;
	private static ClientLevel caveLevel;
	/** the cave darkness the last fog got (0 when the fog was left alone), read by the sky */
	private static volatile float applied;

	/** how much the sky is darkened this frame: 0 normal .. 1 black */
	public static float skyDarkness() {
		return applied;
	}

	public static void apply(FogData fog, FogType fogType, int renderDistanceChunks, Camera camera, ClientLevel level) {
		String before = String.format(java.util.Locale.ROOT, "%s env %.1f..%.1f rd %.1f..%.1f", fogType, fog.environmentalStart, fog.environmentalEnd,
			fog.renderDistanceStart, fog.renderDistanceEnd);
		applied = 0f;
		try {
			updateCave(camera, level);
			apply0(fog, fogType, renderDistanceChunks);
			if (fogType == FogType.ATMOSPHERIC) {
				if (holdNext) {
					held = new float[] {fog.environmentalStart, fog.environmentalEnd, fog.renderDistanceStart, fog.renderDistanceEnd, fog.skyEnd, fog.cloudEnd};
					holdNext = false;
				}
				float[] h = held;
				if (h != null) {
					fog.environmentalStart = h[0];
					fog.environmentalEnd = h[1];
					fog.renderDistanceStart = h[2];
					fog.renderDistanceEnd = h[3];
					fog.skyEnd = h[4];
					fog.cloudEnd = h[5];
				}
			}
		} finally {
			lastFog = before + String.format(java.util.Locale.ROOT, " -> env %.1f..%.1f rd %.1f..%.1f sky %.1f cave %.2f", fog.environmentalStart,
				fog.environmentalEnd, fog.renderDistanceStart, fog.renderDistanceEnd, fog.skyEnd, applied);
		}
	}

	private static void updateCave(Camera camera, ClientLevel level) {
		EhConfig cfg = EhConfig.get();
		float target = 0f;
		if (cfg.caveDarkness && level != null && level.dimensionType().hasSkyLight() && !IrisCompat.packInUse()) {
			float sky = level.getLightEngine().getLayerListener(LightLayer.SKY).getLightValue(camera.blockPosition());
			target = Math.clamp((OUTSIDE_SKY_LIGHT - sky) / OUTSIDE_SKY_LIGHT, 0f, 1f);
		}
		long now = System.nanoTime();
		double dt = (now - caveNanos) / 1e9;
		caveNanos = now;
		if (level != caveLevel || dt > 2.0) {
			// a new world or a long pause (loading, a menu): no easing from a stale value
			caveLevel = level;
			cave = target;
		} else {
			cave += (float) ((target - cave) * (1.0 - Math.exp(-dt / CAVE_EASE_S)));
		}
	}

	private static void apply0(FogData fog, FogType fogType, int renderDistanceChunks) {
		EhConfig cfg = EhConfig.get();
		if (!cfg.enabled || !cfg.fog || LodManager.get() == null) {
			return;
		}
		if (fogType != FogType.ATMOSPHERIC) {
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc.gui != null && mc.gui.getBossOverlay().shouldCreateWorldFog()) {
			return;
		}
		if (mc.getCameraEntity() instanceof LivingEntity e && (e.hasEffect(MobEffects.BLINDNESS) || e.hasEffect(MobEffects.DARKNESS))) {
			return;
		}
		// (R135: the distance the LODs really reach from this height, LodManager.visibleChunks)
		int eff = dev.extremehorizons.world.LodManager.effectiveChunks;
		float lod = (eff > 0 ? Math.min(eff, cfg.distanceChunks()) : cfg.distanceChunks()) * 16f;
		float vanillaEnd = renderDistanceChunks * 16f;
		if (lod <= vanillaEnd) {
			return;
		}
		float envStart = fog.environmentalStart, envEnd = fog.environmentalEnd, rdStart = fog.renderDistanceStart, rdEnd = fog.renderDistanceEnd;
		float k = lod / VANILLA_HAZE_END;
		if (k > 1f) {
			fog.environmentalStart = Math.max(0f, fog.environmentalStart * k);
			fog.environmentalEnd = Math.max(fog.environmentalStart + 1f, fog.environmentalEnd * k);
		}
		fog.renderDistanceStart = lod * cfg.fogStart;
		fog.renderDistanceEnd = lod;

		float c = cave;
		if (c < 0.001f) {
			return;
		}
		// back towards vanilla's own fog at the real chunks; distances eased geometrically so half way is already
		// close in (a linear blend from tens of thousands of blocks would show the far LODs until the very end)
		fog.renderDistanceStart = geo(fog.renderDistanceStart, rdStart, c);
		fog.renderDistanceEnd = geo(fog.renderDistanceEnd, rdEnd, c);
		fog.environmentalStart += (envStart - fog.environmentalStart) * c;
		fog.environmentalEnd = geo(fog.environmentalEnd, envEnd, c);
		fog.skyEnd *= 1f - c;
		fog.cloudEnd *= 1f - c;
		float b = 1f - c;
		fog.color.mul(b, b, b, 1f);
		applied = c;
	}

	private static float geo(float from, float to, float t) {
		if (from <= 0f || to <= 0f) {
			return from + (to - from) * t;
		}
		return (float) (from * Math.pow(to / from, t));
	}
}
