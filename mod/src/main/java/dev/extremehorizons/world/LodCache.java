package dev.extremehorizons.world;

import dev.extremehorizons.ExtremeHorizons;
import dev.extremehorizons.data.Levels;
import dev.extremehorizons.ingest.StoreDictionary;
import dev.extremehorizons.mesh.SectionMesh;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import org.jspecify.annotations.Nullable;

/**
 * Finished LOD meshes, saved with the world: joining again shows them straight from disk instead of generating
 * every node anew (seed generation is ~50-60 ms of CPU per node, reading a saved one well under a millisecond).
 *
 * One file per level and 32 x 32 nodes ({@code L<level>/r.<x>.<z>.ehm}): an 8 KiB table of (first sector, length)
 * per node, then the records in 512-byte sectors. A record that grows moves to the first free run of sectors, so
 * rewritten nodes do not make the files grow. Records are deflated; material and biome ids are stored by name
 * (their runtime ids change between sessions). Writes and deletions go through one IO thread, latest per node wins.
 *
 * Kept valid by: a key (the mod build and the settings that shape the terrain) - a different key starts over; and
 * {@link #invalidate} for every node whose real data changed. A node built on a guessed biome palette is saved with
 * the names of those biomes and read again only while none of them has been learned.
 */
public final class LodCache {
	private static final int FORMAT = 9; // 3: a kind byte per section (main / cave / cap); 4: 8 counts (plants); 5: a flags byte; 6: plant quads per vanilla model (plant.glsl); 7: water steps and water side faces ending at the surface; 8: cave skirts, Big Globe lakes; 9: the epoch (build) a record was made by
	/** records of this format are read too (no epoch: always from an older build) */
	private static final int FORMAT_OLD = 8;
	private static final int SECTOR = 512;
	private static final int ENTRIES = 1024;
	private static final int HEADER_SECTORS = ENTRIES * 8 / SECTOR;
	/** a pending deletion */
	private static final Object DELETE = new Object();

	/**
	 * A node's meshes and the biomes whose palette was still a guess when they were built (by name; the node is built
	 * again once one of them is learned, so a record naming a biome learned since is out of date).
	 */
	public record Saved(List<SectionMesh> meshes, @Nullable BitSet guessed, int flags) {
	}

	/**
	 * Saved with: FLAG_FOREST / FLAG_FOLIAGE - built with stand-ins (the exact forest / the plants were still being
	 * computed): shown at once when read, built again when they are there; FLAG_CARVED - caves carved in
	 */
	public static final int FLAG_FOREST = 1, FLAG_FOLIAGE = 2, FLAG_CARVED = 4, FLAG_TREES_FAR = 16; // (8 is FLAG_STALE: it was both, and never saved)
	/** read only: made by an older build of the mod - shown at once, built again in the background */
	public static final int FLAG_STALE = 8;

	private record Pending(List<SectionMesh> meshes, String[] guessed, int flags) {
	}

