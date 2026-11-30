package dev.extremehorizons.world;

import dev.extremehorizons.data.MaterialRegistry;
import dev.extremehorizons.data.Voxel;
import dev.extremehorizons.gen.SurfacePalette;
import dev.extremehorizons.mesh.SectionMesh;
import dev.extremehorizons.render.LodRenderer;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.Arrays;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * R149: dark rock on the inside of the loaded chunks' edge, where a dark cave reaches it. A tunnel that goes on past
 * the real chunks ran into the LODs' rock there - solid voxels with no face looking into it - and through its end
 * the camera saw whatever LOD surface lay beyond (the lit ground behind the hill, like an opening to the outside that is
 * not there; the game alone shows the sky there). Per loaded chunk on the edge, per block column along that edge: every run
 * of dark air (sky light under DARK, within DEPTH blocks under the surface) gets a quad on the edge's plane, facing
 * in, unlit stone - the tunnel ends in darkness. Lit air (an overhang, an arch, a ravine open to the sky) gets none:
 * the LODs go on there. Nothing of it can show anywhere else: a wall stands only behind air the real chunks have.
 *
 * Level-0 sections (KIND_CAP: drawn only with the camera outside; flagged partial: the masked programs drop a wall
 * whose own column is a real chunk drawn). Edges are cached and looked at again every REDO_MS.
 */
public final class EdgeWalls {
	/** sky light under this is a cave's dark */
	private static final int DARK = 8;
	/** blocks under the surface looked at */
	private static final int DEPTH = 128;
	private static final long PERIOD_MS = 500;
	/** an edge's walls are made again after this long (blocks broken, light changed) */
	private static final long REDO_MS = 20_000;
	/** edges made per update at most (the rest next time) */
	private static final int EDGES_PER_UPDATE = 48;

	/** harness A/B */
	public static volatile boolean debugOff;

	private static final class Edge {
		/** quads: box key, face, w0 (box-local) - three ints each */
		int[] quads;
		long madeMs;
	}

	private static final class Piece {
		int slot = -1;
		long off = -1;
		int quads;
		int[] q;
	}

	private final Long2ObjectOpenHashMap<Edge> edges = new Long2ObjectOpenHashMap<>();
	private final Long2ObjectOpenHashMap<Piece> pieces = new Long2ObjectOpenHashMap<>();
	private final ArrayList<Piece> retired = new ArrayList<>();
	private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
	private long nextMs;
	private ClientLevel lastLevel;
	public int statEdges, statQuads, statPieces;

