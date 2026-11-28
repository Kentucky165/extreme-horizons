package dev.extremehorizons.gen.structure;

import dev.extremehorizons.data.MaterialRegistry;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import java.util.BitSet;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

/**
 * One structure as the LODs draw it: its blocks reduced to voxels for every LOD level from {@link #minLevel} up.
 * <ul>
 * <li>level 0: every block its pieces set - the air they cleared too (a house cut into a slope)</li>
 * <li>coarser levels: the structure's hull. A building is a shell of one-block walls around air; counted block by
 * block (the rule real chunks are reduced by) a house is a quarter of the 4-block voxels it stands in and vanished
 * from 1.5 km on, an end city's towers from 800 blocks. Seen from that far it is a solid shape: every column of a
 * piece counts as filled between its lowest and highest block, and a voxel is the structure's where enough of it
 * lies inside that hull (half at level 1, a quarter from level 3: a 9-block tower stays one 16-block voxel wide
 * instead of nothing). Arches, bridges and overhangs stay open (their columns hold only the lintel).</li>
 * </ul>
 * Positions are world voxels of the level, packed relative to the model's corner. Immutable.
 */
public final class StructureModel {
	public static final int MAX_LEVEL = 5;
	/** nothing starts there (the biome or the terrain said no) */
	public static final StructureModel EMPTY = new StructureModel();
	/**
	 * a material of level 0: a block no LOD draws (a fence, a door, a torch, a flower). Where it took the place of solid
	 * ground the ground is opened; water stays water (a wreck's door was an air pocket in the sea, its sides drawn)
	 */
	public static final char THIN = 0xFFFF;
	/** harness: models note which undrawn blocks they hold */
	public static volatile boolean DEBUG_UNDRAWN;
	/** harness A/B (R94): the ground raised to each column's lowest block as before, eaves and all */
	public static volatile boolean FILL_TO_LOWEST;

	/** the block box of everything it holds */
	public final int minX, minY, minZ, maxX, maxY, maxZ;
	/** voxels are held for levels minLevel..MAX_LEVEL */
	public final int minLevel;
	/** per level: dy << 22 | dz << 11 | dx (in voxels of the level, from the voxel holding the box's corner) */
	final int[][] pos = new int[MAX_LEVEL + 1][];
	/** per level: the material of each voxel; 0 = air the structure cleared (level 0 only, listed first) */
	final char[][] mat = new char[MAX_LEVEL + 1][];
	/**
	 * per level: columns standing on the ground (the same packing, dy = the row the ground is raised to, exclusive):
	 * the ground is raised under them where the LOD's terrain lies lower - the world's own terrain is shaped to its
	 * villages' houses (a "beard"), the predicted terrain is not, and houses on a slope stood on air. The row is the
	 * column's lowest block, but never above the piece's own ground level (R94: under a roof's overhang the lowest
	 * block is the eave - the ground was raised to it, every house stood in a shell of grass or snow blocks)
	 */
	final int[][] fill = new int[MAX_LEVEL + 1][];
	/**
	 * the pieces the world shapes its ground to (rigid pieces of a structure with a beard), six numbers each: the box
	 * min x, min z, max x, max z, the ground level (the first row of air over it) and the box's top
	 */
	public final int[] pads;
	/** the box of all of them (min > max: none) */
	public final int padMinX, padMinZ, padMaxX, padMaxZ;
	/** the coarsest level it has a voxel at (-1: none) */
	public final int topLevel;
	public final long bytes;
	public final String name;
	public final int blocks, pieces;
	public final float assembleMs, placeMs, reduceMs;
	/** columns whose ground the placing asked for, and the time in it */
	public final int groundColumns;
	public final float groundMs;
	/** harness: the blocks it holds that an LOD does not draw (the commonest, with their counts) */
	public String undrawn = "";

	private StructureModel() {
		pads = new int[0];
		padMinX = padMinZ = Integer.MAX_VALUE;
		padMaxX = padMaxZ = Integer.MIN_VALUE;
		groundColumns = 0;
		groundMs = 0;
		minX = minY = minZ = 0;
		maxX = maxY = maxZ = -1;
		minLevel = 0;
		topLevel = -1;
		bytes = 0;
		name = "";
		blocks = pieces = 0;
		assembleMs = placeMs = reduceMs = 0;
	}

