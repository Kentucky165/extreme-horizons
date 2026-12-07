package dev.extremehorizons.gen.structure;

import dev.extremehorizons.ExtremeHorizons;
import dev.extremehorizons.core.EhConfig;
import dev.extremehorizons.data.Levels;
import dev.extremehorizons.data.MaterialRegistry;
import dev.extremehorizons.data.NodeVolume;
import dev.extremehorizons.data.Voxel;
import dev.extremehorizons.gen.SeedContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.TerrainAdjustment;
import net.minecraft.world.level.levelgen.structure.pieces.PiecesContainer;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool;

/**
 * The world's structures in the LODs (R86): villages, outposts, temples, mansions, end cities and whatever datapacks
 * and mods add, at every LOD level they are big enough to see at, as part of the node that shows their ground.
 *
 * A node being built asks for the structures that may reach into it: every structure set's placement grid gives the
 * candidate start chunks (the server's own rule, a few integer operations each), and each candidate's
 * {@link StructureModel} is made the first time a node needs it, by that node's worker - the structure's start laid
 * out by the game's own code with heights and biomes from the seed sampler ({@link FastStructureGen}), its pieces
 * placed once into a sparse world over the predicted ground ({@link StampWorld}), the blocks reduced to voxels for the
 * level asked for and every coarser one. A node's structures are therefore there when its terrain is: nothing is
 * scanned for, queued or stamped afterwards, and there is no radius - a zoomed-in node 10 km out makes its village
 * like any other node.
 *
 * (Before: sites were scanned 3 km around the player on one thread, then stamped one or two at a time - only one
 * while moving, none while the server was busy - by building proto chunks of ground around every piece; each stamp
 * took 0.8-5 s, a fresh view had 36% of its 387 sites after two minutes, and nothing past 3 km ever.)
 */
public final class StructureLayer {
	private static final int REACH_CHUNKS = 9;
	/**
	 * level 0: predicted ground up to this many blocks over a piece's ground level is cut down to it inside the piece's
	 * box (higher: the piece lies in the hill, in the world too); -1: the boxes are left alone (harness A/B)
	 */
	public static volatile int padCut = 6;
	/**
	 * level 0, around those boxes: how far the predicted ground may lie off the piece's ground level r blocks from its box,
	 * out to PAD_REACH - r * r / 12 blocks (negative: the divisor; positive: blocks per block of distance; 0: nothing
	 * around the boxes). The beard fades with distance: the world's ground eases up or down to a house, it does not end
	 * in a wall at the box's edge. Measured on a desert and a snowy village (beardcheck: the world's ground is off the
	 * piece's level by 0.1-0.2 blocks next to the box, 0.4-1.2 six blocks out): the LOD's ground around the boxes is
	 * 0.36 / 0.65 blocks off the world's without it, 0.25 / 0.54 with r * r / 12 (a straight slope of 1: 0.36 / 0.64,
	 * of 0.5: 0.32 / 0.59, r * r / 8: 0.28 / 0.55)
	 */
	public static volatile float padSlope = -12f;
	static final int PAD_REACH = 6;
	/** models of a set built before its levels are trusted */
	private static final int LEARN = 12;

	/** one structure set of the dimension that the LODs draw */
	public static final class SetInfo {
		final int index;
		public final String name;
		final RandomSpreadStructurePlacement placement;
		final List<StructureSet.StructureSelectionEntry> structures;
		/** per level: the models made that hold it, and how many of them have a voxel there */
		final java.util.concurrent.atomic.AtomicIntegerArray seen = new java.util.concurrent.atomic.AtomicIntegerArray(StructureModel.MAX_LEVEL + 1),
			shown = new java.util.concurrent.atomic.AtomicIntegerArray(StructureModel.MAX_LEVEL + 1);
		final LongAdder candidates = new LongAdder(), built = new LongAdder(), assembleNanos = new LongAdder(), placeNanos = new LongAdder(),
			reduceNanos = new LongAdder(), blocks = new LongAdder(), groundColumns = new LongAdder(), groundNanos = new LongAdder();
		final AtomicInteger[] byTop = new AtomicInteger[StructureModel.MAX_LEVEL + 2];

		SetInfo(int index, String name, RandomSpreadStructurePlacement placement, List<StructureSet.StructureSelectionEntry> structures) {
			this.index = index;
			this.name = name;
			this.placement = placement;
			this.structures = structures;
			for (int i = 0; i < byTop.length; i++) {
				byTop[i] = new AtomicInteger();
			}
		}

		/**
		 * is the set worth looking at for a node of this level: at level 0 always (every block counts there); else
		 * until enough of its structures have been made for that level, yes; then only if some of them had a voxel
		 * there (a shipwreck never fills a quarter of a 16-block voxel, an ocean ruin lies under the sea: nodes 10 km
		 * out do not make every one under them to find that out again)
		 */
		boolean wantedAt(int level) {
			int n = seen.get(level);
			return level == 0 || n < LEARN || shown.get(level) * 20 >= n;
		}
	}

