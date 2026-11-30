package dev.extremehorizons.render;

import dev.extremehorizons.compat.SodiumCompat;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.core.BlockPos;
import dev.extremehorizons.data.Levels;
import dev.extremehorizons.world.LodManager;
import dev.extremehorizons.world.LodNode;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import net.minecraft.client.Minecraft;
import org.lwjgl.opengl.GL45;
import org.lwjgl.system.MemoryUtil;

/**
 * Which chunk columns the real renderer is drawing right now: every render section of the column is built, and the
 * column is inside the renderer's own distance test. From that:
 * - LOD sections whose whole footprint is covered are skipped by the cull pass (no work at all),
 * - partially covered ones are drawn with a per-fragment mask test (exact chunk-column edges),
 * - everything else is drawn normally.
 * So the LODs fill exactly the gaps (unloaded, not yet built, beyond render distance) and nothing else.
 */
public final class VanillaCoverage {
	public static volatile boolean active;
	public static int originX, originZ;
	/** stats: chunk columns covered, LOD sections fully covered / partially covered (last frame) */
	public static int statColumns, statCovered, statPartial;
	/** columns in hand-over (real chunk fading in over its LOD) this frame */
	public static int fadingColumns;

	/** when each loaded chunk arrived on the client (client thread) */
	private static final it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap loadedAt = new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap();
	/** columns whose hand-over started, and when */
	private static final it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap fadeStart = new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap();
	/** a chunk counts as new (fades in) when the renderer first draws it within this long after it loaded */
	private static final long NEW_CHUNK_MS = 6000;

	public static void chunkLoaded(int cx, int cz) {
		loadedAt.put(net.minecraft.world.level.ChunkPos.pack(cx, cz), System.currentTimeMillis());
	}

	public static void chunkUnloaded(int cx, int cz) {
		long k = net.minecraft.world.level.ChunkPos.pack(cx, cz);
		loadedAt.remove(k);
		fadeStart.remove(k);
	}

	private static final int S = LodRenderer.MASK_SIZE;
	/**
	 * per column: 0 the LOD is drawn, 1..252 handing over (fading), 253 covered but the LOD keeps what is under the
	 * water, 254 (shaderpacks, beyond shaderCoverage) only the LOD water is hidden, 255 covered
	 */
	private static final byte[] mask = new byte[S * S];
	static final byte WATER_ONLY = (byte) 254;
	/**
	 * R147: a real column beyond the shaderpack's fade radius (no water): the LOD stays behind its terrain, only what of
	 * the LOD stands over the real column's highest block is dropped (DhProgram, with the tops buffer) - a predicted
	 * tree where the world has air floated over the real chunks there until its node was rebuilt with them
	 */
	static final byte ABOVE_ONLY = (byte) 251;
	/** the tops buffer's slots (absolute chunk position modulo S): the chunk each holds, and when it was read */
	private static final long[] topChunk = new long[S * S], topReadAt = new long[S * S];
	private static java.nio.ShortBuffer topStaging;
	/** harness A/B: no ABOVE_ONLY (the LOD whole behind the real chunks past the fade radius, as before) */
	public static volatile boolean debugNoAboveOnly;

	static {
		Arrays.fill(topChunk, Long.MIN_VALUE);
	}
	/**
	 * the pack's own real / LOD water hand-over was switched off (Chocapic family: Bliss, IrisDhPath): its real water
	 * is drawn whole out to the render distance, so the LOD water must step aside there. Packs that cross-fade the two
	 * themselves (Complementary: LOD water fades in from 40% of the distance, real water out at the edge) keep it - hidden
	 * there, their faded real water showed its own edge as a dark line across the sea
	 */
	public static volatile boolean packWaterStacks;
	/** ints of section cover bits per column (LodRenderer.MASK_WORDS: up to 256 sections, a 4096-tall world) */
	private static final int W = LodRenderer.MASK_WORDS;
	/** per column, which real sections cover the LOD (SodiumCompat.coverBits); all set without Sodium */
	private static final int[] cover = new int[S * S * W];
	private static final int[] coverUploaded = new int[S * S * W];
	/** the cover bits' lowest section y; words used (0: no per-section data, the column decides) */
	public static int coverMinSY, coverWords;
	private static java.nio.IntBuffer coverStaging;
	private static final byte[] uploaded = new byte[S * S];
	/** harness covwatch: coverage lost between consecutive frames (see update) */
	public static volatile boolean debugWatch;
	public static long watchDrops, watchWaterDrops, watchFrames, watchStale, watchStaleFrames;
	private static boolean staleThisFrame;
	/** harness covfix off: the pre-R129 flags (on the node's newest slots, not the drawn ones) */
	public static volatile boolean debugOldSlots;
	public static final java.util.List<String> watchLog = new java.util.ArrayList<>();
	private static int watchOriginX = Integer.MIN_VALUE, watchOriginZ = Integer.MIN_VALUE;
	private static final int[] sat = new int[(S + 1) * (S + 1)];
	private static final int[] satFull = new int[(S + 1) * (S + 1)];
	private static ByteBuffer staging;
	private static boolean dirtyUpload = true;

