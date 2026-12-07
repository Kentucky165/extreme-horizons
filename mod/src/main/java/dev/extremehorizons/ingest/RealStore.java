package dev.extremehorizons.ingest;

import dev.extremehorizons.ExtremeHorizons;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;

/**
 * Real chunk data of one dimension: a bounded in-memory cache in front of region files on disk
 * ({@code r.<x>.<z>.ehr}: 32x32 chunks, a header of 1024 (offset, length) pairs, deflated records appended). Survives
 * restarts, so visited terrain stays in the LODs.
 */
public final class RealStore {
	/**
	 * chunks kept decoded (~30 KB each). The real chunks around a player are the view plus the band: ~3800 at 32
	 * chunks, and with 3072 kept the coarse nodes over them (256-1024 chunks each) read the same chunks from the file
	 * over and over, one worker at a time per region file: two workers' worth of waiting while an area loaded
	 */
	private static final int MEMORY_CHUNKS = Integer.getInteger("eh.realMemoryChunks", Runtime.getRuntime().maxMemory() >= (6L << 30) ? 8192 : Runtime.getRuntime().maxMemory() >= (3L << 30) ? 5120 : 3072);
	private static final int HEADER = 1024 * 8;
	private static final String REAL_FILE = "real-chunks-2.bin";

