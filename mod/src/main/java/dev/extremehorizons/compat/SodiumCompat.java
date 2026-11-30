package dev.extremehorizons.compat;

import net.fabricmc.loader.api.FabricLoader;

/** Sodium is optional: everything that touches its classes sits behind {@link #LOADED}. */
public final class SodiumCompat {
	public static final boolean LOADED = FabricLoader.getInstance().isModLoaded("sodium");

	private SodiumCompat() {
	}

	/**
	 * Marks every chunk column Sodium drew (has geometry in this frame's render lists) in {@code mask}
	 * (size x size, origin = chunk coords of cell 0). Returns false if Sodium is not rendering.
	 */
	public static boolean drawnColumns(byte[] mask, int size, int originX, int originZ, double camY) {
		return drawnColumns(mask, size, originX, originZ, camY, (byte) 0);
	}

	/**
	 * @param building the mask value for a water column whose real water surface is drawn while the sections under it
	 *                 are not built yet (0: the LOD stays whole there)
	 */
	/** stats: column-frames where only the LOD water stepped aside while the real water was still being built, frames with any */
	public static volatile long buildingWaterTotal, buildingWaterFrames;

	public static boolean drawnColumns(byte[] mask, int size, int originX, int originZ, double camY, byte building) {
		return LOADED && Impl.drawnColumns(mask, size, originX, originZ, camY, building);
	}

	/**
	 * shadow pass: per column of a size x size window (chunk originX, originZ), 255 where the real chunk around
	 * (ccx, ccz) within {@code radius} chunks has its surface sections built - its real blocks are in the shadow map -
	 * and 0 elsewhere. False without Sodium
	 */
	public static boolean builtColumns(byte[] out, int size, int originX, int originZ, int ccx, int ccz, int radius) {
		return LOADED && Impl.builtColumns(out, size, originX, originZ, ccx, ccz, radius);
	}

	private static final class Impl {
		static boolean builtColumns(byte[] out, int size, int originX, int originZ, int ccx, int ccz, int radius) {
			var wr = net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer.instanceNullable();
			var level = net.minecraft.client.Minecraft.getInstance().level;
			if (wr == null || level == null) {
				return false;
			}
			var mgr = ((dev.extremehorizons.mixin.sodium.SodiumWorldRendererAccessor) wr).eh$manager();
			if (mgr == null) {
				return false;
			}
			var sections = Sections.of(mgr);
			java.util.Arrays.fill(out, (byte) 0);
			for (int cz = ccz - radius; cz <= ccz + radius; cz++) {
				int z = cz - originZ;
				if (z < 0 || z >= size) {
					continue;
				}
				for (int cx = ccx - radius; cx <= ccx + radius; cx++) {
					int x = cx - originX;
					if (x < 0 || x >= size) {
						continue;
					}
					long key = net.minecraft.world.level.ChunkPos.pack(cx, cz);
					if (SURFACE_BUILT.contains(key)) {
						out[z * size + x] = (byte) 255;
					} else if (surfaceBuilt(level, sections, cx, cz)) {
						SURFACE_BUILT.add(key);
						out[z * size + x] = (byte) 255;
					}
				}
			}
			return true;
		}

