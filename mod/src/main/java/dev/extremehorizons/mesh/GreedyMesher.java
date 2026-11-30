package dev.extremehorizons.mesh;

import dev.extremehorizons.data.Levels;
import dev.extremehorizons.data.MaterialRegistry;
import dev.extremehorizons.data.NodeVolume;
import dev.extremehorizons.data.Voxel;
import dev.extremehorizons.gen.SurfacePalette;
import java.util.Arrays;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * Turns one 32^3 section of a padded node volume into quads.
 *
 * For each of the 6 face directions and each of the 32 slices along that axis, a 32x32 mask holds the voxel value of
 * every visible face (opaque voxel next to a non-opaque one; water next to air), with the light taken from the voxel
 * the face looks into. Equal neighbouring mask cells are merged into maximal rectangles (grow along u, then along
 * v). A flat 32x32 field of grass becomes one quad instead of 1024.
 *
 * Quad = 2 ints. w0: x(5) y(5) z(5) du-1(5) dv-1(5) face(3), the voxel coordinates of the rectangle's min corner;
 * w1: the voxel value (material | biome | light). Faces: 0 -X, 1 +X, 2 -Y, 3 +Y, 4 -Z, 5 +Z.
 * Water: w0's high nibble is the surface code of the top water voxel (Voxel.WATER_AT_SEA or a signed offset in 16ths
 * of a voxel; top faces and side faces both end there). Water steps (two surfaces side by side in one voxel row,
 * waterStep) are single-voxel side quads whose w1 high nibble is the lower surface + 8: the quad spans from there
 * up to its own surface.
 * Output order: opaque quads grouped by face 0..5, then water quads, then plants.
 *
 * Plants (MaterialRegistry.CLASS_PLANT, level 0 only: a block is a voxel there): one quad per plane of the plant's
 * vanilla model, high nibble = the plane's kind (0, 1 crossed planes, 2 flat on the floor, 3..8 a wall -X +X -Z +Z, the
 * ceiling, the floor, 9 crop planes, 10 a sunflower head, 11 bamboo stalk, 12..14 dripleaf pads), bits 15-24 per kind
 * (random offset, height, quadrant...), face 6 (crosses: their vertical offset there instead) - the full format is in
 * shaders/plant.glsl, which draws them. For everything else a plant voxel is air.
 *
 * Caves (NodeVolume.cave): faces looking into the cave region go to a cave mesh, drawn only when the camera is in a
 * cave; from outside the cave region is the solid stone it used to be filled with, and its faces towards open space
 * (caps) go to a third mesh, drawn only when the camera is outside. Seen from outside nothing changes, and the caves
 * cost nothing there.
 */
public final class GreedyMesher {
	private static final int N = Levels.SECTION;
	private static final int P = NodeVolume.P;
	private static final int PLANE = NodeVolume.PLANE;

	// masks are all zero between slices: only faces are written, and merge() clears every cell it turns into a quad
	private final int[] maskO = new int[N * N];
	private final int[] maskW = new int[N * N];
	private final int[] maskOC = new int[N * N];
	private final int[] maskWC = new int[N * N];
	private final int[] maskP = new int[N * N];
	/** per cell of maskO: the edges of the face a wall stands along (ambient occlusion, level 0: see ao()) */
	private final byte[] maskA = new byte[N * N];
	private boolean aoOn;
	/** harness A/B (R111): no ambient occlusion edges in the meshes built from now on */
	public static volatile boolean debugNoAo;
	private final IntList[] opaque = lists();
	private final IntList water = new IntList();
	private final IntList[] caveOpaque = lists();
	private final IntList caveWater = new IntList();
	private final IntList[] capOpaque = lists();
	private final IntList noWater = new IntList();
	private final IntList plants = new IntList();
	private final IntList cavePlants = new IntList();
	private final BlockPos.MutableBlockPos plantPos = new BlockPos.MutableBlockPos();
	/** harness: every voxel visited (meshcheck compares) */
	public boolean forceSlow;

	private static IntList[] lists() {
		IntList[] l = new IntList[6];
		for (int i = 0; i < 6; i++) {
			l[i] = new IntList();
		}
		return l;
	}

	/** the always-drawn mesh only (null when it has no faces) */
	public SectionMesh mesh(NodeVolume vol, int k) {
		java.util.List<SectionMesh> out = new java.util.ArrayList<>(3);
		mesh(vol, k, out);
		for (SectionMesh m : out) {
			if (m.kind() == SectionMesh.KIND_MAIN) {
				return m;
			}
		}
		return null;
	}

