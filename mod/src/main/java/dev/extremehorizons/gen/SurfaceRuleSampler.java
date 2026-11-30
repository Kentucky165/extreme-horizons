package dev.extremehorizons.gen;

import dev.extremehorizons.ExtremeHorizons;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.SurfaceRules;
import net.minecraft.world.level.levelgen.SurfaceSystem;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.ticks.ProtoChunkTicks;
import org.jspecify.annotations.Nullable;

/**
 * R152: the world's own surface rules, block by block, over predicted ground - what the game's surface step puts at
 * (x, y, z) with the given stone depth above it and water over it. The biome palettes (SurfacePalette: a table for
 * vanilla biomes, a name/temperature guess or a learned top block for modded ones) had Terralith's shield as sand and
 * its amethyst rainforest as grass where the world has coarse dirt, podzol, rooted dirt: saplings failed or took the
 * wrong ground. The rules are the dimension's (datapacks and mods included), with the game's surface noise, its
 * fuzzy biome lookup and the seed sampler's preliminary surface; steep slopes read the predicted ground of the chunk
 * (Heights). One per thread (the rules' context is mutable); null where the rules can't be run here.
 */
public final class SurfaceRuleSampler {
	/** the current chunk's surface heights (the game's WORLD_SURFACE_WG: the highest block, water counted) */
	public interface Heights {
		int surfaceHeight(int localX, int localZ);
	}

	private static final @Nullable MethodHandle NEW, UPDATE_XZ, UPDATE_Y, TRY_APPLY;
	private static volatile boolean broken;

	static {
		MethodHandle n = null, xz = null, y = null, t = null;
		try {
			Class<?> ctx = Class.forName("net.minecraft.world.level.levelgen.SurfaceRules$Context");
			Class<?> rule = Class.forName("net.minecraft.world.level.levelgen.SurfaceRules$SurfaceRule");
			MethodHandles.Lookup l = MethodHandles.lookup();
			Constructor<?> c = ctx.getDeclaredConstructor(SurfaceSystem.class, RandomState.class, ChunkAccess.class, NoiseChunk.class, Function.class,
				Registry.class, WorldGenerationContext.class);
			c.setAccessible(true);
			n = l.unreflectConstructor(c).asType(MethodType.methodType(Object.class, SurfaceSystem.class, RandomState.class, ChunkAccess.class,
				NoiseChunk.class, Function.class, Registry.class, WorldGenerationContext.class));
			Method m = ctx.getDeclaredMethod("updateXZ", int.class, int.class);
			m.setAccessible(true);
			xz = l.unreflect(m).asType(MethodType.methodType(void.class, Object.class, int.class, int.class));
			m = ctx.getDeclaredMethod("updateY", int.class, int.class, int.class, int.class, int.class, int.class);
			m.setAccessible(true);
			y = l.unreflect(m).asType(MethodType.methodType(void.class, Object.class, int.class, int.class, int.class, int.class, int.class, int.class));
			m = rule.getDeclaredMethod("tryApply", int.class, int.class, int.class);
			m.setAccessible(true);
			t = l.unreflect(m).asType(MethodType.methodType(BlockState.class, Object.class, int.class, int.class, int.class));
		} catch (Throwable e) {
			ExtremeHorizons.LOG.warn("LOD trees: the surface rules can't be run here; the biome palettes stay ({})", e.toString());
			n = xz = y = t = null;
		}
		NEW = n;
		UPDATE_XZ = xz;
		UPDATE_Y = y;
		TRY_APPLY = t;
	}

	private static final ThreadLocal<@Nullable SurfaceRuleSampler> THREAD = new ThreadLocal<>();

	/** this thread's sampler for the level (made the first time; null: the rules can't be run) */
	public static @Nullable SurfaceRuleSampler forThread(ServerLevel level, SeedContext seed) {
		if (NEW == null || broken) {
			return null;
		}
		SurfaceRuleSampler s = THREAD.get();
		if (s == null || s.seed != seed || s.level != level) {
			try {
				s = new SurfaceRuleSampler(level, seed);
			} catch (Throwable e) {
				broken = true;
				ExtremeHorizons.LOG.warn("LOD trees: the surface rules could not be set up; the biome palettes stay", e);
				return null;
			}
			THREAD.set(s);
		}
		return s;
	}

