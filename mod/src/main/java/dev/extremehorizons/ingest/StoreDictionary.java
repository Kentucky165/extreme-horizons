package dev.extremehorizons.ingest;

import dev.extremehorizons.ExtremeHorizons;
import dev.extremehorizons.data.BiomeRegistry;
import dev.extremehorizons.data.MaterialRegistry;
import dev.extremehorizons.data.Voxel;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

/**
 * Material and biome ids are handed out at runtime in the order blocks and biomes are first met, so they differ from
 * one session to the next. Stored chunks therefore use the store's own ids, defined by name in materials.txt /
 * biomes.txt next to the region files, and are translated when written and read. Reading re-classifies by name, so
 * a change in how a block is drawn (grass that used to become a cube) applies to old data too.
 */
public final class StoreDictionary {
	private final Path materialsFile, biomesFile;
	private final Object2IntOpenHashMap<String> materialIds = new Object2IntOpenHashMap<>(), biomeIds = new Object2IntOpenHashMap<>();
	private final List<String> materialNames = new ArrayList<>(), biomeNames = new ArrayList<>();
	/** runtime -> stored, stored -> runtime (current session) */
	private final Int2IntOpenHashMap matOut = new Int2IntOpenHashMap(), matIn = new Int2IntOpenHashMap();
	private final Int2IntOpenHashMap bioOut = new Int2IntOpenHashMap(), bioIn = new Int2IntOpenHashMap();
	// the same lookups without the lock (value + 1, 0 = not looked up yet; a mapping never changes once made): every
	// saved quad and stored voxel goes through them, from 16 LOD workers at once - the lock was most of a read
	private final int[] matOutFast = new int[Voxel.MATERIAL_MASK + 1], matInFast = new int[Voxel.MATERIAL_MASK + 1];
	private final int[] bioOutFast = new int[256], bioInFast = new int[256];

	public StoreDictionary(Path dir) {
		materialsFile = dir.resolve("materials.txt");
		biomesFile = dir.resolve("biomes.txt");
		load(materialsFile, materialNames, materialIds);
		load(biomesFile, biomeNames, biomeIds);
		matOut.defaultReturnValue(-1);
		matIn.defaultReturnValue(-1);
		bioOut.defaultReturnValue(-1);
		bioIn.defaultReturnValue(-1);
	}

	/** a store written before the dictionary existed: its ids are meaningless now */
	static boolean exists(Path dir) {
		return Files.exists(dir.resolve("materials.txt"));
	}

	static void create(Path dir) throws IOException {
		Path f = dir.resolve("materials.txt");
		if (!Files.exists(f)) {
			Files.writeString(f, "", StandardCharsets.UTF_8);
		}
	}