		static boolean drawnColumns(byte[] mask, int size, int originX, int originZ, double camY, byte building) {
			var wr = net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer.instanceNullable();
			if (wr == null) {
				return false;
			}
			var mgr = ((dev.extremehorizons.mixin.sodium.SodiumWorldRendererAccessor) wr).eh$manager();
			if (mgr == null) {
				return false;
			}
			var lists = ((dev.extremehorizons.mixin.sodium.RenderSectionManagerAccessor) mgr).eh$renderLists();
			var it = lists.iterator(false);
			var lvl = net.minecraft.client.Minecraft.getInstance().level;
			int minSY = lvl != null ? lvl.getMinSectionY() : 0;
			int sectionsY = lvl != null ? lvl.getMaxSectionY() - minSY + 1 : 64;
			int words = (sectionsY + 63) >> 6;
			if (drawnBits.length < size * size * words) {
				drawnBits = new long[size * size * words];
			} else if (words != drawnWords || size != drawnSize) {
				java.util.Arrays.fill(drawnBits, 0, size * size * words, 0L);
			} else if (drawnRowHi >= drawnRowLo) {
				// only the rows last frame set bits in (the render distance's band of a 128-column mask)
				java.util.Arrays.fill(drawnBits, drawnRowLo * size * words, (drawnRowHi + 1) * size * words, 0L);
			}
			drawnRowLo = Integer.MAX_VALUE;
			drawnRowHi = -1;
			drawnWords = words;
			drawnMinSY = minSY;
			drawnSize = size;
			drawnOriginX = originX;
			drawnOriginZ = originZ;
			while (it.hasNext()) {
				var list = it.next();
				var region = list.getRegion();
				long[] map = ((dev.extremehorizons.mixin.sodium.ChunkRenderListAccessor) list).eh$geometryMap();
				int rx = region.getChunkX() - originX, rz = region.getChunkZ() - originZ;
				for (int w = 0; w < map.length; w++) {
					long bits = map[w];
					while (bits != 0) {
						int idx = (w << 6) | Long.numberOfTrailingZeros(bits);
						bits &= bits - 1;
						int x = rx + ((idx >> 5) & 7), z = rz + ((idx >> 2) & 7);
						if (x >= 0 && z >= 0 && x < size && z < size) {
							mask[z * size + x] = 1;
							int rel = region.getChunkY() + (idx & 3) - minSY;
							if (rel >= 0 && rel < sectionsY) {
								drawnBits[(z * size + x) * words + (rel >> 6)] |= 1L << rel;
								drawnRowLo = Math.min(drawnRowLo, z);
								drawnRowHi = Math.max(drawnRowHi, z);
							}
						}
					}
				}
			}
			// a column is drawn as soon as one of its sections is; the LOD may only step aside once the sections that
			// make up its surface are built, else a mountain top (still being meshed) vanishes into sky for a moment
			var sections = Sections.of(mgr);
			var level = net.minecraft.client.Minecraft.getInstance().level;
			if (level == null) {
				return true;
			}
			int nBuilding = 0;
			for (int z = 0; z < size; z++) {
				for (int x = 0; x < size; x++) {
					if (mask[z * size + x] == 0) {
						continue;
					}
					int cx = originX + x, cz = originZ + z;
					long key = net.minecraft.world.level.ChunkPos.pack(cx, cz);
					// water: Sodium culls sections by 3D distance, so towards the render distance it draws a sea's surface
					// section but no longer the floor sections below it (farther from a camera above the water). Real
					// water over nothing showed the sky - light holes in the sea while flying. A column with water is
					// covered only while every section down to its floor is drawn this frame.
					long range = surfaceRange(level, cx, cz);
					int waterFloor = WATER_FLOOR.getOrDefault(key, Integer.MAX_VALUE);
					// only for a camera above the water's floor: underground (below a river or a lake) the sections up at
					// the water are never drawn, and the rule kept the LODs over the real caves under every such column
					// while the real water's surface is drawn and what is under it is not built yet, the LOD stays - its
					// floor (else the sky shows through the real water) but not its water: the two water surfaces stacked
					// for the few frames it takes, a whiter chunk-shaped tint flashing on lakes while flying
					// (the water's own top, not the column's highest block: land floating over the water - an island, a
					// tree's crown - has its sections culled whenever it is out of the picture, and held against "every
					// section up to the top is drawn" the column kept its LOD: LOD water over the real water, a paler
					// chunk-edged square under every floating island, going chunk by chunk as the island came into view, R105)
					int waterTop = range == Long.MIN_VALUE || debugWaterToColumnTop ? (int) range : WATER_TOP.getOrDefault(key, (int) range);
					boolean surfaceWater = building != 0 && range != Long.MIN_VALUE && waterFloor != Integer.MAX_VALUE
						&& drawn(x, z, (waterTop - 1) >> 4);
					if (range != Long.MIN_VALUE && waterFloor != Integer.MAX_VALUE && camY >= waterFloor - 1) {
						int hi = waterTop;
						boolean all = true;
						for (int sy = Math.max(level.getMinSectionY(), (waterFloor - 1) >> 4); sy <= (hi - 1) >> 4 && all; sy++) {
							if (!drawn(x, z, sy)) {
								// a section of only water between the floor and the surface has no faces: Sodium never
								// lists it, and the LOD water stayed over every real sea or lake deeper than a section
								// (a lighter, chunk-edged patch of water). Built with nothing to draw = drawn, its
								// height covered too (an LOD floor piece there would show through the real water)
								all = builtEmpty(sections, cx, sy, cz);
								if (all) {
									markDrawn(x, z, sy);
								}
							}
						}
						if (!all) {
							mask[z * size + x] = surfaceWater ? building : 0;
							nBuilding += surfaceWater ? 1 : 0;
							continue;
						}
					}
					if (SURFACE_BUILT.contains(key)) {
						continue;
					}
					// a section Sodium never reaches (enclosed underground) must not keep the LOD up for good: drawn
					// for 1.5 s counts as built whatever is left (the LOD over the real world showed floating trees)
					long now = System.currentTimeMillis();
					long first = FIRST_DRAWN.get(key);
					if (first == 0) {
						FIRST_DRAWN.put(key, now);
						first = now;
					}
					if (now - first > dev.extremehorizons.core.EhConfig.get().coverageFallbackMs || surfaceBuilt(level, sections, cx, cz)) {
						SURFACE_BUILT.add(key);
						FIRST_DRAWN.remove(key);
					} else {
						mask[z * size + x] = surfaceWater ? building : 0;
						nBuilding += surfaceWater ? 1 : 0;
					}
				}
			}
			if (nBuilding > 0) {
				buildingWaterTotal += nBuilding;
				buildingWaterFrames++;
			}
			return true;
		}

