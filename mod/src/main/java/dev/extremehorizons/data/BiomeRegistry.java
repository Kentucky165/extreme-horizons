package dev.extremehorizons.data;

import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;

/**
 * Biome -> 8-bit index used in voxels, plus the tint colours the GPU needs (grass, foliage, water, dry foliage). Keyed by registry key so the server's
 * (seed generation) and the client's (received chunks) holders of the same biome share one index.
 * Index 0 is "unknown" (plains-like colours).
 */
public final class BiomeRegistry {
	public static final int MAX = 256;
	/** vanilla's dry foliage colour where a biome has none of its own (unknown biome, tint entries) */
	private static final int DRY_FOLIAGE_DEFAULT = net.minecraft.world.level.DryFoliageColor.FOLIAGE_DRY_DEFAULT & 0xFFFFFF;
	private static final BiomeRegistry INSTANCE = new BiomeRegistry();

	private final ConcurrentHashMap<Object, Integer> ids = new ConcurrentHashMap<>();
	private final int[] grass = new int[MAX];
	private final int[] foliage = new int[MAX];
	private final int[] water = new int[MAX];
	/** leaf litter's tint (Biome.getDryFoliageColor) */
	private final int[] dryFoliage = new int[MAX];
	private final float[] temperature = new float[MAX];
	private final String[] names = new String[MAX];
	/**
	 * R128: per index the first index with the same four colours (grass, foliage, water, dry foliage) - every LOD shader
	 * reads a biome only through those (lod.fsh tintOf, DhProgram eh_tint), so a voxel drawn with either looks the same
	 * to the bit. The mesher writes this one into its quads (GreedyMesher.canonBiomes): faces of ocean and deep ocean,
	 * plains and sunflower plains... merge into one quad where they meet. Fixed once set (an index's colours never change)
	 */
	private final int[] canon = new int[MAX];
	/**
	 * the same for water: the first index with the same WATER colour (all water reads is biomes[b].z). Far sea voxels
	 * carry whatever biome their column sampled - frozen and deep frozen ocean (other grass), plains and forest at the
	 * coasts (the ocean's water colour): their sea was cut into faces 1-3 voxels big at the far levels
	 */
	private final int[] canonWater = new int[MAX];
	/** the same by grass colour alone, by foliage colour alone, by dry foliage colour alone */
	private final int[] canonGrass = new int[MAX], canonFoliage = new int[MAX], canonDry = new int[MAX];
	private volatile int count = 1;
	private volatile int version;

	private BiomeRegistry() {
		grass[0] = 0x91BD59;
		foliage[0] = 0x77AB2F;
		water[0] = 0x3F76E4;
		dryFoliage[0] = DRY_FOLIAGE_DEFAULT;
		temperature[0] = 0.8f;
		names[0] = "unknown";
	}

	public static BiomeRegistry get() {
		return INSTANCE;
	}

	/** registry name of an index ("unknown" for 0) */
	public String nameOf(int index) {
		String n = index >= 0 && index < MAX ? names[index] : null;
		return n == null ? "unknown" : n;
	}

	public int indexOf(Holder<Biome> biome) {
		Object key = biome.unwrapKey().map(k -> (Object) k.identifier()).orElse(biome.value());
		Integer i = ids.get(key);
		return i != null ? i : register(key, biome);
	}

	private synchronized int register(Object key, Holder<Biome> holder) {
		Integer i = ids.get(key);
		if (i != null) {
			return i;
		}
		if (count >= MAX) {
			ids.put(key, 0);
			return 0;
		}
		int id = count;
		Biome b = holder.value();
		try {
			grass[id] = b.getGrassColor(0, 0) & 0xFFFFFF;
			foliage[id] = b.getFoliageColor() & 0xFFFFFF;
			water[id] = b.getWaterColor() & 0xFFFFFF;
			dryFoliage[id] = b.getDryFoliageColor() & 0xFFFFFF;
		} catch (RuntimeException e) {
			grass[id] = grass[0];
			foliage[id] = foliage[0];
			water[id] = water[0];
			dryFoliage[id] = dryFoliage[0];
		}
		temperature[id] = b.getBaseTemperature();
		names[id] = holder.unwrapKey().map(ResourceKey::identifier).map(Object::toString).orElse("?");
		canon[id] = sameColours(id);
		canonWater[id] = sameWater(id);
		canonGrass[id] = sameOne(grass, canonGrass, id);
		canonFoliage[id] = sameOne(foliage, canonFoliage, id);
		canonDry[id] = sameOne(dryFoliage, canonDry, id);
		ids.put(key, id);
		count = id + 1;
		version++;
		return id;
	}