	private static final class Entry {
		volatile StructureModel model;
		volatile long lastUsed;
	}

	private final ServerLevel level;
	private final SeedContext seed;
	private final FastStructureGen gen;
	private final ChunkGeneratorStructureState state;
	private final long levelSeed;
	private final BlockState body, fluid;
	private final SetInfo[] sets;
	private final Map<Structure, Integer> indexInStep = new java.util.IdentityHashMap<>();
	private final dev.extremehorizons.core.ChunkKeyMap<Entry> entries = new dev.extremehorizons.core.ChunkKeyMap<>();
	private final AtomicLong bytes = new AtomicLong();
	private final long bytesMax = Math.max(96L << 20, Runtime.getRuntime().maxMemory() / 24);
	private final Set<String> reported = ConcurrentHashMap.newKeySet();
	private final LongAdder nodes = new LongAdder(), nodesWith = new LongAdder(), applyNanos = new LongAdder(), voxelsWritten = new LongAdder(),
		rebuilt = new LongAdder(), evicted = new LongAdder();
	private volatile boolean closed;

	public StructureLayer(ServerLevel level, SeedContext seed) {
		this.level = level;
		this.seed = seed;
		MaterialRegistry mats = MaterialRegistry.get();
		this.body = mats.stateOf(seed.bodyMaterial);
		this.fluid = seed.fluidMaterial == 0 ? net.minecraft.world.level.block.Blocks.AIR.defaultBlockState() : mats.stateOf(seed.fluidMaterial);
		this.gen = new FastStructureGen(level.getChunkSource().getGenerator(), seed, body, fluid);
		this.state = level.getChunkSource().getGeneratorState();
		this.levelSeed = state.getLevelSeed();
		List<SetInfo> found = new ArrayList<>();
		for (Holder<StructureSet> set : state.possibleStructureSets()) {
			if (!(set.value().placement() instanceof RandomSpreadStructurePlacement rs)) {
				continue; // concentric rings: strongholds, underground
			}
			boolean surface = false;
			for (StructureSet.StructureSelectionEntry e : set.value().structures()) {
				surface |= e.structure().value().step() == GenerationStep.Decoration.SURFACE_STRUCTURES;
			}
			if (!surface || found.size() >= 250) {
				continue;
			}
			String name = set.unwrapKey().map(k -> k.identifier().toString()).orElse("?");
			found.add(new SetInfo(found.size(), name, rs, set.value().structures()));
		}
		this.sets = found.toArray(SetInfo[]::new);
		// vanilla seeds a structure's placement by its place among the structures of its generation step
		Map<Integer, Integer> counters = new java.util.HashMap<>();
		level.registryAccess().lookupOrThrow(Registries.STRUCTURE).stream().forEach(st -> indexInStep.put(st, counters.merge(st.step().ordinal(), 1, Integer::sum) - 1));
		StringBuilder names = new StringBuilder();
		for (SetInfo s : sets) {
			names.append(' ').append(s.name);
		}
		ExtremeHorizons.LOG.info("LOD structures for {}: {} sets ({} )", level.dimension().identifier(), sets.length, names);
	}

	public void close() {
		closed = true;
		entries.clear();
	}

	public SetInfo[] sets() {
		return sets;
	}

	/** harness (A/B of how models are made): every model is made again when next asked for */
	public void forgetModels() {
		for (Entry e : entries.values()) {
			synchronized (e) {
				StructureModel m = e.model;
				if (m != null) {
					bytes.addAndGet(-m.bytes);
					e.model = null;
				}
			}
		}
	}

	// ------------------------------------------------------------------ models

	/** the structure of set {@code set} starting in chunk (cx, cz) for levels {@code level} and up; EMPTY when none does */
	public StructureModel model(SetInfo set, int cx, int cz, int level) {
		long key = (long) set.index << 56 | (cx & 0xFFFFFFFL) << 28 | (cz & 0xFFFFFFFL);
		Entry e = entries.get(key);
		if (e == null) {
			Entry fresh = new Entry();
			e = entries.putIfAbsent(key, fresh);
			if (e == null) {
				e = fresh;
			}
		}
		StructureModel m = e.model;
		if (m != null && (m == StructureModel.EMPTY || m.minLevel <= level)) {
			e.lastUsed = System.nanoTime();
			return m;
		}
		// kept from a tier's finest level on (a structure seen from 10 km is asked for again at 3 km and at 700 blocks,
		// not at every level in between)
		level = StructureModel.keepFrom(level);
		// one maker per site: a neighbouring node's worker waits for it (it needs the same model)
		synchronized (e) {
			m = e.model;
			if (m == null || m != StructureModel.EMPTY && m.minLevel > level) {
				if (m != null) {
					bytes.addAndGet(-m.bytes);
					rebuilt.increment(); // asked for at a finer level than it was kept at
				}
				m = build(set, cx, cz, level);
				e.model = m;
				if (bytes.addAndGet(m.bytes) > bytesMax) {
					evict();
				}
			}
			e.lastUsed = System.nanoTime();
		}
		return m;
	}

