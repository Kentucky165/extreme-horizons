package dev.extremehorizons.ingest;

import dev.extremehorizons.data.Levels;
import dev.extremehorizons.data.MaterialRegistry;
import dev.extremehorizons.data.NodeVolume;
import dev.extremehorizons.data.Voxel;
import dev.extremehorizons.gen.SeedNodeGenerator;
import dev.extremehorizons.gen.SurfacePalette;
import java.util.Arrays;

/**
 * Writes real terrain over a node volume: every voxel column whose whole footprint is covered by stored real chunks
 * is rebuilt from them (seed terrain stays where nothing real is known). Coarse voxels use the same majority rule as
 * the seed path: a voxel is solid when at least half its blocks are, its material is the highest solid block inside
 * it, water likewise, otherwise air carrying the average light of the air inside (the brightest, before: one glowing
 * block lit a whole coarse face - long glowing strips on cave ledges, light from nowhere). Plants are kept at level 0 only
 * (a voxel is a block there); coarser voxels see them as air.
 * <p>
 * Trees not grown yet: Big Globe plants its trees as markers and grows them only once everything around (up to 65
 * blocks) is loaded, so real chunks near the edge of what was ever loaded have bare ground and markers where the
 * world will have trees. The node's own trees (the source's forest: what grows there) are kept where such a real
 * column has air - else crowns were cut off at the real chunks' edge: flat walls of leaves with the crown's dark
 * inside showing (Big Globe cherry forests under Bliss).
 */
public final class RealOverlay {
	private static final int P = NodeVolume.P;
	/** harness A/B (R146): thin snow kept as a block of its own at the coarse levels, as before */
	public static volatile boolean debugNoSnowFold;

	/** per-thread scratch, sized to the volume height */
	private static final class Scratch {
		int[] solid = new int[0], water = new int[0], topSolid = new int[0], solidValue = new int[0], waterValue = new int[0], sky = new int[0], cave = new int[0],
			plant = new int[0];
		/** per voxel row: air blocks inside, and the sums of their sky and block light */
		int[] airN = new int[0], skySum = new int[0], blockSum = new int[0];
		/**
		 * per voxel row: glowing solid blocks inside, and the highest solid block that does not glow. A coarse voxel took
		 * the highest solid block inside it: one froglight or shroomlight on a cave ledge became a 4- or 8-block glowing
		 * voxel, long full-bright strips in dark caves (light from nowhere). A voxel glows now only if most of it does
		 */
		int[] emissiveN = new int[0], topPlain = new int[0], plainValue = new int[0];
		/** per voxel row (2- and 4-block voxels): blocks of thin plants that stand out from afar (FLAG_THIN: chorus) */
		int[] thin = new int[0];
		/** per voxel row: the thin material counted there last (its stand-in is the row's cube, MaterialRegistry.standInOf) */
		int[] thinMat = new int[0];
		boolean[] airSeen = new boolean[0];
		/** the column's voxels as they come out, before they are written into the volume */
		int[] outV = new int[0];
		boolean[] outCave = new boolean[0];

		void ensure(int h) {
			if (solid.length < h) {
				outV = new int[h];
				outCave = new boolean[h];
				solid = new int[h];
				water = new int[h];
				topSolid = new int[h];
				solidValue = new int[h];
				waterValue = new int[h];
				sky = new int[h];
				cave = new int[h];
				plant = new int[h];
				airSeen = new boolean[h];
				airN = new int[h];
				skySum = new int[h];
				blockSum = new int[h];
				emissiveN = new int[h];
				thin = new int[h];
				thinMat = new int[h];
				topPlain = new int[h];
				plainValue = new int[h];
			}
		}
	}

	private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

	/** how far (chunks) a tree can reach from its marker: Big Globe's largest delayed trees, 64 blocks */
	private static final int TREE_REACH_CHUNKS = 4;
	/** Big Globe's tree marker block (its delayed generation), -1 when Big Globe is not installed; 0 = not looked up */
	private static volatile int markerId;

	private static int markerId() {
		int m = markerId;
		if (m == 0) {
			var id = net.minecraft.resources.Identifier.tryParse("bigglobe:delayed_generation");
			var b = id == null ? null : net.minecraft.core.registries.BuiltInRegistries.BLOCK.getOptional(id).orElse(null);
			m = b == null ? -1 : MaterialRegistry.get().idOf(b.defaultBlockState());
			markerId = m = m <= 0 ? -1 : m;
		}
		return m;
	}