	private final Path dir;
	private final dev.extremehorizons.core.ChunkKeyMap<RealChunk> memory = new dev.extremehorizons.core.ChunkKeyMap<>();
	private final ConcurrentLinkedQueue<Long> order = new ConcurrentLinkedQueue<>();
	private final dev.extremehorizons.core.ChunkKeyMap<Region> regions = new dev.extremehorizons.core.ChunkKeyMap<>();
	private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "EH Store IO");
		t.setDaemon(true);
		return t;
	});
	private final AtomicInteger stored = new AtomicInteger();
	/** every chunk with real data, in memory or on disk (filled from the region headers at startup) */
	private final dev.extremehorizons.core.ChunkKeySet known = new dev.extremehorizons.core.ChunkKeySet();
	/**
	 * chunks whose data came from the world itself (not from exact generation): kept in real-chunks-2.bin. The old
	 * real-chunks.bin is not read: its chunks were stored without caves (version 1), so the pregen band and chunk loads
	 * take them again (the old data is shown until then).
	 */
	private final dev.extremehorizons.core.ChunkKeySet real = new dev.extremehorizons.core.ChunkKeySet();
	private volatile boolean closed;

	private final StoreDictionary dict;

	public RealStore(Path dir) {
		this.dir = dir;
		try {
			Files.createDirectories(dir);
			if (!StoreDictionary.exists(dir)) {
				// written before stored ids were defined by name: the material ids in it mean nothing now
				int n = 0;
				try (var files = Files.list(dir)) {
					for (Path f : (Iterable<Path>) files::iterator) {
						if (f.getFileName().toString().endsWith(".ehr")) {
							Files.delete(f);
							n++;
						}
					}
				}
				if (n > 0) {
					ExtremeHorizons.LOG.info("LOD store {}: old format, cleared {} region files (rebuilt as you play)", dir.getFileName(), n);
				}
				StoreDictionary.create(dir);
			}
			try (var files = Files.list(dir)) {
				files.filter(f -> f.getFileName().toString().matches("r\\.-?\\d+\\.-?\\d+\\.ehr")).forEach(f -> {
					String[] parts = f.getFileName().toString().split("\\.");
					int rx = Integer.parseInt(parts[1]), rz = Integer.parseInt(parts[2]);
					Region r = region(rx, rz, false);
					if (r != null) {
						for (int i = 0; i < 1024; i++) {
							if (r.has(i & 31, i >> 5)) {
								known.add(ChunkPos.pack((rx << 5) + (i & 31), (rz << 5) + (i >> 5)));
							}
						}
					}
				});
			}
			Files.deleteIfExists(dir.resolve("real-chunks.bin"));
			Path realFile = dir.resolve(REAL_FILE);
			if (Files.exists(realFile)) {
				try (var in = new java.io.DataInputStream(new java.io.BufferedInputStream(Files.newInputStream(realFile)))) {
					int n = in.readInt();
					for (int i = 0; i < n; i++) {
						long k = in.readLong();
						if (known.contains(k)) {
							real.add(k);
						}
					}
				} catch (IOException e) {
					ExtremeHorizons.LOG.debug("real-chunks.bin unreadable", e);
				}
			}
			if (!known.isEmpty()) {
				ExtremeHorizons.LOG.info("LOD store {}: {} chunks on disk ({} from the world itself)", dir.getFileName(), known.size(), real.size());
			}
		} catch (IOException e) {
			ExtremeHorizons.LOG.warn("cannot open {}", dir, e);
		}
		this.dict = new StoreDictionary(dir);
	}

	/** once (the marker file): every stored chunk forgotten - they are taken again as the world loads or is generated */
	public void forgetAll(String marker) {
		forget(marker, false);
	}

	/**
	 * Chunks from exact generation as a build before R89 stored them in a dimension whose tiles are made at full height
	 * (the End, the nether): only their tops, stone taken for granted below - a block of stone under every island and
	 * through every cavern. Forgotten once (the marker file), so their tiles are made again; chunks from the world stay
	 */
	public void forgetPredicted(String marker) {
		forget(marker, true);
	}

	/** in the region files too (their headers): only forgotten in memory, the old chunks were back at the next start */
	private void forget(String marker, boolean keepReal) {
		Path m = dir.resolve(marker);
		if (Files.exists(m)) {
			return;
		}
		int[] forgotten = {0};
		regions.forEach((k, region) -> {
			int rx = (int) k, rz = (int) (k >> 32);
			if (ChunkPos.pack(rx, rz) != k) {
				return;
			}
			try {
				forgotten[0] += region.forget(i -> keepReal && real.contains(ChunkPos.pack((rx << 5) + (i & 31), (rz << 5) + (i >> 5))));
			} catch (IOException ex) {
				ExtremeHorizons.LOG.warn("cannot rewrite a region of {}", dir, ex);
			}
		});
		int n = forgotten[0];
		if (keepReal) {
			known.retainAll(real);
		} else {
			known.clear();
			real.clear();
		}
		try {
			Files.writeString(m, "1");
		} catch (IOException e) {
			ExtremeHorizons.LOG.warn("cannot write {}", m, e);
		}
		if (n > 0) {
			ExtremeHorizons.LOG.info("LOD store {}: {} chunks stored by an older build forgotten ({}): made again as you play", dir.getFileName(), n,
				keepReal ? "those from exact generation" : "all");
		}
	}

	public int knownChunks() {
		return known.size();
	}

	/** any real chunk in [cx0, cx1] x [cz0, cz1]? */
	public boolean anyIn(int cx0, int cz0, int cx1, int cz1) {
		if (known.isEmpty()) {
			return false;
		}
		for (int cz = cz0; cz <= cz1; cz++) {
			for (int cx = cx0; cx <= cx1; cx++) {
				if (known.contains(ChunkPos.pack(cx, cz))) {
					return true;
				}
			}
		}
		return false;
	}

	public Path dir() {
		return dir;
	}

	public int storedThisSession() {
		return stored.get();
	}

	/** how often a chunk was stored this session (0: as it came from disk) */
	private final dev.extremehorizons.core.ChunkKeyMap<Integer> versions = new dev.extremehorizons.core.ChunkKeyMap<>();
	/** RealOverlay's voxel columns per chunk for levels 3 and 4 (they outlive the chunk's stay in memory) */
	@SuppressWarnings("unchecked")
	private final dev.extremehorizons.core.ChunkKeyMap<RealOverlay.Coarse>[] coarse = new dev.extremehorizons.core.ChunkKeyMap[] {new dev.extremehorizons.core.ChunkKeyMap<>(), new dev.extremehorizons.core.ChunkKeyMap<>(), new dev.extremehorizons.core.ChunkKeyMap<>()};
	/** entries per level 2 (not used) / 3 / 4 (some 1.5 KB and 0.3 KB each): about 50 + 40 MB at most with a big heap */
	private static final int[] COARSE_MAX = Runtime.getRuntime().maxMemory() >= (6L << 30) ? new int[] {6144, 32768, 131072} : new int[] {2048, 12288, 49152};

	private final java.util.concurrent.atomic.AtomicLong putsStarted = new java.util.concurrent.atomic.AtomicLong(),
		putsFinished = new java.util.concurrent.atomic.AtomicLong();

	/** harness: chunks whose storing has begun / is done (equal and unchanged over a stretch = nothing changed in it) */
	public long putsStarted() {
		return putsStarted.get();
	}

	public long putsFinished() {
		return putsFinished.get();
	}

	/** chunks being stored this moment (the old one may still be what get() returns): nothing of them is kept or taken */
	private final dev.extremehorizons.core.ChunkKeyMap<Integer> putting = new dev.extremehorizons.core.ChunkKeyMap<>();

	/**
	 * the chunk's version, or -1 while it is being stored. A column kept under version n was made by someone who read n
	 * here and the chunk after that: from the chunk as stored the n-th time, or a later one - never an older one
	 */
	public int version(long key) {
		if (putting.containsKey(key)) {
			return -1;
		}
		Integer v = versions.get(key);
		return v == null ? 0 : v;
	}

	RealOverlay.Coarse coarse(int level, long key) {
		return coarse[level - 2].get(key);
	}

	void coarse(int level, long key, RealOverlay.Coarse c) {
		dev.extremehorizons.core.ChunkKeyMap<RealOverlay.Coarse> m = coarse[level - 2];
		if (m.size() >= COARSE_MAX[level - 2]) {
			// room for more: an eighth goes (whichever the map hands out first - they are made again when asked for)
			int drop = COARSE_MAX[level - 2] / 8;
			for (var it = m.keys(); drop > 0 && it.hasNext(); drop--) {
				it.nextLong();
				it.remove();
			}
		}
		m.put(key, c);
	}

	public void put(RealChunk c) {
		long k = ChunkPos.pack(c.cx, c.cz);
		putsStarted.incrementAndGet();
		putting.merge(k, 1, Integer::sum);
		try {
			coarse[0].remove(k);
			coarse[1].remove(k);
			coarse[2].remove(k);
			if (memory.put(k, c) == null) {
				order.add(k);
			}
			// the new chunk is in place: the next version (columns kept under the old one are nobody's)
			versions.merge(k, 1, Integer::sum);
		} finally {
			putting.computeIfPresent(k, (key, n) -> n <= 1 ? null : n - 1);
			putsFinished.incrementAndGet();
		}
		known.add(k);
		if (c.stamp >= 0) {
			real.add(k);
		}
		trim();
		stored.incrementAndGet();
		if (!closed) {
			io.execute(() -> write(c));
		}
	}

	private void trim() {
		while (memory.size() > MEMORY_CHUNKS) {
			Long k = order.poll();
			if (k == null) {
				return;
			}
			memory.remove(k);
		}
	}

	public boolean has(int cx, int cz) {
		return known.contains(ChunkPos.pack(cx, cz));
	}

	/** data from the world itself (a loaded or pregenerated real chunk), not a prediction */
	public boolean hasReal(int cx, int cz) {
		return real.contains(ChunkPos.pack(cx, cz));
	}

	public @Nullable RealChunk get(int cx, int cz) {
		long k = ChunkPos.pack(cx, cz);
		RealChunk c = memory.get(k);
		if (c != null) {
			return c;
		}
		Region r = region(cx >> 5, cz >> 5, false);
		if (r == null) {
			return null;
		}
		c = r.read(cx, cz);
		if (c != null) {
			c = dict.fromStore(c);
		}
		if (c != null && memory.putIfAbsent(k, c) == null) {
			order.add(k);
			trim();
		}
		return c;
	}

	private @Nullable Region region(int rx, int rz, boolean create) {
		long k = ChunkPos.pack(rx, rz);
		Region r = regions.get(k);
		if (r != null) {
			return r;
		}
		Path p = dir.resolve("r." + rx + "." + rz + ".ehr");
		if (!create && !Files.exists(p)) {
			return null;
		}
		synchronized (regions) {
			r = regions.get(k);
			if (r == null) {
				try {
					r = new Region(p);
					regions.put(k, r);
				} catch (IOException e) {
					ExtremeHorizons.LOG.warn("cannot open {}", p, e);
					return null;
				}
			}
		}
		return r;
	}

	private void write(RealChunk c) {
		try {
			ByteArrayOutputStream bytes = new ByteArrayOutputStream(8192);
			Deflater d = new Deflater(Deflater.BEST_SPEED);
			// (buffered: a DataOutputStream hands the deflater every int on its own - a native call each)
			try (DataOutputStream out = new DataOutputStream(new java.io.BufferedOutputStream(new DeflaterOutputStream(bytes, d), 16384))) {
				dict.toStore(c).write(out);
			} finally {
				d.end();
			}
			Region r = region(c.cx >> 5, c.cz >> 5, true);
			if (r != null) {
				r.write(c.cx & 31, c.cz & 31, bytes.toByteArray());
			}
		} catch (IOException e) {
			ExtremeHorizons.LOG.warn("cannot store chunk {},{}", c.cx, c.cz, e);
		}
	}

	public void close() {
		closed = true;
		try (var out = new java.io.DataOutputStream(new java.io.BufferedOutputStream(Files.newOutputStream(dir.resolve(REAL_FILE))))) {
			long[] ks = real.toArray();
			out.writeInt(ks.length);
			for (long k : ks) {
				out.writeLong(k);
			}
		} catch (IOException e) {
			ExtremeHorizons.LOG.warn("cannot write " + REAL_FILE, e);
		}
		io.shutdown();
		try {
			io.awaitTermination(10, TimeUnit.SECONDS);
		} catch (InterruptedException ignored) {
		}
		for (Region r : regions.values()) {
			r.close();
		}
		regions.clear();
		memory.clear();
	}

	private static final class Region {
		private final RandomAccessFile file;
		private final int[] offsets = new int[1024];
		private final int[] lengths = new int[1024];

		Region(Path p) throws IOException {
			boolean exists = Files.exists(p);
			file = new RandomAccessFile(p.toFile(), "rw");
			if (!exists || file.length() < HEADER) {
				file.setLength(HEADER);
			} else {
				// in one read (readInt asks the file for every byte: 8192 system calls to open a region)
				byte[] head = new byte[HEADER];
				file.seek(0);
				file.readFully(head);
				java.nio.IntBuffer ints = java.nio.ByteBuffer.wrap(head).asIntBuffer();
				for (int i = 0; i < 1024; i++) {
					offsets[i] = ints.get();
					lengths[i] = ints.get();
				}
			}
		}

		synchronized boolean has(int x, int z) {
			return lengths[z * 32 + x] > 0;
		}

		@Nullable RealChunk read(int cx, int cz) {
			int i = (cz & 31) * 32 + (cx & 31);
			try {
				byte[] b;
				// the file under the lock, inflating and decoding outside it (the workers of a node read side by side)
				synchronized (this) {
					if (lengths[i] <= 0) {
						return null;
					}
					b = new byte[lengths[i]];
					file.seek(offsets[i]);
					file.readFully(b);
				}
				// buffered: a DataInputStream asks the inflater for every int on its own (a native call each, some 10,000 a
				// chunk: 0.45 ms of the 0.5 a chunk took to come back from disk - a level-2 node over explored land reads 81)
				try (DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(new InflaterInputStream(new ByteArrayInputStream(b)), 16384))) {
					return RealChunk.read(cx, cz, in);
				}
			} catch (IOException e) {
				// a worker still reading as the store closes (dimension change, leaving the world): not a corrupt record
				if (!"Stream Closed".equals(e.getMessage())) {
					ExtremeHorizons.LOG.warn("corrupt LOD record {},{}: {}", cx, cz, e.toString());
				}
				return null;
			}
		}

		synchronized void write(int x, int z, byte[] data) throws IOException {
			int i = z * 32 + x;
			long end = file.length();
			int off;
			if (lengths[i] >= data.length) {
				off = offsets[i]; // fits in place
			} else {
				off = (int) end;
			}
			file.seek(off);
			file.write(data);
			offsets[i] = off;
			lengths[i] = data.length;
			file.seek(i * 8L);
			file.writeInt(off);
			file.writeInt(data.length);
		}

		/** entries not kept are dropped from the header (their bytes stay in the file, unused); how many */
		synchronized int forget(java.util.function.IntPredicate keep) throws IOException {
			int n = 0;
			for (int i = 0; i < 1024; i++) {
				if (lengths[i] > 0 && !keep.test(i)) {
					lengths[i] = 0;
					n++;
				}
			}
			if (n > 0) {
				java.nio.ByteBuffer head = java.nio.ByteBuffer.allocate(HEADER);
				for (int i = 0; i < 1024; i++) {
					head.putInt(offsets[i]).putInt(lengths[i]);
				}
				file.seek(0);
				file.write(head.array());
			}
			return n;
		}

		synchronized void close() {
			try {
				file.close();
			} catch (IOException ignored) {
			}
		}
	}
}