	/** over the memory limit: the models not used for the longest go (they are made again if a node asks) */
	private void evict() {
		long now = System.nanoTime();
		for (long age = 60_000_000_000L; age >= 0 && bytes.get() > bytesMax * 3 / 4; age = age == 0 ? -1 : age / 4) {
			for (Entry e : entries.values()) {
				StructureModel m = e.model;
				if (m != null && m != StructureModel.EMPTY && now - e.lastUsed >= age) {
					synchronized (e) {
						if (e.model == m) {
							e.model = null;
							bytes.addAndGet(-m.bytes);
							evicted.increment();
						}
					}
				}
			}
		}
		if (entries.size() > 400_000) {
			entries.values().removeIf(en -> en.model == StructureModel.EMPTY);
		}
	}

	private StructureModel build(SetInfo set, int cx, int cz, int reqLevel) {
		set.candidates.increment();
		try {
			if (closed || !set.placement.isStructureChunk(state, cx, cz)) {
				return StructureModel.EMPTY;
			}
			long t0 = System.nanoTime();
			StructureStart start = start(set, cx, cz);
			if (start == null || !start.isValid() || start.getPieces().isEmpty()) {
				return StructureModel.EMPTY;
			}
			long t1 = System.nanoTime();
			Structure structure = start.getStructure();
			String name = level.registryAccess().lookupOrThrow(Registries.STRUCTURE).getKey(structure) + "";
			BoundingBox box = start.getBoundingBox();
			int lim0x = (cx - REACH_CHUNKS) << 4, lim0z = (cz - REACH_CHUNKS) << 4, lim1x = ((cx + REACH_CHUNKS) << 4) + 15, lim1z = ((cz + REACH_CHUNKS) << 4) + 15;
			// what its pieces may write: its box and a little around it (a mansion's foundations, the trees and hay of a
			// village's pools), never farther from its start than the game itself lets a structure reach
			BoundingBox writable = new BoundingBox(Math.max(box.minX() - 16, lim0x), level.getMinY(), Math.max(box.minZ() - 16, lim0z),
				Math.min(box.maxX() + 16, lim1x), level.getMaxY(), Math.min(box.maxZ() + 16, lim1z));
			StampWorld world = new StampWorld(level, seed, gen, body, fluid, writable, reqLevel == 0);
			StampWorld.Region region = world.region(cx, cz);
			StructureManager sm = level.structureManager().forWorldGenRegion(region);
			// the random numbers the game places it with in its start chunk
			WorldgenRandom random = new WorldgenRandom(new XoroshiroRandomSource(0L));
			long decorationSeed = random.setDecorationSeed(levelSeed, cx << 4, cz << 4);
			random.setFeatureSeed(decorationSeed, indexInStep.getOrDefault(structure, 0), structure.step().ordinal());
			List<StructurePiece> pieces = start.getPieces();
			BoundingBox first = pieces.get(0).getBoundingBox();
			BlockPos centre = first.getCenter();
			BlockPos reference = new BlockPos(centre.getX(), first.minY(), centre.getZ());
			ChunkPos chunkPos = new ChunkPos(cx, cz);
			StampWorld.PLACING.set(true);
			try {
				// every piece once, whole (the game places it chunk by chunk, running each template once per chunk it touches)
				for (int i = 0; i < pieces.size(); i++) {
					world.piece = i;
					try {
						pieces.get(i).postProcess(region, sm, gen, random, writable, chunkPos, reference);
					} catch (RuntimeException ex) {
						report(name, "a piece", ex);
					}
				}
				world.piece = pieces.size();
				try {
					structure.afterPlace(region, sm, gen, random, writable, chunkPos, new PiecesContainer(pieces));
				} catch (RuntimeException ex) {
					report(name, "its finish", ex);
				}
			} finally {
				StampWorld.PLACING.set(false);
			}
			long t2 = System.nanoTime();
			// structures the world shapes its terrain to (villages, outposts): their pieces stand on the ground
			TerrainAdjustment adj = structure.terrainAdaptation();
			boolean[] grounded = new boolean[pieces.size() + 1];
			java.util.Arrays.fill(grounded, adj == TerrainAdjustment.BEARD_THIN || adj == TerrainAdjustment.BEARD_BOX);
			// the ground level the world shapes for each of them, as Beardifier takes it: a rigid piece's box floor + its
			// ground level delta (the first row of air; a house's lowest layer is the ground's top block). Pieces laid
			// onto the terrain block by block (streets) have none
			int[] groundY = new int[pieces.size() + 1];
			java.util.Arrays.fill(groundY, Integer.MAX_VALUE);
			it.unimi.dsi.fastutil.ints.IntArrayList pads = new it.unimi.dsi.fastutil.ints.IntArrayList();
			for (int i = 0; i < pieces.size() && grounded[i]; i++) {
				StructurePiece piece = pieces.get(i);
				BoundingBox b = piece.getBoundingBox();
				if (piece instanceof PoolElementStructurePiece pool) {
					if (pool.getElement().getProjection() != StructureTemplatePool.Projection.RIGID) {
						continue;
					}
					groundY[i] = b.minY() + pool.getGroundLevelDelta();
				} else {
					groundY[i] = b.minY();
				}
				pads.add(b.minX());
				pads.add(b.minZ());
				pads.add(b.maxX());
				pads.add(b.maxZ());
				pads.add(groundY[i]);
				pads.add(b.maxY());
			}
			StructureModel m = new StructureModel(world, name, pieces.size(), grounded, groundY, pads.toIntArray(), reqLevel,
				fluid.isAir() ? Integer.MIN_VALUE : seed.seaLevel, (t1 - t0) / 1e6f, (t2 - t1) / 1e6f);
			set.built.increment();
			set.assembleNanos.add(t1 - t0);
			set.placeNanos.add(t2 - t1);
			set.reduceNanos.add((long) (m.reduceMs * 1e6));
			set.blocks.add(m.blocks);
			set.groundColumns.add(m.groundColumns);
			set.groundNanos.add((long) (m.groundMs * 1e6));
			set.byTop[m.topLevel + 1].incrementAndGet();
			for (int l = Math.max(1, m.minLevel); l <= StructureModel.MAX_LEVEL; l++) {
				set.seen.incrementAndGet(l);
				if (m.voxels(l) > 0) {
					set.shown.incrementAndGet(l);
				}
			}
			return m.blocks == 0 ? StructureModel.EMPTY : m;
		} catch (java.util.concurrent.CancellationException ex) {
			throw ex;
		} catch (Throwable t) {
			report(set.name, "its layout", t);
			return StructureModel.EMPTY;
		}
	}