	private final Path dir;
	private final StoreDictionary dict;
	private final dev.extremehorizons.core.ChunkKeyMap<Region> regions = new dev.extremehorizons.core.ChunkKeyMap<>();
	private final dev.extremehorizons.core.ChunkKeyMap<Object> pending = new dev.extremehorizons.core.ChunkKeyMap<>();
	private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "EH LOD Save");
		t.setDaemon(true);
		t.setPriority(Thread.MIN_PRIORITY + 1);
		return t;
	});
	private final AtomicBoolean draining = new AtomicBoolean();
	private volatile boolean closed;
	public final AtomicLong hits = new AtomicLong(), misses = new AtomicLong(), written = new AtomicLong(), bytesWritten = new AtomicLong(),
		readNanos = new AtomicLong(), unusable = new AtomicLong(), staleHits = new AtomicLong(), goneBlocks = new AtomicLong(), learnedGuess = new AtomicLong();

	private final java.util.concurrent.atomic.AtomicLongArray staleByLevel = new java.util.concurrent.atomic.AtomicLongArray(16),
		currentByLevel = new java.util.concurrent.atomic.AtomicLongArray(16);

	/** records are current when made in this epoch (it moves on with every new build of the mod) */
	private final int epoch;
	/**
	 * the last change of build only changed nodes up to this level (-1: all of them): records of the epoch before it
	 * above that level are current too. A change to what fine nodes hold (structures, levels 0-5) rebuilt every saved
	 * node out to the horizon otherwise
	 */
	private final int partialLevel;
	/**
	 * the same for the change before that one: records made two epochs ago are current above this level (-1: none are).
	 * Two such updates in a row (R89, then R94 a few hours later) made every node of the first one's untouched levels -
	 * the whole far world - two epochs old: all of it built again for a change to houses
	 */
	private final int partialLevel2;

	/**
	 * {@code key}: the settings that shape the terrain (other settings: starts over); {@code build}: the mod build. Records
	 * of an older build are kept and read as FLAG_STALE: an update of the mod used to clear the save and every join
	 * after it generated the whole world anew (a minute and a half at quality 64)
	 */
	public LodCache(Path dir, String key, String build) throws IOException {
		this(dir, key, build, java.util.Set.of());
	}

	/** {@code sameAs}: older build names whose records are as good as this build's (not rebuilt) */
	public LodCache(Path dir, String key, String build, java.util.Set<String> sameAs) throws IOException {
		this(dir, key, build, sameAs, java.util.Map.of());
	}

	/** {@code partial}: older build names that differ from this one only in nodes up to a level (the value) */
	public LodCache(Path dir, String key, String build, java.util.Set<String> sameAs, java.util.Map<String, Integer> partial) throws IOException {
		this.dir = dir;
		Files.createDirectories(dir);
		Path meta = dir.resolve("meta.txt");
		java.util.Map<String, String> have = new java.util.HashMap<>();
		if (Files.exists(meta)) {
			for (String line : Files.readAllLines(meta, StandardCharsets.UTF_8)) {
				int eq = line.indexOf('=');
				if (eq > 0) {
					have.put(line.substring(0, eq), line.substring(eq + 1));
				}
			}
		}
		String haveKey = have.getOrDefault("key", ""), haveBuild = have.getOrDefault("build", "");
		if (haveKey.startsWith("build=")) {
			// format 8: the build was part of the key
			int semi = haveKey.indexOf(';');
			haveBuild = semi < 0 ? haveKey.substring(6) : haveKey.substring(6, semi);
			haveKey = semi < 0 ? "" : haveKey.substring(semi + 1);
		}
		String fmt = have.getOrDefault("format", "");
		boolean keep = (fmt.equals(String.valueOf(FORMAT)) || fmt.equals(String.valueOf(FORMAT_OLD))) && haveKey.equals(key);
		int e = 0, pl = -1, pl2 = -1;
		if (keep) {
			try {
				e = Integer.parseInt(have.getOrDefault("epoch", "0"));
				pl = Integer.parseInt(have.getOrDefault("partial", "-1"));
				pl2 = Integer.parseInt(have.getOrDefault("partial2", "-1"));
			} catch (NumberFormatException ex) {
				e = 0;
				pl = -1;
				pl2 = -1;
			}
			if (!haveBuild.equals(build) && !sameAs.contains(haveBuild)) {
				e = (e + 1) & 0x7FFF;
				Integer upTo = partial.get(haveBuild);
				// what was one epoch old is two now: current above both changes' levels
				pl2 = upTo != null && pl >= 0 ? Math.max(pl, upTo) : -1;
				pl = upTo != null ? upTo : -1;
				ExtremeHorizons.LOG.info("saved LODs in {} were made by another build: shown, then built again in the background{}", dir,
					pl >= 0 ? " (levels 0-" + pl + " only)" : "");
			}
		} else {
			int n = clear(dir);
			if (n > 0) {
				ExtremeHorizons.LOG.info("saved LODs in {} were made with other settings: cleared {} files", dir, n);
			}
		}
		this.epoch = e;
		this.partialLevel = pl;
		this.partialLevel2 = pl2;
		Files.writeString(meta, "format=" + FORMAT + "\nkey=" + key + "\nbuild=" + build + "\nepoch=" + e + "\npartial=" + pl + "\npartial2=" + pl2 + "\n",
			StandardCharsets.UTF_8);
		this.dict = new StoreDictionary(dir);
	}

	/** deletes the cache files under {@code dir} (not meta.txt); returns how many */
	private static int clear(Path dir) throws IOException {
		int n = 0;
		try (var walk = Files.walk(dir)) {
			for (Path p : (Iterable<Path>) walk.sorted(java.util.Comparator.reverseOrder())::iterator) {
				if (p.equals(dir) || p.getFileName().toString().equals("meta.txt")) {
					continue;
				}
				Files.deleteIfExists(p);
				n++;
			}
		}
		return n;
	}

	// ------------------------------------------------------------------ API

	/** any thread: the saved meshes of a node, or null */
	public @Nullable Saved read(long key) {
		if (closed) {
			return null;
		}
		Object p = pending.get(key);
		if (p == DELETE) {
			misses.incrementAndGet();
			return null;
		}
		if (p instanceof Pending w) {
			Saved s = resolve(w.meshes, w.guessed, w.flags);
			if (s != null) {
				hits.incrementAndGet();
				return s;
			}
			misses.incrementAndGet();
			return null;
		}
		long t0 = System.nanoTime();
		try {
			Region r = region(key, false);
			byte[] b = r == null ? null : r.read(entry(key));
			Saved m = b == null ? null : decode(b, Levels.keyLevel(key));
			if (m == null) {
				misses.incrementAndGet();
				if (b != null) {
					unusable.incrementAndGet();
					invalidate(key); // unreadable or out of date: rebuilt and saved again
				}
				return null;
			}
			hits.incrementAndGet();
			return m;
		} catch (IOException e) {
			misses.incrementAndGet();
			return null;
		} finally {
			readNanos.addAndGet(System.nanoTime() - t0);
		}
	}

	/**
	 * render thread: a node's new meshes and the biomes guessed for them (runtime indices; written by the IO thread,
	 * a newer write or deletion of the node replaces it)
	 */
	public void write(long key, List<SectionMesh> meshes, @Nullable BitSet guessed, int flags) {
		if (closed) {
			return;
		}
		String[] names = new String[guessed == null ? 0 : guessed.cardinality()];
		if (guessed != null) {
			int k = 0;
			for (int b = guessed.nextSetBit(0); b >= 0; b = guessed.nextSetBit(b + 1)) {
				names[k++] = dev.extremehorizons.data.BiomeRegistry.get().nameOf(b);
			}
		}
		pending.put(key, new Pending(meshes, names, flags));
		kick();
	}

	/** guessed biome names back to runtime indices; null when one of them has been learned meanwhile */
	private @Nullable Saved resolve(List<SectionMesh> meshes, String[] guessed, int flags) {
		if (guessed.length == 0) {
			return new Saved(meshes, null, flags);
		}
		BitSet g = new BitSet();
		for (String n : guessed) {
			net.minecraft.resources.Identifier id = net.minecraft.resources.Identifier.tryParse(n);
			if (id != null && dev.extremehorizons.gen.SurfacePalette.learnedEntries().containsKey(id)) {
				learnedGuess.incrementAndGet();
				return null;
			}
			g.set(StoreDictionary.biomeIndex(n));
		}
		return new Saved(meshes, g, flags);
	}

	/** any thread: the node's saved meshes are out of date */
	public void invalidate(long key) {
		if (!closed) {
			pending.put(key, DELETE);
			kick();
		}
	}

	public String stats() {
		long h = hits.get(), m = misses.get();
		StringBuilder by = new StringBuilder();
		for (int l = 0; l < 16; l++) {
			if (staleByLevel.get(l) + currentByLevel.get(l) > 0) {
				by.append(' ').append(l).append(':').append(staleByLevel.get(l)).append('/').append(staleByLevel.get(l) + currentByLevel.get(l));
			}
		}
		return String.format(java.util.Locale.ROOT,
			"saved LODs: %d read (%.2f ms each, %d of an older build - per level, older/read:%s; epoch %d, older builds' records kept above level %d / %d), %d not in the save (%d unusable: %d gone blocks, %d learned biomes), %d written (%.1f KiB each), %d pending",
			h, h == 0 ? 0 : readNanos.get() / 1e6 / (h + m), staleHits.get(), by, epoch, partialLevel, partialLevel2, m, unusable.get(), goneBlocks.get(), learnedGuess.get(),
			written.get(), written.get() == 0 ? 0 : bytesWritten.get() / 1024.0 / written.get(), pending.size());
	}

	/** leaving the world: what is still pending is written (up to a few seconds), then the files are closed */
	public void close() {
		closed = true;
		io.execute(this::drainAll);
		io.shutdown();
		try {
			if (!io.awaitTermination(5, TimeUnit.SECONDS)) {
				ExtremeHorizons.LOG.warn("saved LODs: {} node(s) not written in time", pending.size());
			}
		} catch (InterruptedException ignored) {
			Thread.currentThread().interrupt();
		}
		for (Region r : regions.values()) {
			r.close();
		}
		regions.clear();
	}

	// ------------------------------------------------------------------ IO thread

	private void kick() {
		if (draining.compareAndSet(false, true)) {
			try {
				io.execute(() -> {
					try {
						drainAll();
					} finally {
						draining.set(false);
						if (!pending.isEmpty() && !closed) {
							kick();
						}
					}
				});
			} catch (java.util.concurrent.RejectedExecutionException e) {
				draining.set(false);
			}
		}
	}

	private void drainAll() {
		for (var it = pending.keys(); it.hasNext();) {
			long key = it.nextLong();
			Object v = pending.get(key);
			if (v == null || !pending.remove(key, v)) {
				continue; // replaced meanwhile: the newer one comes next
			}
			try {
				if (v == DELETE) {
					Region r = region(key, false);
					if (r != null) {
						r.delete(entry(key));
					}
				} else {
					Pending w = (Pending) v;
					byte[] b = encode(w.meshes, w.guessed, w.flags);
					Region r = region(key, true);
					if (r != null) {
						r.write(entry(key), b);
						written.incrementAndGet();
						bytesWritten.addAndGet(b.length);
					}
				}
			} catch (IOException | RuntimeException ex) {
				ExtremeHorizons.LOG.warn("saved LODs: node {} not written: {}", Levels.keyString(key), ex.toString());
			}
		}
	}

	// ------------------------------------------------------------------ records

	/**
	 * byte format, short guessed biomes + their names, short sections; per section: int sectionY, 8 ints counts, all
	 * first quad words, all second quad words (stored ids). Split this way the deflater sees long runs of alike words.
	 */
	private byte[] encode(List<SectionMesh> meshes, String[] guessed, int flags) throws IOException {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream(4096);
		Deflater d = new Deflater(Deflater.BEST_SPEED);
		try (DataOutputStream out = new DataOutputStream(new DeflaterOutputStream(bytes, d, 8192))) {
			out.writeByte(FORMAT);
			out.writeByte(flags & ~FLAG_STALE);
			out.writeShort(epoch);
			out.writeShort(guessed.length);
			for (String g : guessed) {
				out.writeUTF(g);
			}
			out.writeShort(meshes.size());
			for (SectionMesh m : meshes) {
				out.writeInt(m.sectionY());
				out.writeByte(m.kind());
				int[] c = m.counts();
				for (int i = 0; i < SectionMesh.COUNTS; i++) {
					out.writeInt(c[i]);
				}
				int[] q = m.quads();
				int n = q.length >> 1;
				for (int i = 0; i < n; i++) {
					out.writeInt(q[i * 2]);
				}
				for (int i = 0; i < n; i++) {
					out.writeInt(dict.quadOut(q[i * 2 + 1]));
				}
			}
		} finally {
			d.end();
		}
		return bytes.toByteArray();
	}

	/** inflated entries are parsed from here (one per reading thread; grows to the largest entry) */
	private static final ThreadLocal<byte[]> RAW = ThreadLocal.withInitial(() -> new byte[1 << 18]);

	/**
	 * an entry back into meshes: inflated in one go, then read with a ByteBuffer (the layout encode writes with a
	 * DataOutputStream, big-endian). A DataInputStream over an InflaterInputStream fetched every int byte by byte: 2-8
	 * ms a node, and a world full of saved LODs took a minute to show
	 */
	private @Nullable Saved decode(byte[] b, int level) {
		Inflater inf = new Inflater();
		try {
			inf.setInput(b);
			byte[] raw = RAW.get();
			int len = 0;
			while (!inf.finished()) {
				if (len == raw.length) {
					raw = java.util.Arrays.copyOf(raw, raw.length * 2);
					RAW.set(raw);
				}
				int n = inf.inflate(raw, len, raw.length - len);
				if (n == 0 && (inf.needsInput() || inf.needsDictionary())) {
					break; // truncated entry
				}
				len += n;
			}
			ByteBuffer in = ByteBuffer.wrap(raw, 0, len);
			int format = in.get();
			if (format != FORMAT && format != FORMAT_OLD) {
				return null;
			}
			int flags = in.get();
			int made = format == FORMAT ? in.getShort() : -1;
			if (made != epoch && !(partialLevel >= 0 && level > partialLevel && made == ((epoch - 1) & 0x7FFF))
				&& !(partialLevel2 >= 0 && level > partialLevel2 && made == ((epoch - 2) & 0x7FFF))) {
				flags |= FLAG_STALE;
				staleHits.incrementAndGet();
				staleByLevel.incrementAndGet(Math.min(level, 15));
			} else {
				currentByLevel.incrementAndGet(Math.min(level, 15));
			}
			String[] guessed = new String[in.getShort()];
			for (int i = 0; i < guessed.length; i++) {
				int ul = in.getShort() & 0xFFFF, at = in.position();
				// modified UTF-8 as writeUTF made it: its own reader over these bytes and their length
				guessed[i] = DataInputStream.readUTF(new DataInputStream(new ByteArrayInputStream(raw, at - 2, ul + 2)));
				in.position(at + ul);
			}
			int sections = in.getShort();
			List<SectionMesh> out = new ArrayList<>(sections);
			java.nio.IntBuffer ints = null;
			for (int s = 0; s < sections; s++) {
				int sy = in.getInt();
				int kind = in.get();
				int[] c = new int[SectionMesh.COUNTS];
				int n = 0;
				for (int i = 0; i < SectionMesh.COUNTS; i++) {
					c[i] = in.getInt();
					n += c[i];
				}
				if (n < 0 || n > 1 << 22 || in.remaining() < n * 8) {
					return null;
				}
				int[] q = new int[n * 2];
				ints = in.slice().asIntBuffer();
				for (int i = 0; i < n; i++) {
					q[i * 2] = ints.get(i);
				}
				for (int i = 0; i < n; i++) {
					int w = dict.quadIn(ints.get(n + i));
					if (w == -1) {
						goneBlocks.incrementAndGet();
						return null; // a block of this mesh does not exist any more
					}
					q[i * 2 + 1] = w;
				}
				in.position(in.position() + n * 8);
				out.add(new SectionMesh(sy, q, c, kind));
			}
			return resolve(out, guessed, flags);
		} catch (IOException | RuntimeException | java.util.zip.DataFormatException e) {
			return null;
		} finally {
			inf.end();
		}
	}

	// ------------------------------------------------------------------ files

	private static int entry(long key) {
		return (Levels.keyZ(key) & 31) * 32 + (Levels.keyX(key) & 31);
	}

	private @Nullable Region region(long key, boolean create) throws IOException {
		int l = Levels.keyLevel(key), rx = Levels.keyX(key) >> 5, rz = Levels.keyZ(key) >> 5;
		long rk = Levels.nodeKey(l, rx, rz);
		Region r = regions.get(rk);
		if (r != null) {
			return r;
		}
		Path p = dir.resolve("L" + l).resolve("r." + rx + "." + rz + ".ehm");
		if (!create && !Files.exists(p)) {
			return null;
		}
		synchronized (regions) {
			r = regions.get(rk);
			if (r == null) {
				Files.createDirectories(p.getParent());
				r = new Region(p);
				regions.put(rk, r);
			}
		}
		return r;
	}

	private static final class Region {
		private final FileChannel ch;
		private final int[] start = new int[ENTRIES], length = new int[ENTRIES];
		private final BitSet used = new BitSet();

		Region(Path p) throws IOException {
			ch = FileChannel.open(p, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
			long size = ch.size();
			used.set(0, HEADER_SECTORS);
			if (size < (long) HEADER_SECTORS * SECTOR) {
				writeFully(ByteBuffer.allocate(HEADER_SECTORS * SECTOR), 0);
				return;
			}
			ByteBuffer h = ByteBuffer.allocate(ENTRIES * 8);
			readFully(h, 0);
			h.flip();
			long sectorsInFile = size / SECTOR;
			for (int i = 0; i < ENTRIES; i++) {
				int s = h.getInt(), len = h.getInt();
				int n = sectors(len);
				// an entry pointing outside the file or into the table or another record is dropped
				if (len <= 0 || s < HEADER_SECTORS || s + n > sectorsInFile || used.get(s, s + n).cardinality() > 0) {
					continue;
				}
				start[i] = s;
				length[i] = len;
				used.set(s, s + n);
			}
		}

		private static int sectors(int len) {
			return (len + SECTOR - 1) / SECTOR;
		}

		synchronized byte @Nullable [] read(int i) throws IOException {
			if (length[i] <= 0) {
				return null;
			}
			ByteBuffer b = ByteBuffer.allocate(length[i]);
			readFully(b, (long) start[i] * SECTOR);
			return b.array();
		}

		synchronized void write(int i, byte[] data) throws IOException {
			int need = sectors(data.length);
			int have = length[i] > 0 ? sectors(length[i]) : 0;
			int at;
			if (have >= need) {
				at = start[i];
				used.clear(at + need, at + have);
			} else {
				if (have > 0) {
					used.clear(start[i], start[i] + have);
				}
				at = HEADER_SECTORS;
				while (true) {
					at = used.nextClearBit(at);
					int next = used.nextSetBit(at);
					if (next < 0 || next - at >= need) {
						break;
					}
					at = next;
				}
			}
			writeFully(ByteBuffer.wrap(data), (long) at * SECTOR);
			used.set(at, at + need);
			start[i] = at;
			length[i] = data.length;
			writeEntry(i);
		}

		synchronized void delete(int i) throws IOException {
			if (length[i] <= 0) {
				return;
			}
			used.clear(start[i], start[i] + sectors(length[i]));
			start[i] = 0;
			length[i] = 0;
			writeEntry(i);
		}

		private void writeEntry(int i) throws IOException {
			ByteBuffer e = ByteBuffer.allocate(8);
			e.putInt(start[i]).putInt(length[i]).flip();
			writeFully(e, i * 8L);
		}

		private void readFully(ByteBuffer b, long pos) throws IOException {
			while (b.hasRemaining()) {
				if (ch.read(b, pos + b.position()) < 0) {
					throw new IOException("unexpected end of file");
				}
			}
		}

		private void writeFully(ByteBuffer b, long pos) throws IOException {
			while (b.hasRemaining()) {
				ch.write(b, pos + b.position());
			}
		}

		synchronized void close() {
			try {
				ch.close();
			} catch (IOException ignored) {
			}
		}
	}
}
