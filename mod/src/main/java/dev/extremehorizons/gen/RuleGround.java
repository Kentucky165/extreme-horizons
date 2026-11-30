package dev.extremehorizons.gen;

import dev.extremehorizons.ExtremeHorizons;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import org.jspecify.annotations.Nullable;

/**
 * R152: the LOD terrain's ground blocks of a biome from the world's surface rules (SurfaceRuleSampler.palette) instead
 * of what the first few exact chunks of it had (BiomeLearning) or a name guess - for modded biomes, and for every biome
 * where a datapack or mod replaced the dimension's surface rule (Terralith rewrites the overworld's: its vanilla biomes
 * are not vanilla's either). Only the ground (top, filler, steep top, floor) is replaced; the trees of the palette stay
 * as learned. Worked out once per biome, the first time seed generation meets it (a 128 x 128 sample around it, ~3 ms);
 * a biome met only at a thin edge is tried again at the next place it is met (4 times at most).
 */
public final class RuleGround {
	private RuleGround() {
	}

	/** harness A/B: the palettes' own ground (off) */
	public static volatile boolean on = true;

	private static final ConcurrentHashMap<Object, int[]> GROUND = new ConcurrentHashMap<>();
	private static final ConcurrentHashMap<Object, Integer> TRIES = new ConcurrentHashMap<>();
	/** per biome: the palette the derived one was made from, and the derived one */
	private static final ConcurrentHashMap<Object, SurfacePalette[]> DERIVED = new ConcurrentHashMap<>();
	private static final ConcurrentHashMap<SeedContext, Boolean> REPLACED = new ConcurrentHashMap<>();

	/** the palette seed generation uses for this biome: p with the rules' ground where known */
	public static SurfacePalette palette(SeedContext ctx, Holder<Biome> b, SurfacePalette p, int x, int z) {
		if (!on || ctx.hasCeiling || ctx.floatingIslands) {
			return p;
		}
		Object key = b.unwrapKey().map(k -> (Object) k.identifier()).orElse(b);
		int[] g = GROUND.get(key);
		if (g == null) {
			boolean modded = b.unwrapKey().map(k -> !k.identifier().getNamespace().equals("minecraft")).orElse(true);
			if (!modded && !rulesReplaced(ctx)) {
				return p;
			}
			// (one thread at a time per biome: a second one keeps the palette it has meanwhile)
			Integer t0 = TRIES.get(key);
			int tries = t0 == null ? 0 : t0;
			if (tries >= 4 || tries < 0) {
				return p;
			}
			if (!(t0 == null ? TRIES.putIfAbsent(key, -1) == null : TRIES.replace(key, t0, -1))) {
				return p; // (another thread is working it out)
			}
			// (called in the middle of a node's columns: the sampler's blending is the node's - put back after; the
			// decorated chunks search their ground at full resolution)
			var cs = ctx.sampler();
			boolean blended = cs.blended();
			int[] r;
			try {
				cs.setSampleSpacing(1);
				SurfaceRuleSampler sr = SurfaceRuleSampler.forThread(ctx.level, ctx);
				r = sr == null ? null : sr.palette(b, x, z);
				if (r != null) {
					decorated(ctx, b, x, z, r);
				}
			} finally {
				cs.setBlended(blended);
			}
			TRIES.put(key, tries + 1);
			if (r == null) {
				return p;
			}
			GROUND.putIfAbsent(key, r);
			g = GROUND.get(key);
			var mats = dev.extremehorizons.data.MaterialRegistry.get();
			ExtremeHorizons.LOG.info("ground of {} from the surface rules: top {} filler {} steep {} floor {} ({} columns; palette had {})", key,
				name(mats, g[0]), name(mats, g[1]), name(mats, g[2]), name(mats, g[3]), g[4], name(mats, p.top));
		}
		SurfacePalette[] d = DERIVED.get(key);
		if (d != null && d[0] == p) {
			return d[1];
		}
		SurfacePalette out = p.withGround(g[0], g[1], g[3], g[2]);
		DERIVED.put(key, new SurfacePalette[] {p, out});
		return out;
	}

	/**
	 * TreeLayer.sampleTops (null: no tree layer): a chunk decorated alone, its columns' top blocks - the ground with what the
	 * surface features of every step laid on it
	 */
	public static volatile java.util.function.@Nullable BiFunction<Integer, Integer, int[]> tops;