	private void report(String name, String what, Throwable t) {
		if (reported.add(name + ":" + what + ":" + t.getClass().getName())) {
			ExtremeHorizons.LOG.warn("LOD structure {}: {} failed (shown once, the rest of it is drawn)", name, what, t);
		}
	}

	/** the start the game would make in the chunk for this set: its own choice among the set's structures, its own layout */
	private StructureStart start(SetInfo set, int cx, int cz) {
		List<StructureSet.StructureSelectionEntry> list = set.structures;
		if (list.size() == 1) {
			return generate(list.get(0), cx, cz);
		}
		ArrayList<StructureSet.StructureSelectionEntry> options = new ArrayList<>(list);
		WorldgenRandom random = new WorldgenRandom(new LegacyRandomSource(0L));
		random.setLargeFeatureSeed(levelSeed, cx, cz);
		int total = 0;
		for (StructureSet.StructureSelectionEntry o : options) {
			total += o.weight();
		}
		while (!options.isEmpty()) {
			int choice = random.nextInt(total);
			int index = 0;
			for (StructureSet.StructureSelectionEntry o : options) {
				choice -= o.weight();
				if (choice < 0) {
					break;
				}
				index++;
			}
			StructureSet.StructureSelectionEntry selected = options.get(index);
			StructureStart s = generate(selected, cx, cz);
			if (s.isValid()) {
				return s;
			}
			options.remove(index);
			total -= selected.weight();
		}
		return StructureStart.INVALID_START;
	}

	private StructureStart generate(StructureSet.StructureSelectionEntry selected, int cx, int cz) {
		Structure structure = selected.structure().value();
		return structure.generate(selected.structure(), level.dimension(), level.registryAccess(), gen, gen.getBiomeSource(), state.randomState(),
			level.getServer().getStructureManager(), levelSeed, new ChunkPos(cx, cz), 0, level, structure.biomes()::contains);
	}

	// ------------------------------------------------------------------ into a node

