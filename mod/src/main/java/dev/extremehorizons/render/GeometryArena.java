package dev.extremehorizons.render;

import dev.extremehorizons.ExtremeHorizons;
import it.unimi.dsi.fastutil.longs.Long2LongAVLTreeMap;
import it.unimi.dsi.fastutil.longs.LongAVLTreeSet;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GL44;
import org.lwjgl.opengl.GL45;

/**
 * All LOD quads live in one device-local buffer (8 bytes per quad). Space is handed out by a best-fit allocator
 * with coalescing; uploads go through a persistently mapped staging ring and a GPU-side copy, so the render thread
 * only memcpys. The ring is fenced per frame and a frame's part is reused only once its fence has signalled: the
 * old 4-frame ring gave up waiting after 50 ms and reused the space anyway, so a GPU running far behind (a heavy
 * shaderpack, VRAM paging) could copy half-overwritten data into the arena; that node then drew another node's
 * geometry at its own place and scale (a tilted "pillar" out of the ocean).
 */
public final class GeometryArena {
	public static final int QUAD_BYTES = 8;

	private int buffer;
	private long capacity; // in quads
	// free blocks: offset -> size, and (size << 32 | offset) ordered set for best fit
	private final Long2LongAVLTreeMap freeByOffset = new Long2LongAVLTreeMap();
	private final LongAVLTreeSet freeBySize = new LongAVLTreeSet();
	private long used;

	// staging ring
	private int staging;
	private ByteBuffer stagingMap;
	private final long stagingSize;
	private long stagingHead;
	/** frames whose copies the GPU may still be running: fence + ring position where their data starts (FIFO) */
	private static final int MAX_FRAMES = 64;
	private final long[] fences = new long[MAX_FRAMES];
	private final long[] fenceStart = new long[MAX_FRAMES];
	/** the frame pacer's frame each fence was set in */
	private final long[] fenceFrame = new long[MAX_FRAMES];
	private int fenceHead, fenceCount;
	private long frameStart;

	public GeometryArena(long capacityQuads, long stagingBytes) {
		this.stagingSize = stagingBytes;
		allocate(capacityQuads);
		staging = GL45.glCreateBuffers();
		int flags = GL30.GL_MAP_WRITE_BIT | GL44.GL_MAP_PERSISTENT_BIT | GL44.GL_MAP_COHERENT_BIT;
		GL45.glNamedBufferStorage(staging, stagingBytes, flags);
		stagingMap = GL45.glMapNamedBufferRange(staging, 0, stagingBytes, flags);
	}

	private void allocate(long quads) {
		buffer = GL45.glCreateBuffers();
		GL45.glNamedBufferStorage(buffer, quads * QUAD_BYTES, 0);
		capacity = quads;
		freeByOffset.clear();
		freeBySize.clear();
		addFree(0, quads);
		used = 0;
		ExtremeHorizons.LOG.info("LOD geometry arena: {} MiB", quads * QUAD_BYTES >> 20);
	}

	public int buffer() {
		return buffer;
	}

	/**
	 * Full: a buffer half as big again (GPU copy of everything in it, the old one freed), while the graphics card
	 * keeps a gigabyte free and up to maxQuads. Carved caves out to level 3 alone filled the 320 MiB start: what did
	 * not fit was never drawn - holes. Offsets stay; the shaderpack path's buffer views follow the new name.
	 */
	public long maxQuads = 192L << 20; // 1.5 GiB (the texture buffer's texel limit and the free gigabyte still apply): the nether's
	// floors and ceilings over 1024 blocks filled 768 MiB at detail 48
	public int grows;

	private boolean grow(int need) {
		long newCap = Math.min(maxQuads, Math.max(capacity * 3 / 2, capacity + need));
		if (newCap < capacity + need) {
			return false;
		}
		return resize(newCap, need);
	}

	/**
	 * at least {@code quads} big (when the detail setting goes up): grown now rather than full in the middle of a flight
	 * or a cave, where the copy was a 45-180 ms frame
	 */
	public boolean growTo(long quads) {
		long newCap = Math.min(maxQuads, quads);
		return newCap > capacity && resize(newCap, 0);
	}