	/** SurfaceRulesPreliminaryMixin: the preliminary surface of a context made here (it has no noise chunk) */
	public static int preliminary(int x, int z) {
		SurfaceRuleSampler s = THREAD.get();
		if (s == null) {
			throw new IllegalStateException("surface rules without a noise chunk outside the LOD sampler");
		}
		return s.preliminaryAt(x, z);
	}

	final ServerLevel level;
	final SeedContext seed;
	private final Object context, rule;
	private final Function<BlockPos, Holder<Biome>> biomeGetter;
	private final View view;
	private final int minY;
	private int lastX = Integer.MIN_VALUE, lastZ = Integer.MIN_VALUE;
	private @Nullable Heights lastHeights;
	/** preliminary surface per 16-block cell corner (direct-mapped) */
	private final long[] preKeys = new long[256];
	private final int[] preValues = new int[256];
	public long evaluations;

	private SurfaceRuleSampler(ServerLevel level, SeedContext seed) throws Throwable {
		this.level = level;
		this.seed = seed;
		this.minY = level.getMinY();
		java.util.Arrays.fill(preKeys, Long.MIN_VALUE);
		this.view = new View(level);
		var generator = level.getChunkSource().getGenerator();
		Registry<Biome> biomes = level.registryAccess().lookupOrThrow(Registries.BIOME);
		// the game's fuzzy biome lookup over the biome source (as the surface step: the chunks' biomes are the noise biomes)
		BiomeManager bm = level.getBiomeManager().withDifferentSource((qx, qy, qz) -> seed.sampler().biome(qx << 2, qy << 2, qz << 2));
		Function<BlockPos, Holder<Biome>> biomeGetter = bm::getBiome;
		this.biomeGetter = biomeGetter;
		RandomState rs = seed.randomState;
		this.context = NEW.invokeExact(rs.surfaceSystem(), rs, (ChunkAccess) view, (NoiseChunk) null, biomeGetter, biomes,
			new WorldGenerationContext(generator, level));
		@SuppressWarnings("unchecked")
		Function<Object, Object> src = (Function<Object, Object>) (Function<?, ?>) seed.settings.surfaceRule();
		this.rule = src.apply(context);
	}

	private int preliminaryAt(int x, int z) {
		long k = (long) x << 32 | (z & 0xFFFFFFFFL);
		int i = (int) (((x >> 4) * 31 + (z >> 4)) & 255);
		if (preKeys[i] == k) {
			return preValues[i];
		}
		int v = seed.sampler().preliminary(x, z);
		preKeys[i] = k;
		preValues[i] = v;
		return v;
	}

	/**
	 * the block the surface rules put at (x, y, z), or null (the dimension's default block stays): depth is the stone
	 * depth above the block (1: the top block), waterHeight the y over the highest water above it (MIN_VALUE: none)
	 */
	public @Nullable BlockState at(Heights heights, int x, int y, int z, int depth, int waterHeight) {
		try {
			if (x != lastX || z != lastZ || heights != lastHeights) {
				view.heights = heights;
				UPDATE_XZ.invokeExact(context, x, z);
				lastX = x;
				lastZ = z;
				lastHeights = heights;
			}
			// below: solid ground far down (a surface column; the rules' ceiling checks are for cave roofs)
			UPDATE_Y.invokeExact(context, depth, y - minY + 1, waterHeight, x, y, z);
			evaluations++;
			return (BlockState) TRY_APPLY.invokeExact(rule, x, y, z);
		} catch (Throwable e) {
			if (!broken) {
				broken = true;
				ExtremeHorizons.LOG.warn("LOD trees: the surface rules failed at {} {} {}; the biome palettes stay", x, y, z, e);
			}
			return null;
		}
	}

	/** harness (rulecheck): the biome the rules see at a block */
	public Holder<Biome> biomeAt(int x, int y, int z) {
		return biomeGetter.apply(new BlockPos(x, y, z));
	}

	public static boolean broken() {
		return broken;
	}

	/** a column's heights for the steep check: flat, or rising 4 to the south (the game's steep: south >= north + 4) */
	private static final class Slope implements Heights {
		int h, z;
		boolean steep;