	/**
	 * may trees still grow into real chunk (cx, cz): it holds a tree marker, or a chunk a tree could reach it from is
	 * not real (its trees never grew: nothing around them was loaded)
	 */
	/**
	 * does apply() replace every column of node (level, nx, nz), its border included - every chunk under it real, none
	 * with trees still to grow? Then nothing generated would be left: the node is built from the real chunks alone
	 */
	public static boolean coversAll(RealStore store, int level, int nx, int nz) {
		int s = 1 << level, span = Levels.sectionBlocks(level);
		int x0 = nx << Levels.sectionBlockShift(level), z0 = nz << Levels.sectionBlockShift(level);
		int cx0 = (x0 - s) >> 4, cx1 = (x0 + span + s - 1) >> 4, cz0 = (z0 - s) >> 4, cz1 = (z0 + span + s - 1) >> 4;
		for (int cz = cz0; cz <= cz1; cz++) {
			for (int cx = cx0; cx <= cx1; cx++) {
				if (!store.has(cx, cz)) {
					return false;
				}
			}
		}
		it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap memo = new it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap();
		for (int cz = cz0; cz <= cz1; cz++) {
			for (int cx = cx0; cx <= cx1; cx++) {
				if (store.get(cx, cz) == null || treesPending(store, cx, cz, memo)) {
					return false;
				}
			}
		}
		return true;
	}

	private static boolean treesPending(RealStore store, int cx, int cz, it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap memo) {
		long key = (long) cx << 32 ^ (cz & 0xFFFFFFFFL);
		if (memo.containsKey(key)) {
			return memo.get(key);
		}
		boolean pending = false;
		int marker = markerId();
		if (marker > 0) {
			RealChunk c = store.get(cx, cz);
			for (int k = 0; c != null && k < 256 && !pending; k++) {
				int[] col = c.runs();
				for (int r = c.from(k), e = c.to(k); r < e; r += 2) {
					if ((col[r] & Voxel.MATERIAL_MASK) == marker) {
						pending = true;
						break;
					}
				}
			}
			for (int dz = -TREE_REACH_CHUNKS; dz <= TREE_REACH_CHUNKS && !pending; dz++) {
				for (int dx = -TREE_REACH_CHUNKS; dx <= TREE_REACH_CHUNKS && !pending; dx++) {
					pending = !store.has(cx + dx, cz + dz);
				}
			}
		}
		memo.put(key, pending);
		return pending;
	}

	/** a tree's block (leaves, logs, wood; snow-topped too) */
	public static boolean treeBlock(MaterialRegistry mats, int mat) {
		if (mat == 0) {
			return false;
		}
		int b = mats.baseOf(mat);
		return (mats.flagsOf(b) & MaterialRegistry.FLAG_LEAVES) != 0 || mats.isLog(b);
	}

	private RealOverlay() {
	}

	/** returns how many voxel columns were replaced by real data */
	public static int apply(NodeVolume vol, RealStore store, int minY, int maxY, int seaLevel) {
		return apply(vol, store, minY, maxY, seaLevel, false);
	}

	/**
	 * the stored chunks' cave line means nothing in this level: it comes from sky-lit air, and there is none under a
	 * ceiling (the nether) or without sky light. Nor in the End: islands and void cloud ribbons 100-200 blocks wide over
	 * the void - a chunk under a ribbon sees no sky-lit air, so all the air under it was "cave", and the caps standing
	 * for its rock were huge flat walls from the ribbons' edges down to the islands (R82)
	 */
	/** harness A/B (R113): stored chunks' cave lines under water taken as they are */
	public static volatile boolean debugSeaSurfaceCut;

	public static boolean noCaveLine(net.minecraft.world.level.Level level) {
		var t = level.dimensionType();
		return t.hasCeiling() || !t.hasSkyLight() || level.dimension() == net.minecraft.world.level.Level.END;
	}