	public boolean isEmpty() {
		return topLevel < 0;
	}

	/** voxels at a level (0 when the level is not held) */
	public int voxels(int level) {
		return pos[level] == null ? 0 : pos[level].length;
	}

	/** a voxel of the model: its world voxel position at the level and its material (0: cleared) */
	public interface VoxelConsumer {
		void accept(int vx, int vy, int vz, int material);
	}

	/** harness: every voxel held for a level */
	public void forEach(int level, VoxelConsumer out) {
		int[] p = pos[level];
		if (p == null) {
			return;
		}
		int s = 1 << level;
		int vx0 = Math.floorDiv(minX, s), vy0 = Math.floorDiv(minY, s), vz0 = Math.floorDiv(minZ, s);
		for (int i = 0; i < p.length; i++) {
			out.accept(vx0 + (p[i] & 0x7FF), vy0 + (p[i] >>> 22), vz0 + (p[i] >>> 11 & 0x7FF), mat[level][i]);
		}
	}

	static int pack(int dx, int dy, int dz) {
		return dy << 22 | dz << 11 | dx;
	}

	/** share of a voxel that must lie inside the hull, in 1/256 */
	private static int threshold(int level) {
		return level <= 1 ? 128 : level == 2 ? 90 : 64;
	}

	/** the finest level kept for a structure a node of {@code level} asks for: its own, or the tier it belongs to */
	static int keepFrom(int level) {
		return level == 0 ? 0 : level <= 2 ? 1 : 3;
	}