		static boolean coverBits(int[] out, byte[] mask, int size, int words) {
			if (drawnSize != size || drawnBits.length == 0) {
				return false;
			}
			var level = net.minecraft.client.Minecraft.getInstance().level;
			if (level == null) {
				return false;
			}
			int sections = Math.min(words * 32, drawnWords * 64);
			var wr = net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer.instanceNullable();
			var mgr = wr == null ? null : ((dev.extremehorizons.mixin.sodium.SodiumWorldRendererAccessor) wr).eh$manager();
			var built = mgr == null || debugNoEmptyCover ? null : Sections.of(mgr);
			int frame = coverFrame++;
			for (int c = 0; c < size * size; c++) {
				int o = c * words;
				if (mask[c] == 0) {
					// left as it was: the bits of a column are read only where its mask is set (shaders, rangeBits)
					continue;
				}
				int cx = drawnOriginX + (c % size), cz = drawnOriginZ + (c / size);
				long key = net.minecraft.world.level.ChunkPos.pack(cx, cz);
				long range = SURFACE_RANGE.getOrDefault(key, Long.MIN_VALUE);
				// first section wholly above the column's highest block (relative to drawnMinSY)
				int firstAir = range == Long.MIN_VALUE ? Integer.MAX_VALUE : Math.floorDiv((int) range + 15, 16) - drawnMinSY;
				// sections the real world has nothing to draw in (built, no faces): the LOD has no business there either.
				// The highest block is the one the chunk arrived with: a chorus plant or a tree broken since leaves its
				// sections empty under that height, never drawn, and the LOD - which reads the chunk again only seconds
				// later - showed the plant it still had, standing in the air (R96). Looked up (a hash lookup per section) when the
				// column is first covered, for two seconds after a block changed in it, and once every 256 frames (every
				// 8th frame for all of them cost 0.09 ms a frame)
				int[] empty = built == null ? null : EMPTY_SECTIONS.get(key);
				int again = built == null || EMPTY_AGAIN.isEmpty() ? 0 : EMPTY_AGAIN.get(key);
				if (again > 0) {
					if (again == 1) {
						EMPTY_AGAIN.remove(key);
					} else {
						EMPTY_AGAIN.put(key, again - 1);
					}
				}
				if (built != null && (empty == null || empty.length != words || again > 0 || ((cx * 3 + cz * 5 + frame) & 255) == 0)) {
					if (empty == null || empty.length != words) {
						empty = new int[words];
						EMPTY_SECTIONS.put(key, empty);
					} else {
						java.util.Arrays.fill(empty, 0);
					}
					int top = Math.min(sections, firstAir);
					for (int rel = 0; rel < top; rel++) {
						if (builtEmpty(built, cx, rel + drawnMinSY, cz)) {
							empty[rel >> 5] |= 1 << rel;
						}
					}
				}
				for (int w = 0; w < words; w++) {
					int bits = empty == null ? 0 : empty[w];
					if (w * 32 < sections) {
						long l = drawnBits[c * drawnWords + (w >> 1)];
						bits |= (int) ((w & 1) == 0 ? l : l >>> 32);
					}
					int lo = w * 32;
					if (firstAir <= lo) {
						bits = -1;
					} else if (firstAir < lo + 32) {
						bits |= -1 << (firstAir - lo);
					}
					out[o + w] = bits;
				}
			}
			return true;
		}