	/**
	 * {@code roof}: no cave line ({@link #noCaveLine}). The stored chunks' cave line comes from sky-lit air - there is none
	 * under a roof, so everything below the roof counted as cave, drawn only from inside one and only near: the explored
	 * nether past that showed holes (the fog colour) where its lava sea and caverns are. In the End the air under every
	 * void cloud was cave (R82). There nothing is cave: what the chunks hold is the world as it is seen
	 */
	public static int apply(NodeVolume vol, RealStore store, int minY, int maxY, int seaLevel, boolean roof) {
		if (!verify) {
			return apply0(vol, store, minY, maxY, seaLevel, roof, skyRows, coarseColumns);
		}
		// harness: the same overlay without and with the sky rows left out, on the same volume: the same voxels?
		for (int attempt = 0; ; attempt++) {
			long started = store.putsStarted(), finished = store.putsFinished();
			int[] d0 = vol.data.clone();
			long[] c0 = vol.cave.clone();
			boolean a0 = vol.anyCave;
			int r1 = apply0(vol, store, minY, maxY, seaLevel, roof, false, false);
			int[] d1 = vol.data.clone();
			long[] c1 = vol.cave.clone();
			boolean a1 = vol.anyCave;
			System.arraycopy(d0, 0, vol.data, 0, d0.length);
			System.arraycopy(c0, 0, vol.cave, 0, c0.length);
			vol.anyCave = a0;
			int r2 = apply0(vol, store, minY, maxY, seaLevel, roof, true, true);
			boolean same = r1 == r2 && a1 == vol.anyCave && Arrays.equals(d1, vol.data) && Arrays.equals(c1, vol.cave);
			// a chunk stored while the two were made: they may differ for that alone
			boolean quiet = started == finished && store.putsStarted() == started;
			if (!same && !quiet && attempt >= 20) {
				SKIPPED.incrementAndGet();
				return r2;
			}
			if (same || quiet) {
				VERIFIED.incrementAndGet();
				if (!same) {
					if (MISMATCHED.incrementAndGet() <= 8) {
						int n = 0, first = -1;
						for (int k = 0; k < d1.length; k++) {
							if (d1[k] != vol.data[k]) {
								n++;
								first = first < 0 ? k : first;
							}
						}
						int fx = first < 0 ? 0 : first % P, fz = first < 0 ? 0 : first / P % P, fy = first < 0 ? 0 : first / NodeVolume.PLANE;
						org.slf4j.LoggerFactory.getLogger("ExtremeHorizons").warn(
							"[EH] overlayverify: level {} node {} {}: {} voxels differ, columns replaced {} / {}, caves the same {}; first at column {} {} row {}: {} / {}",
							vol.level, vol.nodeX, vol.nodeZ, n, r1, r2, Arrays.equals(c1, vol.cave), fx, fz, fy,
							first < 0 ? "-" : Integer.toHexString(d1[first]), first < 0 ? "-" : Integer.toHexString(vol.data[first]));
					}
				}
				return r2;
			}
			System.arraycopy(d0, 0, vol.data, 0, d0.length);
			System.arraycopy(c0, 0, vol.cave, 0, c0.length);
			vol.anyCave = a0;
		}
	}

	/**
	 * rows above the highest block of a voxel column's footprint are open sky in every block column under it. They
	 * were added up like any other air: at level 0 some 250 rows for each of the 1156 columns of a node, more work
	 * than everything below them. Left out, such a row is one nothing was seen in - which is written as sky air, the
	 * value the sums came to (sky 15, block 0 at every level). Config overlaySkyRows (harness A/B)
	 */
	public static volatile boolean skyRows = true;
	/** harness: every overlay is made both ways and compared */
	public static volatile boolean verify;
	public static final java.util.concurrent.atomic.AtomicLong VERIFIED = new java.util.concurrent.atomic.AtomicLong(),
		MISMATCHED = new java.util.concurrent.atomic.AtomicLong(), SKIPPED = new java.util.concurrent.atomic.AtomicLong();

	/**
	 * Levels 3 and 4 (8- and 16-block voxels): a voxel column's footprint lies inside one chunk and its rows are cut at
	 * multiples of the voxel size, so what comes out is the chunk's alone - the same whichever node asks. A level-4 node
	 * read 1156 stored chunks, every run of every block column, each time one of them changed (and their chunks from
	 * disk again once more than the store keeps in memory had been explored). The columns are kept per chunk now:
	 * {@link RealStore#coarse}. An entry carries the chunk's version in the store (a chunk stored anew gets the next
	 * one) and everything else the result depends on. Config overlayCoarseColumns (harness A/B)
	 */
	public static volatile boolean coarseColumns = true;

	/** one chunk's voxel columns at level 3 (2 x 2) or 4 (1) (level 2 would be 4 x 4: not kept, see apply0) */
	static final class Coarse {
		final int version, h, voxelBottom, minY, maxY, seaLevel;
		final boolean roof;
		final java.util.concurrent.atomic.AtomicReferenceArray<Col> cols;

		Coarse(int version, int h, int voxelBottom, int minY, int maxY, int seaLevel, boolean roof, int n) {
			this.version = version;
			this.h = h;
			this.voxelBottom = voxelBottom;
			this.minY = minY;
			this.maxY = maxY;
			this.seaLevel = seaLevel;
			this.roof = roof;
			this.cols = new java.util.concurrent.atomic.AtomicReferenceArray<>(n);
		}