	private static void load(Path f, List<String> names, Object2IntOpenHashMap<String> ids) {
		names.add("");
		ids.put("", 0);
		if (!Files.exists(f)) {
			return;
		}
		try {
			for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
				if (line.isBlank()) {
					continue;
				}
				ids.put(line, names.size());
				names.add(line);
			}
		} catch (IOException e) {
			ExtremeHorizons.LOG.warn("cannot read {}", f, e);
		}
	}

	private int add(Path f, List<String> names, Object2IntOpenHashMap<String> ids, String name) {
		int id = ids.getOrDefault(name, -1);
		if (id >= 0) {
			return id;
		}
		id = names.size();
		names.add(name);
		ids.put(name, id);
		try {
			Files.writeString(f, name + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		} catch (IOException e) {
			ExtremeHorizons.LOG.warn("cannot write {}", f, e);
		}
		return id;
	}

	// ------------------------------------------------------------------ names

	private static String materialName(int runtimeId) {
		BlockState s = MaterialRegistry.get().stateOf(runtimeId);
		StringBuilder n = new StringBuilder(BuiltInRegistries.BLOCK.getKey(s.getBlock()).toString());
		if (s.hasProperty(BlockStateProperties.AXIS)) {
			n.append("|axis=").append(s.getValue(BlockStateProperties.AXIS).getSerializedName());
		}
		// (chorus: its joined sides are its shape also where it is a cube - the coarse stand-in; a flower dead or alive)
		if (MaterialRegistry.get().classOf(runtimeId) == MaterialRegistry.CLASS_PLANT || s.getBlock() instanceof net.minecraft.world.level.block.ChorusPlantBlock
			|| s.is(net.minecraft.world.level.block.Blocks.CHORUS_FLOWER)) {
			// plants keep the properties that change their look (MaterialRegistry.canonical: the walls a vine or lichen
			// is on, half, age...): by name. Without them a vine read back as a vine on no wall - nothing - and every
			// saved LOD with one was thrown away
			BlockState d = s.getBlock().defaultBlockState();
			for (net.minecraft.world.level.block.state.properties.Property<?> pr : s.getProperties()) {
				if (pr != BlockStateProperties.AXIS && pr != BlockStateProperties.SNOWY && !s.getValue(pr).equals(d.getValue(pr))) {
					n.append('|').append(pr.getName()).append('=').append(valueName(s, pr));
				}
			}
		}
		if (s.hasProperty(BlockStateProperties.SNOWY) && s.getValue(BlockStateProperties.SNOWY)) {
			n.append("|snowy");
		}
		if (MaterialRegistry.get().isSnowTop(runtimeId)) {
			n.append("|snowtop"); // a block with thin snow folded into it (SnowTops): its own id, the same state
		}
		return n.toString();
	}

	private static <T extends Comparable<T>> String valueName(BlockState s, net.minecraft.world.level.block.state.properties.Property<T> pr) {
		return pr.getName(s.getValue(pr));
	}

	private static <T extends Comparable<T>> BlockState withValue(BlockState s, net.minecraft.world.level.block.state.properties.Property<T> pr, String v) {
		var val = pr.getValue(v);
		return val.isPresent() ? s.setValue(pr, val.get()) : s;
	}

	private static int materialFromName(String name) {
		String[] p = name.split("\\|");
		Block b = BuiltInRegistries.BLOCK.getValue(Identifier.tryParse(p[0]));
		if (b == null || b == Blocks.AIR) {
			return 0;
		}
		BlockState s = b.defaultBlockState();
		boolean snowTop = false;
		for (int i = 1; i < p.length; i++) {
			if (p[i].equals("snowtop")) {
				snowTop = true;
				continue;
			}
			int eq = p[i].indexOf('=');
			if (eq > 0) {
				var pr = b.getStateDefinition().getProperty(p[i].substring(0, eq));
				if (pr != null) {
					s = withValue(s, pr, p[i].substring(eq + 1));
				}
			} else if (p[i].equals("snowy") && s.hasProperty(BlockStateProperties.SNOWY)) {
				s = s.setValue(BlockStateProperties.SNOWY, true);
			}
		}
		int id = MaterialRegistry.get().idOf(s);
		return snowTop ? MaterialRegistry.get().snowyOf(id) : id;
	}

	/** runtime index of a biome by name (0 when unknown) */
	public static int biomeIndex(String name) {
		return biomeFromName(name);
	}

	private static int biomeFromName(String name) {
		if (name.startsWith(BiomeRegistry.TINT_PREFIX)) {
			return BiomeRegistry.get().tintByName(name);
		}
		var level = Minecraft.getInstance().level;
		if (level == null) {
			return 0;
		}
		var reg = level.registryAccess().lookup(Registries.BIOME).orElse(null);
		Identifier id = Identifier.tryParse(name);
		if (reg == null || id == null) {
			return 0;
		}
		Holder<Biome> h = reg.get(ResourceKey.create(Registries.BIOME, id)).map(x -> (Holder<Biome>) x).orElse(null);
		return h == null ? 0 : BiomeRegistry.get().indexOf(h);
	}

	// ------------------------------------------------------------------ translation

	private int matToStore(int m) {
		int f = matOutFast[m];
		return f != 0 ? f - 1 : matToStoreLocked(m);
	}

	private synchronized int matToStoreLocked(int m) {
		if (m == 0) {
			return 0;
		}
		int s = matOut.get(m);
		if (s < 0) {
			s = add(materialsFile, materialNames, materialIds, materialName(m));
			matOut.put(m, s);
			matIn.put(s, m);
		}
		matOutFast[m] = s + 1;
		return s;
	}

	private int goneLogged;

	private int matFromStore(int s) {
		int f = matInFast[s];
		return f != 0 ? f - 1 : matFromStoreLocked(s);
	}

	private synchronized int matFromStoreLocked(int s) {
		if (s == 0) {
			return 0;
		}
		int m = matIn.get(s);
		if (m < 0) {
			m = s < materialNames.size() ? materialFromName(materialNames.get(s)) : 0;
			matIn.put(s, m);
			if (m == 0 && goneLogged++ < 20) {
				ExtremeHorizons.LOG.info("stored material {} ({}) not known any more", s, s < materialNames.size() ? materialNames.get(s) : "?");
			}
		}
		matInFast[s] = m + 1;
		return m;
	}

	private int bioToStore(int b) {
		int f = bioOutFast[b];
		return f != 0 ? f - 1 : bioToStoreLocked(b);
	}

	private synchronized int bioToStoreLocked(int b) {
		if (b == 0) {
			return 0;
		}
		int s = bioOut.get(b);
		if (s < 0) {
			String name = BiomeRegistry.get().nameOf(b);
			if (biomeIds.getOrDefault(name, -1) < 0 && biomeNames.size() >= 256) {
				return 0; // stored voxels hold 8 bits: a full dictionary stores "unknown" (default colours)
			}
			s = add(biomesFile, biomeNames, biomeIds, name);
			bioOut.put(b, s);
			bioIn.put(s, b);
		}
		bioOutFast[b] = s + 1;
		return s;
	}

	private int bioFromStore(int s) {
		int f = bioInFast[s];
		return f != 0 ? f - 1 : bioFromStoreLocked(s);
	}

	private synchronized int bioFromStoreLocked(int s) {
		if (s == 0) {
			return 0;
		}
		int b = bioIn.get(s);
		if (b < 0) {
			b = s < biomeNames.size() ? biomeFromName(biomeNames.get(s)) : 0;
			bioIn.put(s, b);
		}
		if (Minecraft.getInstance().level != null) {
			bioInFast[s] = b + 1; // (no level: no biome registry yet - looked up again later)
		}
		return b;
	}

	private int out(int v) {
		int m = Voxel.material(v);
		return (v & Voxel.LIGHT_MASK) | matToStore(m) | (bioToStore(Voxel.biome(v)) << Voxel.BIOME_SHIFT);
	}

	private int in(int v) {
		int m = matFromStore(Voxel.material(v));
		int b = m == 0 ? 0 : bioFromStore(Voxel.biome(v));
		// re-applies today's rules: a material that is now air (grass) keeps only its light
		// a stored block that is air now (plants used to be cubes) sits on the surface: open sky
		int sky = m == 0 && Voxel.material(v) != 0 ? 15 : Voxel.sky(v);
		int value = MaterialRegistry.get().voxel(m, b, sky);
		return (value & ~(0xF << Voxel.BLOCK_SHIFT)) | (v & (0xF << Voxel.BLOCK_SHIFT));
	}

	/**
	 * A mesh quad's voxel word (material | biome | light, or water's surface code in the high nibble) in stored ids.
	 * The high byte is kept as it is.
	 */
	public int quadOut(int w) {
		return (w & 0xFF000000) | matToStore(w & Voxel.MATERIAL_MASK) | (bioToStore((w >>> Voxel.BIOME_SHIFT) & 0xFF) << Voxel.BIOME_SHIFT);
	}

	/** a stored quad word back in runtime ids; -1 when its block no longer exists (the mesh is out of date) */
	public int quadIn(int w) {
		int stored = w & Voxel.MATERIAL_MASK;
		int m = matFromStore(stored);
		if (m == 0 && stored != 0) {
			return -1;
		}
		int b = m == 0 ? 0 : bioFromStore((w >>> Voxel.BIOME_SHIFT) & 0xFF);
		return (w & 0xFF000000) | m | (b << Voxel.BIOME_SHIFT);
	}

	/** a copy of {@code c} in stored ids */
	RealChunk toStore(RealChunk c) {
		RealChunk o = new RealChunk(c.cx, c.cz);
		o.stamp = c.stamp;
		o.full = c.full;
		System.arraycopy(c.cut, 0, o.cut, 0, 256);
		for (int i = 0; i < 256; i++) {
			int[] col = c.columns[i];
			if (col == null) {
				continue;
			}
			int[] t = col.clone();
			for (int k = 0; k < t.length; k += 2) {
				t[k] = out(t[k]);
			}
			o.columns[i] = t;
		}
		return o;
	}

	/** {@code c} (just read) back in runtime ids, in place */
	RealChunk fromStore(RealChunk c) {
		for (int[] col : c.columns) {
			if (col == null) {
				continue;
			}
			for (int k = 0; k < col.length; k += 2) {
				col[k] = in(col[k]);
			}
		}
		return c;
	}
}