	/** adds the section's meshes (one per kind that has faces) to {@code out} */
	public void mesh(NodeVolume vol, int k, java.util.List<SectionMesh> out) {
		if (vol.sectionState[k] != 0) {
			return;
		}
		for (int i = 0; i < 6; i++) {
			opaque[i].clear();
			caveOpaque[i].clear();
			capOpaque[i].clear();
		}
		water.clear();
		caveWater.clear();
		plants.clear();
		cavePlants.clear();
		byte[] cls = MaterialRegistry.get().classes();
		if (MaterialRegistry.get().version() != fluidVersion) {
			fluidVersion = MaterialRegistry.get().version();
			fluids = MaterialRegistry.get().fluidIds();
			int max = -1;
			for (int f : fluids) {
				max = Math.max(max, f);
			}
			boolean[] t = new boolean[max + 1];
			for (int f : fluids) {
				t[f] = true;
			}
			fluidTable = t;
		}
		int[] data = vol.data;
		canon = (canonMode < 0 ? canonBiomes : canonMode == 1) ? dev.extremehorizons.data.BiomeRegistry.get().canonTable() : null;
		var biomeReg = dev.extremehorizons.data.BiomeRegistry.get();
		canonWater = biomeReg.canonWaterTable();
		canonGrass = biomeReg.canonGrassTable();
		canonFoliage = biomeReg.canonFoliageTable();
		canonDry = biomeReg.canonDryTable();
		boolean caves = vol.anyCave;
		long[] cv = vol.cave;
		int capStone = MaterialRegistry.get().voxel(SurfacePalette.MAT_STONE, 0, 0) & Voxel.SURFACE_MASK;
		int yBase = 1 + k * N; // padded y of the section's lowest voxel row
		// (zoom puts level 0 next to levels far coarser than itself: the fine side's wall reaches a coarse voxel down)
		capSkirtDepth = vol.level == 0 ? 8 : vol.level == 1 ? 4 : 2;
		aoOn = vol.level == 0 && !debugNoAo && dev.extremehorizons.core.EhConfig.get().lodAo;
		// the sea's surface (code WATER_AT_SEA) in the voxel units of this volume, for water steps next to the sea
		seaVoxels = (dev.extremehorizons.render.LodRenderer.seaSurface() / (float) (1 << vol.level)) - vol.worldVoxelBottom();

		// no caves: only voxels next to another class can make a face - found with bit rows (opaque / water / air or
		// plant per padded row along x), and only those go through visit(). Walking all 32^3 voxels 6 times was ~15% of
		// a node (water: every voxel next to water). The same visit() in the same order: the same quads
		boolean fast = !caves && !forceSlow && dev.extremehorizons.core.EhConfig.get().fastMesh;
		// R149: frozen water on chunk borders (levels 0-2: the real chunks' edge is a chunk border) - iceCurtains()
		boolean curtains = vol.level <= 2 && !debugNoIceCurtains;
		int vs = 1 << vol.level;
		int nodeX0 = vol.nodeX << Levels.sectionBlockShift(vol.level), nodeZ0 = vol.nodeZ << Levels.sectionBlockShift(vol.level);
		if (fast) {
			buildRows(data, cls, yBase);
		}
		for (int face = 0; face < 6; face++) {
			int axis = face >> 1;
			boolean positive = (face & 1) == 1;
			int nStep = switch (axis) {
				case 0 -> 1;
				case 1 -> PLANE;
				default -> P;
			};
			if (!positive) {
				nStep = -nStep;
			}
			if (fast && axis == 0) {
				xCandidates(positive);
			}
			for (int w = 0; w < N; w++) {
				int any = 0;
				// side faces on the node's outer boundary look into the border columns
				boolean edge = axis != 1 && (positive ? w == N - 1 : w == 0);
				if (fast) {
					for (int v = 0; v < N; v++) {
						int bits = candidates(axis, positive, edge, w, v);
						while (bits != 0) {
							int u = Integer.numberOfTrailingZeros(bits);
							bits &= bits - 1;
							any |= visit(data, cls, cv, caves, capStone, yBase, axis, face, nStep, edge, u, v, w);
						}
					}
				} else {
					for (int v = 0; v < N; v++) {
						for (int u = 0; u < N; u++) {
							any |= visit(data, cls, cv, caves, capStone, yBase, axis, face, nStep, edge, u, v, w);
						}
					}
				}
				if (curtains && axis != 1 && (((axis == 0 ? nodeX0 : nodeZ0) + (positive ? w + 1 : w) * vs) & 15) == 0) {
					any |= iceCurtains(data, cls, yBase, axis, nStep, w);
				}
				if ((any & 1) != 0) {
					if (debugStats) {
						statLevel = vol.level;
						stats(maskO);
					}
					if (aoOn) {
						mergeAo(maskO, maskA, axis, w, face, opaque[face]);
					} else {
						merge(maskO, axis, w, face, opaque[face], false);
					}
				}
				if ((any & 2) != 0) {
					merge(maskW, axis, w, face, water, true);
				}
				if ((any & 4) != 0) {
					merge(maskOC, axis, w, face, caveOpaque[face], false);
				}
				if ((any & 8) != 0) {
					merge(maskWC, axis, w, face, caveWater, true);
				}
				if ((any & 16) != 0) {
					merge(maskP, axis, w, face, capOpaque[face], false);
				}
			}
		}
		int sy = vol.sectionMin + k;
		if (vol.level == 0) {
			plants(vol, k, cls, yBase);
		}
		emit(out, sy, opaque, water, plants, SectionMesh.KIND_MAIN);
		emit(out, sy, caveOpaque, caveWater, cavePlants, SectionMesh.KIND_CAVE);
		emit(out, sy, capOpaque, noWater, noWater, SectionMesh.KIND_CAP);
	}

