package dev.extremehorizons.gen;

import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.placement.NoiseBasedCountPlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;

/**
 * Kelp where the game would grow it (R110), for columns no chunk was generated for yet.
 *
 * Vanilla places kelp per chunk: ceil(noise * ratio) tries (kelp_cold 120, kelp_warm 80), each at a random column of
 * the chunk, 2-11 blocks tall, in the biomes that list the feature (ocean, deep ocean, cold and lukewarm oceans and
 * their deep variants; none in frozen and warm oceans). The noise (Biome.BIOME_INFO_NOISE, one value per chunk,
 * 80 blocks wide features) has a fixed seed: it is the same in every world, so the kelp forests and the bare sea floor
 * between them lie exactly where the real ones do. Which columns of a chunk carry kelp is the chunk's own random
 * (not predicted: a hash with the same odds).
 *
 * Cost: one simplex sample per chunk and biome, one hash per sea column of level 0.
 */
public final class Kelp {
	private Kelp() {
	}

	/** harness A/B: no predicted kelp */
	public static volatile boolean debugOff;

	private static final double[] NONE = new double[0];
	/** per biome: {tries per unit of noise, noise scale in blocks, noise offset}, NONE without kelp */
	private static final ConcurrentHashMap<Biome, double[]> PARAMS = new ConcurrentHashMap<>();

	private static double[] params(Biome biome) {
		double[] p = PARAMS.get(biome);
		if (p == null) {
			p = read(biome);
			PARAMS.put(biome, p);
		}
		return p;
	}

	private static double[] read(Biome biome) {
		try {
			for (HolderSet<PlacedFeature> step : biome.getGenerationSettings().features()) {
				for (Holder<PlacedFeature> h : step) {
					PlacedFeature f = h.value();
					if (f.feature().value().feature() != Feature.KELP) {
						continue;
					}
					for (PlacementModifier m : f.placement()) {
						if (m instanceof NoiseBasedCountPlacement) {
							// (its fields are private: through its codec)
							var json = PlacementModifier.CODEC.encodeStart(com.mojang.serialization.JsonOps.INSTANCE, m).result().orElse(null);
							if (json != null && json.isJsonObject()) {
								var o = json.getAsJsonObject();
								double ratio = o.get("noise_to_count_ratio").getAsDouble();
								double factor = o.get("noise_factor").getAsDouble();
								double offset = o.has("noise_offset") ? o.get("noise_offset").getAsDouble() : 0.0;
								if (ratio > 0 && factor > 0) {
									// (0.76: measured - not every seagrass try takes; real 4244 kelp columns, predicted 4249 with it)
									return new double[] {ratio, factor, offset, 1.0 - 0.76 * seagrass(biome)};
								}
							}
						}
					}
				}
			}
		} catch (RuntimeException e) {
			dev.extremehorizons.ExtremeHorizons.LOG.debug("kelp placement of a biome not read", e);
		}
		return NONE;
	}

	/**
	 * The share of a biome's sea floor that carries seagrass: kelp is placed after it and fails on a column where
	 * seagrass already stands (real chunks had a quarter less kelp than the tries alone give: kelpcheck). From the
	 * biome's seagrass feature (count tries a chunk, each on a random column).
	 */
	private static double seagrass(Biome biome) {
		int tries = 0;
		for (HolderSet<PlacedFeature> step : biome.getGenerationSettings().features()) {
			for (Holder<PlacedFeature> h : step) {
				PlacedFeature f = h.value();
				if (f.feature().value().feature() != Feature.SEAGRASS) {
					continue;
				}
				for (PlacementModifier m : f.placement()) {
					if (m instanceof net.minecraft.world.level.levelgen.placement.CountPlacement) {
						var json = PlacementModifier.CODEC.encodeStart(com.mojang.serialization.JsonOps.INSTANCE, m).result().orElse(null);
						if (json != null && json.isJsonObject() && json.getAsJsonObject().has("count")) {
							var c = json.getAsJsonObject().get("count");
							if (c.isJsonPrimitive()) {
								tries += c.getAsInt();
							} else if (c.isJsonObject() && c.getAsJsonObject().has("value") && c.getAsJsonObject().get("value").isJsonPrimitive()) {
								tries += c.getAsJsonObject().get("value").getAsInt();
							} else {
								tries += 40; // (a count that varies: about the vanilla oceans')
							}
						}
					}
				}
			}
		}
		return tries <= 0 ? 0.0 : 1.0 - Math.pow(255.0 / 256.0, tries);
	}

	/** harness: vanilla's kelp tries in the chunk of (x, z) for this biome (0: none) */
	public static int tries(Biome biome, int x, int z) {
		double[] p = params(biome);
		if (p == NONE) {
			return 0;
		}
		return Math.max(0, (int) Math.ceil((Biome.BIOME_INFO_NOISE.getValue(((x >> 4) << 4) / p[1], ((z >> 4) << 4) / p[1], false) + p[2]) * p[0]));
	}

	/** a thread's last chunk: the tries there (the columns of a node come chunk after chunk) */
	private static final class Last {
		long key = Long.MIN_VALUE;
		double[] params;
		float odds;
	}

	private static final ThreadLocal<Last> LAST = ThreadLocal.withInitial(Last::new);

	/**
	 * how many blocks of kelp stand on the sea floor of column (x, z) of this biome: 0 none, else 2-11 (the last one is
	 * its top); the caller ends it one block under the water's surface, as the game does
	 */
	public static int height(Biome biome, long seed, int x, int z) {
		if (debugOff) {
			return 0;
		}
		double[] p = params(biome);
		if (p == NONE) {
			return 0;
		}
		Last last = LAST.get();
		long key = ((long) (x >> 4) << 32) | ((z >> 4) & 0xFFFFFFFFL);
		if (last.key != key || last.params != p) {
			double n = Biome.BIOME_INFO_NOISE.getValue(((x >> 4) << 4) / p[1], ((z >> 4) << 4) / p[1], false);
			int tries = (int) Math.ceil((n + p[2]) * p[0]);
			// a column gets kelp when at least one of the chunk's tries lands on it (a second try on it fails)
			last.odds = tries <= 0 ? 0f : (float) ((1.0 - Math.pow(255.0 / 256.0, tries)) * p[3]);
			last.key = key;
			last.params = p;
		}
		if (last.odds <= 0f) {
			return 0;
		}
		long hsh = seed ^ (x * 0x9E3779B97F4A7C15L) ^ (z * 0xC2B2AE3D27D4EB4FL);
		hsh ^= hsh >>> 31;
		hsh *= 0xBF58476D1CE4E5B9L;
		hsh ^= hsh >>> 29;
		hsh *= 0x94D049BB133111EBL;
		hsh ^= hsh >>> 32;
		if ((hsh & 0xFFFFFF) >= last.odds * 0x1000000) {
			return 0;
		}
		return 2 + (int) ((hsh >>> 24) % 10);
	}
}