	private boolean resize(long newCap, int need) {
		int maxTexels = GL15.glGetInteger(org.lwjgl.opengl.GL31.GL_MAX_TEXTURE_BUFFER_SIZE);
		if (maxTexels > 0 && newCap > maxTexels) {
			newCap = maxTexels; // the shaderpack path reads the quads through a texture buffer (one texel a quad)
			if (newCap < capacity + need) {
				return false;
			}
		}
		if (newCap <= capacity) {
			return false;
		}
		long extraBytes = (newCap - capacity) * QUAD_BYTES;
		if (org.lwjgl.opengl.GL.getCapabilities().GL_NVX_gpu_memory_info) {
			long freeKiB = GL15.glGetInteger(0x9049); // GPU_MEMORY_INFO_CURRENT_AVAILABLE_VIDMEM_NVX
			if (freeKiB > 0 && freeKiB * 1024L - extraBytes < (1L << 30)) {
				return false;
			}
		}
		int old = buffer;
		int nb = GL45.glCreateBuffers();
		GL45.glNamedBufferStorage(nb, newCap * QUAD_BYTES, 0);
		GL45.glCopyNamedBufferSubData(old, nb, 0, 0, capacity * QUAD_BYTES);
		GL15.glDeleteBuffers(old);
		buffer = nb;
		long oldCap = capacity;
		capacity = newCap;
		// the new space joins a free block that ended the old buffer
		long start = oldCap, size = newCap - oldCap;
		var prev = freeByOffset.headMap(oldCap);
		if (!prev.isEmpty()) {
			long pOff = prev.lastLongKey();
			long pSize = freeByOffset.get(pOff);
			if (pOff + pSize == oldCap) {
				removeFree(pOff, pSize);
				start = pOff;
				size += pSize;
			}
		}
		addFree(start, size);
		grows++;
		ExtremeHorizons.LOG.info("LOD geometry arena grown to {} MiB", newCap * QUAD_BYTES >> 20);
		return true;
	}

	public long capacity() {
		return capacity;
	}

	public long used() {
		return used;
	}

	private void addFree(long off, long size) {
		freeByOffset.put(off, size);
		freeBySize.add((size << 32) | off);
	}

	private void removeFree(long off, long size) {
		freeByOffset.remove(off);
		freeBySize.remove((size << 32) | off);
	}

	/** returns the quad offset, or -1 when full */
	public long alloc(int quads) {
		if (quads <= 0) {
			return -1;
		}
		var it = freeBySize.tailSet((long) quads << 32).iterator();
		if (!it.hasNext()) {
			if (!grow(quads)) {
				return -1;
			}
			it = freeBySize.tailSet((long) quads << 32).iterator();
			if (!it.hasNext()) {
				return -1;
			}
		}
		long key = it.nextLong();
		long size = key >>> 32, off = key & 0xFFFFFFFFL;
		removeFree(off, size);
		if (size > quads) {
			addFree(off + quads, size - quads);
		}
		used += quads;
		return off;
	}

	public void free(long off, int quads) {
		if (off < 0 || quads <= 0) {
			return;
		}
		used -= quads;
		long start = off, size = quads;
		// merge with the previous free block
		var prev = freeByOffset.headMap(off);
		if (!prev.isEmpty()) {
			long pOff = prev.lastLongKey();
			long pSize = freeByOffset.get(pOff);
			if (pOff + pSize == off) {
				removeFree(pOff, pSize);
				start = pOff;
				size += pSize;
			}
		}
		long next = off + quads;
		if (freeByOffset.containsKey(next)) {
			long nSize = freeByOffset.get(next);
			removeFree(next, nSize);
			size += nSize;
		}
		addFree(start, size);
	}

	/**
	 * call once per frame before uploads: retires the staging space of every frame the GPU has finished (no waiting;
	 * space still in use simply is not offered, uploads wait for a later frame). With frame pacing on, the pacer has
	 * already waited for frame n-2: a fence from that frame or older is done without asking the driver - a fence poll,
	 * even with timeout 0, is a round trip to NVIDIA's driver thread that waits out its backlog (ms while chunks load)
	 */
	public void beginFrame() {
		long paced = dev.extremehorizons.core.EhConfig.get().framePacing > 0 ? dev.extremehorizons.core.FramePacer.completedFrame : -1;
		while (fenceCount > 0) {
			long f = fences[fenceHead];
			if (f == 0) {
				// a frame without a fence of its own (frame pacing on): done once the pacer has seen it done
				if (paced < 0) {
					if (dev.extremehorizons.core.EhConfig.get().framePacing > 0) {
						break; // the pacer has not reported a frame yet
					}
					org.lwjgl.opengl.GL11.glFinish(); // pacing switched off with such frames left: waited out once
					paced = Long.MAX_VALUE;
				}
				if (fenceFrame[fenceHead] > paced) {
					break;
				}
			} else if (paced >= 0) {
				if (fenceFrame[fenceHead] > paced) {
					break;
				}
			} else {
				int st = GL32.glClientWaitSync(f, 0, 0L);
				if (st != GL32.GL_ALREADY_SIGNALED && st != GL32.GL_CONDITION_SATISFIED) {
					break;
				}
			}
			if (f != 0) {
				GL32.glDeleteSync(f);
			}
			fences[fenceHead] = 0;
			fenceHead = (fenceHead + 1) % MAX_FRAMES;
			fenceCount--;
		}
		frameStart = stagingHead;
	}