		static String debugColumn(int cx, int cz) {
			var wr = net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer.instanceNullable();
			if (wr == null) {
				return "no renderer";
			}
			var mgr = ((dev.extremehorizons.mixin.sodium.SodiumWorldRendererAccessor) wr).eh$manager();
			var sections = Sections.of(mgr);
			var level = net.minecraft.client.Minecraft.getInstance().level;
			StringBuilder sb = new StringBuilder();
			for (int sy = level.getMaxSectionY(); sy >= level.getMinSectionY(); sy--) {
				var s = sections.get(net.minecraft.core.SectionPos.asLong(cx, sy, cz));
				int mx = cx - drawnOriginX, mz = cz - drawnOriginZ;
				boolean d = mx >= 0 && mz >= 0 && mx < drawnSize && mz < drawnSize && drawn(mx, mz, sy);
				sb.append(sy).append(':').append(d ? "d" : (builtEmpty(sections, cx, sy, cz) ? "e" : (s != null && s.isBuilt() ? "b" : (s != null ? "u" : "-")))).append(' ');
			}
			long k = net.minecraft.world.level.ChunkPos.pack(cx, cz);
			return sb + "| surfaceBuilt " + SURFACE_BUILT.contains(k) + " range " + (SURFACE_RANGE.containsKey(k) ? (SURFACE_RANGE.get(k) >> 32) + ".." + (int) SURFACE_RANGE.get(k) : "?")
				+ " waterFloor " + WATER_FLOOR.getOrDefault(k, Integer.MAX_VALUE);
		}

		/** every section from just below the column's lowest surface point to its highest block has its first build */
		private static boolean surfaceBuilt(net.minecraft.client.multiplayer.ClientLevel level,
			Sections sections, int cx, int cz) {
			long range = surfaceRange(level, cx, cz);
			if (range == Long.MIN_VALUE) {
				return false;
			}
			int lo = (int) (range >> 32), hi = (int) range;
			int sy0 = Math.max(level.getMinSectionY(), (lo - 1) >> 4), sy1 = Math.min(level.getMaxSectionY(), (hi - 1) >> 4);
			for (int sy = sy0; sy <= sy1; sy++) {
				var s = sections.get(net.minecraft.core.SectionPos.asLong(cx, sy, cz));
				if (s == null || !s.isBuilt()) {
					return false;
				}
			}
			return true;
		}

