package dev.extremehorizons.gen;

import dev.extremehorizons.data.MaterialRegistry;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.SurfaceSystem;

/**
 * What a seed-generated column is made of, per biome: a hand-written table for the vanilla biomes (vanilla's surface
 * rules need a whole chunk to run) and a temperature/name heuristic for unknown ones.
 */
public final class SurfacePalette {
	public static final int SPECIAL_NONE = 0;
	public static final int SPECIAL_BADLANDS = 1;

	public final int top;
	public final int filler;
	public final int floor;
	public final int steep;
	/** blocks of filler under the top block */
	public final int fillerDepth;
	public final int special;
	/** water surface freezes when the biome is cold enough */
	public final boolean freezes;
	/** the top turns to snow where the biome is cold enough to snow at that height */
	public final boolean snowCaps;
	/** tree kind for vegetation: see Vegetation */
	public final int trees;
	public final float treeDensity;
	/** learned palettes: the biome's real leaves / logs (0 = the tree kind's own) */
	public final int leavesOverride, logOverride;

	private SurfacePalette(Block top, Block filler, Block floor, Block steep, int fillerDepth, int special, boolean freezes, boolean snowCaps, int trees, float treeDensity) {
		this(MaterialRegistry.get().idOf(top.defaultBlockState()), MaterialRegistry.get().idOf(filler.defaultBlockState()),
			MaterialRegistry.get().idOf(floor.defaultBlockState()), MaterialRegistry.get().idOf(steep.defaultBlockState()), fillerDepth, special,
			freezes, snowCaps, trees, treeDensity, 0, 0);
	}

	private SurfacePalette(int top, int filler, int floor, int steep, int fillerDepth, int special, boolean freezes, boolean snowCaps, int trees,
		float treeDensity, int leaves, int log) {
		this.top = top;
		this.filler = filler;
		this.floor = floor;
		this.steep = steep;
		this.fillerDepth = fillerDepth;
		this.special = special;
		this.freezes = freezes;
		this.snowCaps = snowCaps;
		this.trees = trees;
		this.treeDensity = treeDensity;
		this.leavesOverride = leaves;
		this.logOverride = log;
	}

	/** R152 (RuleGround): this palette with other ground blocks (the trees and the rest kept) */
	public SurfacePalette withGround(int top, int filler, int floor, int steep) {
		return new SurfacePalette(top, filler, floor, steep, fillerDepth, special, freezes, snowCaps, trees, treeDensity, leavesOverride, logOverride);
	}

	/** a palette learned from exact-generated chunks (see BiomeLearning) */
	public static SurfacePalette learned(int top, int filler, int floor, int steep, boolean freezes, int trees, float density, int leaves, int log) {
		return new SurfacePalette(top, filler, floor, steep, 3, SPECIAL_NONE, freezes, false, trees, density, leaves, log);
	}

	private static final Map<Object, SurfacePalette> LEARNED = new java.util.concurrent.ConcurrentHashMap<>();
	private static final java.util.Set<Object> GUESSED = java.util.concurrent.ConcurrentHashMap.newKeySet();

	public static void putLearned(Object key, SurfacePalette p) {
		LEARNED.put(key, p);
		CACHE.put(key, p);
		GUESSED.remove(key);
	}

	public static Map<Object, SurfacePalette> learnedEntries() {
		return LEARNED;
	}

	/** the palette of this biome is a name/temperature guess (modded biome not learned yet) */
	public static boolean isGuessed(Holder<Biome> biome) {
		return GUESSED.contains(biome.unwrapKey().map(k -> (Object) k.identifier()).orElse(biome));
	}

	private static final Map<String, SurfacePalette> TABLE = new HashMap<>();
	private static final Map<Object, SurfacePalette> CACHE = new java.util.concurrent.ConcurrentHashMap<>();
	private static volatile boolean built;

	public static final int MAT_STONE;
	public static final int MAT_WATER;
	public static final int MAT_ICE;
	public static final int MAT_SNOW;
	public static final int MAT_LAVA;

	static {
		MaterialRegistry m = MaterialRegistry.get();
		MAT_STONE = m.idOf(Blocks.STONE.defaultBlockState());
		MAT_WATER = m.idOf(Blocks.WATER.defaultBlockState());
		MAT_ICE = m.idOf(Blocks.ICE.defaultBlockState());
		MAT_SNOW = m.idOf(Blocks.SNOW_BLOCK.defaultBlockState());
		MAT_LAVA = m.idOf(Blocks.LAVA.defaultBlockState());
	}