	/** call once per frame after the frame's uploads were issued */
	public void endFrame() {
		if (stagingHead != frameStart) {
			if (fenceCount == MAX_FRAMES) {
				// the GPU is a whole 64 frames behind (never seen): wait for it rather than lose track of a frame
				org.lwjgl.opengl.GL11.glFinish();
				for (int k = 0; k < fenceCount; k++) {
					GL32.glDeleteSync(fences[(fenceHead + k) % MAX_FRAMES]);
					fences[(fenceHead + k) % MAX_FRAMES] = 0;
				}
				fenceCount = 0;
			}
			int i = (fenceHead + fenceCount) % MAX_FRAMES;
			// frame pacing on: the frame's number is enough (the pacer's own fence tells when it is done). A fence of our
			// own was never waited on there, and creating it sometimes blocked 8-18 ms in NVIDIA's driver (its queue full)
			fences[i] = dev.extremehorizons.core.EhConfig.get().framePacing > 0 ? 0 : GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
			fenceStart[i] = frameStart;
			fenceFrame[i] = dev.extremehorizons.core.FramePacer.frame();
			fenceCount++;
		}
	}

	/** bytes of the staging ring not holding data the GPU may still read */
	public long stagingRoom() {
		long oldest = fenceCount > 0 ? fenceStart[fenceHead] : frameStart;
		return Math.min(stagingSize, roomCap) - (stagingHead - oldest);
	}

	/** harness stress test only: caps the staging room */
	public long roomCap = Long.MAX_VALUE;

	/**
	 * staging room geometry may not take: kept for the section table (at most MAX_SLOTS records, 6 MiB), so its upload
	 * never falls back to a direct buffer update on a buffer the GPU is reading (that waited for the GPU: 5-18 ms)
	 */
	public static final long SECTION_RESERVE = 8L << 20;

	/** copies {@code quads} (2 ints each) to arena quad offset {@code dst}; returns false if staging is full */
	public boolean upload(int[] data, int from, int quads, long dst) {
		if (!dev.extremehorizons.core.EhConfig.get().batchedUploads) {
			return uploadInts(buffer, dst * QUAD_BYTES, data, from * 2, quads * 2, reserve());
		}
		// staged now, copied by one dispatch for the whole frame (flushScatter)
		long pos = stage(data, from * 2, quads * 2, reserve() + SCATTER_ROOM);
		if (pos < 0) {
			return false;
		}
		long src = pos / 4, dstInt = dst * 2;
		int count = quads * 2;
		for (int done = 0; done < count; done += SCATTER_CHUNK) {
			int n = Math.min(SCATTER_CHUNK, count - done);
			scatter.add((int) (src + done));
			scatter.add((int) (dstInt + done));
			scatter.add(n);
		}
		return true;
	}

	/** staging room kept for the frame's scatter command list */
	private static final long SCATTER_ROOM = 256L << 10;
	/** uints per scatter command (a big section is split so several workgroups copy it) */
	private static final int SCATTER_CHUNK = 8192;
	/** this frame's scatter commands: (source uint, destination uint, count) */
	private final it.unimi.dsi.fastutil.ints.IntArrayList scatter = new it.unimi.dsi.fastutil.ints.IntArrayList();
	private int[] scatterCmds = new int[0];