	/**
	 * the structures reaching into the node, into its voxels. topVoxel: the world voxel row of each padded column's
	 * terrain top; biome: each column's biome index (tinted blocks take it). True when anything was written.
	 */
	public boolean apply(NodeVolume vol, int[] topVoxel, int[] biome) {
		int lvl = vol.level;
		if (lvl > Math.min(StructureModel.MAX_LEVEL, EhConfig.get().structureMaxLevel) || sets.length == 0 || closed) {
			return false;
		}
		long t0 = System.nanoTime();
		int s = 1 << lvl, span = Levels.sectionBlocks(lvl);
		int x0 = vol.nodeX << Levels.sectionBlockShift(lvl), z0 = vol.nodeZ << Levels.sectionBlockShift(lvl);
		// the node's padded columns, in blocks
		int bx0 = x0 - s, bz0 = z0 - s, bx1 = x0 + span + s - 1, bz1 = z0 + span + s - 1;
		int reach = REACH_CHUNKS * 16;
		int c0x = (bx0 - reach) >> 4, c0z = (bz0 - reach) >> 4, c1x = (bx1 + reach) >> 4, c1z = (bz1 + reach) >> 4;
		int[] rows = {Integer.MAX_VALUE, Integer.MIN_VALUE};
		for (SetInfo set : sets) {
			if (!set.wantedAt(lvl)) {
				continue;
			}
			int sp = set.placement.spacing();
			for (int gz = Math.floorDiv(c0z, sp); gz <= Math.floorDiv(c1z, sp); gz++) {
				for (int gx = Math.floorDiv(c0x, sp); gx <= Math.floorDiv(c1x, sp); gx++) {
					ChunkPos p = set.placement.getPotentialStructureChunk(levelSeed, gx * sp, gz * sp);
					if (p.x() < c0x || p.x() > c1x || p.z() < c0z || p.z() > c1z) {
						continue;
					}
					StructureModel m = model(set, p.x(), p.z(), lvl);
					if (m == StructureModel.EMPTY) {
						continue;
					}
					// (level 0: the ground is eased towards its pieces as far as PAD_REACH around their boxes)
					boolean reaches = m.maxX >= bx0 && m.minX <= bx1 && m.maxZ >= bz0 && m.minZ <= bz1
						|| lvl == 0 && m.padMaxX + PAD_REACH >= bx0 && m.padMinX - PAD_REACH <= bx1 && m.padMaxZ + PAD_REACH >= bz0 && m.padMinZ - PAD_REACH <= bz1;
					if (!reaches) {
						continue;
					}
					overlay(vol, m, lvl, topVoxel, biome, rows);
				}
			}
		}
		nodes.increment();
		boolean wrote = rows[0] <= rows[1];
		if (wrote) {
			nodesWith.increment();
			// the sections written into may have faces now (the terrain's own marks said solid or empty)
			for (int k = 0; k < vol.sections; k++) {
				int r0 = 1 + k * Levels.SECTION, r1 = r0 + Levels.SECTION - 1;
				if (r1 >= rows[0] - 1 && r0 <= rows[1] + 1) {
					vol.sectionState[k] = 0;
				}
			}
		}
		applyNanos.add(System.nanoTime() - t0);
		return wrote;
	}