	/**
	 * level 0: every plant voxel of the section as its own quads (caves: into the cave mesh), vanilla's model geometry
	 * per kind (plant.glsl has the quad format and draws them): crossed planes, crop planes, flat quadrants, wall
	 * patches, a sunflower's head, bamboo stalks, small dripleaf pads
	 */
	private void plants(NodeVolume vol, int k, byte[] cls, int yBase) {
		MaterialRegistry mats = MaterialRegistry.get();
		int[] data = vol.data;
		int bx = vol.nodeX << Levels.sectionBlockShift(0), bz = vol.nodeZ << Levels.sectionBlockShift(0);
		int by = (vol.sectionMin + k) * N;
		int lastMat = -1, shape = 0, param = 0;
		boolean offsets = false;
		BlockState state = null;
		for (int y = 0; y < N; y++) {
			for (int z = 0; z < N; z++) {
				int row = ((yBase + y) * P + (z + 1)) * P + 1;
				for (int x = 0; x < N; x++) {
					int idx = row + x;
					int vox = data[idx];
					int mat = vox & Voxel.MATERIAL_MASK;
					if (mat == 0 || mat >= cls.length || cls[mat] != MaterialRegistry.CLASS_PLANT) {
						if (mat != 0 && mat < cls.length && cls[mat] == MaterialRegistry.CLASS_WATER && mat != dev.extremehorizons.gen.SurfacePalette.MAT_WATER) {
							waterPlant(vol, data, cls, idx, x, y, z, mat, vox);
						}
						continue;
					}
					if (mat != lastMat) {
						lastMat = mat;
						shape = mats.plantShape(mat);
						param = mats.plantParams(mat);
						state = mats.stateOf(mat);
						offsets = state.hasOffsetFunction();
					}
					IntList out = vol.anyCave && cave(vol.cave, idx) ? cavePlants : plants;
					int base = x | (y << 5) | (z << 10);
					int w0 = base | (6 << 25);
					// the block's random offset like vanilla's: x / z nibbles (bit 19: has one), and how far down
					// (short grass, ferns, small dripleaf), in 15ths of 0.2 blocks
					int off = 0, down = 0;
					if (offsets && (shape & OFFSET_SHAPES) != 0) {
						Vec3 o = state.getOffset(plantPos.set(bx + x, by + y, bz + z));
						int ox = Math.max(0, Math.min(15, Math.round(((float) o.x / 0.5f + 0.5f) * 15f)));
						int oz = Math.max(0, Math.min(15, Math.round(((float) o.z / 0.5f + 0.5f) * 15f)));
						off = (ox << 15) | (1 << 19) | (oz << 20);
						down = Math.max(0, Math.min(15, Math.round((float) -o.y / 0.2f * 15f)));
					}
					if ((shape & MaterialRegistry.SHAPE_CROSS) != 0) {
						// two planes corner to corner; the vertical offset sits in bits 24-27 (xor 12: none reads face 6)
						int cross = base | off | ((down ^ 12) << 24);
						out.add(cross, vox);
						out.add(cross | (1 << 28), vox);
					}
					if ((shape & MaterialRegistry.SHAPE_CROP) != 0) {
						for (int i = 0; i < 4; i++) {
							out.add(w0 | (9 << 28) | (i << 15), vox);
						}
					}
					if ((shape & MaterialRegistry.SHAPE_HEAD) != 0) {
						out.add(w0 | (10 << 28) | off, vox);
					}
					if ((shape & MaterialRegistry.SHAPE_STALK) != 0) {
						out.add(w0 | (11 << 28) | off, vox);
						out.add(w0 | (11 << 28) | off | (1 << 24), vox);
					}
					if ((shape & MaterialRegistry.SHAPE_BEAMS) != 0) {
						// a chorus plant: per axis the stem right through (joined on both sides), or half of it towards the
						// side it joins; joined nowhere, its knob. Two planes each (plant.glsl kind 15: 15-18 which, 24 the plane)
						int conn = (param >> MaterialRegistry.PARAM_CONN_SHIFT) & 63;
						for (int ax = 0; ax < 3; ax++) {
							// WALLS order: west east (x), north south (z), up down (y); segments: 0 x, 1 y, 2 z through,
							// 3 4 x halves (- +), 5 6 y halves, 7 8 z halves
							int lo = ax == 0 ? conn & 1 : ax == 1 ? (conn >> 5) & 1 : (conn >> 2) & 1;
							int hi = ax == 0 ? (conn >> 1) & 1 : ax == 1 ? (conn >> 4) & 1 : (conn >> 3) & 1;
							int seg = lo != 0 && hi != 0 ? ax : lo != 0 ? 3 + ax * 2 : hi != 0 ? 4 + ax * 2 : -1;
							if (seg >= 0) {
								out.add(w0 | (15 << 28) | (seg << 15), vox);
								out.add(w0 | (15 << 28) | (seg << 15) | (1 << 24), vox);
							}
						}
						if (conn == 0) {
							out.add(w0 | (15 << 28) | (9 << 15), vox);
							out.add(w0 | (15 << 28) | (9 << 15) | (1 << 24), vox);
						}
					}
					if ((shape & MaterialRegistry.SHAPE_PADS) != 0) {
						// bit 19 is not needed (small dripleaf always has an offset): it and bit 24 hold the rotation
						int rot = param & MaterialRegistry.PARAM_ROT_MASK;
						int pads = w0 | (off & ~(1 << 19)) | ((rot & 1) << 19) | ((rot >> 1) << 24);
						for (int i = 0; i < 3; i++) {
							out.add(pads | ((12 + i) << 28), vox);
						}
					}
					if ((shape & MaterialRegistry.SHAPE_FLAT) != 0) {
						flat(out, w0 | (2 << 28), param, vox);
					}
					boolean box = (shape & MaterialRegistry.SHAPE_BOX) != 0;
					for (int i = 0; i < 6; i++) {
						if ((shape & (MaterialRegistry.SHAPE_WEST << i)) != 0) {
							if (box) {
								// glass: no face towards the same glass or a cube (west east north south up down)
								int nIdx = idx + (i == 0 ? -1 : i == 1 ? 1 : i == 2 ? -P : i == 3 ? P : i == 4 ? PLANE : -PLANE);
								if (nIdx >= 0 && nIdx < data.length) {
									int nm = data[nIdx] & Voxel.MATERIAL_MASK;
									if (nm == mat || nm != 0 && nm < cls.length && cls[nm] == MaterialRegistry.CLASS_OPAQUE) {
										continue;
									}
								}
							}
							out.add(w0 | ((3 + i) << 28), vox);
						}
					}
				}
			}
		}
	}

	/** harness A/B (R110): a quad pair per block of kelp, not per stalk */
	public static volatile boolean debugKelpPerBlock;

	/**
	 * Kelp (water with a plant's planes, MaterialRegistry.isKelp): crossed planes like any cross, but one pair for a
	 * whole run of the same material up the column (up to 16 blocks, plant.glsl: bits 20-23 = the blocks above the
	 * first) - a kelp forest is a few quads per stalk, not two per block. Lit by the run's top voxel (water dims with
	 * depth: by its foot a stalk was black to its tip); the voxel's high nibble is the water's surface code, not light.
	 */
	private void waterPlant(NodeVolume vol, int[] data, byte[] cls, int idx, int x, int y, int z, int mat, int vox) {
		if ((MaterialRegistry.get().plantShape(mat) & MaterialRegistry.SHAPE_CROSS) == 0) {
			return;
		}
		// (a run ends at the cave line too: what stands above it is drawn from outside, the rest only from inside)
		boolean inCave = vol.anyCave && cave(vol.cave, idx);
		int below = 0;
		if (!debugKelpPerBlock) {
			while (below < y && (data[idx - (below + 1) * PLANE] & Voxel.MATERIAL_MASK) == mat
				&& (vol.anyCave && cave(vol.cave, idx - (below + 1) * PLANE)) == inCave) {
				below++;
			}
			if ((below & 15) != 0) {
				return; // part of the run that started below
			}
		}
		int len = 1;
		if (!debugKelpPerBlock) {
			while (len < 16 && y + len < N && (data[idx + len * PLANE] & Voxel.MATERIAL_MASK) == mat
				&& (vol.anyCave && cave(vol.cave, idx + len * PLANE)) == inCave) {
				len++;
			}
		}
		int value = (data[idx + (len - 1) * PLANE] & ~(0xF << Voxel.BLOCK_SHIFT) & ~Voxel.MATERIAL_MASK) | mat;
		IntList out = inCave ? cavePlants : plants;
		int cross = x | (y << 5) | (z << 10) | ((len - 1) << 20) | (12 << 24);
		out.add(cross, value);
		out.add(cross | (1 << 28), value);
	}

	/** plant shapes drawn with the block's random offset */
	private static final int OFFSET_SHAPES = MaterialRegistry.SHAPE_CROSS | MaterialRegistry.SHAPE_HEAD | MaterialRegistry.SHAPE_STALK
		| MaterialRegistry.SHAPE_PADS;