	/** colour entries (worlds that tint by position, not biome: Big Globe), by quantised grass, foliage and water colour */
	private final ConcurrentHashMap<Long, Integer> tints = new ConcurrentHashMap<>();
	/** the table full: a colour's nearest entry, found once */
	private final ConcurrentHashMap<Long, Integer> nearest = new ConcurrentHashMap<>();
	/** tint entries may use the table up to here; the rest stays for real biomes */
	private static final int TINT_LIMIT = MAX - 48;
	public static final String TINT_PREFIX = "eh-tint:";

	/**
	 * An index whose colours are these (grass, foliage, water as 0xRRGGBB), each channel snapped to the middle of a
	 * 16-step cell (at most 8 off): colours in the same cells share an entry, and the entry's name (its snapped colours)
	 * is the same every session, so saved LODs find it again. Past the limit the nearest entry is used.
	 */
	public int tint(int grass, int foliage, int water) {
		return tint(grass, foliage, water, dev.extremehorizons.core.EhConfig.get().tintStep);
	}

	/** with its own cell width (far LOD levels: coarser cells, bigger merged faces) */
	public int tint(int grass, int foliage, int water, int step) {
		int shift = Integer.numberOfTrailingZeros(Math.max(16, Integer.highestOneBit(Math.min(64, step))));
		long key = (long) shift << 40 | (long) quant(grass, shift) << 24 | (long) quant(foliage, shift) << 12 | quant(water, shift);
		Integer i = tints.get(key);
		if (i == null) {
			i = nearest.get(key);
		}
		return i != null ? i : registerTint(key, grass, foliage, water);
	}

	/** a tint entry by its name (saved LODs), 0 when the name is not one */
	public int tintByName(String name) {
		if (!name.startsWith(TINT_PREFIX)) {
			return 0;
		}
		try {
			String[] p = name.substring(TINT_PREFIX.length()).split("-");
			int step = p.length > 3 ? Integer.parseInt(p[3]) : 16;
			return tint(Integer.parseInt(p[0], 16), Integer.parseInt(p[1], 16), Integer.parseInt(p[2], 16), step);
		} catch (RuntimeException e) {
			return 0;
		}
	}

	/**
	 * a colour's cells (2^shift wide per channel, 4 bits per channel). Only the channel's own top 8 - shift bits: with
	 * wider cells (32, 64) a 4-bit mask also took the next channel's low bits, and an odd green made blue 255 (the far
	 * canopy and grass came out light blue in patches)
	 */
	private static int quant(int rgb, int shift) {
		int m = (1 << (8 - shift)) - 1;
		return ((rgb >> (16 + shift)) & m) << 8 | ((rgb >> (8 + shift)) & m) << 4 | ((rgb >> shift) & m);
	}

	/** the middle of a quantised cell, as 0xRRGGBB */
	private static int unquant(int q, int shift) {
		int step = 1 << shift, half = step / 2;
		return Math.min(255, ((q >> 8) & 15) * step + half) << 16 | Math.min(255, ((q >> 4) & 15) * step + half) << 8 | Math.min(255, (q & 15) * step + half);
	}