	private static void put(String name, SurfacePalette p) {
		TABLE.put(name, p);
	}

	private static SurfacePalette p(Block top, Block filler, Block floor, Block steep, int trees, float density) {
		return new SurfacePalette(top, filler, floor, steep, 3, SPECIAL_NONE, false, true, trees, density);
	}

	private static synchronized void build() {
		if (built) {
			return;
		}
		Block G = Blocks.GRASS_BLOCK, D = Blocks.DIRT, S = Blocks.STONE, SA = Blocks.SAND, GR = Blocks.GRAVEL;
		// trees: Vegetation kinds; densities are trees per 16x16 chunk, roughly vanilla's
		put("plains", p(G, D, SA, S, Vegetation.OAK, 0.05f));
		put("sunflower_plains", p(G, D, SA, S, Vegetation.OAK, 0.05f));
		put("meadow", p(G, D, SA, S, Vegetation.OAK, 0.04f));
		put("forest", p(G, D, SA, S, Vegetation.OAK_BIRCH, 9f));
		put("flower_forest", p(G, D, SA, S, Vegetation.OAK_BIRCH, 5f));
		put("birch_forest", p(G, D, SA, S, Vegetation.BIRCH, 9f));
		put("old_growth_birch_forest", p(G, D, SA, S, Vegetation.TALL_BIRCH, 9f));
		put("dark_forest", p(G, D, SA, S, Vegetation.DARK_OAK, 16f));
		put("pale_garden", p(G, D, SA, S, Vegetation.PALE_OAK, 14f));
		put("cherry_grove", p(G, D, SA, S, Vegetation.CHERRY, 6f));
		put("taiga", p(G, D, SA, S, Vegetation.SPRUCE, 10f));
		put("old_growth_pine_taiga", p(Blocks.PODZOL, D, SA, S, Vegetation.TALL_SPRUCE, 12f));
		put("old_growth_spruce_taiga", p(Blocks.PODZOL, D, SA, S, Vegetation.TALL_SPRUCE, 12f));
		put("snowy_taiga", p(Blocks.SNOW_BLOCK, D, SA, S, Vegetation.SPRUCE, 8f));
		put("savanna", p(G, D, SA, S, Vegetation.ACACIA, 1.2f));
		put("savanna_plateau", p(G, D, SA, S, Vegetation.ACACIA, 1.5f));
		put("windswept_savanna", p(G, D, SA, S, Vegetation.ACACIA, 0.8f));
		put("jungle", p(G, D, SA, S, Vegetation.JUNGLE, 40f));
		put("sparse_jungle", p(G, D, SA, S, Vegetation.JUNGLE, 6f));
		put("bamboo_jungle", p(G, D, SA, S, Vegetation.JUNGLE, 20f));
		put("swamp", p(G, D, Blocks.CLAY, S, Vegetation.SWAMP_OAK, 2f));
		put("mangrove_swamp", p(Blocks.MUD, Blocks.MUD, Blocks.MUD, S, Vegetation.MANGROVE, 20f));
		put("windswept_hills", p(G, D, GR, S, Vegetation.SPRUCE, 0.3f));
		put("windswept_forest", p(G, D, GR, S, Vegetation.SPRUCE, 6f));
		put("windswept_gravelly_hills", p(GR, GR, GR, S, Vegetation.SPRUCE, 0.2f));
		put("stony_peaks", p(S, S, GR, S, Vegetation.NONE, 0f));
		put("jagged_peaks", p(Blocks.SNOW_BLOCK, S, GR, S, Vegetation.NONE, 0f));
		put("frozen_peaks", p(Blocks.SNOW_BLOCK, Blocks.PACKED_ICE, GR, Blocks.PACKED_ICE, Vegetation.NONE, 0f));
		put("snowy_slopes", p(Blocks.SNOW_BLOCK, S, GR, S, Vegetation.NONE, 0f));
		put("grove", p(Blocks.SNOW_BLOCK, D, GR, S, Vegetation.SPRUCE, 6f));
		put("snowy_plains", p(Blocks.SNOW_BLOCK, D, GR, S, Vegetation.SPRUCE, 0.1f));
		put("ice_spikes", p(Blocks.SNOW_BLOCK, D, GR, Blocks.PACKED_ICE, Vegetation.NONE, 0f));
		put("beach", new SurfacePalette(SA, Blocks.SANDSTONE, SA, S, 3, SPECIAL_NONE, false, true, Vegetation.NONE, 0f));
		put("snowy_beach", new SurfacePalette(SA, Blocks.SANDSTONE, SA, S, 3, SPECIAL_NONE, true, true, Vegetation.NONE, 0f));
		put("desert", new SurfacePalette(SA, Blocks.SANDSTONE, SA, Blocks.SANDSTONE, 4, SPECIAL_NONE, false, false, Vegetation.CACTUS, 0.6f));
		put("stony_shore", p(S, S, GR, S, Vegetation.NONE, 0f));
		put("mushroom_fields", p(Blocks.MYCELIUM, D, GR, S, Vegetation.MUSHROOM, 0.5f));
		put("badlands", new SurfacePalette(Blocks.RED_SAND, Blocks.TERRACOTTA, Blocks.RED_SAND, Blocks.TERRACOTTA, 2, SPECIAL_BADLANDS, false, false, Vegetation.NONE, 0f));
		put("eroded_badlands", new SurfacePalette(Blocks.RED_SAND, Blocks.TERRACOTTA, Blocks.RED_SAND, Blocks.TERRACOTTA, 2, SPECIAL_BADLANDS, false, false, Vegetation.NONE, 0f));
		put("wooded_badlands", new SurfacePalette(Blocks.COARSE_DIRT, Blocks.TERRACOTTA, Blocks.RED_SAND, Blocks.TERRACOTTA, 2, SPECIAL_BADLANDS, false, false, Vegetation.OAK, 2f));
		put("river", new SurfacePalette(G, D, SA, S, 3, SPECIAL_NONE, false, true, Vegetation.NONE, 0f));
		put("frozen_river", new SurfacePalette(Blocks.SNOW_BLOCK, D, GR, S, 3, SPECIAL_NONE, true, true, Vegetation.NONE, 0f));
		put("ocean", new SurfacePalette(SA, SA, GR, S, 3, SPECIAL_NONE, false, true, Vegetation.NONE, 0f));
		put("deep_ocean", new SurfacePalette(SA, SA, GR, S, 3, SPECIAL_NONE, false, true, Vegetation.NONE, 0f));
		put("cold_ocean", new SurfacePalette(SA, SA, GR, S, 3, SPECIAL_NONE, false, true, Vegetation.NONE, 0f));
		put("deep_cold_ocean", new SurfacePalette(SA, SA, GR, S, 3, SPECIAL_NONE, false, true, Vegetation.NONE, 0f));
		put("lukewarm_ocean", new SurfacePalette(SA, SA, SA, S, 3, SPECIAL_NONE, false, true, Vegetation.NONE, 0f));
		put("deep_lukewarm_ocean", new SurfacePalette(SA, SA, SA, S, 3, SPECIAL_NONE, false, true, Vegetation.NONE, 0f));
		put("warm_ocean", new SurfacePalette(SA, SA, SA, S, 3, SPECIAL_NONE, false, true, Vegetation.NONE, 0f));
		put("frozen_ocean", new SurfacePalette(SA, SA, GR, S, 3, SPECIAL_NONE, true, true, Vegetation.NONE, 0f));
		put("deep_frozen_ocean", new SurfacePalette(SA, SA, GR, S, 3, SPECIAL_NONE, true, true, Vegetation.NONE, 0f));
		// nether / end
		put("nether_wastes", new SurfacePalette(Blocks.NETHERRACK, Blocks.NETHERRACK, Blocks.NETHERRACK, Blocks.NETHERRACK, 1, SPECIAL_NONE, false, false, Vegetation.NONE, 0f));
		put("crimson_forest", new SurfacePalette(Blocks.CRIMSON_NYLIUM, Blocks.NETHERRACK, Blocks.NETHERRACK, Blocks.NETHERRACK, 1, SPECIAL_NONE, false, false, Vegetation.NONE, 0f));
		put("warped_forest", new SurfacePalette(Blocks.WARPED_NYLIUM, Blocks.NETHERRACK, Blocks.NETHERRACK, Blocks.NETHERRACK, 1, SPECIAL_NONE, false, false, Vegetation.NONE, 0f));
		put("soul_sand_valley", new SurfacePalette(Blocks.SOUL_SAND, Blocks.SOUL_SOIL, Blocks.SOUL_SAND, Blocks.SOUL_SOIL, 1, SPECIAL_NONE, false, false, Vegetation.NONE, 0f));
		put("basalt_deltas", new SurfacePalette(Blocks.BASALT, Blocks.BLACKSTONE, Blocks.BASALT, Blocks.BLACKSTONE, 1, SPECIAL_NONE, false, false, Vegetation.NONE, 0f));
		put("the_end", new SurfacePalette(Blocks.END_STONE, Blocks.END_STONE, Blocks.END_STONE, Blocks.END_STONE, 1, SPECIAL_NONE, false, false, Vegetation.NONE, 0f));
		put("end_highlands", new SurfacePalette(Blocks.END_STONE, Blocks.END_STONE, Blocks.END_STONE, Blocks.END_STONE, 1, SPECIAL_NONE, false, false, Vegetation.CHORUS, 0.4f));
		put("end_midlands", new SurfacePalette(Blocks.END_STONE, Blocks.END_STONE, Blocks.END_STONE, Blocks.END_STONE, 1, SPECIAL_NONE, false, false, Vegetation.NONE, 0f));
		put("small_end_islands", new SurfacePalette(Blocks.END_STONE, Blocks.END_STONE, Blocks.END_STONE, Blocks.END_STONE, 1, SPECIAL_NONE, false, false, Vegetation.NONE, 0f));
		put("end_barrens", new SurfacePalette(Blocks.END_STONE, Blocks.END_STONE, Blocks.END_STONE, Blocks.END_STONE, 1, SPECIAL_NONE, false, false, Vegetation.NONE, 0f));
		built = true;
	}

