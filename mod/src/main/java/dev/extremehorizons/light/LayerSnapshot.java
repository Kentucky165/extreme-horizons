package dev.extremehorizons.light;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.ObjectCollection;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.chunk.DataLayer;
import org.jspecify.annotations.Nullable;

/**
 * An immutable copy of a light engine's section map (section -> light data), kept per chunk column so the next copy
 * shares every column whose light did not change.
 * <p>
 * The light engine publishes a copy of its working map for readers (rendering, Sodium's chunk meshing) whenever any
 * light changed - on the client once a frame while chunks load or blocks change. Vanilla copies the whole map: with Big
 * Globe's 2048-block-tall chunks that is ~100k sections, ~3 MB per light layer, 2-8 ms of the render thread per frame
 * and as much garbage. Here a copy costs the column table (one entry per loaded chunk) plus the columns that changed.
 * <p>
 * Read-only: the light engine only calls {@link #get(long)} / {@link #containsKey(long)} on its published copy. The
 * light data objects are shared exactly as in vanilla's shallow copy (the engine never writes into a published one, it
 * copies a section's data before its first write after publishing).
 */
public final class LayerSnapshot extends Long2ObjectOpenHashMap<DataLayer> {
	static final LayerSnapshot EMPTY = new LayerSnapshot(new Long2ObjectOpenHashMap<>(), 0);

	/** one chunk column's sections, index = section y - base; never changed once part of a snapshot */
	record Column(int base, @Nullable DataLayer[] layers, int count) {
	}

	private final Long2ObjectOpenHashMap<Column> columns;
	private final int count;
	/** the whole map as a plain one, made on demand for iteration (nothing in the game iterates it) */
	private volatile @Nullable Long2ObjectOpenHashMap<DataLayer> flat;

	private LayerSnapshot(Long2ObjectOpenHashMap<Column> columns, int count) {
		super(0);
		this.columns = columns;
		this.count = count;
	}

	@Override
	public @Nullable DataLayer get(long k) {
		Column c = columns.get(SectionPos.getZeroNode(k));
		if (c == null) {
			return null;
		}
		int i = SectionPos.y(k) - c.base;
		return i >= 0 && i < c.layers.length ? c.layers[i] : null;
	}

	@Override
	public boolean containsKey(long k) {
		return get(k) != null;
	}

	@Override
	public DataLayer getOrDefault(long k, DataLayer defaultValue) {
		DataLayer v = get(k);
		return v != null ? v : defaultValue;
	}

	@Override
	public int size() {
		return count;
	}

	@Override
	public boolean isEmpty() {
		return count == 0;
	}

	@Override
	public LayerSnapshot clone() {
		return this; // immutable
	}

	private Long2ObjectOpenHashMap<DataLayer> flat() {
		Long2ObjectOpenHashMap<DataLayer> f = flat;
		if (f == null) {
			f = new Long2ObjectOpenHashMap<>(count);
			for (var e : columns.long2ObjectEntrySet()) {
				int x = SectionPos.x(e.getLongKey()), z = SectionPos.z(e.getLongKey());
				Column c = e.getValue();
				for (int i = 0; i < c.layers.length; i++) {
					if (c.layers[i] != null) {
						f.put(SectionPos.asLong(x, c.base + i, z), c.layers[i]);
					}
				}
			}
			flat = f;
		}
		return f;
	}

	@Override
	public LongSet keySet() {
		return flat().keySet();
	}

	@Override
	public ObjectCollection<DataLayer> values() {
		return flat().values();
	}

	@Override
	public FastEntrySet<DataLayer> long2ObjectEntrySet() {
		return flat().long2ObjectEntrySet();
	}

	/** the next snapshot: this one with the sections in {@code changed} set to their value in {@code source} */
	LayerSnapshot with(LongSet changed, Long2ObjectOpenHashMap<DataLayer> source) {
		Long2ObjectOpenHashMap<Column> cols = columns.clone();
		Long2ObjectOpenHashMap<Builder> touched = new Long2ObjectOpenHashMap<>();
		int n = count;
		LongIterator it = changed.iterator();
		while (it.hasNext()) {
			long k = it.nextLong();
			long col = SectionPos.getZeroNode(k);
			Builder b = touched.get(col);
			if (b == null) {
				b = new Builder(cols.get(col));
				touched.put(col, b);
			}
			DataLayer v = source.get(k);
			DataLayer before = b.set(SectionPos.y(k), v);
			n += (v != null ? 1 : 0) - (before != null ? 1 : 0);
		}
		for (var e : touched.long2ObjectEntrySet()) {
			Column c = e.getValue().build();
			if (c == null) {
				cols.remove(e.getLongKey());
			} else {
				cols.put(e.getLongKey(), c);
			}
		}
		return new LayerSnapshot(cols, n);
	}

	/** a column being changed for the next snapshot (a copy of the old one's array) */
	private static final class Builder {
		int base;
		@Nullable DataLayer[] layers;
		int count;

		Builder(@Nullable Column old) {
			if (old != null) {
				base = old.base;
				layers = old.layers.clone();
				count = old.count;
			} else {
				layers = new DataLayer[0];
			}
		}

		@Nullable DataLayer set(int y, @Nullable DataLayer v) {
			int i = y - base;
			if (i < 0 || i >= layers.length) {
				if (v == null) {
					return null;
				}
				if (layers.length == 0) {
					base = y;
					layers = new DataLayer[1];
				} else {
					int lo = Math.min(base, y), hi = Math.max(base + layers.length - 1, y);
					DataLayer[] grown = new DataLayer[hi - lo + 1];
					System.arraycopy(layers, 0, grown, base - lo, layers.length);
					layers = grown;
					base = lo;
				}
				i = y - base;
			}
			DataLayer before = layers[i];
			layers[i] = v;
			count += (v != null ? 1 : 0) - (before != null ? 1 : 0);
			return before;
		}

		@Nullable Column build() {
			return count == 0 ? null : new Column(base, layers, count);
		}
	}
}