		boolean fits(int version, int h, int voxelBottom, int minY, int maxY, int seaLevel, boolean roof) {
			return this.version == version && this.h == h && this.voxelBottom == voxelBottom && this.minY == minY && this.maxY == maxY
				&& this.seaLevel == seaLevel && this.roof == roof;
		}
	}

	/** rows 0 .. v.length - 1 of a column (sky air above); cave: the rows below the cave line, or null */
	record Col(int[] v, boolean[] cave) {
	}

	private static int apply0(NodeVolume vol, RealStore store, int minY, int maxY, int seaLevel, boolean roof, boolean skyTrick, boolean coarse) {
		int level = vol.level;
		int s = 1 << level;
		int x0 = vol.nodeX << Levels.sectionBlockShift(level);
		int z0 = vol.nodeZ << Levels.sectionBlockShift(level);
		// quick reject: nothing real anywhere under this node (+ border)
		int span = Levels.sectionBlocks(level);
		int rcx0 = (x0 - s) >> 4, rcz0 = (z0 - s) >> 4, rcx1 = (x0 + span + s - 1) >> 4, rcz1 = (z0 + span + s - 1) >> 4;
		if (!store.anyIn(rcx0, rcz0, rcx1, rcz1)) {
			return 0;
		}
		// night 2: store.has per chunk once per node (0 not asked, 1 real, 2 not): at level 0 the 1156 columns lie in ~9
		// chunks, each asked of a set of boxed longs (1.8% of a worker's time flying)
		int rw = rcx1 - rcx0 + 1;
		byte[] hasMemo = new byte[rw * (rcz1 - rcz0 + 1)];
		Scratch sc = SCRATCH.get();
		int h = vol.heightVoxels;
		sc.ensure(h);
		int voxelBottom = vol.worldVoxelBottom(); // world voxel row of padded y = 0
		int replaced = 0;
		byte[] cls = MaterialRegistry.get().classes();
		MaterialRegistry mats = MaterialRegistry.get();
		int stone = MaterialRegistry.get().voxel(SurfacePalette.MAT_STONE, 0, 0);
		int snowId = mats.snowLayerId();
		boolean snowFold = !debugNoSnowFold && snowId != 0;
		// levels 1 and 2 only: an 8- or 16-block cube for a plant a block thick is no likeness
		boolean thinKept = s == 2 || s == 4;
		int thinCube = thinKept ? MaterialRegistry.get().voxel(MaterialRegistry.get().thinStandIn(), 0, 0) : 0;
		it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap pendingMemo = new it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap();
		// the node's own tree voxels per material: looked up once (isLog asks the block's tags)
		it.unimi.dsi.fastutil.ints.Int2BooleanOpenHashMap treeMemo = new it.unimi.dsi.fastutil.ints.Int2BooleanOpenHashMap();
		boolean inFull = false; // the column in work again, every row added up (its chunk changed under the first go)
		for (int j = 0; j < P; j++) {
			int bz = z0 + (j - 1) * s;
			for (int i = 0; i < P; i++) {
				int bx = x0 + (i - 1) * s;
				// all chunks under the footprint must be real
				int cx0 = bx >> 4, cx1 = (bx + s - 1) >> 4, cz0 = bz >> 4, cz1 = (bz + s - 1) >> 4;
				boolean all = true;
				for (int cz = cz0; cz <= cz1 && all; cz++) {
					for (int cx = cx0; cx <= cx1 && all; cx++) {
						int mi = (cz - rcz0) * rw + (cx - rcx0);
						byte m = hasMemo[mi];
						if (m == 0) {
							m = hasMemo[mi] = (byte) (store.has(cx, cz) ? 1 : 2);
						}
						all = m == 1;
					}
				}
				if (!all) {
					continue;
				}
				Coarse co = null;
				Col hit = null;
				boolean coNew = false;
				long coKey = 0;
				int coIndex = 0;
				// (level 2 too was tried: 16 columns and 5 KB a chunk, and no less time in a flight - its nodes change with every chunk)
				if (coarse && s >= 8 && s <= 16) {
					coKey = net.minecraft.world.level.ChunkPos.pack(cx0, cz0);
					coIndex = s == 16 ? 0 : s == 8 ? ((bz & 15) >> 3) * 2 + ((bx & 15) >> 3) : ((bz & 15) >> 2) * 4 + ((bx & 15) >> 2);
					int version = store.version(coKey); // before the chunk is looked at: stored anew meanwhile = an entry nobody takes
					co = version < 0 ? null : store.coarse(level, coKey);
					if (version < 0) {
						// being stored this moment: made from whatever get() returns, kept by nobody
					} else if (co == null || !co.fits(version, h, voxelBottom, minY, maxY, seaLevel, roof)) {
						co = new Coarse(version, h, voxelBottom, minY, maxY, seaLevel, roof, s == 16 ? 1 : s == 8 ? 4 : 16);
						coNew = true;
					} else {
						hit = co.cols.get(coIndex);
					}
				}
				if (hit == null) {
				// a material newer than the class table in hand counts as opaque for this build (the next one knows it):
				// such a column is not kept
				boolean classesKnown = true;
				// rows [used, h) are open sky in every block column of the footprint; sky air is added up to skyTop only
				int used = h, skyTop = maxY - 1;
				boolean trick = skyTrick && !inFull;
				inFull = false;
				if (trick) {
					int maxTop = Integer.MIN_VALUE;
					RealChunk pc = null;
					int pcx = Integer.MIN_VALUE, pcz = Integer.MIN_VALUE;
					boolean there = true;
					for (int dz = 0; dz < s && there; dz++) {
						for (int dx = 0; dx < s; dx++) {
							int wx = bx + dx, wz = bz + dz;
							if ((wx >> 4) != pcx || (wz >> 4) != pcz) {
								pcx = wx >> 4;
								pcz = wz >> 4;
								pc = store.get(pcx, pcz);
							}
							if (pc == null) {
								there = false;
								break;
							}
							int ci = RealChunk.index(wx & 15, wz & 15);
							int[] col = pc.runs();
							int cb = pc.from(ci);
							if (pc.to(ci) - cb > 1 && col[cb + 1] > maxTop) {
								maxTop = col[cb + 1];
							}
							if (pc.cut[ci] > maxTop) {
								maxTop = pc.cut[ci];
							}
						}
					}
					if (!there) {
						continue;
					}
					if (maxTop < minY) {
						used = 0;
						skyTop = Integer.MIN_VALUE;
					} else {
						int rTop = Math.floorDiv(maxTop, s) - voxelBottom;
						if (rTop < h - 1) {
							used = Math.max(0, rTop + 1);
							skyTop = Math.min(maxY - 1, (rTop + voxelBottom) * s + s - 1);
						}
					}
				}
				Arrays.fill(sc.solid, 0, used, 0);
				Arrays.fill(sc.water, 0, used, 0);
				Arrays.fill(sc.topSolid, 0, used, Integer.MIN_VALUE);
				Arrays.fill(sc.sky, 0, used, 0);
				Arrays.fill(sc.cave, 0, used, 0);
				Arrays.fill(sc.airSeen, 0, used, false);
				Arrays.fill(sc.airN, 0, used, 0);
				Arrays.fill(sc.skySum, 0, used, 0);
				Arrays.fill(sc.blockSum, 0, used, 0);
				Arrays.fill(sc.emissiveN, 0, used, 0);
				Arrays.fill(sc.topPlain, 0, used, Integer.MIN_VALUE);
				if (thinKept) {
					Arrays.fill(sc.thin, 0, used, 0);
					Arrays.fill(sc.thinMat, 0, used, 0);
				}
				if (s == 1) {
					Arrays.fill(sc.plant, 0, used, 0);
				}
				int waterTop = Integer.MIN_VALUE;
				boolean ok = true;
				RealChunk c = null;
				int lastCx = Integer.MIN_VALUE, lastCz = Integer.MIN_VALUE;
				for (int dz = 0; dz < s && ok; dz++) {
					for (int dx = 0; dx < s; dx++) {
						int wx = bx + dx, wz = bz + dz;
						if ((wx >> 4) != lastCx || (wz >> 4) != lastCz) {
							lastCx = wx >> 4;
							lastCz = wz >> 4;
							c = store.get(lastCx, lastCz);
						}
						if (c == null) {
							ok = false;
							break;
						}
						int ci = RealChunk.index(wx & 15, wz & 15);
						int[] col = c.runs();
						int cb = c.from(ci);
						int cut = c.cut[ci];
						int n = (c.to(ci) - cb) / 2;
						if (!debugSeaSurfaceCut && n > 0 && cut >= minY) {
							// chunks stored before R113 have their cave line 16 blocks under the water's surface (ChunkIngestor)
							if (!c.full) {
								// nothing kept below the line: a column that ends in water has no sea floor - the predicted
								// column stays (its floor, its kelp) instead of flat rock at the line
								int lowest = col[cb + (n - 1) * 2] & Voxel.MATERIAL_MASK;
								if (lowest != 0 && lowest < cls.length && cls[lowest] == MaterialRegistry.CLASS_WATER) {
									ok = false;
									break;
								}
							} else {
								// a whole chunk: the line moves to 16 under the sea floor, as it is stored from now on
								int r = 0;
								while (r + 1 < n && col[cb + (r + 1) * 2 + 1] > cut) {
									r++;
								}
								int at = col[cb + r * 2] & Voxel.MATERIAL_MASK;
								if (col[cb + r * 2 + 1] > cut && at != 0 && at < cls.length && cls[at] == MaterialRegistry.CLASS_WATER) {
									int f = r + 1;
									while (f < n) {
										int fm = col[cb + f * 2] & Voxel.MATERIAL_MASK;
										if (fm != 0 && fm < cls.length && cls[fm] != MaterialRegistry.CLASS_WATER && cls[fm] != MaterialRegistry.CLASS_PLANT) {
											break;
										}
										f++;
									}
									cut = f < n ? Math.max(minY - 1, Math.min(cut, col[cb + f * 2 + 1] - 16)) : minY - 1;
								}
							}
						}
						if (used < h && (n > 0 && Math.floorDiv(col[cb + 1], s) - voxelBottom >= used || cut >= minY && Math.floorDiv(cut, s) - voxelBottom >= used)) {
							// the chunk was stored anew between the two looks, higher than it was: this column again, in full
							ok = false;
							inFull = true;
							break;
						}
						boolean snowAbove = false;
						int aboveAir = Voxel.SKY_AIR;
						for (int r = 0; r < n; r++) {
							int value = col[cb + r * 2];
							int top = col[cb + r * 2 + 1];
							int bottom = r + 1 < n ? col[cb + (r + 1) * 2 + 1] + 1 : c.full ? minY : cut + 1;
							if (r == 0) {
								// everything above the first run is open sky
								addAir(sc, top + 1, skyTop, Voxel.SKY_AIR, s, voxelBottom, h);
							}
							int mat = value & Voxel.MATERIAL_MASK;
							byte k = mat == 0 ? MaterialRegistry.CLASS_AIR : mat < cls.length ? cls[mat] : MaterialRegistry.CLASS_OPAQUE;
							if (mat >= cls.length) {
								classesKnown = false;
							}
							// thin snow on solid ground folds into the ground's top block, at every level (R146): what SnowTops does to
							// level 0 after the fact. Kept as a block of its own, the layer lies a block above the ground: wherever the
							// ground reaches a coarse voxel's top, the layer fell into the voxel above (mostly air: dropped) and the voxel
							// showed its bare top block. On mountains that is most of the slope: grey stone treads in a grid pattern
							// where the real slope is white everywhere, and the layer counted as a whole block of ground besides
							if (snowFold && mat == snowId && r + 1 < n) {
								int bm = col[cb + (r + 1) * 2] & Voxel.MATERIAL_MASK;
								if (bm != 0 && bm != snowId && bm < cls.length && cls[bm] == MaterialRegistry.CLASS_OPAQUE) {
									addAir(sc, bottom, top, aboveAir, s, voxelBottom, h); // lit like the air over it
									snowAbove = true;
									continue;
								}
							}
							aboveAir = k == MaterialRegistry.CLASS_AIR ? value : Voxel.SKY_AIR;
							if (thinKept && mat != 0 && (mats.flagsOf(mat) & MaterialRegistry.FLAG_THIN) != 0) {
								addCount(sc.thin, bottom, top, s, voxelBottom, h);
								int tr0 = Math.max(0, Math.floorDiv(bottom, s) - voxelBottom), tr1 = Math.min(h - 1, Math.floorDiv(top, s) - voxelBottom);
								for (int tp = tr0; tp <= tr1; tp++) {
									sc.thinMat[tp] = mat;
								}
							}
							if (k == MaterialRegistry.CLASS_OPAQUE && snowAbove) {
								snowAbove = false;
								if (top > bottom) {
									addSolid(sc, bottom, top - 1, value, s, voxelBottom, h);
								}
								addSolid(sc, top, top, (value & ~Voxel.MATERIAL_MASK) | mats.snowyOf(mat), s, voxelBottom, h);
							} else if (k == MaterialRegistry.CLASS_OPAQUE) {
								addSolid(sc, bottom, top, value, s, voxelBottom, h);
							} else if (k == MaterialRegistry.CLASS_WATER) {
								addWater(sc, bottom, top, value, s, voxelBottom, h);
								waterTop = Math.max(waterTop, top + 1);
							} else {
								addAir(sc, bottom, top, value, s, voxelBottom, h);
								if (k == MaterialRegistry.CLASS_PLANT && s == 1) {
									for (int y = bottom; y <= top; y++) {
										int py = y - voxelBottom;
										if (py >= 0 && py < h) {
											sc.plant[py] = value;
										}
									}
								}
							}
						}
						if (cut >= minY) {
							if (!c.full) {
								addSolid(sc, minY, cut, stone, s, voxelBottom, h); // version 1: no caves kept
							}
							if (!roof) {
								addCount(sc.cave, minY, cut, s, voxelBottom, h);
							}
						}
					}
				}
				if (!ok) {
					if (inFull) {
						i--;
					}
					continue;
				}
				// resolve voxels
				int total = s * s * s;
				int topWater = -1;
				for (int py = 0; py < h; py++) {
					int v;
					if (py >= used) {
						v = Voxel.SKY_AIR;
					} else if (sc.solid[py] * 2 >= total) {
						v = sc.solidValue[py] & Voxel.SURFACE_MASK;
						if (s > 1 && sc.emissiveN[py] * 2 < sc.solid[py] && sc.topPlain[py] != Integer.MIN_VALUE
							&& (mats.flagsOf(v & Voxel.MATERIAL_MASK) & MaterialRegistry.FLAG_EMISSIVE) != 0) {
							v = sc.plainValue[py] & Voxel.SURFACE_MASK;
						}
						if (thinKept && sc.thin[py] >= s && sc.thinMat[py] != 0 && mats.isRedstone(sc.thinMat[py])) {
							// redstone lying on a floor inside this voxel: the voxel takes its look (dust on stone: red)
							v = mats.voxel(mats.standInOf(sc.thinMat[py]), 0, 0);
						}
					} else if ((sc.solid[py] + sc.water[py]) * 2 >= total && sc.water[py] > 0) {
						v = sc.waterValue[py] & ~(0xF << Voxel.BLOCK_SHIFT);
						topWater = py;
					} else if (s == 1 && sc.plant[py] != 0) {
						v = sc.plant[py];
					} else if (thinKept && sc.thin[py] >= s) {
						// a stem's worth of chorus in a voxel that is not half full: its cube (else nothing was left of a
						// chorus forest one level out); redstone parts: their stand-in (R108)
						v = sc.thinMat[py] == 0 ? thinCube : mats.voxel(mats.standInOf(sc.thinMat[py]), 0, 0);
					} else {
						if (!sc.airSeen[py]) {
							v = Voxel.SKY_AIR;
						} else if (s == 1 || sc.airN[py] == 0) {
							v = sc.sky[py];
						} else {
							int n = sc.airN[py];
							int sky = (sc.skySum[py] + n / 2) / n, block = (sc.blockSum[py] + n / 2) / n;
							v = (sky << Voxel.SKY_SHIFT) | (block << Voxel.BLOCK_SHIFT);
						}
					}
					sc.outV[py] = v;
					sc.outCave[py] = py < used && sc.cave[py] * 2 >= total; // mostly below the cave line
				}
				if (topWater >= 0 && waterTop != Integer.MIN_VALUE) {
					// shift the top water face to the real surface, like the seed path
					int voxelTopY = (voxelBottom + topWater + 1) * s;
					int off;
					if (waterTop == seaLevel) {
						off = Voxel.WATER_AT_SEA; // exactly the sea's surface at every level
					} else {
						off = Math.round((waterTop - SeedNodeGenerator.WATER_DROP - voxelTopY) / (float) s * 16f);
						off = Math.max(-7, Math.min(7, off)) & 15;
					}
					// (the top water row is always written below: water is no air a pending tree could keep)
					sc.outV[topWater] = (sc.outV[topWater] & ~(0xF << Voxel.BLOCK_SHIFT)) | (off << Voxel.BLOCK_SHIFT);
				}
				if (co != null && classesKnown) {
					int len = h;
					while (len > 0 && sc.outV[len - 1] == Voxel.SKY_AIR && !sc.outCave[len - 1]) {
						len--;
					}
					boolean anyCave = false;
					for (int py = 0; py < len && !anyCave; py++) {
						anyCave = sc.outCave[py];
					}
					co.cols.set(coIndex, new Col(Arrays.copyOf(sc.outV, len), anyCave ? Arrays.copyOf(sc.outCave, len) : null));
					if (coNew) {
						store.coarse(level, coKey, co);
					}
				}
				}
				boolean pending = false;
				for (int cz = cz0; cz <= cz1 && !pending; cz++) {
					for (int cx = cx0; cx <= cx1 && !pending; cx++) {
						pending = treesPending(store, cx, cz, pendingMemo);
					}
				}
				// into the volume
				int[] wv = hit != null ? hit.v() : sc.outV;
				boolean[] wc = hit != null ? hit.cave() : sc.outCave;
				int wn = hit != null ? wv.length : h;
				int base = j * P + i;
				for (int py = 0; py < h; py++) {
					int v = py < wn ? wv[py] : Voxel.SKY_AIR;
					if (pending && (v & Voxel.MATERIAL_MASK) == 0) {
						int om = vol.data[base + py * NodeVolume.PLANE] & Voxel.MATERIAL_MASK;
						if (om != 0 && treeMemo.computeIfAbsent(om, (int m) -> treeBlock(mats, m))) {
							continue; // a tree that has not grown here yet: the node's stays
						}
					}
					vol.data[base + py * NodeVolume.PLANE] = v;
					if (wc != null && py < wn && wc[py]) {
						vol.setCave(base + py * NodeVolume.PLANE);
					}
				}
				replaced++;
			}
		}
		return replaced;
	}