	/**
	 * flat plants: one quad over the block (lily pads, carpets, full leaf litter), or one per quadrant a segmented plant
	 * covers (leaf litter, pink petals, wildflowers: 1-4 of them by amount, turned by facing, flowerbeds at their
	 * models' heights)
	 */
	private static void flat(IntList out, int w0, int param, int vox) {
		int amount = (param >> MaterialRegistry.PARAM_AMOUNT_SHIFT) & 7;
		boolean flowerbed = (param & MaterialRegistry.PARAM_FLOWERBED) != 0;
		int height = (param >> MaterialRegistry.PARAM_HEIGHT_SHIFT) & 15;
		int rot = param & MaterialRegistry.PARAM_ROT_MASK; // 0 for blocks without a facing
		if (amount == 0 || amount >= 4 && !flowerbed) {
			out.add(w0 | (height << 15) | (rot << 20), vox);
			return;
		}
		for (int i = 0; i < Math.min(4, amount); i++) {
			int h = flowerbed ? MaterialRegistry.FLOWERBED_HEIGHT[i] : height;
			out.add(w0 | (h << 15) | (1 << 19) | (rot << 20) | (MaterialRegistry.SEGMENT_ORDER[i] << 22), vox);
		}
	}

	// bit rows of the section being meshed (fast path): per padded row (y from yBase - 1 to yBase + N, z 0..P-1), bit x
	// (0..P-1) set where the voxel is opaque / water / air or a plant
	private final long[] rowOpq = new long[(N + 2) * P], rowWat = new long[(N + 2) * P], rowAop = new long[(N + 2) * P];
	/** bit x set where the voxel is the top of a lava-like fluid (fluidTop): its neighbours' sides show over it */
	private final long[] rowFlt = new long[(N + 2) * P];
	/** the materials with MaterialRegistry.FLAG_FLUID_TOP, as of fluidVersion */
	private int[] fluids = new int[0];
	private int fluidVersion = -1;
	/** the mark on faces that end at a fluid's surface (the biome byte: such materials have no biome tint) */
	private static final int FLUID_SURFACE = 0xFF << Voxel.BIOME_SHIFT;

	/** night 2: fluids as a table by material id (the list scanned for every visible face was 5% of a worker flying) */
	private boolean[] fluidTable = new boolean[0];

	private boolean fluid(int mat) {
		boolean[] t = fluidTable;
		return mat < t.length && t[mat];
	}

	/** voxel idx is a lava-like fluid with open air over it: its surface lies 1/9 block under the voxel's top */
	private boolean fluidTop(int[] data, byte[] cls, int idx) {
		if (!fluid(data[idx] & Voxel.MATERIAL_MASK)) {
			return false;
		}
		int up = idx + PLANE;
		if (up >= data.length) {
			return true;
		}
		byte c = classOf(cls, data[up]);
		return c == MaterialRegistry.CLASS_AIR || c == MaterialRegistry.CLASS_PLANT;
	}
	/** x faces: per (y, z) of the section the candidate bits over x (padded bit positions) for the current face */
	private final long[] xCand = new long[N * N];

	private void buildRows(int[] data, byte[] cls, int yBase) {
		for (int ry = 0; ry < N + 2; ry++) {
			int yy = yBase - 1 + ry;
			for (int zz = 0; zz < P; zz++) {
				int base = (yy * P + zz) * P;
				long o = 0, wt = 0, ap = 0, ft = 0;
				for (int xx = 0; xx < P; xx++) {
					int mat = data[base + xx] & Voxel.MATERIAL_MASK;
					byte c = mat == 0 ? MaterialRegistry.CLASS_AIR : mat < cls.length ? cls[mat] : MaterialRegistry.CLASS_OPAQUE;
					long bit = 1L << xx;
					if (c == MaterialRegistry.CLASS_OPAQUE) {
						o |= bit;
						if (fluids.length != 0 && fluidTop(data, cls, base + xx)) {
							ft |= bit;
						}
					} else if (c == MaterialRegistry.CLASS_WATER) {
						wt |= bit;
					} else {
						ap |= bit; // air or a plant (the only other classes)
					}
				}
				int r = ry * P + zz;
				rowOpq[r] = o;
				rowWat[r] = wt;
				rowAop[r] = ap;
				rowFlt[r] = ft;
			}
		}
	}

	/** x faces: the candidate bits of every (y, z) row for face +X / -X (the edge slice's opaque voxels included) */
	private void xCandidates(boolean positive) {
		long edgeBit = positive ? 1L << N : 1L << 1;
		for (int v = 0; v < N; v++) {
			for (int u = 0; u < N; u++) {
				int r = (v + 1) * P + (u + 1);
				long o = rowOpq[r], wt = rowWat[r], ap = rowAop[r], wa = rowWat[r + P], ft = rowFlt[r];
				long c;
				// (o & ~ft & ft-next-door: the side of a voxel beside a fluid's top shows over the fluid's surface)
				if (positive) {
					c = (o & ~(o >>> 1)) | (wt & (ap >>> 1)) | (wt & (wt >>> 1) & ~(wa & (wa >>> 1))) | (o & ~ft & (ft >>> 1));
				} else {
					c = (o & ~(o << 1)) | (wt & (ap << 1)) | (wt & (wt << 1) & ~(wa & (wa << 1))) | (o & ~ft & (ft << 1));
				}
				xCand[v * N + u] = c | (o & edgeBit);
			}
		}
	}

	/** the voxels of row v of slice w that can have a face (bit u), from the bit rows */
	private int candidates(int axis, boolean positive, boolean edge, int w, int v) {
		switch (axis) {
			case 0 -> {
				// x faces: slice w = x, row v = y, u = z (gathered from the (y, z) rows' bit w + 1)
				int bits = 0, sh = w + 1;
				int base = v * N;
				for (int u = 0; u < N; u++) {
					bits |= (int) ((xCand[base + u] >>> sh) & 1L) << u;
				}
				return bits;
			}
			case 1 -> {
				// y faces: slice w = y, row v = z, u = x
				int r = (w + 1) * P + (v + 1), n = positive ? r + P : r - P;
				long c = (rowOpq[r] & ~rowOpq[n]) | (rowWat[r] & rowAop[n]);
				return (int) (c >>> 1);
			}
			default -> {
				// z faces: slice w = z, row v = y, u = x
				int r = (v + 1) * P + (w + 1), n = positive ? r + 1 : r - 1;
				long o = rowOpq[r], wt = rowWat[r];
				long c = (edge ? o : o & ~rowOpq[n]) | (wt & rowAop[n]) | (wt & rowWat[n] & ~(rowWat[r + P] & rowWat[n + P])) | (o & ~rowFlt[r] & rowFlt[n]);
				return (int) (c >>> 1);
			}
		}
	}

