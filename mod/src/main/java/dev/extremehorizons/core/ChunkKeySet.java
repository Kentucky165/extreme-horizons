package dev.extremehorizons.core;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** A concurrent set of chunk positions (ChunkPos.asLong), spread like {@link ChunkKeyMap} (see there) */
public final class ChunkKeySet {
	private final Set<Long> set = ConcurrentHashMap.newKeySet();

	public boolean add(long k) {
		return set.add(ChunkKeyMap.mix(k));
	}

	public boolean contains(long k) {
		return set.contains(ChunkKeyMap.mix(k));
	}

	public boolean remove(long k) {
		return set.remove(ChunkKeyMap.mix(k));
	}

	public int size() {
		return set.size();
	}

	public boolean isEmpty() {
		return set.isEmpty();
	}

	public void clear() {
		set.clear();
	}

	/** keeps only the positions also in {@code other} */
	public void retainAll(ChunkKeySet other) {
		set.retainAll(other.set);
	}

	/** the positions (ChunkPos.asLong), in no particular order */
	public long[] toArray() {
		Long[] ks = set.toArray(new Long[0]);
		long[] out = new long[ks.length];
		for (int i = 0; i < ks.length; i++) {
			out[i] = ChunkKeyMap.unmix(ks[i]);
		}
		return out;
	}
}