	private static void addSolid(Scratch sc, int bottom, int top, int value, int s, int voxelBottom, int h) {
		int r0 = Math.max(0, Math.floorDiv(bottom, s) - voxelBottom), r1 = Math.min(h - 1, Math.floorDiv(top, s) - voxelBottom);
		boolean glows = s > 1 && (MaterialRegistry.get().flagsOf(value & Voxel.MATERIAL_MASK) & MaterialRegistry.FLAG_EMISSIVE) != 0;
		for (int py = r0; py <= r1; py++) {
			int vy = py + voxelBottom;
			int lo = Math.max(bottom, vy * s), hi = Math.min(top, vy * s + s - 1);
			sc.solid[py] += hi - lo + 1;
			if (hi > sc.topSolid[py]) {
				sc.topSolid[py] = hi;
				sc.solidValue[py] = value;
			}
			if (glows) {
				sc.emissiveN[py] += hi - lo + 1;
			} else if (hi > sc.topPlain[py]) {
				sc.topPlain[py] = hi;
				sc.plainValue[py] = value;
			}
		}
	}

	/** blocks of [bottom, top] per voxel row */
	private static void addCount(int[] count, int bottom, int top, int s, int voxelBottom, int h) {
		int r0 = Math.max(0, Math.floorDiv(bottom, s) - voxelBottom), r1 = Math.min(h - 1, Math.floorDiv(top, s) - voxelBottom);
		for (int py = r0; py <= r1; py++) {
			int vy = py + voxelBottom;
			count[py] += Math.min(top, vy * s + s - 1) - Math.max(bottom, vy * s) + 1;
		}
	}