	private void overlay(NodeVolume vol, StructureModel m, int lvl, int[] topVoxel, int[] biome, int[] rows) {
		int[] pos = m.pos[lvl];
		char[] mat = m.mat[lvl];
		int[] fill = m.fill[lvl];
		if (pos == null) {
			return;
		}
		final int s = 1 << lvl, P = NodeVolume.P, plane = NodeVolume.PLANE, h = vol.heightVoxels;
		// the model's corner and the node's padded corner, in world voxels of the level
		final int vx0 = Math.floorDiv(m.minX, s), vy0 = Math.floorDiv(m.minY, s), vz0 = Math.floorDiv(m.minZ, s);
		final int ox = vx0 - ((vol.nodeX << Levels.SECTION_BITS) - 1), oz = vz0 - ((vol.nodeZ << Levels.SECTION_BITS) - 1), oy = vy0 - vol.worldVoxelBottom();
		final int nvy = vol.worldVoxelBottom();
		int[] data = vol.data;
		MaterialRegistry mats = MaterialRegistry.get();
		final int seaLevel = seed.seaLevel;
		final boolean hasSea = seed.fluidMaterial != 0 && mats.classOf(seed.fluidMaterial) == MaterialRegistry.CLASS_WATER;
		int lo = rows[0], hi = rows[1];
		long n = 0;
		int maxFill = lvl == 0 ? 12 : Math.max(2, 16 >> lvl);
		if (lvl == 0 && padCut >= 0 && !StructureModel.FILL_TO_LOWEST) {
			// block by block: the ground inside the box of every piece the world shapes its ground to, made level with the
			// piece's ground - raised where the predicted ground lies lower, cut down where it lies higher - and what the
			// prediction grew there (trees) taken away. A village's pieces are placed with their air left out: they clear
			// nothing themselves, in the world the beard does (R94: houses stood half in a hillside, trees through roofs)
			final int bx0 = (vol.nodeX << Levels.SECTION_BITS) - 1, bz0 = (vol.nodeZ << Levels.SECTION_BITS) - 1;
			final int[] pads = m.pads;
			final float slope = padSlope;
			if (slope != 0f && pads.length > 0) {
				// first the ground around the boxes, eased towards each piece's level (what stands on it moves with it);
				// the boxes themselves after, so that a neighbour's slope never ends up inside a house
				boolean[] inside = new boolean[P * P];
				for (int q = 0; q + 5 < pads.length; q += 6) {
					for (int j = Math.max(0, pads[q + 1] - bz0); j <= Math.min(P - 1, pads[q + 3] - bz0); j++) {
						for (int i = Math.max(0, pads[q] - bx0); i <= Math.min(P - 1, pads[q + 2] - bx0); i++) {
							inside[j * P + i] = true;
						}
					}
				}
				for (int q = 0; q + 5 < pads.length; q += 6) {
					int p0x = pads[q] - bx0, p1x = pads[q + 2] - bx0, p0z = pads[q + 1] - bz0, p1z = pads[q + 3] - bz0;
					int g = pads[q + 4] - nvy;
					if (p1x + PAD_REACH < 0 || p0x - PAD_REACH > P - 1 || p1z + PAD_REACH < 0 || p0z - PAD_REACH > P - 1 || g < 1 || g >= h) {
						continue;
					}
					for (int j = Math.max(0, p0z - PAD_REACH); j <= Math.min(P - 1, p1z + PAD_REACH); j++) {
						int dz = j < p0z ? p0z - j : j > p1z ? j - p1z : 0;
						for (int i = Math.max(0, p0x - PAD_REACH); i <= Math.min(P - 1, p1x + PAD_REACH); i++) {
							int c = j * P + i;
							if (inside[c]) {
								continue;
							}
							int dx = i < p0x ? p0x - i : i > p1x ? i - p1x : 0;
							float r = (float) Math.sqrt(dx * dx + dz * dz);
							if (r > PAD_REACH) {
								continue;
							}
							int may = (int) (slope > 0f ? slope * r : r * r / -slope);
							int t = topVoxel[c] - nvy;
							int to = t < g - 1 - may ? g - 1 - may : t > g - 1 + may ? g - 1 + may : t;
							if (to == t || t < 1 || t >= h || to < 1 || to >= h || t - to > padCut || to - t > maxFill) {
								continue;
							}
							int ground = data[c + t * plane];
							if (mats.classOf(Voxel.material(ground)) != MaterialRegistry.CLASS_OPAQUE
								|| t + 1 < h && mats.classOf(Voxel.material(data[c + (t + 1) * plane])) == MaterialRegistry.CLASS_WATER) {
								continue;
							}
							int k = to - t;
							if (k > 0) {
								// raised: the column from its top block up moves k rows up, the block under the top fills in
								int under = mats.classOf(Voxel.material(data[c + (t - 1) * plane])) == MaterialRegistry.CLASS_OPAQUE ? data[c + (t - 1) * plane] : ground;
								for (int py = h - 1; py >= to; py--) {
									int nv = data[c + (py - k) * plane];
									if (data[c + py * plane] != nv) {
										data[c + py * plane] = nv;
										hi = Math.max(hi, py);
										n++;
									}
								}
								for (int py = t; py < to; py++) {
									data[c + py * plane] = under;
								}
								lo = Math.min(lo, t);
								hi = Math.max(hi, to);
							} else {
								// cut: the column from its top block up moves down
								for (int py = to; py < h; py++) {
									int nv = py - k < h ? data[c + (py - k) * plane] : Voxel.SKY_AIR;
									if (data[c + py * plane] != nv) {
										data[c + py * plane] = nv;
										hi = Math.max(hi, py);
										n++;
									}
								}
								lo = Math.min(lo, to);
							}
							topVoxel[c] = to + nvy;
						}
					}
				}
			}
			for (int q = 0; q + 5 < pads.length; q += 6) {
				int i0 = Math.max(0, pads[q] - bx0), i1 = Math.min(P - 1, pads[q + 2] - bx0), j0 = Math.max(0, pads[q + 1] - bz0), j1 = Math.min(P - 1, pads[q + 3] - bz0);
				int g = pads[q + 4] - nvy; // the first row over the piece's ground
				if (i0 > i1 || j0 > j1 || g < 1 || g >= h) {
					continue;
				}
				for (int j = j0; j <= j1; j++) {
					for (int i = i0; i <= i1; i++) {
						int c = j * P + i;
						int t = topVoxel[c] - nvy;
						if (t < 0 || t >= h || t - g + 1 > padCut || g - 1 - t > maxFill) {
							continue; // far over the piece (it lies in the hill) or far under it (it stands in the air): as predicted
						}
						int ground = data[c + t * plane];
						if (mats.classOf(Voxel.material(ground)) != MaterialRegistry.CLASS_OPAQUE
							|| t + 1 < h && mats.classOf(Voxel.material(data[c + (t + 1) * plane])) == MaterialRegistry.CLASS_WATER) {
							continue; // the sea's floor stays
						}
						if (t < g - 1) {
							int under = t > 0 ? data[c + (t - 1) * plane] : ground;
							if (mats.classOf(Voxel.material(under)) != MaterialRegistry.CLASS_OPAQUE) {
								under = ground;
							}
							for (int py = t; py < g - 1; py++) {
								data[c + py * plane] = under;
							}
							lo = Math.min(lo, t);
						}
						data[c + (g - 1) * plane] = ground;
						lo = Math.min(lo, g - 1);
						hi = Math.max(hi, g - 1);
						for (int py = g; py < h; py++) {
							if (data[c + py * plane] != Voxel.SKY_AIR) {
								data[c + py * plane] = Voxel.SKY_AIR;
								hi = Math.max(hi, py);
								n++;
							}
						}
						topVoxel[c] = g - 1 + nvy;
					}
				}
			}
		}
		// the ground raised to the columns that stand on it (before the structure's own voxels: it copies the terrain's top)
		for (int f : fill) {
			int i = ox + (f & 0x7FF), j = oz + (f >>> 11 & 0x7FF);
			if (i < 0 || j < 0 || i >= P || j >= P) {
				continue;
			}
			int c = j * P + i;
			int t = topVoxel[c] - nvy; // padded row of the terrain's top
			int low = oy + (f >>> 22);
			int gap = low - 1 - t;
			if (gap <= 0 || gap > maxFill || t < 0 || t >= h) {
				continue;
			}
			int ground = data[c + t * plane];
			if (mats.classOf(Voxel.material(ground)) != MaterialRegistry.CLASS_OPAQUE) {
				continue; // the sea or nothing under it: nothing to raise
			}
			// the ground's top on top, what lies under it below (dirt under grass): the top block copied all the way up
			// was a stack of grass blocks, every one with its green edge (R94)
			int top = Math.min(low, h) - 1;
			int under = t > 0 && !StructureModel.FILL_TO_LOWEST ? data[c + (t - 1) * plane] : ground;
			if (mats.classOf(Voxel.material(under)) != MaterialRegistry.CLASS_OPAQUE) {
				under = ground;
			}
			for (int py = t; py < top; py++) {
				data[c + py * plane] = under;
				n++;
			}
			data[c + top * plane] = ground;
			lo = Math.min(lo, t);
			hi = Math.max(hi, top);
		}
		for (int k = 0; k < pos.length; k++) {
			int v = pos[k];
			int i = ox + (v & 0x7FF);
			if (i < 0 || i >= P) {
				continue;
			}
			int j = oz + (v >>> 11 & 0x7FF);
			if (j < 0 || j >= P) {
				continue;
			}
			int py = oy + (v >>> 22);
			if (py < 0 || py >= h) {
				continue;
			}
			int c = j * P + i, idx = c + py * plane;
			int id = mat[k];
			if (id == 0 || id == StructureModel.THIN) {
				// cleared by the structure (level 0): air it set, or a block no LOD draws in the place of solid ground
				int cur = Voxel.material(data[idx]);
				if (cur != 0 && (id == 0 || mats.classOf(cur) == MaterialRegistry.CLASS_OPAQUE)) {
					data[idx] = Voxel.SKY_AIR;
					lo = Math.min(lo, py);
					hi = Math.max(hi, py);
					n++;
				}
				continue;
			}
			boolean water = mats.classOf(id) == MaterialRegistry.CLASS_WATER;
			if (water && mats.classOf(Voxel.material(data[idx])) == MaterialRegistry.CLASS_WATER) {
				continue; // water in the sea (a wreck's waterlogged fences): the sea's own voxel, its light and its surface
			}
			if (lvl > 0 && py + nvy < topVoxel[c]) {
				continue; // inside the coarse terrain: the terrain's look stays
			}
			if (water) {
				// water of its own (a monument floods the sea bed it stands in, a village has a well): under the sea's
				// surface it is the sea - its light by depth, its surface at the sea's
				int wy = (py + nvy) * s;
				boolean inSea = hasSea && wy < seaLevel;
				int wv = mats.voxel(id, biome[c], inSea ? Math.max(0, 15 - (seaLevel - 1 - wy)) : 15);
				data[idx] = inSea ? wv | Voxel.WATER_AT_SEA << Voxel.BLOCK_SHIFT : wv;
			} else if (mats.classOf(id) == MaterialRegistry.CLASS_PLANT) {
				// D: a plant is drawn with its own light: the light of the air it takes the place of (full sky where it
				// replaces something solid) - with 0 the structure's flowers, vines and crops were drawn black
				int old = data[idx];
				int light = mats.classOf(Voxel.material(old)) == MaterialRegistry.CLASS_OPAQUE ? Voxel.SKY_AIR : old & Voxel.LIGHT_MASK;
				data[idx] = (mats.voxel(id, biome[c], 0) & Voxel.SURFACE_MASK) | light;
			} else {
				data[idx] = mats.voxel(id, biome[c], 0);
			}
			lo = Math.min(lo, py);
			hi = Math.max(hi, py);
			n++;
		}
		rows[0] = lo;
		rows[1] = hi;
		voxelsWritten.add(n);
	}