	public static SurfacePalette of(Holder<Biome> biome) {
		if (!built) {
			build();
		}
		Object key = biome.unwrapKey().map(k -> (Object) k.identifier()).orElse(biome);
		SurfacePalette p = CACHE.get(key);
		if (p != null) {
			return p;
		}
		String path = biome.unwrapKey().map(k -> k.identifier().getPath()).orElse("");
		boolean vanilla = biome.unwrapKey().map(k -> k.identifier().getNamespace().equals("minecraft")).orElse(false);
		p = LEARNED.get(key);
		if (p == null && vanilla) {
			p = TABLE.get(path);
			if (p == null) {
				p = guess(path, biome.value());
			}
		}
		if (p == null) {
			// a modded biome: name/temperature guess until exact generation has seen it (BiomeLearning)
			p = guess(path, biome.value());
			GUESSED.add(key);
		}
		CACHE.put(key, p);
		return p;
	}

	/** modded / unknown biomes: guess from the name, then from the temperature */
	private static SurfacePalette guess(String path, Biome b) {
		for (String k : new String[] {"badlands", "desert", "beach", "ocean", "river", "jungle", "taiga", "swamp", "savanna", "peaks", "snowy", "forest", "plains"}) {
			if (path.contains(k)) {
				SurfacePalette t = TABLE.get(k.equals("peaks") ? "stony_peaks" : k.equals("snowy") ? "snowy_plains" : k);
				if (t != null) {
					return t;
				}
			}
		}
		float temp = b.getBaseTemperature();
		if (temp < 0.15f) {
			return TABLE.get("snowy_plains");
		}
		if (temp > 1.5f) {
			return TABLE.get("desert");
		}
		return TABLE.get("plains");
	}

	// ---- badlands clay bands, exact (vanilla's own band table, seeded) ----
	private static MethodHandle getBand;

	static int band(SurfaceSystem surface, int x, int y, int z) {
		try {
			if (getBand == null) {
				Method m = SurfaceSystem.class.getDeclaredMethod("getBand", int.class, int.class, int.class);
				m.setAccessible(true);
				getBand = MethodHandles.lookup().unreflect(m);
			}
			BlockState s = (BlockState) getBand.invoke(surface, x, y, z);
			return MaterialRegistry.get().idOf(s);
		} catch (Throwable t) {
			return MaterialRegistry.get().idOf(Blocks.TERRACOTTA.defaultBlockState());
		}
	}
}