	private static void addWater(Scratch sc, int bottom, int top, int value, int s, int voxelBottom, int h) {
		int r0 = Math.max(0, Math.floorDiv(bottom, s) - voxelBottom), r1 = Math.min(h - 1, Math.floorDiv(top, s) - voxelBottom);
		for (int py = r0; py <= r1; py++) {
			int vy = py + voxelBottom;
			int lo = Math.max(bottom, vy * s), hi = Math.min(top, vy * s + s - 1);
			sc.water[py] += hi - lo + 1;
			sc.waterValue[py] = value;
		}
	}

	private static void addAir(Scratch sc, int bottom, int top, int value, int s, int voxelBottom, int h) {
		if (top < bottom) {
			return;
		}
		int r0 = Math.max(0, Math.floorDiv(bottom, s) - voxelBottom), r1 = Math.min(h - 1, Math.floorDiv(top, s) - voxelBottom);
		int light = value & Voxel.LIGHT_MASK;
		int sky = Voxel.sky(value), block = Voxel.block(value);
		for (int py = r0; py <= r1; py++) {
			if (!sc.airSeen[py] || Integer.compareUnsigned(light, sc.sky[py]) > 0) {
				sc.sky[py] = light;
			}
			sc.airSeen[py] = true;
			int vy = py + voxelBottom;
			int n = Math.min(top, vy * s + s - 1) - Math.max(bottom, vy * s) + 1;
			sc.airN[py] += n;
			sc.skySum[py] += sky * n;
			sc.blockSum[py] += block * n;
		}
	}
}