	/** render thread, every frame: true when the drawn slots changed (the draw list has to be made again) */
	boolean update(LodRenderer r, LodRenderer.Frame f, boolean want) {
		Minecraft mc = Minecraft.getInstance();
		ClientLevel lvl = mc.level;
		if (!want || debugOff || lvl == null || lvl != lastLevel) {
			lastLevel = lvl;
			edges.clear();
			if (pieces.isEmpty()) {
				return false;
			}
			retired.addAll(pieces.values());
			pieces.clear();
			return true;
		}
		long now = System.currentTimeMillis();
		if (now < nextMs) {
			return false;
		}
		nextMs = now + PERIOD_MS;
		int rd = mc.options.getEffectiveRenderDistance();
		int ccx = Math.floorDiv((int) Math.floor(f.camX), 16), ccz = Math.floorDiv((int) Math.floor(f.camZ), 16);
		int reach = rd + 2;
		// the loaded chunks' edges: a loaded chunk next to one that is not (or past the render distance)
		LongOpenHashSet live = new LongOpenHashSet();
		int made = 0;
		boolean pending = false;
		for (int dz = -reach; dz <= reach; dz++) {
			for (int dx = -reach; dx <= reach; dx++) {
				int cx = ccx + dx, cz = ccz + dz;
				if (!inside(lvl, ccx, ccz, reach, cx, cz)) {
					continue;
				}
				for (int side = 0; side < 4; side++) {
					int nx = cx + (side == 0 ? 1 : side == 1 ? -1 : 0), nz = cz + (side == 2 ? 1 : side == 3 ? -1 : 0);
					if (inside(lvl, ccx, ccz, reach, nx, nz)) {
						continue;
					}
					long key = edgeKey(cx, cz, side);
					live.add(key);
					Edge e = edges.get(key);
					if (e == null || now - e.madeMs > REDO_MS) {
						if (made >= EDGES_PER_UPDATE) {
							pending = true;
							continue;
						}
						made++;
						if (e == null) {
							e = new Edge();
							edges.put(key, e);
						}
						e.quads = walls(lvl, cx, cz, side);
						e.madeMs = now;
					}
				}
			}
		}
		boolean gone = edges.keySet().retainAll(live);
		if (pending) {
			nextMs = now; // more next frame
		}
		if (made == 0 && !gone && !pending && !piecesStale) {
			return false;
		}
		// the quads per 32-block box, faces in order
		Long2ObjectOpenHashMap<IntArrayList[]> boxes = new Long2ObjectOpenHashMap<>();
		int total = 0;
		for (Edge e : edges.values()) {
			int[] q = e.quads;
			for (int i = 0; i < q.length; i += 3) {
				long box = boxKeyOf(q[i], q[i + 1]);
				IntArrayList[] lists = boxes.computeIfAbsent(box, k -> new IntArrayList[6]);
				int face = q[i + 2] >>> 25 & 7;
				if (lists[face] == null) {
					lists[face] = new IntArrayList();
				}
				lists[face].add(q[i + 2]);
				total++;
			}
		}
		statEdges = edges.size();
		statQuads = total;
		boolean changed = false;
		piecesStale = false;
		int stone = MaterialRegistry.get().voxel(SurfacePalette.MAT_STONE, 0, 0) & Voxel.SURFACE_MASK; // sky 0, block 0
		var it = pieces.long2ObjectEntrySet().fastIterator();
		while (it.hasNext()) {
			var en = it.next();
			if (!boxes.containsKey(en.getLongKey())) {
				retired.add(en.getValue());
				it.remove();
				changed = true;
			}
		}
		for (var en : boxes.long2ObjectEntrySet()) {
			IntArrayList[] lists = en.getValue();
			int n = 0;
			int[] counts = new int[8];
			for (int fc = 0; fc < 6; fc++) {
				counts[fc] = lists[fc] == null ? 0 : lists[fc].size();
				n += counts[fc];
			}
			int[] q = new int[n * 2];
			int p = 0;
			for (int fc = 0; fc < 6; fc++) {
				if (lists[fc] != null) {
					for (int i = 0; i < lists[fc].size(); i++) {
						q[p++] = lists[fc].getInt(i);
						q[p++] = stone;
					}
				}
			}
			Piece old = pieces.get(en.getLongKey());
			if (old != null && Arrays.equals(old.q, q)) {
				continue;
			}
			long off = r.arena().alloc(n);
			if (off < 0) {
				piecesStale = true;
				continue;
			}
			if (!r.arena().upload(q, 0, n, off)) {
				r.arena().free(off, n);
				piecesStale = true; // staging full this frame: again next time
				nextMs = now;
				continue;
			}
			Piece pc = new Piece();
			pc.off = off;
			pc.quads = n;
			pc.q = q;
			pc.slot = r.allocSlot();
			long box = en.getLongKey();
			r.setSection(pc.slot, boxX(box), boxY(box), boxZ(box), 0, SECTION_FLAG_PARTIAL, off, counts, SectionMesh.KIND_CAP);
			if (old != null) {
				retired.add(old);
			}
			pieces.put(box, pc);
			changed = true;
		}
		statPieces = pieces.size();
		return changed;
	}