	/**
	 * one voxel's face towards nStep into the slice masks (and water steps into the water lists); returns which masks
	 * got something: 1 opaque, 2 water, 4 cave opaque, 8 cave water, 16 caps
	 */
	private int visit(int[] data, byte[] cls, long[] cv, boolean caves, int capStone, int yBase, int axis, int face, int nStep, boolean edge, int u,
		int v, int w) {
		int x, y, z;
		switch (axis) {
			case 0 -> {
				x = w;
				y = v;
				z = u;
			}
			case 1 -> {
				x = u;
				y = w;
				z = v;
			}
			default -> {
				x = u;
				y = v;
				z = w;
			}
		}
		int idx = ((yBase + y) * P + (z + 1)) * P + (x + 1);
		int nIdx = idx + nStep;
		int vox = data[idx];
		int mat = vox & Voxel.MATERIAL_MASK;
		int bio = (vox >>> Voxel.BIOME_SHIFT) & 0xFF;
		int m = v * N + u;
		int any = 0;
		if (mat == 0) {
			if (caves && cave(cv, idx) && !cave(cv, nIdx)) {
				// cave air seen from open space: the cap of the stone it stands for
				int nb = data[nIdx];
				if (classOf(cls, nb) != MaterialRegistry.CLASS_OPAQUE) {
					maskP[m] = capStone | lightOf(cls, nb);
					any |= 16;
				}
			} else if (edge && caves && cave(cv, idx) && capSkirt(data, cls, cv, idx, nIdx, capStone, m)) {
				any |= 16;
			}
			return any;
		}
		byte c = mat < cls.length ? cls[mat] : MaterialRegistry.CLASS_OPAQUE;
		if (c == MaterialRegistry.CLASS_WATER && mat != dev.extremehorizons.gen.SurfacePalette.MAT_WATER) {
			// water with a plant in it (kelp): its faces are water's
			vox = (vox & ~Voxel.MATERIAL_MASK) | dev.extremehorizons.gen.SurfacePalette.MAT_WATER;
		}
		if (canon != null && bio != 0 && bio != 0xFF) {
			// only the colours of its biome the material shows count: the first biome alike in those
			vox = (vox & ~(0xFF << Voxel.BIOME_SHIFT)) | (canonFor(c == MaterialRegistry.CLASS_WATER ? -1 : vox & Voxel.MATERIAL_MASK, bio) << Voxel.BIOME_SHIFT);
		}
		int nb = data[nIdx];
		byte nc = classOf(cls, nb);
		if (c == MaterialRegistry.CLASS_OPAQUE) {
			if (nc != MaterialRegistry.CLASS_OPAQUE) {
				int val = (vox & Voxel.SURFACE_MASK) | lightOf(cls, nb);
				if (fluids.length != 0 && fluid(mat)) {
					// lava: its top and the upper end of its sides lie at the fluid's surface (marked for the shaders)
					val = (val & ~FLUID_SURFACE) | (face != 2 && fluidTop(data, cls, idx) ? FLUID_SURFACE : 0);
				}
				if (caves && cave(cv, nIdx)) {
					maskOC[m] = val;
					any |= 4;
				} else {
					maskO[m] = val;
					if (aoOn) {
						maskA[m] = (byte) ao(data, cls, nIdx, axis);
					}
					any |= 1;
				}
			} else if (fluids.length != 0 && axis != 1 && fluidTop(data, cls, nIdx) && !fluidTop(data, cls, idx)) {
				// beside the top of a lava-like fluid: the fluid ends 1/9 block under its voxel's top, this side shows
				// over it (lit by the air over the fluid)
				int up = nIdx + PLANE;
				int val = (vox & Voxel.SURFACE_MASK) | (up < data.length ? lightOf(cls, data[up]) : Voxel.SKY_AIR);
				if (fluid(mat)) {
					val &= ~FLUID_SURFACE;
				}
				if (caves && up < data.length && cave(cv, up)) {
					maskOC[m] = val;
					any |= 4;
				} else {
					maskO[m] = val;
					maskA[m] = 0;
					any |= 1;
				}
			} else if (edge) {
				// skirt: the neighbour node may be drawn at a coarser/finer level and end lower than this border column
				// says; keep the top of the wall so level seams cannot crack. In caves the same at the cave's floor and
				// ceiling, into the cave mesh (deep underground only that is drawn: cracks between levels were pinholes
				// of sky in Bliss)
				int sk = skirt(data, cls, caves ? cv : null, nIdx);
				int surf = vox & Voxel.SURFACE_MASK;
				if (sk != SKIRT_NONE && fluids.length != 0 && fluid(mat)) {
					surf = (surf & ~FLUID_SURFACE) | (fluidTop(data, cls, idx) ? FLUID_SURFACE : 0); // (ends with its top face)
				}
				if (sk == SKIRT_OPEN) {
					maskO[m] = surf | Voxel.SKY_AIR;
					maskA[m] = 0;
					any |= 1;
				} else if (sk >= 0) {
					maskOC[m] = surf | lightOf(cls, data[sk]);
					any |= 4;
				}
			}
		} else {
			boolean here = caves && cave(cv, idx);
			if (c == MaterialRegistry.CLASS_WATER && (nc == MaterialRegistry.CLASS_AIR || nc == MaterialRegistry.CLASS_PLANT)) {
				// high nibble: the water's surface code (not block light) - top faces, and the side faces of the top water
				// voxel: they end at the surface too (a lowered surface left its side poking up over the water, a raised
				// one a slit under its edge)
				// (only water with open space over it has a surface: under a block it fills its voxel - a sea-coded voxel
				// under a monument's floor had its sides drawn up to the sea's surface, walls of water standing in the sea, R113)
				int off = face == 3 || axis != 1 && openAbove(data, cls, idx) ? vox & 0xF0000000 : 0;
				int val = (vox & Voxel.SURFACE_MASK) | (nb & 0x0F000000) | off;
				if (here || caves && cave(cv, nIdx)) {
					maskWC[m] = val;
					any |= 8;
				} else {
					maskW[m] = val;
					any |= 2;
				}
			}
			if (c == MaterialRegistry.CLASS_WATER && nc == MaterialRegistry.CLASS_WATER && axis != 1) {
				waterStep(data, cls, idx, nIdx, x, y, z, face, vox, here || caves && cave(cv, nIdx) ? caveWater : water);
			}
			if (here && nc != MaterialRegistry.CLASS_OPAQUE && !cave(cv, nIdx)) {
				maskP[m] = capStone | lightOf(cls, nb);
				any |= 16;
			} else if (edge && here && capSkirt(data, cls, cv, idx, nIdx, capStone, m)) {
				any |= 16;
			}
		}
		return any;
	}

	/** harness A/B (R149): no frozen-water curtains on chunk borders (as before) */
	public static volatile boolean debugNoIceCurtains;