	/**
	 * The frame's staged geometry into the arena with one compute dispatch ({@code arena_scatter.comp}) instead of one
	 * buffer copy per section: hundreds of copies a frame (a Big Globe node is dozens of sections) stalled NVIDIA's
	 * driver. Call after the frame's uploads, before anything reads the arena.
	 */
	public void flushScatter(int program, int countUniform) {
		int n = scatter.size() / 3;
		if (n == 0) {
			return;
		}
		if (scatterCmds.length < n * 4) {
			scatterCmds = new int[Math.max(n * 4, 4096)];
		}
		for (int i = 0; i < n; i++) {
			scatterCmds[i * 4] = scatter.getInt(i * 3);
			scatterCmds[i * 4 + 1] = scatter.getInt(i * 3 + 1);
			scatterCmds[i * 4 + 2] = scatter.getInt(i * 3 + 2);
			scatterCmds[i * 4 + 3] = 0;
		}
		// the command list goes into the ring too (16-byte aligned for the storage binding)
		long pad = (16 - (stagingHead % 16)) % 16;
		stagingHead += pad;
		long cmdPos = stage(scatterCmds, 0, n * 4, 0);
		if (cmdPos < 0) {
			// cannot happen (room for it was kept by every upload): copy one by one as before
			for (int i = 0; i < n; i++) {
				GL45.glCopyNamedBufferSubData(staging, buffer, (long) scatter.getInt(i * 3) * 4, (long) scatter.getInt(i * 3 + 1) * 4,
					(long) scatter.getInt(i * 3 + 2) * 4);
			}
			scatter.clear();
			return;
		}
		org.lwjgl.opengl.GL30.glBindBufferBase(org.lwjgl.opengl.GL43.GL_SHADER_STORAGE_BUFFER, 32, staging);
		org.lwjgl.opengl.GL30.glBindBufferBase(org.lwjgl.opengl.GL43.GL_SHADER_STORAGE_BUFFER, 33, buffer);
		org.lwjgl.opengl.GL30.glBindBufferRange(org.lwjgl.opengl.GL43.GL_SHADER_STORAGE_BUFFER, 34, staging, cmdPos, (long) n * 16);
		org.lwjgl.opengl.GL20.glUseProgram(program);
		org.lwjgl.opengl.GL30.glUniform1ui(countUniform, n);
		org.lwjgl.opengl.GL43.glDispatchCompute(n, 1, 1);
		org.lwjgl.opengl.GL42.glMemoryBarrier(org.lwjgl.opengl.GL43.GL_SHADER_STORAGE_BARRIER_BIT | org.lwjgl.opengl.GL42.GL_TEXTURE_FETCH_BARRIER_BIT
			| org.lwjgl.opengl.GL42.GL_VERTEX_ATTRIB_ARRAY_BARRIER_BIT);
		org.lwjgl.opengl.GL20.glUseProgram(0);
		scatter.clear();
	}

	/**
	 * writes {@code count} ints into the staging ring and returns their byte position, or -1 if the ring has no room
	 * (keeping {@code keep} bytes free)
	 */
	private long stage(int[] data, int from, int count, long keep) {
		long bytes = (long) count * 4;
		if (bytes + keep > stagingRoom()) {
			return -1;
		}
		long pos = stagingHead % stagingSize;
		if (pos + bytes > stagingSize) {
			long skip = stagingSize - pos;
			if (bytes + skip + keep > stagingRoom()) {
				return -1;
			}
			stagingHead += skip;
			pos = 0;
		}
		IntBuffer ib = stagingMap.position((int) pos).slice().order(java.nio.ByteOrder.nativeOrder()).asIntBuffer();
		ib.put(data, from, count);
		stagingMap.position(0);
		stagingHead += bytes;
		return pos;
	}

	/** the reserve, never more than a quarter of the ring (the harness can shrink it to stress uploads) */
	public long reserve() {
		return Math.min(SECTION_RESERVE, Math.min(stagingSize, roomCap) / 4);
	}

	public boolean uploadInts(int dstBuffer, long dstByteOffset, int[] data, int from, int count) {
		return uploadInts(dstBuffer, dstByteOffset, data, from, count, 0);
	}

	/**
	 * Copies {@code count} ints to any buffer through the staging ring: a memcpy here and a GPU-side copy ordered with
	 * the frame's other commands, so the driver never has to stall for a buffer the GPU is still reading. Returns
	 * false if the staging ring is full.
	 */
	private boolean uploadInts(int dstBuffer, long dstByteOffset, int[] data, int from, int count, long keep) {
		long bytes = (long) count * 4;
		if (bytes + keep > stagingRoom()) {
			return false;
		}
		long pos = stagingHead % stagingSize;
		if (pos + bytes > stagingSize) {
			// do not split: skip to the ring start
			long skip = stagingSize - pos;
			if (bytes + skip + keep > stagingRoom()) {
				return false;
			}
			stagingHead += skip;
			pos = 0;
		}
		IntBuffer ib = stagingMap.position((int) pos).slice().order(java.nio.ByteOrder.nativeOrder()).asIntBuffer();
		ib.put(data, from, count);
		stagingMap.position(0);
		GL45.glCopyNamedBufferSubData(staging, dstBuffer, pos, dstByteOffset, bytes);
		stagingHead += bytes;
		return true;
	}

	public void close() {
		if (stagingMap != null) {
			GL45.glUnmapNamedBuffer(staging);
			stagingMap = null;
		}
		GL15.glDeleteBuffers(staging);
		GL15.glDeleteBuffers(buffer);
		for (long f : fences) {
			if (f != 0) {
				GL32.glDeleteSync(f);
			}
		}
	}
}