	private boolean piecesStale;
	/** common.glsl SECTION_FLAG_PARTIAL: drawn by the masked programs */
	private static final int SECTION_FLAG_PARTIAL = 2;

	/** per loaded chunk: its lowest ground or water surface (MOTION_BLOCKING_NO_LEAVES), made when an edge needs it */
	private final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap chunkFloor = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
	private long chunkFloorMs;

	/** the lowest ground of the loaded chunks within 2 of this one */
	private int floorAround(ClientLevel lvl, int cx, int cz) {
		long now = System.currentTimeMillis();
		if (now - chunkFloorMs > REDO_MS) {
			chunkFloor.clear();
			chunkFloorMs = now;
		}
		int f = Integer.MAX_VALUE;
		for (int dz = -2; dz <= 2; dz++) {
			for (int dx = -2; dx <= 2; dx++) {
				int x = cx + dx, z = cz + dz;
				if (!lvl.getChunkSource().hasChunk(x, z)) {
					continue;
				}
				long k = net.minecraft.world.level.ChunkPos.pack(x, z);
				int v;
				if (chunkFloor.containsKey(k)) {
					v = chunkFloor.get(k);
				} else {
					LevelChunk c = lvl.getChunk(x, z);
					v = Integer.MAX_VALUE;
					for (int lz = 0; lz < 16; lz++) {
						for (int lx = 0; lx < 16; lx++) {
							v = Math.min(v, c.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, lx, lz));
						}
					}
					chunkFloor.put(k, v);
				}
				f = Math.min(f, v);
			}
		}
		return f;
	}

	/** loaded, and within the chunk circle the walls follow */
	private static boolean inside(ClientLevel lvl, int ccx, int ccz, int reach, int cx, int cz) {
		int dx = cx - ccx, dz = cz - ccz;
		return dx * dx + dz * dz <= reach * reach && lvl.getChunkSource().hasChunk(cx, cz);
	}

	/** the walls of one loaded chunk's side (0 +X, 1 -X, 2 +Z, 3 -Z): box key, face, w0 per quad */
	private int[] walls(ClientLevel lvl, int cx, int cz, int side) {
		LevelChunk ch = lvl.getChunk(cx, cz);
		IntArrayList out = new IntArrayList();
		int minY = lvl.getMinY();
		boolean xSide = side < 2;
		int face = side == 0 ? 0 : side == 1 ? 1 : side == 2 ? 4 : 5;
		// the voxel the face belongs to: the first column past the edge (-X / -Z faces) or the last one before it
		int edgeV = side == 0 ? cx * 16 + 16 : side == 1 ? cx * 16 - 1 : side == 2 ? cz * 16 + 16 : cz * 16 - 1;
		int lEdge = side == 0 || side == 2 ? 15 : 0; // the chunk's own column along the edge (local)
		// the previous column's quads, for merging along the edge: y0, y1 (world), index of w0 in out
		int[] prev = new int[0];
		// R151: only air under the lowest ground around (the loaded chunks within 2): a cave. The shadow under a floating
		// island or an overhang is dark too, but it lies over the sea or the ground beside it - walled, it was a black
		// stone strip hanging from every floating island on the edge of the loaded chunks
		int floor = floorAround(lvl, cx, cz);
		for (int t = 0; t < 16; t++) {
			int lx = xSide ? lEdge : t, lz = xSide ? t : lEdge;
			int wx = cx * 16 + lx, wz = cz * 16 + lz;
			int top = Math.min(ch.getHeight(Heightmap.Types.WORLD_SURFACE, lx, lz), floor);
			int bot = Math.max(minY, top - DEPTH);
			IntArrayList runs = new IntArrayList();
			int runTop = Integer.MIN_VALUE;
			for (int y = top - 1; y >= bot; y--) {
				pos.set(wx, y, wz);
				boolean dark = ch.getBlockState(pos).isAir() && lvl.getBrightness(LightLayer.SKY, pos) < DARK;
				if (dark && runTop == Integer.MIN_VALUE) {
					runTop = y;
				} else if (!dark && runTop != Integer.MIN_VALUE) {
					runs.add(y + 1);
					runs.add(runTop);
					runTop = Integer.MIN_VALUE;
				}
			}
			if (runTop != Integer.MIN_VALUE) {
				runs.add(bot);
				runs.add(runTop);
			}
			// split at 32-block boxes; merge with the previous column's identical piece
			IntArrayList cur = new IntArrayList();
			int u = xSide ? wz : wx; // world coordinate along the edge
			for (int k = 0; k < runs.size(); k += 2) {
				int y0 = runs.getInt(k), y1 = runs.getInt(k + 1);
				for (int ys = y0; ys <= y1; ys = Math.floorDiv(ys, 32) * 32 + 32) {
					int ye = Math.min(y1, Math.floorDiv(ys, 32) * 32 + 31);
					int merged = -1;
					for (int i = 0; i < prev.length; i += 3) {
						if (prev[i] == ys && prev[i + 1] == ye && Math.floorDiv(u, 32) == Math.floorDiv(u - 1, 32)) {
							merged = prev[i + 2];
							break;
						}
					}
					if (merged >= 0) {
						// one wider: du + 1
						int w0 = out.getInt(merged + 2);
						int du = (w0 >>> 15 & 31) + 1;
						out.set(merged + 2, (w0 & ~(31 << 15)) | (du << 15));
						cur.add(ys);
						cur.add(ye);
						cur.add(merged);
					} else {
						int vx = xSide ? edgeV : wx, vz = xSide ? wz : edgeV;
						int bx = Math.floorDiv(vx, 32) * 32, by = Math.floorDiv(ys, 32) * 32, bz = Math.floorDiv(vz, 32) * 32;
						int w0 = (vx - bx) | (ys - by) << 5 | (vz - bz) << 10 | (ye - ys) << 20 | face << 25;
						cur.add(ys);
						cur.add(ye);
						cur.add(out.size());
						out.add(packHi(bx, bz));
						out.add(packLo(by));
						out.add(w0);
					}
				}
			}
			prev = cur.toIntArray();
		}
		return out.toIntArray();
	}

	// box key: x and z in 32-block units (21 bits each), y in 32-block units (16 bits, offset)
	private static int packHi(int bx, int bz) {
		return ((bx >> 5) & 0xFFFF) << 16 | ((bz >> 5) & 0xFFFF);
	}

	private static int packLo(int by) {
		return (by >> 5) + 0x8000;
	}

	private static long boxKeyOf(int hi, int lo) {
		return (long) hi << 32 | (lo & 0xFFFFFFFFL);
	}

	private static int boxX(long key) {
		return (short) (key >>> 48) * 32;
	}

	private static int boxZ(long key) {
		return (short) (key >>> 32) * 32;
	}

	private static int boxY(long key) {
		return ((int) (key & 0xFFFFFFFFL) - 0x8000) * 32;
	}

	private static long edgeKey(int cx, int cz, int side) {
		return ((long) cx & 0x3FFFFFFFL) << 32 | ((long) cz & 0x3FFFFFFFL) << 2 | side;
	}

	/** the wall slots, after the nodes' (draw list) */
	void addSlots(IntArrayList drawSlots) {
		for (Piece p : pieces.values()) {
			if (p.slot >= 0) {
				drawSlots.add(p.slot);
			}
		}
	}

	/** after the draw list no longer has them */
	void freeRetired(LodRenderer r) {
		for (Piece p : retired) {
			if (p.slot >= 0) {
				r.arena().free(p.off, p.quads);
				r.freeSlot(p.slot);
			}
		}
		retired.clear();
	}

	String stats() {
		return "edge walls: " + statEdges + " edges, " + statQuads + " quads in " + statPieces + " sections";
	}
}