	/**
	 * R149: frozen water on a chunk-border plane (the edge of the real chunks is always one) gets a face between its
	 * columns from the ice down to the floor, ice-coloured - the shaders give an ice side face next to a real chunk the
	 * dark water colour. Seen through the real ice at the edge of the real chunks the view goes on into the LOD's ice
	 * and water, which have no faces between their own voxels: the real ice was drawn over the sky there (155/189/254,
	 * a bright line where the game has the dark water under the ice), except where a node's edge happened to lie
	 * (skirts). Anywhere else these faces lie under the LOD's own ice, out of sight: one or two quads per border
	 */
	private int iceCurtains(int[] data, byte[] cls, int yBase, int axis, int nStep, int w) {
		MaterialRegistry mats = MaterialRegistry.get();
		int any = 0;
		for (int u = 0; u < N; u++) {
			int x = axis == 0 ? w : u, z = axis == 0 ? u : w;
			int col = (z + 1) * P + (x + 1);
			long own = frozenRows(data, cls, mats, col, yBase);
			if (own == 0) {
				continue;
			}
			long both = own & frozenRows(data, cls, mats, col + nStep, yBase);
			while (both != 0) {
				int v = Long.numberOfTrailingZeros(both);
				both &= both - 1;
				int m = v * N + u;
				if (maskO[m] != 0) {
					continue;
				}
				int vox = data[(yBase + v) * PLANE + col];
				int mat = vox & Voxel.MATERIAL_MASK;
				int val = (mats.flagsOf(mat) & MaterialRegistry.FLAG_ICE) != 0 ? vox & Voxel.SURFACE_MASK
					: mats.voxel(SurfacePalette.MAT_ICE, (vox >>> Voxel.BIOME_SHIFT) & 0xFF, 0) & Voxel.SURFACE_MASK;
				int bio = (val >>> Voxel.BIOME_SHIFT) & 0xFF;
				if (canon != null && bio != 0 && bio != 0xFF) {
					val = (val & ~(0xFF << Voxel.BIOME_SHIFT)) | (canonFor(val & Voxel.MATERIAL_MASK, bio) << Voxel.BIOME_SHIFT);
				}
				maskO[m] = val | Voxel.SKY_AIR;
				maskA[m] = 0;
				any |= 1;
			}
		}
		return any;
	}

	/** rows 0..N-1 of the section (bits) where column {@code col} is ice or water under ice */
	private static long frozenRows(int[] data, byte[] cls, MaterialRegistry mats, int col, int yBase) {
		int rows = data.length / PLANE;
		// above the section: through its water (at most 64 voxels) to whatever caps it
		int y = yBase + N, lim = Math.min(rows, y + 64);
		while (y < lim && classOf(cls, data[y * PLANE + col]) == MaterialRegistry.CLASS_WATER) {
			y++;
		}
		boolean frozen = y < lim && iceVoxel(mats, data[y * PLANE + col]);
		long bits = 0;
		for (int v = N - 1; v >= 0; v--) {
			int vox = data[(yBase + v) * PLANE + col];
			if (iceVoxel(mats, vox)) {
				frozen = true;
				bits |= 1L << v;
			} else if (frozen && classOf(cls, vox) == MaterialRegistry.CLASS_WATER) {
				bits |= 1L << v;
			} else {
				frozen = false;
			}
		}
		return bits;
	}

	private static boolean iceVoxel(MaterialRegistry mats, int vox) {
		int mat = vox & Voxel.MATERIAL_MASK;
		return mat != 0 && (mats.flagsOf(mat) & MaterialRegistry.FLAG_ICE) != 0;
	}

	/** R128: biomes written as the first one with the same colours (merging across biome borders); off = as before */
	public static volatile boolean canonBiomes = true;
	private int @org.jspecify.annotations.Nullable [] canon, canonWater, canonGrass, canonFoliage, canonDry;

	/** biome {@code bio} of material {@code mat} (-1: water) as the first biome that looks the same on it */
	private int canonFor(int mat, int bio) {
		if (mat < 0) {
			return canonWater[bio];
		}
		int modes = MaterialRegistry.get().tintModes(mat);
		if (modes == 0) {
			return canon[bio]; // not known yet: all four colours
		}
		// TINT_GRASS 1, TINT_FOLIAGE 2, TINT_WATER 3, TINT_DRY_FOLIAGE 5 (NONE 0 and FIXED 4 read no biome)
		int used = modes & (1 << 1 | 1 << 2 | 1 << 3 | 1 << 5);
		return switch (used) {
			case 0 -> 0;
			case 1 << 1 -> canonGrass[bio];
			case 1 << 2 -> canonFoliage[bio];
			case 1 << 3 -> canonWater[bio];
			case 1 << 5 -> canonDry[bio];
			default -> canon[bio];
		};
	}
	/** harness (mergecheck): this mesher's own setting, -1 = follow canonBiomes */
	public int canonMode = -1;

	/** harness A/B (R109): no wall under the cap along a node's edges, as before */
	public static volatile boolean debugNoCapSkirt;
	/** how many voxels the cap's wall hangs down along a node's edges (by level, set per mesh) */
	private int capSkirtDepth = 2;

	/**
	 * The cap (the lid over everything below the cave line that is drawn only from inside: under deep water it lies 16
	 * blocks below the surface) ends at a different height in every level - the cave line falls on another voxel row.
	 * Where two levels meet, the step between their lids was open: a slit of sky through the sea, seen through the
	 * water as a pale line along every level's edge (R109). Along a node's edges the lid gets a wall hanging down
	 * from it, like the skirt of the ground: border voxel {@code idx} (below the cave line, not rock) whose column has
	 * the lid within capSkirtDepth voxels above it, towards a neighbour column that is below the line too.
	 */
	private boolean capSkirt(int[] data, byte[] cls, long[] cv, int idx, int nIdx, int capStone, int m) {
		if (debugNoCapSkirt || !cave(cv, nIdx) || classOf(cls, data[nIdx]) == MaterialRegistry.CLASS_OPAQUE) {
			return false;
		}
		for (int k = 1; k <= capSkirtDepth; k++) {
			int up = idx + k * PLANE;
			if (up >= data.length) {
				return false;
			}
			int above = data[up];
			if (classOf(cls, above) == MaterialRegistry.CLASS_OPAQUE) {
				return false; // rock over it: no lid here
			}
			if (!cave(cv, up)) {
				maskP[m] = capStone | lightOf(cls, above);
				return true;
			}
		}
		return false;
	}

	/** harness A/B (R102): faces beside water take the water voxel's whole light byte, surface code and all, as before */
	public static volatile boolean debugWaterCodeAsLight;