	/** harness A/B: columns past the game's far plane still count as covered (R119) */
	public static volatile boolean debugNoFarCut;

	private VanillaCoverage() {
	}

	static void update(LodRenderer r, LodManager m, LodRenderer.Frame f) {
		update(r, m, f, 1f);
	}

	/**
	 * @param radiusFraction only columns within this fraction of the render distance count as covered. Shaderpacks
	 *                       fade real terrain out towards their edge and expect LODs behind it there (0.4 = the inner
	 *                       part no pack fades).
	 */
	static void update(LodRenderer r, LodManager m, LodRenderer.Frame f, float radiusFraction) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.level == null) {
			active = false;
			return;
		}
		int rd = mc.options.getEffectiveRenderDistance();
		float reach = rd * 16f;
		int camBX = (int) Math.floor(f.camX), camBZ = (int) Math.floor(f.camZ);
		int camCX = camBX >> 4, camCZ = camBZ >> 4;
		originX = camCX - S / 2;
		originZ = camCZ - S / 2;

		// columns the real renderer drew this frame (culling already ran): exactly where it has terrain on screen
		Arrays.fill(mask, (byte) 0);
		// shaderpacks: a water column still being built hides only the LOD water where the real water is drawn
		// (WATER_ONLY + the section bits; the plain path has no WATER_ONLY)
		boolean ok = SodiumCompat.drawnColumns(mask, S, originX, originZ, f.camY, radiusFraction < 1f ? WATER_ONLY : 0);
		if (!ok) {
			ok = vanillaDrawnColumns(mc);
		}
		if (dev.extremehorizons.core.EhConfig.get().debugNoCoverage) {
			Arrays.fill(mask, (byte) 0);
		}
		if (!ok) {
			if (active) {
				clearFlags(r, m);
			}
			active = false;
			return;
		}
		if (radiusFraction < 1f) {
			float lim = rd * 16f * radiusFraction;
			float lim2 = lim * lim;
			for (int z = 0; z < S; z++) {
				for (int x = 0; x < S; x++) {
					int i = z * S + x;
					if (mask[i] == 0) {
						continue;
					}
					// farthest point of the column, horizontally
					double cx = (originX + x) * 16.0, cz = (originZ + z) * 16.0;
					double fx = Math.max(Math.abs(cx - f.camX), Math.abs(cx + 16 - f.camX));
					double fz = Math.max(Math.abs(cz - f.camZ), Math.abs(cz + 16 - f.camZ));
					if (fx * fx + fz * fz > lim2) {
						// the LOD terrain stays behind the real terrain here - not the LOD water where the pack draws its
						// real water whole: Bliss shaded the two surfaces stacked (a lighter, chunk-edged patch of sea or
						// lake from 40% of the render distance on). WATER_ONLY: only the LOD water steps aside
						mask[i] = packWaterStacks && SodiumCompat.hasWater(originX + x, originZ + z) ? WATER_ONLY : debugNoAboveOnly ? 0 : ABOVE_ONLY;
					}
				}
			}
		}
		// the game's far plane (R119): from about a thousand blocks up the real chunks below lie at or past it. The
		// renderer still lists their sections, but what they draw is cut where the plane crosses them - the sky in
		// chunk-sized rectangles with stripes (the plane's depth, fragment by fragment), flickering as the camera
		// moves. A column whose ground may reach the plane is not covered: its LOD is drawn behind what is left of it.
		if (!debugNoFarCut) {
			float far = Math.max(rd * 16f * 4f, mc.options.cloudRange().get() * 16f) - 32f;
			double dy = Math.max(0, f.camY - (mc.level.getSeaLevel() - 24));
			if (dy > far - reach * 1.5f) {
				double far2 = (double) far * far - dy * dy;
				for (int z = 0; z < S; z++) {
					for (int x = 0; x < S; x++) {
						int i = z * S + x;
						if (mask[i] == 0) {
							continue;
						}
						double cx = (originX + x) * 16.0, cz = (originZ + z) * 16.0;
						double fx = Math.max(Math.abs(cx - f.camX), Math.abs(cx + 16 - f.camX));
						double fz = Math.max(Math.abs(cz - f.camZ), Math.abs(cz + 16 - f.camZ));
						if (fx * fx + fz * fz > far2) {
							mask[i] = 0;
						}
					}
				}
			}
		}
		// hand-over: a column whose chunk loaded moments ago starts covered-but-fading; the LOD fades out over it.
		// (A column that simply comes into view - the camera turned - was never shown as LOD: covered at once.)
		int fadeMs = dev.extremehorizons.core.EhConfig.get().handoverFadeMs;
		long now = System.currentTimeMillis();
		int cols = 0, fading = 0;
		for (int z = 0; z < S; z++) {
			for (int x = 0; x < S; x++) {
				int i = z * S + x;
				if (mask[i] == 0 || mask[i] == WATER_ONLY || mask[i] == ABOVE_ONLY) {
					continue;
				}
				cols++;
				byte v = (byte) 255;
				if (fadeMs > 0) {
					long k = net.minecraft.world.level.ChunkPos.pack(originX + x, originZ + z);
					long start = fadeStart.get(k);
					if (start == 0) {
						long at = loadedAt.get(k);
						if (at != 0 && now - at < NEW_CHUNK_MS) {
							start = now;
							fadeStart.put(k, now);
						}
					}
					if (start != 0) {
						long t = now - start;
						if (t < fadeMs) {
							v = (byte) Math.max(1, Math.min(252, (int) (t * 255 / fadeMs)));
							fading++;
						}
					}
				}
				if (v == (byte) 255 && f.camY >= SodiumCompat.waterFloor(originX + x, originZ + z) - 1
					&& !dev.extremehorizons.core.EhConfig.get().debugNoUnderwaterKeep) {
					// covered, but the LOD keeps what is under the water (Sodium builds deep floors late) - only for a
					// camera above the water's floor: below it (in a cave under a river) that kept LOD cave walls drawn
					// over the real ones
					v = (byte) 253;
				}
				mask[i] = v;
			}
		}
		if (fadeStart.size() > 4096) {
			fadeStart.long2LongEntrySet().removeIf(e -> now - e.getLongValue() > fadeMs);
		}
		fadingColumns = fading;
		statColumns = cols;
		statCovered = 0;
		statPartial = 0;
		if (debugWatch && originX == watchOriginX && originZ == watchOriginZ) {
			// harness covwatch: columns covered last frame (LOD hidden) that are not now - the LOD (and its water) back
			// over real terrain for as long as it lasts
			for (int i = 0; i < mask.length; i++) {
				byte was = uploaded[i], cur = mask[i];
				boolean wasCovered = was == (byte) 255 || was == (byte) 253 || was == WATER_ONLY;
				boolean nowCovered = cur == (byte) 255 || cur == (byte) 253 || cur == WATER_ONLY;
				if (wasCovered && !nowCovered) {
					watchDrops++;
					int cx = originX + i % S, cz = originZ + i / S;
					double dx = (cx * 16 + 8) - f.camX, dz = (cz * 16 + 8) - f.camZ;
					boolean water = SodiumCompat.hasWater(cx, cz);
					if (water) {
						watchWaterDrops++;
					}
					if (watchLog.size() < 40) {
						double len = Math.max(1e-6, Math.sqrt(dx * dx + dz * dz));
						double ang = Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, (dx * f.lookX + dz * f.lookZ) / len
							/ Math.max(1e-6, Math.sqrt(f.lookX * f.lookX + f.lookZ * f.lookZ))))));
						watchLog.add(String.format(java.util.Locale.ROOT, "f%d chunk %d %d dist %.0f angle %.0f was %d now %d water %b", watchFrames, cx, cz,
							len, ang, was & 255, cur & 255, water));
					}
				}
			}
		}
		watchOriginX = originX;
		watchOriginZ = originZ;
		watchFrames++;
		if (radiusFraction < 1f) {
			uploadTops(r, mc, now);
		}
		if (dirtyUpload || !Arrays.equals(mask, uploaded)) {
			upload(r);
			System.arraycopy(mask, 0, uploaded, 0, mask.length);
			dirtyUpload = false;
		}
		// per real section (16 blocks tall): which of a covered column's heights the renderer really has
		int sectionsY = mc.level.getMaxSectionY() - mc.level.getMinSectionY() + 1;
		int words = Math.min(W, (sectionsY + 31) >> 5);
		// the rows with a set mask: only their columns' bits are written (and read) - compared and uploaded, not all 128
		// rows (half a megabyte compared, copied and sent every frame while flying)
		int rowLo = S, rowHi = -1;
		for (int z = 0; z < S; z++) {
			for (int x = 0, o = z * S; x < S; x++) {
				if (mask[o + x] != 0) {
					rowLo = Math.min(rowLo, z);
					rowHi = z;
					break;
				}
			}
		}
		if (SodiumCompat.coverBits(cover, mask, S, W)) {
			coverWords = words;
			coverMinSY = SodiumCompat.coverMinSY();
		} else {
			Arrays.fill(cover, -1);
			coverWords = 0;
			coverMinSY = mc.level.getMinSectionY();
			rowLo = 0;
			rowHi = S - 1;
		}
		if (rowHi >= rowLo) {
			int from = rowLo * S * W, to = (rowHi + 1) * S * W;
			if (!Arrays.equals(cover, from, to, coverUploaded, from, to)) {
				if (coverStaging == null) {
					coverStaging = MemoryUtil.memAllocInt(S * S * W);
				}
				coverStaging.clear();
				coverStaging.put(cover, from, to - from).flip();
				GL45.glNamedBufferSubData(r.coverBuffer(), (long) from * 4, coverStaging);
				System.arraycopy(cover, from, coverUploaded, from, to - from);
			}
		}
		// summed-area tables for O(1) footprint queries: any real chunk / fully handed over
		for (int z = 0; z < S; z++) {
			int row = 0, rowFull = 0;
			for (int x = 0; x < S; x++) {
				byte b = mask[z * S + x];
				row += b != 0 ? 1 : 0;
				rowFull += b == (byte) 255 ? 1 : 0;
				sat[(z + 1) * (S + 1) + x + 1] = sat[z * (S + 1) + x + 1] + row;
				satFull[(z + 1) * (S + 1) + x + 1] = satFull[z * (S + 1) + x + 1] + rowFull;
			}
		}

		// only the nodes over a covered column get flags: the drawn nodes' keys are scanned (no node touched), the rest
		// keep 0 - the sections flagged last time and not now are reset (walking every drawn node and section, ~13k and
		// ~24k at quality 48, was 1-8 ms of every frame)
		List<LodNode> nodes = m.drawnNodes();
		List<int[]> slotArrays = m.drawnSlotArrays();
		staleThisFrame = false;
		it.unimi.dsi.fastutil.longs.LongArrayList keys = m.drawKeys();
		long[] ka = keys.elements();
		int[] mirror = r.sectionMirror();
		for (int i = 0, n = Math.min(keys.size(), nodes.size()); i < n; i++) {
			long key = ka[i];
			int level = Levels.keyLevel(key);
			int chunkShift = level + 1; // node = (2 << level) chunks per side
			int size = 1 << chunkShift;
			int x0 = (Levels.keyX(key) << chunkShift) - originX, z0 = (Levels.keyZ(key) << chunkShift) - originZ;
			if (x0 >= S || z0 >= S || x0 + size <= 0 || z0 + size <= 0) {
				continue;
			}
			int ax = Math.max(0, x0), az = Math.max(0, z0), bx = Math.min(S, x0 + size), bz = Math.min(S, z0 + size);
			int covered = sat[bz * (S + 1) + bx] - sat[az * (S + 1) + bx] - sat[bz * (S + 1) + ax] + sat[az * (S + 1) + ax];
			if (covered == 0) {
				continue;
			}
			LodNode node = nodes.get(i);
			// the sections the draw list really has for this node (a node rebuilt since has new slots, not drawn yet)
			int[] drawnSlots = i < slotArrays.size() && !debugOldSlots ? slotArrays.get(i) : node.slots;
			if (drawnSlots == null) {
				continue;
			}
			if (debugWatch && drawnSlots != node.slots) {
				// harness covwatch: a node over real chunks rebuilt since the draw list was made (these lost their flags
				// before R129: the LOD drawn whole over the real chunk for that frame)
				watchStale++;
				staleThisFrame = true;
			}
			int full = satFull[bz * (S + 1) + bx] - satFull[az * (S + 1) + bx] - satFull[bz * (S + 1) + ax] + satFull[az * (S + 1) + ax];
			boolean inside = ax == x0 && az == z0 && bx == x0 + size && bz == z0 + size;
			// fully covered (skipped) only once every column is handed over; fading ones are drawn by the fade pass
			int flagsH = inside && full == size * size ? 1 : 2;
			int sectionBlocks = Levels.sectionBlocks(node.level);
			for (int s = 0; s < drawnSlots.length; s++) {
				int slot = drawnSlots[s];
				int flags = 0;
				if (flagsH != 0) {
					// the real sections over this LOD section's height, per column of its footprint: skipped when all of
					// them stand in for it, masked per pixel when some do
					int oy = mirror[slot * 12 + 1];
					int lo = Math.floorDiv(oy, 16) - coverMinSY, hi = Math.floorDiv(oy + sectionBlocks - 1, 16) - coverMinSY;
					boolean any = false, all = flagsH == 1;
					for (int z = az; z < bz && (all || !any); z++) {
						for (int x = ax; x < bx && (all || !any); x++) {
							int c = z * S + x;
							if (mask[c] == 0) {
								all = false;
								continue;
							}
							int bits = rangeBits(c, lo, hi);
							any |= bits != 0;
							all &= bits == 2 && mask[c] == (byte) 255;
						}
					}
					flags = all ? 1 : any ? 2 : 0;
				}
				r.setSectionFlags(slot, flags);
				if (flags != 0) {
					flaggedNow.add(slot);
					nowBits.set(slot);
				}
				if (flags == 1) {
					statCovered++;
				} else if (flags == 2) {
					statPartial++;
				}
			}
		}
		if (staleThisFrame) {
			watchStaleFrames++;
		}
		for (int k = 0; k < flaggedPrev.size(); k++) {
			int slot = flaggedPrev.getInt(k);
			if (!nowBits.get(slot)) {
				r.setSectionFlags(slot, 0);
			}
		}
		for (int k = 0; k < flaggedNow.size(); k++) {
			nowBits.clear(flaggedNow.getInt(k));
		}
		it.unimi.dsi.fastutil.ints.IntArrayList t = flaggedPrev;
		flaggedPrev = flaggedNow;
		flaggedNow = t;
		flaggedNow.clear();
		active = true;
	}

	/** sections with flags set last update (only these can have any: setSection writes 0) */
	private static it.unimi.dsi.fastutil.ints.IntArrayList flaggedPrev = new it.unimi.dsi.fastutil.ints.IntArrayList(),
		flaggedNow = new it.unimi.dsi.fastutil.ints.IntArrayList();
	private static final java.util.BitSet nowBits = new java.util.BitSet(LodRenderer.MAX_SLOTS);

	/** cover bits of column c over sections [lo, hi] (relative): 0 none set, 1 some, 2 all */
	private static int rangeBits(int c, int lo, int hi) {
		int top = (coverWords == 0 ? W : coverWords) * 32 - 1;
		if (hi < 0 || lo > top) {
			return 0;
		}
		boolean partial = lo < 0 || hi > top;
		lo = Math.max(0, lo);
		hi = Math.min(top, hi);
		boolean any = false, all = !partial;
		for (int w = lo >> 5; w <= hi >> 5; w++) {
			int a = Math.max(lo, w << 5) & 31, b = Math.min(hi, (w << 5) + 31) & 31;
			int m = (b == 31 ? -1 : (1 << (b + 1)) - 1) & (-1 << a);
			int v = cover[c * W + w] & m;
			any |= v != 0;
			all &= v == m;
		}
		return all ? 2 : any ? 1 : 0;
	}

	/** harness: this frame's cover bits for chunk column (cx, cz) as text (bit = real section stands in for the LOD) */
	public static String debugCover(int cx, int cz) {
		int x = cx - originX, z = cz - originZ;
		if (x < 0 || z < 0 || x >= S || z >= S) {
			return "-";
		}
		StringBuilder sb = new StringBuilder();
		int n = (coverWords == 0 ? W : coverWords) * 32;
		for (int i = n - 1; i >= 0; i--) {
			sb.append((cover[(z * S + x) * W + (i >> 5)] >>> (i & 31) & 1) != 0 ? '1' : '.');
		}
		return "sections from " + coverMinSY + " (top first): " + sb;
	}

	/** harness: this frame's mask value for chunk column (cx, cz) (-1 outside) */
	public static int debugMask(int cx, int cz) {
		int x = cx - originX, z = cz - originZ;
		return x < 0 || z < 0 || x >= S || z >= S ? -1 : mask[z * S + x] & 255;
	}

	/** coverage not used this frame (shaderpack blends LODs itself): no flags, no mask */
	static void disable(LodRenderer r, LodManager m) {
		if (active) {
			clearFlags(r, m);
		}
		active = false;
		fadingColumns = 0;
		statColumns = 0;
		statCovered = 0;
		statPartial = 0;
	}

	private static void clearFlags(LodRenderer r, LodManager m) {
		for (int k = 0; k < flaggedPrev.size(); k++) {
			r.setSectionFlags(flaggedPrev.getInt(k), 0);
		}
		flaggedPrev.clear();
	}

	/** vanilla renderer: its visible, compiled, non-empty sections */
	private static boolean vanillaDrawnColumns(Minecraft mc) {
		if (SodiumCompat.LOADED) {
			return false;
		}
		for (SectionRenderDispatcher.RenderSection section : mc.levelRenderer.getVisibleSections()) {
			SectionMesh mesh = section.getSectionMesh();
			if (mesh == CompiledSectionMesh.UNCOMPILED || mesh == CompiledSectionMesh.EMPTY) {
				continue;
			}
			BlockPos o = section.getRenderOrigin();
			int x = (o.getX() >> 4) - originX, z = (o.getZ() >> 4) - originZ;
			if (x >= 0 && z >= 0 && x < S && z < S) {
				mask[z * S + x] = 1;
			}
		}
		return true;
	}

	/**
	 * the real highest block of every block column of the chunks marked ABOVE_ONLY / WATER_ONLY (the client chunk's
	 * WORLD_SURFACE heightmap) into their tops slots: a chunk new to its slot at once, the others again about once a second
	 * (trees cut, blocks placed), at most 48 chunks a frame
	 */
	private static void uploadTops(LodRenderer r, Minecraft mc, long now) {
		int budget = 48;
		int minY = mc.level.getMinY();
		for (int i = 0; i < mask.length && budget > 0; i++) {
			if (mask[i] != ABOVE_ONLY && mask[i] != WATER_ONLY) {
				continue;
			}
			int cx = originX + i % S, cz = originZ + i / S;
			int slot = (cz & (S - 1)) * S + (cx & (S - 1));
			long key = net.minecraft.world.level.ChunkPos.pack(cx, cz);
			if (topChunk[slot] == key && now - topReadAt[slot] < 1000) {
				continue;
			}
			var ch = mc.level.getChunkSource().getChunk(cx, cz, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, false);
			if (ch == null) {
				continue;
			}
			if (topStaging == null) {
				topStaging = MemoryUtil.memAllocShort(LodRenderer.TOP_COLUMNS);
			}
			topStaging.clear();
			for (int z = 0; z < 16; z++) {
				for (int x = 0; x < 16; x++) {
					int h = ch.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, x, z);
					topStaging.put((short) (h < minY ? 0 : Math.min(65535, h - minY + 1)));
				}
			}
			topStaging.flip();
			GL45.glNamedBufferSubData(r.topBuffer(), (long) slot * LodRenderer.TOP_COLUMNS * 2, topStaging);
			topChunk[slot] = key;
			topReadAt[slot] = now;
			budget--;
		}
	}

	private static void upload(LodRenderer r) {
		if (staging == null) {
			staging = MemoryUtil.memAlloc(S * S);
		}
		staging.clear();
		staging.put(mask).flip();
		GL45.glNamedBufferSubData(r.maskBuffer(), 0, staging);
	}
}