	/**
	 * @param grounded per piece (and one more for the structure's own afterPlace): its columns stand on the ground
	 * @param groundY per piece (the same indices): the first block row over the ground the world shapes for it (the
	 *     beard's top: its box's floor + its ground level delta), MAX_VALUE: none (it follows the terrain block by block)
	 * @param pads see {@link #pads}
	 * @param reqLevel the finest level wanted
	 * @param sea the sea's level (MIN_VALUE: the dimension has none): from level 1 up, what lies wholly under its surface
	 *     is left out - an ocean monument's roof is two blocks under water, and as 16-block voxels it stood in the
	 *     sea's top voxel: prismarine islands
	 */
	StructureModel(StampWorld world, String name, int pieces, boolean[] grounded, int[] groundY, int[] pads, int reqLevel, int sea, float assembleMs,
		float placeMs) {
		long t0 = System.nanoTime();
		this.pads = pads;
		int pa = Integer.MAX_VALUE, pb = Integer.MAX_VALUE, pc = Integer.MIN_VALUE, pd = Integer.MIN_VALUE;
		for (int q = 0; q + 5 < pads.length; q += 6) {
			pa = Math.min(pa, pads[q]);
			pb = Math.min(pb, pads[q + 1]);
			pc = Math.max(pc, pads[q + 2]);
			pd = Math.max(pd, pads[q + 3]);
		}
		padMinX = pa;
		padMinZ = pb;
		padMaxX = pc;
		padMaxZ = pd;
		MaterialRegistry mats = MaterialRegistry.get();
		int n = world.written;
		int[] bx = new int[n], by = new int[n], bz = new int[n], bp = new int[n];
		char[] bm = new char[n];
		byte[] kind = new byte[n]; // 0 cleared (air or nothing an LOD draws), 1 opaque, 2 water
		Int2IntOpenHashMap matOf = new Int2IntOpenHashMap();
		matOf.defaultReturnValue(-1);
		Int2IntOpenHashMap undrawnCount = new Int2IntOpenHashMap();
		int k = 0;
		int x0 = Integer.MAX_VALUE, y0 = Integer.MAX_VALUE, z0 = Integer.MAX_VALUE, x1 = Integer.MIN_VALUE, y1 = Integer.MIN_VALUE, z1 = Integer.MIN_VALUE;
		for (StampWorld.Chunk c : world.chunks()) {
			var it = c.blocks.int2LongEntrySet().fastIterator();
			while (it.hasNext()) {
				var e = it.next();
				int key = e.getIntKey();
				long v = e.getLongValue();
				int id = (int) v;
				int m = matOf.get(id);
				if (m < 0) {
					BlockState st = Block.stateById(id);
					m = mats.idOf(st);
					byte cls = mats.classOf(m);
					// kind in the top bits: 1 opaque, 2 water, 0 anything else (air, plants, thin blocks)
					m |= (cls == MaterialRegistry.CLASS_OPAQUE ? 1 : cls == MaterialRegistry.CLASS_WATER ? 2 : 0) << 20;
					if (st.isAir()) {
						m |= 1 << 22;
					}
					matOf.put(id, m);
				}
				int x = (c.cx << 4) + (key & 15), z = (c.cz << 4) + ((key >> 4) & 15), y = (key >> 8) + world.minY;
				bx[k] = x;
				by[k] = y;
				bz[k] = z;
				bp[k] = (int) (v >>> 32);
				kind[k] = (byte) (m >>> 20 & 3);
				bm[k] = kind[k] == 0 ? ((m >>> 22 & 1) != 0 ? 0 : THIN) : (char) (m & 0xFFFF);
				if (kind[k] == 0 && DEBUG_UNDRAWN) {
					undrawnCount.addTo(id, 1);
				}
				x0 = Math.min(x0, x);
				y0 = Math.min(y0, y);
				z0 = Math.min(z0, z);
				x1 = Math.max(x1, x);
				y1 = Math.max(y1, y);
				z1 = Math.max(z1, z);
				k++;
			}
		}
		n = k;
		if (!undrawnCount.isEmpty()) {
			StringBuilder sb = new StringBuilder();
			undrawnCount.int2IntEntrySet().stream().sorted((a, b) -> b.getIntValue() - a.getIntValue()).limit(10).forEach(e -> {
				BlockState st = Block.stateById(e.getIntKey());
				sb.append(' ').append(st.getBlock().getDescriptionId().replace("block.minecraft.", "")).append(st.getFluidState().isEmpty() ? "" : "(wet)").append('=')
					.append(e.getIntValue());
			});
			undrawn = sb.toString();
		}
		this.name = name;
		this.pieces = pieces;
		this.blocks = n;
		this.minLevel = reqLevel;
		this.assembleMs = assembleMs;
		this.placeMs = placeMs;
		this.groundColumns = world.groundColumns;
		this.groundMs = world.groundNanos / 1e6f;
		if (n == 0 || x1 - x0 >= 2040 || z1 - z0 >= 2040 || y1 - y0 >= 1020) {
			minX = minY = minZ = 0;
			maxX = maxY = maxZ = -1;
			topLevel = -1;
			bytes = 0;
			reduceMs = 0;
			return;
		}
		minX = x0;
		minY = y0;
		minZ = z0;
		maxX = x1;
		maxY = y1;
		maxZ = z1;
		int top = -1;
		long size = 0;
		if (reqLevel == 0) {
			// every block as it is: what was cleared first, then what was built
			int[] p = new int[n];
			char[] m = new char[n];
			int o = 0;
			for (int pass = 0; pass < 2; pass++) {
				for (int i = 0; i < n; i++) {
					if ((kind[i] == 0) == (pass == 0)) {
						p[o] = pack(bx[i] - x0, by[i] - y0, bz[i] - z0);
						m[o++] = bm[i];
					}
				}
			}
			pos[0] = p;
			mat[0] = m;
			// the lowest block of each column of the pieces that stand on the ground, at most the piece's ground level
			Long2LongOpenHashMap low = new Long2LongOpenHashMap();
			low.defaultReturnValue(Long.MAX_VALUE);
			for (int i = 0; i < n; i++) {
				int piece = Math.min(bp[i], grounded.length - 1);
				if (kind[i] == 1 && grounded[piece]) {
					long col = (long) (bz[i] - z0) << 11 | (bx[i] - x0);
					int to = (FILL_TO_LOWEST ? by[i] : Math.min(by[i], groundY[piece])) - y0;
					if (to < low.get(col)) {
						low.put(col, to);
					}
				}
			}
			IntArrayList f = new IntArrayList(low.size());
			for (var e : low.long2LongEntrySet()) {
				if (e.getLongValue() >= 0) { // (under the model's lowest block: nothing of it stands there)
					f.add((int) e.getLongValue() << 22 | (int) e.getLongKey());
				}
			}
			fill[0] = f.toIntArray();
			size += n * 6L + fill[0].length * 4L;
			for (int i = 0; i < n && top < 0; i++) {
				if (kind[i] != 0) {
					top = 0;
				}
			}
		}
		if (reqLevel <= MAX_LEVEL) {
			// the hull: per piece and column, everything between its lowest and highest opaque block
			int dx = x1 - x0 + 1, dy = y1 - y0 + 1, dz = z1 - z0 + 1;
			Long2LongOpenHashMap range = new Long2LongOpenHashMap();
			range.defaultReturnValue(-1L);
			Int2IntOpenHashMap matCount = new Int2IntOpenHashMap();
			for (int i = 0; i < n; i++) {
				if (kind[i] != 1) {
					continue;
				}
				matCount.addTo(bm[i], 1);
				long col = (long) bp[i] << 40 | (long) (bz[i] - z0) << 20 | (bx[i] - x0);
				long r = range.get(col);
				int y = by[i] - y0;
				if (r == -1L) {
					range.put(col, (long) y << 32 | y);
				} else {
					int lo = (int) (r >>> 32), hi = (int) r;
					if (y < lo || y > hi) {
						range.put(col, (long) Math.min(lo, y) << 32 | Math.max(hi, y));
					}
				}
			}
			int common = 0, commonN = 0;
			for (var e : matCount.int2IntEntrySet()) {
				if (e.getIntValue() > commonN) {
					commonN = e.getIntValue();
					common = e.getIntKey();
				}
			}
			long cells = (long) dx * dy * dz;
			if (commonN > 0 && cells < (1L << 31)) {
				BitSet hull = new BitSet((int) cells);
				// columns of the grounded pieces (block columns of the box)
				BitSet groundCols = new BitSet(dx * dz);
				// per block column: the lowest ground level (world y) of the grounded pieces standing in it
				Int2IntOpenHashMap groundAt = new Int2IntOpenHashMap();
				groundAt.defaultReturnValue(Integer.MAX_VALUE);
				for (var e : range.long2LongEntrySet()) {
					long col = e.getLongKey();
					int cx = (int) (col & 0xFFFFF), cz = (int) (col >>> 20 & 0xFFFFF), piece = Math.min((int) (col >>> 40), grounded.length - 1);
					int lo = (int) (e.getLongValue() >>> 32), hi = (int) e.getLongValue();
					for (int y = lo; y <= hi; y++) {
						hull.set((y * dz + cz) * dx + cx);
					}
					if (grounded[piece]) {
						groundCols.set(cz * dx + cx);
						if (groundY[piece] < groundAt.get(cz * dx + cx) && !FILL_TO_LOWEST) {
							groundAt.put(cz * dx + cx, groundY[piece]);
						}
					}
				}
				for (int level = Math.max(1, reqLevel); level <= MAX_LEVEL; level++) {
					int s = 1 << level;
					int vx0 = Math.floorDiv(x0, s), vy0 = Math.floorDiv(y0, s), vz0 = Math.floorDiv(z0, s);
					// cells of the hull per voxel
					Int2IntOpenHashMap count = new Int2IntOpenHashMap();
					for (int b = hull.nextSetBit(0); b >= 0; b = hull.nextSetBit(b + 1)) {
						int cx = b % dx, cz = b / dx % dz, cy = b / (dx * dz);
						count.addTo(pack(Math.floorDiv(x0 + cx, s) - vx0, Math.floorDiv(y0 + cy, s) - vy0, Math.floorDiv(z0 + cz, s) - vz0), 1);
					}
					// the highest block's material per voxel (what is seen of it from above)
					Int2LongOpenHashMap topMat = new Int2LongOpenHashMap();
					topMat.defaultReturnValue(-1L);
					for (int i = 0; i < n; i++) {
						if (kind[i] != 1) {
							continue;
						}
						int key = pack(Math.floorDiv(bx[i], s) - vx0, Math.floorDiv(by[i], s) - vy0, Math.floorDiv(bz[i], s) - vz0);
						long v = (long) (by[i] - y0) << 16 | bm[i];
						if (v > topMat.get(key)) {
							topMat.put(key, v);
						}
					}
					long need = ((long) s * s * s * threshold(level) + 255) >> 8;
					IntArrayList keep = new IntArrayList();
					for (var e : count.int2IntEntrySet()) {
						if (e.getIntValue() >= need) {
							keep.add(e.getIntKey());
						}
					}
					if (keep.isEmpty()) {
						pos[level] = new int[0];
						mat[level] = new char[0];
						fill[level] = new int[0];
						continue;
					}
					int[] p = keep.toIntArray();
					java.util.Arrays.sort(p);
					char[] m = new char[p.length];
					int kept = 0;
					for (int i = 0; i < p.length; i++) {
						long v = topMat.get(p[i]);
						// a voxel of the hull's inside holds no block of its own: the look of the voxel over it (the roof),
						// else under it, else the structure's commonest block
						for (int up = 1; v == -1L && up <= 6; up++) {
							v = topMat.get(p[i] + (up << 22));
						}
						for (int down = 1; v == -1L && down <= 6 && (p[i] >>> 22) >= down; down++) {
							v = topMat.get(p[i] - (down << 22));
						}
						// the highest block it shows: under the sea's surface - not drawn from this far
						int topY = v == -1L ? (vy0 + (p[i] >>> 22) + 1) * s - 1 : y0 + (int) (v >>> 16);
						if (sea != Integer.MIN_VALUE && topY < sea - 1) {
							continue;
						}
						p[kept] = p[i];
						m[kept++] = v == -1L ? (char) common : (char) (v & 0xFFFF);
					}
					if (kept == 0) {
						pos[level] = new int[0];
						mat[level] = new char[0];
						fill[level] = new int[0];
						continue;
					}
					if (kept < p.length) {
						p = java.util.Arrays.copyOf(p, kept);
						m = java.util.Arrays.copyOf(m, kept);
					}
					pos[level] = p;
					mat[level] = m;
					// grounded voxel columns: their lowest kept voxel
					Int2IntOpenHashMap low = new Int2IntOpenHashMap();
					low.defaultReturnValue(Integer.MAX_VALUE);
					for (int b = groundCols.nextSetBit(0); b >= 0; b = groundCols.nextSetBit(b + 1)) {
						int col = (Math.floorDiv(z0 + b / dx, s) - vz0) << 11 | (Math.floorDiv(x0 + b % dx, s) - vx0);
						if (!low.containsKey(col)) {
							low.put(col, Integer.MAX_VALUE - 1);
						}
					}
					if (!low.isEmpty()) {
						for (int v : p) {
							int col = v & 0x3FFFFF;
							int cur = low.get(col);
							if (cur != Integer.MAX_VALUE && (v >>> 22) < cur) {
								low.put(col, v >>> 22);
							}
						}
					}
					// never above the pieces' ground level (the voxel row most of which lies under it)
					Int2IntOpenHashMap groundRow = new Int2IntOpenHashMap();
					groundRow.defaultReturnValue(Integer.MAX_VALUE);
					for (var e : groundAt.int2IntEntrySet()) {
						int b = e.getIntKey();
						int col = (Math.floorDiv(z0 + b / dx, s) - vz0) << 11 | (Math.floorDiv(x0 + b % dx, s) - vx0);
						int row = Math.floorDiv(e.getIntValue() + (s >> 1), s) - vy0;
						if (row < groundRow.get(col)) {
							groundRow.put(col, row);
						}
					}
					IntArrayList f = new IntArrayList();
					for (var e : low.int2IntEntrySet()) {
						int row = Math.min(e.getIntValue(), groundRow.get(e.getIntKey()));
						if (e.getIntValue() < Integer.MAX_VALUE - 1 && row >= 0) {
							f.add(row << 22 | e.getIntKey());
						}
					}
					fill[level] = f.toIntArray();
					size += p.length * 6L + fill[level].length * 4L;
					top = level;
				}
			}
		}
		for (int level = Math.max(1, reqLevel); level <= MAX_LEVEL; level++) {
			if (pos[level] == null) {
				pos[level] = new int[0];
				mat[level] = new char[0];
				fill[level] = new int[0];
			}
		}
		this.topLevel = top;
		this.bytes = size + 256;
		this.reduceMs = (System.nanoTime() - t0) / 1e6f;
	}
}