		/** lowest visible point (floors under water included) and top of a loaded column, cached until unload */
		private static long surfaceRange(net.minecraft.client.multiplayer.ClientLevel level, int cx, int cz) {
			long key = net.minecraft.world.level.ChunkPos.pack(cx, cz);
			long range = SURFACE_RANGE.getOrDefault(key, Long.MIN_VALUE);
			if (range != Long.MIN_VALUE) {
				return range;
			}
			var chunk = level.getChunkSource().getChunk(cx, cz, false);
			if (chunk == null) {
				return Long.MIN_VALUE;
			}
			int lo, hi;
			int waterFloor = Integer.MAX_VALUE, waterTop = Integer.MIN_VALUE;
			{
				// the lowest point you can see: under water that is the floor (seen through the surface), not the
				// water's top - a sea whose floor section was still unbuilt showed the sky through the water
				lo = Integer.MAX_VALUE;
				hi = Integer.MIN_VALUE;
				var p = new net.minecraft.core.BlockPos.MutableBlockPos();
				int minY = level.getMinY();
				var secs = chunk.getSections();
				int minSY = level.getMinSectionY();
				// per section: 1 = every block holds a fluid, 2 = maybe not, 0 = not looked at yet
				byte[] allFluid = new byte[secs.length];
				for (int z = 0; z < 16; z++) {
					for (int x = 0; x < 16; x++) {
						int h = chunk.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, x, z);
						int floor = h;
						int wx = (cx << 4) + x, wz = (cz << 4) + z;
						// down the water to its floor, a block at a time - a whole section at once where the section is
						// fluid throughout (deep seas: a hundred blocks a column, 256 columns, for every chunk arriving)
						while (floor - 1 > minY) {
							int y = floor - 1, si = (y >> 4) - minSY;
							if (si < 0 || si >= secs.length || secs[si].hasOnlyAir()) {
								break;
							}
							if ((y & 15) == 15) {
								if (allFluid[si] == 0) {
									allFluid[si] = (byte) (secs[si].getStates().maybeHas(st -> st.getFluidState().isEmpty()) ? 2 : 1);
								}
								if (allFluid[si] == 1) {
									floor = Math.max(y - 15, minY + 1);
									continue;
								}
							}
							if (secs[si].getFluidState(x, y & 15, z).isEmpty()) {
								break;
							}
							floor--;
						}
						// the top block itself counts: water one block deep (sand right under it) is water too - a
						// chunk of only shallow water was taken for land and lost its WATER_ONLY cover (LOD water
						// stacked on the real water)
						if (floor < h || !chunk.getFluidState(p.set(wx, h, wz)).isEmpty()) {
							waterTop = Math.max(waterTop, h);
							waterFloor = Math.min(waterFloor, floor);
						}
						lo = Math.min(lo, floor);
						hi = Math.max(hi, h);
					}
				}
				range = ((long) lo << 32) | (hi & 0xFFFFFFFFL);
				SURFACE_RANGE.put(key, range);
				if (waterFloor != Integer.MAX_VALUE) {
					WATER_TOP.put(key, waterTop);
					WATER_FLOOR.put(key, waterFloor);
				}
			}
			return range;
		}
	}

	/** columns whose surface sections Sodium has built (their LOD may be hidden); cleared when the chunk unloads */
	private static final it.unimi.dsi.fastutil.longs.LongOpenHashSet SURFACE_BUILT = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();

	private static final it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap FIRST_DRAWN = new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap();
	/** per loaded chunk: lowest visible point (floors under water included) and top, computed once */
	private static final it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap SURFACE_RANGE = new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap();
	/** per loaded chunk: its sections that are built and have nothing to draw (coverBits; a bit per section from drawnMinSY) */
	private static final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<int[]> EMPTY_SECTIONS = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
	/** chunks a block changed in: frames their empty sections are still looked up again for */
	private static final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap EMPTY_AGAIN = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
	private static int coverFrame;

	/** render thread: a block changed in chunk (cx, cz) - its sections are meshed again in the next frames */
	public static void blockChanged(int cx, int cz) {
		if (LOADED) {
			EMPTY_AGAIN.put(net.minecraft.world.level.ChunkPos.pack(cx, cz), 120);
		}
	}
	/** harness A/B (R96): empty real sections do not hide the LOD, as before */
	public static volatile boolean debugNoEmptyCover;
	/** per loaded chunk with water: the highest water surface in it (the height over its top water block) */
	private static final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap WATER_TOP = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
	/** harness A/B (R105): a water column needs every section up to its highest block drawn, as before */
	public static volatile boolean debugWaterToColumnTop;
	/** per loaded chunk with water: the lowest floor under it */
	private static final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap WATER_FLOOR = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();

	/** a loaded chunk with water over its floor somewhere (known once its coverage was checked) */
	public static boolean hasWater(int cx, int cz) {
		return LOADED && WATER_FLOOR.containsKey(net.minecraft.world.level.ChunkPos.pack(cx, cz));
	}

	/** the floor under the column's surface water (Integer.MAX_VALUE: no water there) */
	public static int waterFloor(int cx, int cz) {
		return LOADED ? WATER_FLOOR.getOrDefault(net.minecraft.world.level.ChunkPos.pack(cx, cz), Integer.MAX_VALUE) : Integer.MAX_VALUE;
	}

	/** harness: per section of column (cx, cz) from top to bottom: d = in this frame's render lists, b = built, - = neither */
	public static String debugColumn(int cx, int cz) {
		if (!LOADED) {
			return "no sodium";
		}
		return Impl.debugColumn(cx, cz);
	}

	/**
	 * Per coverage column (mask != 0), which real 16-block sections stand in for the LOD there: drawn by Sodium this
	 * frame, or air above the column's highest block. Bit (sy - minSY) in {@code words} ints per column, into
	 * {@code out}; false when there is nothing (no Sodium / no frame yet). A column whose cave sections are not built yet
	 * (flying fast) or are culled keeps its LOD at those heights - with one flag per column, any drawn section hid the
	 * column's LOD at every height: holes in caves, the world seen from below.
	 */
	public static boolean coverBits(int[] out, byte[] mask, int size, int words) {
		return LOADED && Impl.coverBits(out, mask, size, words);
	}

	/** the lowest section y of the cover bits (coverBits bit 0) */
	public static int coverMinSY() {
		return drawnMinSY;
	}

	/** sections in Sodium's render lists this frame */
	/**
	 * sections Sodium drew this frame: per coverage-mask column, one bit per section y. A hash set of every drawn section
	 * (tens of thousands of inserts per frame, more in tall worlds) cost up to a few ms of the render thread.
	 */
	private static long[] drawnBits = new long[0];
	private static int drawnWords = 1, drawnMinSY, drawnSize, drawnOriginX, drawnOriginZ;
	/** mask rows with any drawn bit set (cleared next frame instead of the whole table) */
	private static int drawnRowLo = Integer.MAX_VALUE, drawnRowHi = -1;

	/** mask column (x, z) had section sy drawn this frame */
	private static boolean drawn(int x, int z, int sy) {
		int rel = sy - drawnMinSY;
		if (rel < 0 || (rel >> 6) >= drawnWords) {
			return false;
		}
		return (drawnBits[(z * drawnSize + x) * drawnWords + (rel >> 6)] & (1L << rel)) != 0;
	}

	private static void markDrawn(int x, int z, int sy) {
		int rel = sy - drawnMinSY;
		if (rel >= 0 && (rel >> 6) < drawnWords) {
			drawnBits[(z * drawnSize + x) * drawnWords + (rel >> 6)] |= 1L << rel;
			drawnRowLo = Math.min(drawnRowLo, z);
			drawnRowHi = Math.max(drawnRowHi, z);
		}
	}

	/** Sodium built the section and it has no faces (all water, or all air): nothing of it is ever drawn */
	private static boolean builtEmpty(Sections sections,
		int cx, int sy, int cz) {
		var s = sections.get(net.minecraft.core.SectionPos.asLong(cx, sy, cz));
		return s != null && s.isBuilt() && (Sections.flags(s) & net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionFlags.MASK_HAS_BLOCK_GEOMETRY) == 0;
	}

	public static void chunkUnloaded(int cx, int cz) {
		SURFACE_BUILT.remove(net.minecraft.world.level.ChunkPos.pack(cx, cz));
		FIRST_DRAWN.remove(net.minecraft.world.level.ChunkPos.pack(cx, cz));
		SURFACE_RANGE.remove(net.minecraft.world.level.ChunkPos.pack(cx, cz));
		WATER_FLOOR.remove(net.minecraft.world.level.ChunkPos.pack(cx, cz));
		WATER_TOP.remove(net.minecraft.world.level.ChunkPos.pack(cx, cz));
		EMPTY_SECTIONS.remove(net.minecraft.world.level.ChunkPos.pack(cx, cz));
		EMPTY_AGAIN.remove(net.minecraft.world.level.ChunkPos.pack(cx, cz));
	}

	/**
	 * Sodium's render sections by packed SectionPos, whichever Sodium is installed: 0.8 keeps them in a map
	 * (v08.RenderSectionManagerSectionsAccessor) and a section knows its own flags; 0.9 keeps them in a SectionStorage
	 * and the flags in the section's region. 0.9's members are looked up once by name (this jar is compiled against
	 * 0.8); if a later Sodium renames them, lookups answer "no section" and the coverage falls back to its timeout.
	 */
	@FunctionalInterface
	interface Sections {
		net.caffeinemc.mods.sodium.client.render.chunk.RenderSection get(long sectionPos);

		static Sections of(Object manager) {
			if (dev.extremehorizons.core.ModVersions.SODIUM_09) {
				return V09.of(manager);
			}
			var map = ((dev.extremehorizons.mixin.sodium.v08.RenderSectionManagerSectionsAccessor) manager).eh$sections();
			return map::get;
		}

		static int flags(net.caffeinemc.mods.sodium.client.render.chunk.RenderSection s) {
			return dev.extremehorizons.core.ModVersions.SODIUM_09 ? V09.flags(s) : s.getFlags();
		}
	}

	private static final class V09 {
		private static final java.lang.invoke.MethodHandle STORAGE, GET_CURRENT, SECTION_FLAGS;
		private static final Sections NONE = pos -> null;

		static {
			java.lang.invoke.MethodHandle storage = null, get = null, flags = null;
			try {
				var lookup = java.lang.invoke.MethodHandles.lookup();
				Class<?> mgr = net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager.class;
				Class<?> section = net.caffeinemc.mods.sodium.client.render.chunk.RenderSection.class;
				Class<?> storageType = Class.forName("net.caffeinemc.mods.sodium.client.render.chunk.storage.SectionStorage");
				Class<?> region = net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion.class;
				var priv = java.lang.invoke.MethodHandles.privateLookupIn(mgr, lookup);
				storage = priv.findGetter(mgr, "renderSections", storageType)
					.asType(java.lang.invoke.MethodType.methodType(Object.class, Object.class));
				get = lookup.findVirtual(storageType, "getCurrent", java.lang.invoke.MethodType.methodType(section, long.class))
					.asType(java.lang.invoke.MethodType.methodType(section, Object.class, long.class));
				flags = lookup.findVirtual(region, "getSectionFlags", java.lang.invoke.MethodType.methodType(int.class, int.class));
			} catch (ReflectiveOperationException | RuntimeException e) {
				dev.extremehorizons.ExtremeHorizons.LOG.warn("Sodium {}: render section lookup unavailable ({}); real-chunk coverage falls back to its timeout",
					dev.extremehorizons.core.ModVersions.sodium(), e.toString());
				storage = get = flags = null;
			}
			STORAGE = storage;
			GET_CURRENT = get;
			SECTION_FLAGS = flags;
		}

		static Sections of(Object manager) {
			if (STORAGE == null) {
				return NONE;
			}
			final Object storage;
			try {
				storage = (Object) STORAGE.invokeExact(manager);
			} catch (Throwable t) {
				return NONE;
			}
			return pos -> {
				try {
					return (net.caffeinemc.mods.sodium.client.render.chunk.RenderSection) GET_CURRENT.invokeExact(storage, pos);
				} catch (Throwable t) {
					return null;
				}
			};
		}

		static int flags(net.caffeinemc.mods.sodium.client.render.chunk.RenderSection s) {
			if (SECTION_FLAGS == null) {
				return -1; // unknown: treated as "has geometry", the safe side
			}
			try {
				return (int) SECTION_FLAGS.invokeExact(s.getRegion(), s.getSectionIndex());
			} catch (Throwable t) {
				return -1;
			}
		}
	}
}
