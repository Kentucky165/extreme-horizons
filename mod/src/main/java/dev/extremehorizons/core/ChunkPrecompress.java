package dev.extremehorizons.core;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;

/**
 * Chunk saves, written and compressed on the worker that encoded the chunk (ChunkSaveMixin) instead of on the region
 * storage's single IO thread (RegionWriteMixin), which then only writes the bytes. With Big Globe's 2048-block chunks
 * the IO thread's NBT writing and deflate were what "Save and Quit" waited for after a flight: 5-10 s of one thread
 * busy while the workers idled. Same streams as vanilla's RegionFile.ChunkBuffer, so the same bytes in the file.
 */
public final class ChunkPrecompress {
	private record Packed(CompoundTag tag, byte[] bytes, int version, long at) {
	}

	/**
	 * the latest packed save per chunk position (the tag's xPos / zPos). It was one entry per tag: a save replaced by a
	 * newer one of the same chunk before the IO thread got to it was never taken out, and while the band generated
	 * (chunks around it saved again and again) 100,000 tags with their bytes sat here - the 10 GB heap full after a
	 * minute, 1.7 s freezes. Now the newer save's entry takes the older one's place
	 */
	private static final dev.extremehorizons.core.ChunkKeyMap<Packed> PACKED = new dev.extremehorizons.core.ChunkKeyMap<>();

	private static long key(CompoundTag tag) {
		return net.minecraft.world.level.ChunkPos.pack(tag.getIntOr("xPos", 0), tag.getIntOr("zPos", 0));
	}
	/** stats: chunks packed on workers, written from packed bytes, checks that differed (debugChunkPackCheck) */
	public static final java.util.concurrent.atomic.AtomicLong packed = new java.util.concurrent.atomic.AtomicLong(),
		used = new java.util.concurrent.atomic.AtomicLong(), checkFailed = new java.util.concurrent.atomic.AtomicLong();

	private ChunkPrecompress() {
	}

	/** saves packed and not yet written */
	public static int pending() {
		return PACKED.size();
	}

	/** worker thread, right after the chunk was encoded: its region-file bytes, kept for the IO thread */
	public static void pack(CompoundTag tag) {
		if (!EhConfig.get().parallelChunkCompression) {
			return;
		}
		RegionFileVersion v = RegionFileVersion.getSelected();
		try {
			byte[] b = bytes(tag, v);
			long now = System.nanoTime();
			PACKED.put(key(tag), new Packed(tag, b, v.getId(), now));
			packed.incrementAndGet();
			if (PACKED.size() > 4096) {
				// saves never written (another dimension's chunk at the same position took the entry's place and went)
				PACKED.values().removeIf(p -> now - p.at > 120_000_000_000L);
			}
		} catch (IOException | RuntimeException e) {
			// the IO thread writes it the vanilla way
		}
	}

	/** IO thread: the packed bytes of exactly this tag in this format, if a worker made them (taken out) */
	public static byte[] take(CompoundTag tag, RegionFileVersion version) {
		Long k = key(tag);
		Packed p = PACKED.get(k);
		if (p == null || p.tag != tag) {
			return null; // none, or a newer save's (it stays for that one)
		}
		PACKED.remove(k, p);
		if (p.version != version.getId()) {
			return null;
		}
		if (EhConfig.get().debugChunkPackCheck) {
			try {
				if (!java.util.Arrays.equals(p.bytes, bytes(tag, version))) {
					checkFailed.incrementAndGet();
					dev.extremehorizons.ExtremeHorizons.LOG.warn("packed chunk differs from the vanilla bytes");
					return null;
				}
			} catch (IOException e) {
				return null;
			}
		}
		used.incrementAndGet();
		return p.bytes;
	}

	/** RegionFile.ChunkBuffer's layout: stream length (int), version id, the compressed NBT */
	private static byte[] bytes(CompoundTag tag, RegionFileVersion v) throws IOException {
		ByteArrayOutputStream buf = new ByteArrayOutputStream(8096);
		buf.write(0);
		buf.write(0);
		buf.write(0);
		buf.write(0);
		buf.write(v.getId());
		try (DataOutputStream out = new DataOutputStream(v.wrap(buf))) {
			NbtIo.write(tag, out);
		}
		byte[] b = buf.toByteArray();
		int streamLength = b.length - 5 + 1;
		b[0] = (byte) (streamLength >>> 24);
		b[1] = (byte) (streamLength >>> 16);
		b[2] = (byte) (streamLength >>> 8);
		b[3] = (byte) streamLength;
		return b;
	}
}
