package dev.extremehorizons.gen.exact;

import dev.extremehorizons.gen.SeedContext;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.structures.JigsawStructure;
import org.jspecify.annotations.Nullable;

/**
 * Where the dimension's surface structures will be (villages, outposts, temples, mansions, ruined portals, ... from
 * the game and any datapack or mod), found with the server's own placement rules: each structure set's spread grid,
 * frequency and exclusion zones, then the biome the start chunk would have. Seed generation cannot draw structures;
 * exact generation of the tiles around these sites does, with the real terrain under them.
 * A site found here may still fail the structure's own terrain checks: that costs one tile of exact generation.
 */
public final class StructureScout {
	/**
	 * a possible structure start: its chunk, how many chunks around it the structure may reach, and how visible it
	 * is from afar (0 = big jigsaw structures like villages, 1 = other land structures, 2 = under water)
	 */
	public record Site(int cx, int cz, int reachChunks, String name, int visibility) {
	}

	private final ChunkGeneratorStructureState state;
	private final @Nullable SeedContext seed;
	private final int seaLevel;

	public StructureScout(ServerLevel level, @Nullable SeedContext seed) {
		this.state = level.getChunkSource().getGeneratorState();
		this.seed = seed;
		this.seaLevel = level.getSeaLevel();
	}

	/** surface structure sites within radius chunks of (centreCx, centreCz), nearest first (any thread but the server's) */
	public List<Site> scan(int centreCx, int centreCz, int radius) {
		List<Site> out = new ArrayList<>();
		long seedValue = state.getLevelSeed();
		for (Holder<StructureSet> set : state.possibleStructureSets()) {
			if (!(set.value().placement() instanceof RandomSpreadStructurePlacement rs)) {
				continue; // concentric rings: strongholds, underground
			}
			List<Holder<Structure>> surface = new ArrayList<>();
			for (StructureSet.StructureSelectionEntry e : set.value().structures()) {
				if (e.structure().value().step() == GenerationStep.Decoration.SURFACE_STRUCTURES) {
					surface.add(e.structure());
				}
			}
			if (surface.isEmpty()) {
				continue;
			}
			boolean jigsaw = surface.stream().anyMatch(s -> s.value() instanceof JigsawStructure);
			String name = set.unwrapKey().map(k -> k.identifier().getPath()).orElse("?");
			int spacing = rs.spacing();
			int g0x = Math.floorDiv(centreCx - radius, spacing), g1x = Math.floorDiv(centreCx + radius, spacing);
			int g0z = Math.floorDiv(centreCz - radius, spacing), g1z = Math.floorDiv(centreCz + radius, spacing);
			for (int gz = g0z; gz <= g1z; gz++) {
				for (int gx = g0x; gx <= g1x; gx++) {
					ChunkPos p = rs.getPotentialStructureChunk(seedValue, gx * spacing, gz * spacing);
					long dx = p.x() - centreCx, dz = p.z() - centreCz;
					if (dx * dx + dz * dz > (long) radius * radius) {
						continue;
					}
					if (!rs.isStructureChunk(state, p.x(), p.z())) {
						continue;
					}
					int h = biomeAllows(surface, p);
					if (h == Integer.MIN_VALUE) {
						continue;
					}
					int vis = h < seaLevel - 2 ? 2 : jigsaw ? 0 : 1;
					out.add(new Site(p.x(), p.z(), jigsaw ? 6 : 2, name, vis));
				}
			}
		}
		// the most visible first (a village 2 km away beats a shipwreck next door), nearest first within a class
		out.sort((a, b) -> a.visibility != b.visibility ? Integer.compare(a.visibility, b.visibility)
			: Long.compare(dist2(a, centreCx, centreCz), dist2(b, centreCx, centreCz)));
		return out;
	}

	private static long dist2(Site s, int cx, int cz) {
		long dx = s.cx - cx, dz = s.cz - cz;
		return dx * dx + dz * dz;
	}

	/**
	 * the surface height at the start chunk's centre when its biome there is one some structure of the set may start
	 * in, else Integer.MIN_VALUE
	 */
	private int biomeAllows(List<Holder<Structure>> structures, ChunkPos p) {
		if (seed == null) {
			return seaLevel;
		}
		SeedContext.ColumnSampler s = seed.sampler();
		s.setSampleSpacing(64);
		int x = p.getMiddleBlockX(), z = p.getMiddleBlockZ();
		int h = s.surface(x, z, 4);
		Holder<Biome> b = s.biome(x, Math.max(h, seaLevel - 1), z);
		for (Holder<Structure> st : structures) {
			if (st.value().biomes().contains(b)) {
				return h;
			}
		}
		return Integer.MIN_VALUE;
	}
}