	/**
	 * the light a face takes from the voxel in front of it. A water voxel's high nibble is not block light: it is the
	 * water's surface code (Voxel.WATER_AT_SEA = 8 for the sea, in every water voxel of a generated column). Taken as
	 * light it lit every face that touches water like a torch of level 8 - by day nothing to see, at night the sides
	 * of the far shores (the strip of a coarse land voxel over the lowered sea surface) glowed: a warm line along the
	 * horizon of every sea (R102)
	 */
	private static int lightOf(byte[] cls, int nb) {
		return classOf(cls, nb) == MaterialRegistry.CLASS_WATER && !debugWaterCodeAsLight ? nb & 0x0F000000 : nb & Voxel.LIGHT_MASK;
	}

	private static boolean cave(long[] cv, int idx) {
		return (cv[idx >> 6] & (1L << idx)) != 0;
	}

	private static byte classOf(byte[] cls, int voxel) {
		int mat = voxel & Voxel.MATERIAL_MASK;
		return mat == 0 ? MaterialRegistry.CLASS_AIR : mat < cls.length ? cls[mat] : MaterialRegistry.CLASS_OPAQUE;
	}

	private float seaVoxels;
	/** a water surface with water over it: higher than any surface in this row */
	private static final int CONTINUES = 1000;

	private static boolean waterAt(int[] data, byte[] cls, int i) {
		return i < data.length && classOf(cls, data[i]) == MaterialRegistry.CLASS_WATER;
	}

	/** is the voxel over voxel i open (air, a plant, or above the volume): water under it has a surface */
	private static boolean openAbove(int[] data, byte[] cls, int i) {
		int up = i + PLANE;
		if (up >= data.length) {
			return true;
		}
		byte c = classOf(cls, data[up]);
		return c == MaterialRegistry.CLASS_AIR || c == MaterialRegistry.CLASS_PLANT;
	}

	/** where the water of voxel i ends, in 16ths of a voxel above its top (CONTINUES: more water above it) */
	private int surface16(int[] data, byte[] cls, int i) {
		if (waterAt(data, cls, i + PLANE)) {
			return CONTINUES;
		}
		if (!openAbove(data, cls, i)) {
			return 0; // under a block: full to its top, whatever surface code its column carries
		}
		int code = data[i] >>> 28;
		if (code == Voxel.WATER_AT_SEA) {
			return Math.max(-7, Math.min(7, Math.round((seaVoxels - (i / PLANE + 1)) * 16f)));
		}
		return code > 8 ? code - 16 : code;
	}

	/**
	 * Water next to water in the same voxel row, its surface higher than the neighbour's (a river running downhill:
	 * the surface steps every few blocks, and two levels round it differently): the side between the two surfaces.
	 * Without it the step was a slit through to the river bed - dark lines across rivers.
	 */
	private void waterStep(int[] data, byte[] cls, int idx, int nIdx, int x, int y, int z, int face, int vox, IntList out) {
		int top = surface16(data, cls, idx), low = surface16(data, cls, nIdx);
		boolean continues = top == CONTINUES;
		if (continues) {
			top = 0; // this voxel is full to its top (its side above is the voxel above's)
		}
		if (low >= top) {
			return;
		}
		// the sea keeps its code: drawn at exactly the sea's surface (a voxel under a block has none: its own top)
		int topCode = continues || !openAbove(data, cls, idx) ? 0 : vox >>> 28;
		int light = Math.max(data[nIdx + PLANE] & 0x0F000000, vox & 0x0F000000);
		out.add(x | (y << 5) | (z << 10) | (face << 25) | (topCode << 28), (vox & Voxel.SURFACE_MASK) | light | ((low + 8) << 28));
	}

	private static void emit(java.util.List<SectionMesh> out, int sy, IntList[] opaque, IntList water, IntList plants, int kind) {
		int total = water.size + plants.size;
		for (IntList l : opaque) {
			total += l.size;
		}
		if (total == 0) {
			return;
		}
		int[] q = new int[total];
		int[] counts = new int[SectionMesh.COUNTS];
		int p = 0;
		for (int f = 0; f < 6; f++) {
			System.arraycopy(opaque[f].data, 0, q, p, opaque[f].size);
			p += opaque[f].size;
			counts[f] = opaque[f].size >> 1;
		}
		System.arraycopy(water.data, 0, q, p, water.size);
		counts[6] = water.size >> 1;
		p += water.size;
		System.arraycopy(plants.data, 0, q, p, plants.size);
		counts[7] = plants.size >> 1;
		out.add(new SectionMesh(sy, q, counts, kind));
	}

	/** is border voxel {@code nIdx} within 2 voxels of the top of its column (a voxel above it is not opaque)? */
	private static final int SKIRT_NONE = -1, SKIRT_OPEN = -2;

	/**
	 * a border wall needs a skirt: SKIRT_OPEN (open air within 2 voxels above the neighbour column: the surface mesh),
	 * the index of cave air within 2 voxels above or below it (the cave mesh; cv null = no caves), or SKIRT_NONE
	 */
	private static int skirt(int[] data, byte[] cls, long[] cv, int nIdx) {
		for (int k = 1; k <= 2; k++) {
			int up = nIdx + k * PLANE;
			if (up >= data.length) {
				return SKIRT_OPEN;
			}
			int mat = data[up] & Voxel.MATERIAL_MASK;
			if (mat == 0 || (mat < cls.length && cls[mat] != MaterialRegistry.CLASS_OPAQUE)) {
				return cv != null && cave(cv, up) ? up : SKIRT_OPEN;
			}
		}
		if (cv != null) {
			for (int k = 1; k <= 2; k++) {
				int down = nIdx - k * PLANE;
				if (down < 0) {
					break;
				}
				int mat = data[down] & Voxel.MATERIAL_MASK;
				if ((mat == 0 || (mat < cls.length && cls[mat] != MaterialRegistry.CLASS_OPAQUE)) && cave(cv, down)) {
					return down;
				}
			}
		}
		return SKIRT_NONE;
	}

	/** harness: counts per level what merging would give if faces differing only in some attribute could share a quad */
	public static volatile boolean debugStats;
	/** per level: face cells, quads as made, quads by material alone (light and biome ignored), quads by shape alone */
	public static final java.util.concurrent.atomic.AtomicLongArray STATS = new java.util.concurrent.atomic.AtomicLongArray(16 * 6);
	private int statLevel;
	private final int[] statMask = new int[N * N];