	// ------------------------------------------------------------------ harness

	public String stats() {
		long models = 0, empty = 0;
		for (Entry e : entries.values()) {
			StructureModel m = e.model;
			if (m == StructureModel.EMPTY) {
				empty++;
			} else if (m != null) {
				models++;
			}
		}
		StringBuilder sb = new StringBuilder(String.format(Locale.ROOT,
			"structures: nodes %d (%d with structures, %.2f ms each incl. making them), voxels written %d, models %d (+%d sites with none), %.1f MiB, made again finer %d, evicted %d",
			nodes.sum(), nodesWith.sum(), nodes.sum() == 0 ? 0 : applyNanos.sum() / 1e6 / nodes.sum(), voxelsWritten.sum(), models, empty, bytes.get() / 1048576.0,
			rebuilt.sum(), evicted.sum()));
		for (SetInfo s : sets) {
			long b = s.built.sum();
			if (s.candidates.sum() == 0) {
				continue;
			}
			sb.append(String.format(Locale.ROOT, "%n  %s: candidates %d, built %d", s.name, s.candidates.sum(), b));
			if (b > 0) {
				sb.append(String.format(Locale.ROOT, " (layout %.1f ms, placing %.1f ms - %.1f of it the ground of %d columns -, reducing %.1f ms, %d blocks each), coarsest level:",
					s.assembleNanos.sum() / 1e6 / b, s.placeNanos.sum() / 1e6 / b, s.groundNanos.sum() / 1e6 / b, s.groundColumns.sum() / b, s.reduceNanos.sum() / 1e6 / b,
					s.blocks.sum() / b));
				for (int i = 0; i < s.byTop.length; i++) {
					if (s.byTop[i].get() > 0) {
						sb.append(' ').append(i == 0 ? "none" : "L" + (i - 1)).append('=').append(s.byTop[i].get());
					}
				}
			}
		}
		return sb.toString();
	}

