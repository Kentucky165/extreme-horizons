package dev.extremehorizons.gen.exact;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.Map;
import java.util.function.LongFunction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.ticks.ProtoChunkTicks;
import org.jspecify.annotations.Nullable;

/**
 * The proto chunks of one generation tile: a square of {@code size} x {@code size} chunks starting at (x0, z0). Chunks
 * outside it are blank stand-ins, created on demand (carvers ask for the biome of chunks up to 8 away, features read
 * across the border); each stand-in is its own object because chunks cache their carver biome.
 */
public final class TileChunks {
	final ServerLevel level;
	final int x0, z0, size;
	final ProtoChunk[] chunks;
	/** per tile chunk: something was written into it through a LodGenRegion */
	final boolean[] dirty;
	private final Long2ObjectOpenHashMap<ProtoChunk> outside = new Long2ObjectOpenHashMap<>();
	/** structure starts of any chunk (null: structures off) */
	private final @Nullable LongFunction<Map<Structure, StructureStart>> starts;

	TileChunks(ServerLevel level, int x0, int z0, int size, @Nullable LongFunction<Map<Structure, StructureStart>> starts) {
		this.level = level;
		this.starts = starts;
		this.x0 = x0;
		this.z0 = z0;
		this.size = size;
		this.chunks = new ProtoChunk[size * size];
		this.dirty = new boolean[size * size];
		for (int j = 0; j < size; j++) {
			for (int i = 0; i < size; i++) {
				chunks[j * size + i] = blank(x0 + i, z0 + j);
			}
		}
	}

	private ProtoChunk blank(int cx, int cz) {
		ProtoChunk c = new ProtoChunk(new ChunkPos(cx, cz), UpgradeData.EMPTY, level, level.palettedContainerFactory(), null);
		if (starts != null) {
			// structure pieces are placed from the chunk holding the start, up to 8 chunks away
			c.setAllStarts(starts.apply(ChunkPos.pack(cx, cz)));
		}
		return c;
	}

	void markDirty(int cx, int cz) {
		int i = cx - x0, j = cz - z0;
		if (i >= 0 && j >= 0 && i < size && j < size) {
			dirty[j * size + i] = true;
		}
	}

	public @Nullable ProtoChunk get(int cx, int cz) {
		int i = cx - x0, j = cz - z0;
		if (i < 0 || j < 0 || i >= size || j >= size) {
			return null;
		}
		return chunks[j * size + i];
	}

	/**
	 * Stand-ins far from the tile (carvers ask for the biome of chunks 8 away, structures for their starts) share one
	 * array of empty sections, so the few hundred a tile needs cost a ChunkAccess object each. The ones next to the
	 * tile get their own: features read across the border through BulkSectionAccess, which locks every section it
	 * touches - a shared section would be locked twice and the chunk's remaining features lost.
	 */
	ProtoChunk outside(int cx, int cz) {
		return outside.computeIfAbsent(ChunkPos.pack(cx, cz), k -> {
			int dx = Math.max(x0 - cx, cx - (x0 + size - 1)), dz = Math.max(z0 - cz, cz - (z0 + size - 1));
			if (Math.max(dx, dz) <= 2) {
				return blank(cx, cz);
			}
			ProtoChunk c = new ProtoChunk(new ChunkPos(cx, cz), UpgradeData.EMPTY, emptySections(level), new ProtoChunkTicks<>(),
				new ProtoChunkTicks<>(), level, level.palettedContainerFactory(), null);
			if (starts != null) {
				c.setAllStarts(starts.apply(k));
			}
			return c;
		});
	}

	private static volatile LevelChunkSection[] empty;
	private static volatile ServerLevel emptyFor;

	private static LevelChunkSection[] emptySections(ServerLevel level) {
		LevelChunkSection[] e = empty;
		if (e == null || emptyFor != level) {
			e = new LevelChunkSection[level.getSectionsCount()];
			for (int i = 0; i < e.length; i++) {
				e[i] = new LevelChunkSection(level.palettedContainerFactory());
			}
			empty = e;
			emptyFor = level;
		}
		return e;
	}
}