	private static int countGreedy(int[] mask) {
		int quads = 0;
		for (int v = 0; v < N; v++) {
			int row = v * N;
			for (int u = 0; u < N; ) {
				int m = mask[row + u];
				if (m == 0) {
					u++;
					continue;
				}
				int du = 1;
				while (u + du < N && mask[row + u + du] == m) {
					du++;
				}
				int dv = 1;
				grow:
				while (v + dv < N) {
					int r = (v + dv) * N + u;
					for (int q = 0; q < du; q++) {
						if (mask[r + q] != m) {
							break grow;
						}
					}
					dv++;
				}
				for (int a = 0; a < dv; a++) {
					Arrays.fill(mask, (v + a) * N + u, (v + a) * N + u + du, 0);
				}
				quads++;
				u += du;
			}
		}
		return quads;
	}

	private void stats(int[] mask) {
		int cells = 0;
		for (int i = 0; i < N * N; i++) {
			if (mask[i] != 0) {
				cells++;
			}
		}
		int[] t = statMask;
		System.arraycopy(mask, 0, t, 0, N * N);
		int asMade = countGreedy(t);
		for (int i = 0; i < N * N; i++) {
			t[i] = mask[i] & Voxel.MATERIAL_MASK;
		}
		int byMaterial = countGreedy(t);
		for (int i = 0; i < N * N; i++) {
			t[i] = mask[i] & Voxel.SURFACE_MASK;
		}
		int bySurface = countGreedy(t);
		for (int i = 0; i < N * N; i++) {
			t[i] = mask[i] != 0 ? 1 : 0;
		}
		int byShape = countGreedy(t);
		int o = statLevel * 6;
		STATS.addAndGet(o, cells);
		STATS.addAndGet(o + 1, asMade);
		STATS.addAndGet(o + 2, byMaterial);
		STATS.addAndGet(o + 3, byShape);
		STATS.addAndGet(o + 4, bySurface);
		STATS.addAndGet(o + 5, 1);
	}

	/**
	 * Ambient occlusion like vanilla's smooth lighting (R111), for a face of level 0 whose open side is voxel
	 * {@code nIdx}: which of the face's four edges a block stands along, in the open voxel's plane (bit 0 -u, 1 +u,
	 * 2 -v, 3 +v; u / v as the mesher's: z y for x faces, x z for y faces, x y for z faces). The shaders darken the
	 * face towards those edges, 0.8 at the edge to 1 a block away, 0.4 in a corner between two - vanilla's values.
	 * A cell with a wall on its -u side cannot have a neighbour cell with one there too (that cell's -u side is the
	 * open voxel over this one): faces merge only where their edges agree, so a marked edge is always the edge of a
	 * strip one block wide, and the corner values of that strip are the whole gradient.
	 * (Diagonal blocks - vanilla's corner term - are left out: no bits for them, and they are the faintest part.)
	 */
	private static int ao(int[] data, byte[] cls, int nIdx, int axis) {
		int us = axis == 0 ? P : 1, vs = axis == 1 ? P : PLANE;
		int b = 0;
		if (occludes(data, cls, nIdx - us)) {
			b |= 1;
		}
		if (occludes(data, cls, nIdx + us)) {
			b |= 2;
		}
		if (occludes(data, cls, nIdx - vs)) {
			b |= 4;
		}
		if (occludes(data, cls, nIdx + vs)) {
			b |= 8;
		}
		return b;
	}

	private static boolean occludes(int[] data, byte[] cls, int i) {
		return i >= 0 && i < data.length && classOf(cls, data[i]) == MaterialRegistry.CLASS_OPAQUE;
	}

	/** merge() for opaque faces with ambient occlusion: cells join only with the same edges, the edges go into w0's high nibble */
	private static void mergeAo(int[] mask, byte[] ao, int axis, int w, int face, IntList out) {
		for (int v = 0; v < N; v++) {
			int row = v * N;
			for (int u = 0; u < N; ) {
				int m = mask[row + u];
				if (m == 0) {
					u++;
					continue;
				}
				byte a = ao[row + u];
				int du = 1;
				while (u + du < N && mask[row + u + du] == m && ao[row + u + du] == a) {
					du++;
				}
				int dv = 1;
				grow:
				while (v + dv < N) {
					int r = (v + dv) * N + u;
					for (int q = 0; q < du; q++) {
						if (mask[r + q] != m || ao[r + q] != a) {
							break grow;
						}
					}
					dv++;
				}
				for (int k = 0; k < dv; k++) {
					Arrays.fill(mask, (v + k) * N + u, (v + k) * N + u + du, 0);
				}
				int x, y, z;
				switch (axis) {
					case 0 -> {
						x = w;
						y = v;
						z = u;
					}
					case 1 -> {
						x = u;
						y = w;
						z = v;
					}
					default -> {
						x = u;
						y = v;
						z = w;
					}
				}
				out.add(x | (y << 5) | (z << 10) | ((du - 1) << 15) | ((dv - 1) << 20) | (face << 25) | ((a & 15) << 28), m);
				u += du;
			}
		}
	}

	private static void merge(int[] mask, int axis, int w, int face, IntList out, boolean isWater) {
		for (int v = 0; v < N; v++) {
			int row = v * N;
			for (int u = 0; u < N; ) {
				int m = mask[row + u];
				if (m == 0) {
					u++;
					continue;
				}
				int du = 1;
				while (u + du < N && mask[row + u + du] == m) {
					du++;
				}
				int dv = 1;
				grow:
				while (v + dv < N) {
					int r = (v + dv) * N + u;
					for (int q = 0; q < du; q++) {
						if (mask[r + q] != m) {
							break grow;
						}
					}
					dv++;
				}
				for (int a = 0; a < dv; a++) {
					Arrays.fill(mask, (v + a) * N + u, (v + a) * N + u + du, 0);
				}
				int x, y, z;
				switch (axis) {
					case 0 -> {
						x = w;
						y = v;
						z = u;
					}
					case 1 -> {
						x = u;
						y = w;
						z = v;
					}
					default -> {
						x = u;
						y = v;
						z = w;
					}
				}
				int w0 = x | (y << 5) | (z << 10) | ((du - 1) << 15) | ((dv - 1) << 20) | (face << 25);
				if (isWater) {
					// water: the high nibble is the surface offset, not light
					out.add(w0 | (m & 0xF0000000), m & 0x0FFFFFFF);
				} else {
					out.add(w0, m);
				}
				u += du;
			}
		}
	}

	static final class IntList {
		int[] data = new int[4096];
		int size;

		void clear() {
			size = 0;
		}

		void add(int a, int b) {
			if (size + 2 > data.length) {
				data = Arrays.copyOf(data, data.length * 2);
			}
			data[size++] = a;
			data[size++] = b;
		}
	}
}