	/**
	 * the top, filler and floor of r from up to 6 chunks in the biome around (x, z) decorated as the trees are: the
	 * ground as the world will have it (the rules' steep top stays). r[4]: columns counted
	 */
	private static void decorated(SeedContext ctx, Holder<Biome> b, int x, int z, int[] r) {
		var t = tops;
		if (t == null) {
			return;
		}
		var sampler = ctx.sampler();
		var mats = dev.extremehorizons.data.MaterialRegistry.get();
		it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap top = new it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap(),
			filler = new it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap(), floor = new it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap();
		int chunks = 0, land = 0, water = 0;
		int ccx = x >> 4, ccz = z >> 4;
		for (int j = -3; j <= 3 && chunks < 6; j += 2) {
			for (int i = -3; i <= 3 && chunks < 6; i += 2) {
				int cx = ccx + i, cz = ccz + j, mx = (cx << 4) + 8, mz = (cz << 4) + 8;
				int h = sampler.surface(mx, mz, 1);
				if (h < ctx.minY || sampler.biome(mx, Math.max(h, ctx.seaLevel - 1), mz) != b) {
					continue;
				}
				int[] o;
				try {
					o = t.apply(cx, cz);
				} catch (RuntimeException e) {
					return;
				}
				chunks++;
				for (int c = 0; c < 256; c++) {
					if (o[c * 3] < 0) {
						continue;
					}
					int ti = mats.idOf(net.minecraft.world.level.block.Block.stateById(o[c * 3]));
					int fi = mats.idOf(net.minecraft.world.level.block.Block.stateById(o[c * 3 + 1]));
					if (o[c * 3 + 2] != 0) {
						floor.addTo(ti, 1);
						water++;
					} else {
						top.addTo(ti, 1);
						land++;
						if (fi != ti) {
							filler.addTo(fi, 1);
						}
					}
				}
			}
		}
		if (land >= 128) {
			r[0] = mode(top, r[0]);
			r[1] = mode(filler, r[1]);
			r[4] = land + water;
		}
		if (water >= 64) {
			r[3] = mode(floor, r[3]);
		}
	}

	private static int mode(it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap m, int fallback) {
		int best = fallback, c = -1;
		for (var e : m.int2IntEntrySet()) {
			if (e.getIntValue() > c && e.getIntKey() != 0) {
				c = e.getIntValue();
				best = e.getIntKey();
			}
		}
		return best;
	}

	/** the dimension's surface rule is not the game's own (a datapack's or a mod's) */
	static boolean rulesReplaced(SeedContext ctx) {
		return REPLACED.computeIfAbsent(ctx, c -> {
			try {
				boolean same = c.settings.surfaceRule().equals(net.minecraft.data.worldgen.SurfaceRuleData.overworld());
				ExtremeHorizons.LOG.info("surface rule of {}: {}", c.dimension, same ? "the game's own" : "replaced (datapack / mod): every biome's ground from it");
				return !same;
			} catch (Throwable e) {
				return false;
			}
		});
	}

	private static String name(dev.extremehorizons.data.MaterialRegistry mats, int id) {
		var st = mats.stateOf(id);
		return st == null ? "?" : net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
	}

	/** harness: the ground worked out so far (biome: top filler steep floor) */
	public static String describe() {
		var mats = dev.extremehorizons.data.MaterialRegistry.get();
		StringBuilder sb = new StringBuilder("rule ground " + (on ? "on" : "off") + ", " + GROUND.size() + " biomes:");
		GROUND.forEach((k, g) -> sb.append("\n  ").append(k).append(": ").append(name(mats, g[0])).append(' ').append(name(mats, g[1])).append(' ')
			.append(name(mats, g[2])).append(' ').append(name(mats, g[3])));
		return sb.toString();
	}

	/** the ground of this biome comes from the rules (worked out, and on) */
	public static boolean covers(Holder<Biome> b) {
		return on && GROUND.containsKey(b.unwrapKey().map(k -> (Object) k.identifier()).orElse(b));
	}

	public static @Nullable int[] ground(Object key) {
		return GROUND.get(key);
	}
}
