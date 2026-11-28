package dev.extremehorizons.light;

import dev.extremehorizons.ExtremeHorizons;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.world.level.chunk.DataLayer;
import org.jspecify.annotations.Nullable;

/**
 * A light engine's working section map that remembers which sections changed since it was last copied, so the copy
 * (the engine publishes one for readers after each batch of light updates) is the previous {@link LayerSnapshot} plus
 * those sections instead of a clone of every section. Only the light engine's own thread uses it.
 */
public final class TrackedLayerMap extends Long2ObjectOpenHashMap<DataLayer> {
	/** harness: compare every snapshot with this map in full (slow) */
	public static volatile boolean verify;
	public static final java.util.concurrent.atomic.AtomicLong snapshots = new java.util.concurrent.atomic.AtomicLong();
	public static final java.util.concurrent.atomic.AtomicLong mismatches = new java.util.concurrent.atomic.AtomicLong();
	public static final java.util.concurrent.atomic.AtomicLong rebuilds = new java.util.concurrent.atomic.AtomicLong();
	/** harness: time spent making snapshots (ns), the slowest one, sections changed in all of them */
	public static final java.util.concurrent.atomic.AtomicLong nanos = new java.util.concurrent.atomic.AtomicLong();
	public static final java.util.concurrent.atomic.AtomicLong maxNanos = new java.util.concurrent.atomic.AtomicLong();
	public static final java.util.concurrent.atomic.AtomicLong changedTotal = new java.util.concurrent.atomic.AtomicLong();

	private final LongOpenHashSet changed = new LongOpenHashSet();
	private LayerSnapshot last = LayerSnapshot.EMPTY;

	@Override
	public @Nullable DataLayer put(long k, DataLayer v) {
		changed.add(k);
		return super.put(k, v);
	}

	@Override
	public @Nullable DataLayer remove(long k) {
		changed.add(k);
		return super.remove(k);
	}

	@Override
	public @Nullable DataLayer putIfAbsent(long k, DataLayer v) {
		changed.add(k);
		return super.putIfAbsent(k, v);
	}

	@Override
	public void clear() {
		changed.addAll(keySet());
		super.clear();
	}

	@Override
	public Long2ObjectOpenHashMap<DataLayer> clone() {
		long t0 = System.nanoTime();
		changedTotal.addAndGet(changed.size());
		LayerSnapshot s = last.with(changed, this);
		if (s.size() != size()) {
			// written some way this class does not see (another mod): start over from the full map
			rebuilds.incrementAndGet();
			changed.clear();
			changed.addAll(keySet());
			s = LayerSnapshot.EMPTY.with(changed, this);
		}
		changed.clear();
		changed.trim(1024);
		last = s;
		snapshots.incrementAndGet();
		long dt = System.nanoTime() - t0;
		nanos.addAndGet(dt);
		maxNanos.accumulateAndGet(dt, Math::max);
		if (verify) {
			check(s);
		}
		return s;
	}

	private void check(LayerSnapshot s) {
		long bad = 0;
		for (var e : long2ObjectEntrySet()) {
			if (s.get(e.getLongKey()) != e.getValue()) {
				bad++;
			}
		}
		if (s.size() != size()) {
			bad++;
		}
		if (bad > 0 && mismatches.getAndAdd(bad) == 0) {
			ExtremeHorizons.LOG.warn("light snapshot differs from the light map in {} sections", bad);
		}
	}
}