		@Override
		public int surfaceHeight(int localX, int localZ) {
			return steep && localZ > (z & 15) ? h + 4 : h;
		}
	}

	/**
	 * R152: the ground blocks of a biome by its surface rules, for the LOD terrain's palette (SurfacePalette): the most
	 * common top block, the block under it, the top on steep ground and the floor under water, over a 16 x 16 grid of
	 * columns 8 blocks apart around (x0, z0) that lie in the biome at the surface. The palettes learned from the first
	 * exact chunks of a modded biome took whatever those few chunks had: Terralith's shield came out as sand (a shore),
	 * the whole far shield sand-coloured. Ids of MaterialRegistry; null when fewer than 16 columns were in the biome
	 */
	public int @Nullable [] palette(Holder<Biome> biome, int x0, int z0) {
		var sampler = seed.sampler();
		var mats = dev.extremehorizons.data.MaterialRegistry.get();
		it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap top = new it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap(),
			filler = new it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap(), steep = new it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap(),
			floor = new it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap();
		Slope sl = new Slope();
		int sea = seed.seaLevel, n = 0;
		boolean fluid = seed.fluidMaterial != 0;
		int body = seed.bodyMaterial;
		for (int j = 0; j < 16; j++) {
			for (int i = 0; i < 16; i++) {
				// (x & 15 = 4 or 12: the steep check's neighbours stay inside the column's chunk)
				int x = (x0 & ~15) - 64 + i * 8 + 4, z = (z0 & ~15) - 64 + j * 8 + 4;
				int h = sampler.surface(x, z, 1);
				if (h < seed.minY || sampler.biome(x, Math.max(h, sea - 1), z) != biome) {
					continue;
				}
				n++;
				boolean under = fluid && h < sea - 1;
				int water = under ? sea : Integer.MIN_VALUE;
				sl.h = h;
				sl.z = z;
				sl.steep = false;
				BlockState t = at(sl, x, h, z, 1, water), f = at(sl, x, h - 1, z, 2, water);
				int ti = t == null ? body : mats.idOf(t), fi = f == null ? body : mats.idOf(f);
				if (under) {
					floor.addTo(ti, 1);
					continue;
				}
				top.addTo(ti, 1);
				if (fi != ti) {
					filler.addTo(fi, 1);
				}
				sl.steep = true;
				lastX = Integer.MIN_VALUE; // (the steep check is cached per column: the same column again)
				BlockState st = at(sl, x, h, z, 1, water);
				steep.addTo(st == null ? body : mats.idOf(st), 1);
				lastX = Integer.MIN_VALUE;
			}
		}
		if (n < 16 || broken) {
			return null;
		}
		int t = mode(top, body), f = mode(filler, mats.idOf(net.minecraft.world.level.block.Blocks.DIRT.defaultBlockState()));
		return new int[] {t, f, mode(steep, t), mode(floor, mats.idOf(net.minecraft.world.level.block.Blocks.SAND.defaultBlockState())), n};
	}

	private static int mode(it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap m, int fallback) {
		int best = fallback, c = -1;
		for (var e : m.int2IntEntrySet()) {
			if (e.getIntValue() > c) {
				c = e.getIntValue();
				best = e.getIntKey();
			}
		}
		return best;
	}

	/** the chunk the rules see: its heights only (the steep check), from the current predicted chunk */
	private static final class View extends ProtoChunk {
		@Nullable Heights heights;

		View(ServerLevel level) {
			super(new ChunkPos(0, 0), UpgradeData.EMPTY, sections(level), new ProtoChunkTicks<>(), new ProtoChunkTicks<>(), level,
				level.palettedContainerFactory(), null);
		}

		private static LevelChunkSection[] sections(ServerLevel level) {
			LevelChunkSection[] e = new LevelChunkSection[level.getSectionsCount()];
			for (int i = 0; i < e.length; i++) {
				e[i] = new LevelChunkSection(level.palettedContainerFactory());
			}
			return e;
		}

		@Override
		public int getHeight(Heightmap.Types type, int x, int z) {
			Heights h = heights;
			return h == null ? getMinY() : h.surfaceHeight(x & 15, z & 15);
		}
	}
}