	/**
	 * A new cell: the entry keeps the colours that opened it, not the cell's middle. The middle was up to half a cell off
	 * (16-wide cells: red 0x50 became 0x58, blue 0x2D 0x28 - Big Globe's foliage 10% redder and bluer-less in the LODs
	 * than in the real chunks next to them). Big Globe's colours change slowly across the land, so the first colour of a
	 * cell is the one of the area around it
	 */
	private synchronized int registerTint(long key, int grassRgb, int foliageRgb, int waterRgb) {
		Integer i = tints.get(key);
		if (i == null) {
			i = nearest.get(key);
		}
		if (i != null) {
			return i;
		}
		int qg = (int) (key >> 24) & 4095, qf = (int) (key >> 12) & 4095, qw = (int) key & 4095, shift = (int) (key >> 40);
		if (count >= TINT_LIMIT) {
			// full: the nearest existing entry
			int best = 0;
			long bestD = Long.MAX_VALUE;
			for (var e : tints.entrySet()) {
				long k = e.getKey();
				int ks = (int) (k >> 40);
				// compare in colour space: cells of different widths
				long d = rgbDist(unquant((int) (k >> 24) & 4095, ks), unquant(qg, shift)) * 4L + rgbDist(unquant((int) (k >> 12) & 4095, ks), unquant(qf, shift)) * 2L
					+ rgbDist(unquant((int) k & 4095, ks), unquant(qw, shift));
				if (d < bestD) {
					bestD = d;
					best = e.getValue();
				}
			}
			// remembered: every later sample of this colour finds it without the scan. Not remembered, each one scanned
			// the whole table inside this lock - in a long-played Big Globe world (the table full) the LOD workers
			// queued here and a node took ~1.1 s instead of ~0.1 (the far LODs stayed coarse for minutes)
			nearest.put(key, best);
			return best;
		}
		int id = count;
		grass[id] = grassRgb & 0xFFFFFF;
		foliage[id] = foliageRgb & 0xFFFFFF;
		water[id] = waterRgb & 0xFFFFFF;
		dryFoliage[id] = DRY_FOLIAGE_DEFAULT; // not part of the entry's colours: vanilla's default
		temperature[id] = 0.8f;
		names[id] = String.format(java.util.Locale.ROOT, "%s%06x-%06x-%06x-%d", TINT_PREFIX, grass[id], foliage[id], water[id], 1 << shift);
		canon[id] = sameColours(id);
		canonWater[id] = sameWater(id);
		canonGrass[id] = sameOne(grass, canonGrass, id);
		canonFoliage[id] = sameOne(foliage, canonFoliage, id);
		canonDry[id] = sameOne(dryFoliage, canonDry, id);
		tints.put(key, id);
		count = id + 1;
		version++;
		return id;
	}

	/** the first index (lowest) whose four colours equal index id's (id itself when none does) */
	private int sameColours(int id) {
		for (int j = 0; j < id; j++) {
			if (grass[j] == grass[id] && foliage[j] == foliage[id] && water[j] == water[id] && dryFoliage[j] == dryFoliage[id]) {
				return canon[j];
			}
		}
		return id;
	}

	private int sameWater(int id) {
		for (int j = 0; j < id; j++) {
			if (water[j] == water[id]) {
				return canonWater[j];
			}
		}
		return id;
	}

	private static int sameOne(int[] colour, int[] table, int id) {
		for (int j = 0; j < id; j++) {
			if (colour[j] == colour[id]) {
				return table[j];
			}
		}
		return id;
	}

	public int[] canonGrassTable() {
		return canonGrass;
	}

	public int[] canonFoliageTable() {
		return canonFoliage;
	}

	public int[] canonDryTable() {
		return canonDry;
	}

	/** index -> the first index with the same water colour (water voxels) */
	public int[] canonWaterTable() {
		return canonWater;
	}

	/** index -> the first index with the same colours (see canon); read without a lock: entries below count are final */
	public int[] canonTable() {
		return canon;
	}

	private static long rgbDist(int a, int b) {
		long d = 0;
		for (int s = 0; s < 24; s += 8) {
			int x = ((a >> s) & 255) - ((b >> s) & 255);
			d += (long) x * x;
		}
		return d;
	}

	public int count() {
		return count;
	}

	public int version() {
		return version;
	}

	public int grass(int i) {
		return grass[i];
	}

	public int foliage(int i) {
		return foliage[i];
	}

	public int water(int i) {
		return water[i];
	}

	public int dryFoliage(int i) {
		return dryFoliage[i];
	}

	public String name(int i) {
		return names[i];
	}
}
