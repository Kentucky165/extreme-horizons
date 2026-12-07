package dev.extremehorizons.core;

import java.util.Collection;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;

/**
 * A ConcurrentHashMap keyed by chunk positions (ChunkPos.asLong). Long.hashCode of a packed (x, z) is x ^ z, so the
 * chunks around the player share few hashes. ConcurrentHashMap turns its crowded bins into trees, and every lookup in
 * one walks it with compareTo, after Class.getGenericInterfaces / getActualTypeArguments (reflection: two fresh arrays
 * per lookup). In flight RealStore.get and TreeLayer made 20-30 GB of garbage a minute that way. On Java 21's
 * non-generational ZGC that held the render thread in allocation stalls of 100+ ms.
 * <p>
 * The keys are stored through {@link #mix}, a bijection: the same keys give the same answers, spread over the table.
 */
public final class ChunkKeyMap<V> {
	private final ConcurrentHashMap<Long, V> map = new ConcurrentHashMap<>();

	public @Nullable V get(long k) {
		return map.get(mix(k));
	}

	public @Nullable V put(long k, V v) {
		return map.put(mix(k), v);
	}

	public @Nullable V putIfAbsent(long k, V v) {
		return map.putIfAbsent(mix(k), v);
	}

	public @Nullable V remove(long k) {
		return map.remove(mix(k));
	}

	public int size() {
		return map.size();
	}

	public boolean isEmpty() {
		return map.isEmpty();
	}

	public void clear() {
		map.clear();
	}

	/** the values (a live view: its iterator's remove takes the entry out) */
	public Collection<V> values() {
		return map.values();
	}

	// P2: the rest of what the mod's other long-keyed maps use (node keys hash as badly: Levels.nodeKey's halves XOR to
	// z ^ x >> 2, a 300 x 300 chunk area fell into 512 of 131072 bins)

	public boolean containsKey(long k) {
		return map.containsKey(mix(k));
	}

	public boolean remove(long k, V v) {
		return map.remove(mix(k), v);
	}

	public V computeIfAbsent(long k, java.util.function.LongFunction<? extends V> f) {
		return map.computeIfAbsent(mix(k), m -> f.apply(k));
	}

	public @Nullable V computeIfPresent(long k, java.util.function.BiFunction<Long, ? super V, ? extends V> f) {
		return map.computeIfPresent(mix(k), (m, v) -> f.apply(k, v));
	}

	public @Nullable V compute(long k, java.util.function.BiFunction<Long, ? super V, ? extends V> f) {
		return map.compute(mix(k), (m, v) -> f.apply(k, v));
	}

	public @Nullable V merge(long k, V v, java.util.function.BiFunction<? super V, ? super V, ? extends V> f) {
		return map.merge(mix(k), v, f);
	}

	/** every entry with its own key */
	public void forEach(LongEntry<? super V> action) {
		map.forEach((m, v) -> action.accept(unmix(m), v));
	}

	/** the keys (their iterator's remove takes the entry out) */
	public java.util.PrimitiveIterator.OfLong keys() {
		java.util.Iterator<Long> it = map.keySet().iterator();
		return new java.util.PrimitiveIterator.OfLong() {
			@Override
			public boolean hasNext() {
				return it.hasNext();
			}

			@Override
			public long nextLong() {
				return unmix(it.next());
			}

			@Override
			public void remove() {
				it.remove();
			}
		};
	}

	@FunctionalInterface
	public interface LongEntry<V> {
		void accept(long key, V value);
	}

	private static final long C1 = 0xff51afd7ed558ccdL, C2 = 0xc4ceb9fe1a85ec53L;
	private static final long C1_INV = inverse(C1), C2_INV = inverse(C2);

	/** MurmurHash3's 64-bit finaliser: every bit of the key reaches the hash's low 32 (a bijection) */
	public static long mix(long h) {
		h ^= h >>> 33;
		h *= C1;
		h ^= h >>> 33;
		h *= C2;
		h ^= h >>> 33;
		return h;
	}

	/** the key {@link #mix} came from */
	public static long unmix(long h) {
		// (x ^ x >>> 33 undoes itself: 2 * 33 >= 64)
		h ^= h >>> 33;
		h *= C2_INV;
		h ^= h >>> 33;
		h *= C1_INV;
		h ^= h >>> 33;
		return h;
	}

	/** the multiplicative inverse of an odd number mod 2^64 (Newton: each step doubles the correct low bits) */
	private static long inverse(long c) {
		long x = c;
		for (int i = 0; i < 6; i++) {
			x *= 2 - c * x;
		}
		return x;
	}
}