	/**
	 * harness: the nearest structure whose set's name contains {@code text}, minChunks..maxChunks from (ccx, ccz), that
	 * has a voxel at level {@code lvl} (candidates made nearest first until one does); (name, chunk x, chunk z, model) or null
	 */
	public Object[] find(String text, int ccx, int ccz, int minChunks, int maxChunks, int lvl) {
		List<long[]> cands = new ArrayList<>();
		for (SetInfo set : sets) {
			if (!set.name.contains(text)) {
				continue;
			}
			int sp = set.placement.spacing();
			for (int gz = Math.floorDiv(ccz - maxChunks, sp); gz <= Math.floorDiv(ccz + maxChunks, sp); gz++) {
				for (int gx = Math.floorDiv(ccx - maxChunks, sp); gx <= Math.floorDiv(ccx + maxChunks, sp); gx++) {
					ChunkPos p = set.placement.getPotentialStructureChunk(levelSeed, gx * sp, gz * sp);
					long dx = p.x() - ccx, dz = p.z() - ccz, d2 = dx * dx + dz * dz;
					if (d2 >= (long) minChunks * minChunks && d2 <= (long) maxChunks * maxChunks) {
						cands.add(new long[] {d2, set.index, p.x(), p.z()});
					}
				}
			}
		}
		cands.sort((a, b) -> Long.compare(a[0], b[0]));
		for (long[] c : cands) {
			StructureModel m = model(sets[(int) c[1]], (int) c[2], (int) c[3], lvl);
			if (m != StructureModel.EMPTY && m.voxels(lvl) > 0) {
				return new Object[] {sets[(int) c[1]].name, (int) c[2], (int) c[3], m};
			}
		}
		return null;
	}

	/** harness: every structure start within radius chunks of (ccx, ccz), built for a level; (name, x, z, model) per valid one */
	public List<Object[]> scan(int ccx, int ccz, int radius, int lvl) {
		List<Object[]> out = new ArrayList<>();
		for (SetInfo set : sets) {
			int sp = set.placement.spacing();
			for (int gz = Math.floorDiv(ccz - radius, sp); gz <= Math.floorDiv(ccz + radius, sp); gz++) {
				for (int gx = Math.floorDiv(ccx - radius, sp); gx <= Math.floorDiv(ccx + radius, sp); gx++) {
					ChunkPos p = set.placement.getPotentialStructureChunk(levelSeed, gx * sp, gz * sp);
					long dx = p.x() - ccx, dz = p.z() - ccz;
					if (dx * dx + dz * dz > (long) radius * radius) {
						continue;
					}
					StructureModel m = model(set, p.x(), p.z(), lvl);
					if (m != StructureModel.EMPTY) {
						out.add(new Object[] {set.name, p.x(), p.z(), m});
					}
				}
			}
		}
		return out;
	}
}
