package dev.extremehorizons.world;

import dev.extremehorizons.ExtremeHorizons;
import dev.extremehorizons.core.EhConfig;
import dev.extremehorizons.data.Levels;
import dev.extremehorizons.data.NodeVolume;
import dev.extremehorizons.gen.SeedContext;
import dev.extremehorizons.gen.SeedNodeGenerator;
import dev.extremehorizons.gen.exact.ExactGenerator;
import dev.extremehorizons.gen.exact.StructureScout;
import dev.extremehorizons.ingest.ChunkIngestor;
import dev.extremehorizons.ingest.RealChunk;
import dev.extremehorizons.ingest.RealOverlay;
import dev.extremehorizons.ingest.RealStore;
import dev.extremehorizons.data.MaterialRegistry;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.storage.LevelResource;
import dev.extremehorizons.mesh.GreedyMesher;
import dev.extremehorizons.mesh.SectionMesh;
import dev.extremehorizons.render.LodRenderer;
import it.unimi.dsi.fastutil.doubles.DoubleArrayList;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import org.jspecify.annotations.Nullable;

/**
 * The LOD world of one dimension: which nodes are wanted (clipmap rings around the camera), the worker pool that
 * builds them (seed generation + meshing), the render-thread upload of finished meshes, and the draw set (a node
 * is replaced by its finer children only once all four are on the GPU, so streaming never opens holes).
 */
public final class LodManager {
	private static volatile LodManager current;

	private final ClientLevel level;
	private final @Nullable SeedContext seed;
	/** far terrain from another mod's own generator (Big Globe) when there is no noise router to sample */
	private final dev.extremehorizons.gen.@Nullable NodeSource source;
	private final boolean bigGlobe;
	private final Long2ObjectOpenHashMap<LodNode> nodes = new Long2ObjectOpenHashMap<>();
	private LongOpenHashSet desired = new LongOpenHashSet();
	/**
	 * Waves (config lodWaves): every final node's ancestors WAVE_COARSE and WAVE_MID levels up are wanted too. The coarse
	 * wave covers the whole view with a few hundred nodes and is built first; then the middle wave and the final rings,
	 * each nearest first outwards from the camera (rippling: the finer wave runs WAVE_LAG octaves of distance behind).
	 * The whole view is there in seconds, then sharpens - instead of the rings filling in at full detail for a minute
	 * with the coarse fallback (or nothing) in between. The coarse nodes also tell the finer ones their terrain's height
	 * band (NodeVolume.band) before Big Globe is asked for anything.
	 */
	public static final int WAVE_COARSE = 3, WAVE_MID = 2;
	private static final double WAVE_LAG = 1.0;
	/** per built node (Big Globe): its lowest and highest ground, world y (the band of its descendants) */
	private final dev.extremehorizons.core.ChunkKeyMap<Long> nodeBands = new dev.extremehorizons.core.ChunkKeyMap<>();
	/** nodes with finer wanted nodes under them (cover() descends there) */
	private LongOpenHashSet refinedKeys = new LongOpenHashSet();
	/** the coarsest level cover() starts from */
	private int rootLevel;
	private final WorkQueue queue = new WorkQueue();
	/** re-sorting the queue is throttled: a slightly stale order costs nothing, a re-sort every ring shift does */
	private boolean reprioritizePending;
	private long lastReprioritizeNanos;
	private final ConcurrentLinkedQueue<Result> done = new ConcurrentLinkedQueue<>();
	private final ArrayDeque<Result> pendingUpload = new ArrayDeque<>();
	private final List<Thread> workers = new ArrayList<>();
	private volatile boolean running = true;
	private final AtomicInteger inFlight = new AtomicInteger();

	// real chunks
	private final @Nullable RealStore store;
	private final int realMaxLevel;
	/** finished meshes saved with the world (null: off) */
	private final @Nullable LodCache cache;
	private final Long2LongOpenHashMap ingestDue = new Long2LongOpenHashMap();
	/**
	 * real chunks stored, with the edges where a cave crosses into the next chunk (worked out on the thread that made the
	 * chunk: the render thread read chunks back from disk for it, several ms a frame while flying)
	 */
	private record RealUpdate(long key, int edges) {
	}

	private final ConcurrentLinkedQueue<RealUpdate> realUpdates = new ConcurrentLinkedQueue<>();

	private void realUpdate(RealChunk rc) {
		realUpdates.add(new RealUpdate(ChunkPos.pack(rc.cx, rc.cz), rc.caveEdges()));
	}
	/**
	 * nodes to rebuild: key -> when first / last marked. Real chunks arrive one by one (the pregen band, exact
	 * generation): a node waits until no new chunk touched it for DIRTY_QUIET_MS (at most DIRTY_MAX_WAIT_MS), so it is
	 * rebuilt and uploaded once instead of once per chunk.
	 */
	private final it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap dirtyFirst = new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap();
	private final it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap dirtyLast = new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap();
	private static final long DIRTY_QUIET_MS = 1500, DIRTY_MAX_WAIT_MS = 6000;
	private long lastDirtyFlush;
	private final ExecutorService ingestPool;
	// exact generation: tiles of ExactGenerator.TILE^2 chunks made with the world's own generator
	private final @Nullable ExactGenerator exact;
	private final dev.extremehorizons.gen.exact.@Nullable BiomeLearning learning;
	private final ExecutorService exactPool;
	/** tiles generated, in flight, or found already known (render thread) */
	private final LongOpenHashSet exactTiles = new LongOpenHashSet();
	/** tiles handed back unstarted (the player's chunks fell behind while they were queued): planned again later */
	private final java.util.concurrent.ConcurrentLinkedQueue<Long> exactReturned = new java.util.concurrent.ConcurrentLinkedQueue<>();
	private final AtomicInteger exactInFlight = new AtomicInteger();
	private final AtomicLong exactChunks = new AtomicLong();
	private final AtomicLong exactNanos = new AtomicLong();
	private final AtomicLong exactTilesDone = new AtomicLong();
	private long lastExactPlan;
	private boolean exactPending;
	private double velX, velZ, lastVelX = Double.NaN, lastVelZ;
	private long movingUntilMs;
	/** the integrated server's smoothed tick time is high (hysteresis 38 / 25 ms) */
	private boolean serverBusy;
	private long lastVelNanos;
	private final AtomicLong ingested = new AtomicLong();

	// zoom: finer nodes inside a zoomed view (any zoom mod / spyglass), exact generation where the view is aimed
	private volatile ZoomRefiner.Plan zoomPlan = ZoomRefiner.Plan.NONE;
	private volatile boolean zoomActive;
	/**
	 * D: the refinement runs unzoomed (adaptive detail): built after the rings, the draw set stays incremental (plan
	 * changes mark their nodes dirty), no exact generation aimed at anything
	 */
	private volatile boolean zoomAdaptive;
	private boolean zoomPlanApplied;
	private double zoomFactor = 1;
	private volatile ZoomRefiner.@Nullable Plan zoomPending;
	private ZoomRefiner.@Nullable Plan zoomRequested;
	private long zoomRequestNanos, zoomChangedNanos, zoomReadyNanos, zoomCentreReadyNanos;
	private final java.util.concurrent.atomic.AtomicBoolean zoomBusy = new java.util.concurrent.atomic.AtomicBoolean();
	private final ExecutorService zoomPool;
	private final ExecutorService sortPool;
	/** the rings worked out off the render thread (updateDesired) */
	private final ExecutorService ringPool;
	private final java.util.concurrent.atomic.AtomicBoolean sortBusy = new java.util.concurrent.atomic.AtomicBoolean();
	/** world y range (lo << 32 | hi) of every built node's faces, for the zoom thread */
	private final dev.extremehorizons.core.ChunkKeyMap<Long> nodeRanges = new dev.extremehorizons.core.ChunkKeyMap<>();
	private boolean zoomDirty;
	/** which node owns each GPU section slot (visibility feedback) */
	private final LodNode[] slotOwner = new LodNode[LodRenderer.MAX_SLOTS];
	/** harness runs: hash of the quads each slot was given, checked against the GPU's copy by gpuverify */
	private final long[] slotHash = dev.extremehorizons.harness.Harness.active() ? new long[LodRenderer.MAX_SLOTS] : null;
	/** harness: the same by block and biome names (runtime ids differ between sessions) */
	private final long[] slotCanon = dev.extremehorizons.harness.Harness.active() ? new long[LodRenderer.MAX_SLOTS] : null;
	private static final java.util.concurrent.ConcurrentHashMap<Integer, Long> CANON = new java.util.concurrent.ConcurrentHashMap<>();

	/** a quad word's material and biome by name (light bits kept) */
	private static long canonWord(int w) {
		int m = w & dev.extremehorizons.data.Voxel.MATERIAL_MASK, b = (w >>> dev.extremehorizons.data.Voxel.BIOME_SHIFT) & 0xFF;
		long mh = CANON.computeIfAbsent(m, k -> (long) dev.extremehorizons.data.MaterialRegistry.get().stateOf(k).toString().hashCode());
		long bh = CANON.computeIfAbsent(0x10000 + b, k -> (long) dev.extremehorizons.data.BiomeRegistry.get().nameOf(b).hashCode());
		return (mh * 0x100000001B3L) ^ (bh << 21) ^ (w >>> 24);
	}

	private static long canonHash(int[] q, int quads) {
		long h = 0x9E3779B97F4A7C15L;
		for (int i = 0; i < quads; i++) {
			h = (h ^ q[i * 2]) * 0x100000001B3L;
			h = (h ^ canonWord(q[i * 2 + 1])) * 0x100000001B3L;
		}
		return h;
	}

	public static long quadHash(int[] data, int from, int count) {
		long h = 0x9E3779B97F4A7C15L;
		for (int i = from; i < from + count; i++) {
			h = (h ^ data[i]) * 0x100000001B3L;
		}
		return h;
	}

	/**
	 * harness: every shown node's meshes as one order-independent hash (node key and its sections' quad hashes), the
	 * number of nodes, and how many differ per level from an earlier dump ({@code previous}, may be null)
	 */
	public String meshHashForHarness(java.util.Map<Long, Long> previous, java.util.Map<Long, Long> now) {
		long sum = 0;
		int count = 0;
		for (LodNode n : nodes.values()) {
			if (!n.ready || n.slots == null || !n.wanted) {
				continue;
			}
			long h = n.key * 0x9E3779B97F4A7C15L;
			for (int sl : n.slots) {
				h = h * 31 + slotCanon[sl];
			}
			now.put(n.key, h);
			sum += h;
			count++;
		}
		int[] diff = new int[Levels.MAX_LEVELS];
		int compared = 0;
		if (previous != null) {
			for (var e : now.entrySet()) {
				Long p = previous.get(e.getKey());
				if (p != null) {
					compared++;
					if (!p.equals(e.getValue())) {
						diff[Levels.keyLevel(e.getKey())]++;
					}
				}
			}
		}
		return String.format(Locale.ROOT, "nodes %d hash %016x | compared %d, differing by level %s", count, sum, compared, java.util.Arrays.toString(diff));
	}

	/** harness: slots of the current draw list with the hash their quads had when uploaded */
	public long[] slotHashes() {
		return slotHash;
	}

	public IntArrayList drawSlotsForHarness() {
		return drawSlots;
	}

	public LodNode slotOwnerOf(int slot) {
		return slotOwner[slot];
	}
	private long lastVisSeq = -1, visOnSinceMs, drawSetGen;
	/** a node drawn this long with none of it visible counts as hidden (the zoom does not refine it) */
	private static final long HIDDEN_MS = 600;
	/** uploads only change the draw set a little: it is rebuilt at most every 25 ms for them */
	private boolean drawDirtyUploads;
	private long lastDrawSetNanos;
	/** R128 deferDrawSet: the draw set is worked out at the frame's end (drawSetAtFrameEnd); one made at all yet */
	private boolean deferringDraw, drawSetOnce;
	/** R128 deferUploads: this frame's uploads wait for drawSetAtFrameEnd */
	private boolean deferringUploads;
	/** fade-outs that ran their time while the draw set was deferred: shown fully faded out until it is made again */
	private final java.util.ArrayList<LodNode> fadeOutsDone = new java.util.ArrayList<>();

	/**
	 * Render thread, after the level's rendering was sent (LodHooks.afterLevel): the draw set for the next frame when
	 * deferDrawSet is on and something changed. Its uploads (the draw list) go through the staging ring as a frame of
	 * their own
	 */
	public void drawSetAtFrameEnd(LodRenderer r) {
		if (!deferringDraw || !EhConfig.get().deferDrawSet) {
			return;
		}
		boolean uploads = deferringUploads && (!done.isEmpty() || !pendingUpload.isEmpty());
		deferringUploads = false;
		if (!uploads && !drawDue()) {
			return;
		}
		long t0 = System.nanoTime();
		r.frameEndWork(() -> {
			if (uploads) {
				processResults(r, EhConfig.get());
				dev.extremehorizons.core.GpuMarks.markOnly(dev.extremehorizons.core.GpuMarks.FRAME_UPLOADS);
			}
			if (drawDue()) {
				drawDirty = false;
				drawDirtyUploads = false;
				lastDrawSetNanos = System.nanoTime();
				finishFadeOuts(r);
				computeDrawSet(r);
				drawSetOnce = true;
			}
		});
		lastDeferredDrawNanos = System.nanoTime() - t0;
	}

	private boolean drawDue() {
		return drawDirty || drawDirtyUploads && System.nanoTime() - lastDrawSetNanos > EhConfig.get().drawSetUploadMs * 1_000_000L;
	}

	/** harness: how long the last deferred draw set took */
	public static volatile long lastDeferredDrawNanos;

	private void finishFadeOuts(LodRenderer r) {
		for (int i = 0; i < fadeOutsDone.size(); i++) {
			LodNode n = fadeOutsDone.get(i);
			if (n.fadeMode != FADE_OUT || System.currentTimeMillis() - n.fadeStartMs < FADE_MS) {
				continue; // faded again meanwhile (setFade put it back in the fading list)
			}
			n.inDraw = false; // off screen now: no new fade-out for it next draw set
			n.fadeMode = 0;
			if (n.slots != null) {
				for (int s : n.slots) {
					r.setSectionFade(s, 0);
				}
			}
		}
		fadeOutsDone.clear();
	}
	private final org.joml.Vector3f forward = new org.joml.Vector3f();
	// surface structures: sites from the server's placement rules, exact tiles around them while standing still
	private final @Nullable StructureScout scout;
	/** the world's structures as part of the nodes (R86; null: none - no seed, a roofed dimension, switched off) */
	private final dev.extremehorizons.gen.structure.@Nullable StructureLayer structures;
	/** R125: the world's own trees in the finest rings (null: hashed trees everywhere) */
	private final dev.extremehorizons.gen.structure.@Nullable TreeLayer treeLayer;
	private final ExecutorService scoutPool;
	/** structure stamps: their own threads, so they never wait behind a queue of exact tiles */
	private final ExecutorService stampPool;
	private final java.util.concurrent.atomic.AtomicBoolean scoutBusy = new java.util.concurrent.atomic.AtomicBoolean();
	private final AtomicInteger structureInFlight = new AtomicInteger();
	private volatile @Nullable List<StructureScout.Site> structureSites;
	private int scanCx = Integer.MIN_VALUE / 2, scanCz = Integer.MIN_VALUE / 2;
	/** where the centre of a zoomed view meets the terrain (from the applied zoom plan; render thread) */
	private double focusX, focusZ, focusDist = -1;
	/** zoom-only nodes kept after zooming out while the arena is below this fill */
	private static final double LINGER_MAX_FILL = 0.8;
	private static final long LINGER_MS = 20_000;

	private int[] origins = new int[0];
	private int quality = -1;
	private int lodChunks = -1;
	private boolean drawDirty = true;
	private volatile double camX, camY, camZ;
	private volatile float lookX, lookZ;
	private long frame;
	private final IntArrayList drawSlots = new IntArrayList();
	/** R149: dark walls where caves meet the loaded chunks' edge */
	private final EdgeWalls edgeWalls = new EdgeWalls();

	public String edgeWallStats() {
		return edgeWalls.stats();
	}
	private final ObjectArrayList<LodNode> drawNodes = new ObjectArrayList<>();

	// stats
	private final AtomicLong builtNodes = new AtomicLong();
	/** nodes shown from the world's saved LODs */
	private final AtomicLong loadedNodes = new AtomicLong();
	private final AtomicLong buildNanos = new AtomicLong();
	private long uploadedQuads;
	private long startNanos = System.nanoTime();
	private long firstIdleNanos = 0;
	private int lastDrawNodes;
	/**
	 * Incremental draw set: per root node (rootLevel) the nodes drawn under it. Only the roots whose nodes changed
	 * (built, uploaded, wanted or not any more, a fade ended) are covered again; walking the whole tree (~20k nodes at
	 * quality 48) took the render thread 6-11 ms, up to 40 times a second while the LODs streamed in
	 */
	private final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<RootDraw> rootDraw = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();

	/** a root's part of the draw set: its nodes and their sections (so a draw set copies arrays, not walks nodes) */
	private static final class RootDraw {
		final ObjectArrayList<LodNode> nodes = new ObjectArrayList<>();
		final it.unimi.dsi.fastutil.longs.LongArrayList keys = new it.unimi.dsi.fastutil.longs.LongArrayList();
		int[] slots = new int[0];
		int slotCount;
		/** R152: nodes.get(i).slots as it was when covered (the draw set copies these: reading them off ~20k nodes, one
		 * cache miss each, was 0.9 ms of every draw set while flying) */
		int[][] slotArrays = new int[0][];
		/** the cells drawn last time and the nodes drawn outside them (above CELL_LEVEL); valid when cellInfo */
		final ObjectArrayList<CellDraw> cellsDrawn = new ObjectArrayList<>();
		final ObjectArrayList<LodNode> upper = new ObjectArrayList<>();
		boolean cellInfo;
	}

	private long drawStamp;
	/** harness: why built nodes were built again (bits of dirtyWhy), and how often */
	public static final String[] REBUILD_WHY = {"forest/lakes", "plants", "real chunks", "learned biome", "caves", "deep up", "stale save"};
	public final long[] rebuilds = new long[REBUILD_WHY.length];
	private final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap dirtyWhy = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();

	private void why(long key, int bit) {
		dirtyWhy.put(key, dirtyWhy.get(key) | (1 << bit));
	}
	/** the drawn nodes' keys, in drawNodes' order (a scan over them touches no node: VanillaCoverage) */
	private final it.unimi.dsi.fastutil.longs.LongArrayList drawKeys = new it.unimi.dsi.fastutil.longs.LongArrayList();

	/** render thread: drawKeys().getLong(i) is drawnNodes().get(i)'s key */
	public it.unimi.dsi.fastutil.longs.LongArrayList drawKeys() {
		return drawKeys;
	}
	/** nodes no longer wanted (eviction looks at these only, plus a sweep over every node now and then) */
	private final ObjectArrayList<LodNode> evictList = new ObjectArrayList<>();
	private long lastSweepMs;
	/** the backstop sweep's copy of the node map and how far it got */
	private final ObjectArrayList<LodNode> sweepNodes = new ObjectArrayList<>();
	private int sweepAt;

	private void listForEviction(LodNode n) {
		if (!n.evictListed) {
			n.evictListed = true;
			evictList.add(n);
		}
	}

	/** render thread: root (rl, x, z) covered again; its old nodes not drawn any more leave the draw set */
	private void coverRoot(RootDraw rd, int rl, int x, int z, long nowMs, boolean full) {
		boolean cellsUsable = !cellsOff && !(zoomActive && !zoomAdaptive) && EhConfig.get().incrementalDraw;
		if (cellsUsable && !full && rd.cellInfo) {
			coverRootCells(rd, rl, x, z, nowMs);
			return;
		}
		int mark = drawNodes.size();
		segStart.clear();
		segCell.clear();
		recomputedCells.clear();
		recomputedBlocks.clear();
		recordSegs = cellsUsable;
		cover(rl, x, z);
		recordSegs = false;
		long stamp = ++drawStamp;
		int sc = 0;
		for (int i = mark; i < drawNodes.size(); i++) {
			LodNode n = drawNodes.get(i);
			n.drawStamp = stamp;
			if (!n.inDraw) {
				n.inDraw = true;
				n.drawnSinceMs = nowMs;
			}
			if (n.slots != null) {
				sc += n.slots.length;
			}
		}
		for (int i = 0; i < rd.nodes.size(); i++) {
			LodNode n = rd.nodes.get(i);
			if (n.drawStamp != stamp) {
				n.inDraw = false;
			}
		}
		rd.nodes.clear();
		rd.keys.clear();
		if (rd.slots.length < sc) {
			rd.slots = new int[sc + (sc >> 2)];
		}
		int cnt = drawNodes.size() - mark;
		if (rd.slotArrays.length < cnt) {
			rd.slotArrays = new int[cnt + (cnt >> 2)][];
		} else {
			java.util.Arrays.fill(rd.slotArrays, cnt, rd.slotArrays.length, null); // (no stale meshes held)
		}
		int p = 0;
		for (int i = mark; i < drawNodes.size(); i++) {
			LodNode n = drawNodes.get(i);
			rd.slotArrays[i - mark] = n.slots;
			rd.nodes.add(n);
			rd.keys.add(n.key);
			if (n.slots != null) {
				System.arraycopy(n.slots, 0, rd.slots, p, n.slots.length);
				p += n.slots.length;
			}
		}
		rd.slotCount = p;
		for (int i = 0; i < recomputedCells.size(); i++) {
			CellDraw c = recomputedCells.get(i);
			c.recomputed = false;
			c.old.clear();
			c.inSet = false;
		}
		recomputedCells.clear();
		for (int i = 0; i < recomputedBlocks.size(); i++) {
			BlockDraw b = recomputedBlocks.get(i);
			b.recomputed = false;
			setSubs(b.oldSubs, false);
			b.oldSubs.clear();
			b.oldUpper.clear();
			setSubs(b.subs, false);
			b.inSet = false;
		}
		recomputedBlocks.clear();
		for (int i = 0; i < rd.cellsDrawn.size(); i++) {
			CellDraw c = rd.cellsDrawn.get(i);
			c.inSet = false;
			if (c instanceof BlockDraw b) {
				setSubs(b.subs, false);
			}
		}
		rd.cellsDrawn.clear();
		rd.upper.clear();
		rd.cellInfo = cellsUsable;
		if (cellsUsable) {
			int seg = 0;
			for (int i = mark; i < drawNodes.size();) {
				if (seg < segStart.size() && segStart.getInt(seg) == i) {
					CellDraw c = segCell.get(seg++);
					c.inSet = true;
					if (c instanceof BlockDraw b) {
						setSubs(b.subs, true);
					}
					rd.cellsDrawn.add(c);
					i += c.nodes.size();
				} else {
					rd.upper.add(drawNodes.get(i++));
				}
			}
		}
		segStart.clear();
		segCell.clear();
	}

	private static void setSubs(ObjectArrayList<CellDraw> subs, boolean inSet) {
		for (int k = 0; k < subs.size(); k++) {
			subs.get(k).inSet = inSet;
		}
	}

	/**
	 * A root covered again with its cells: the cells that did not change are copied as they are (nodes, keys, sections),
	 * only the nodes of changed cells and above the cells are walked. At detail 64 a near root holds ~20k nodes: walking
	 * them all for every dirty root was 5-7 ms frames while flying. P3: the same one level up - the blocks that did not
	 * change are copied whole, a changed one walks its nodes above its cells
	 */
	private void coverRootCells(RootDraw rd, int rl, int x, int z, long nowMs) {
		int mark = drawNodes.size();
		segStart.clear();
		segCell.clear();
		recomputedCells.clear();
		recomputedBlocks.clear();
		recordSegs = true;
		cover(rl, x, z);
		recordSegs = false;
		long stamp = ++drawStamp;
		int end = drawNodes.size();
		// A: what is drawn now and was not (nodes above the cells and blocks, cells and blocks new to the set or
		// recomputed, and within those their cells new to the set or recomputed): stamped, flags on
		ObjectArrayList<LodNode> upperNow = new ObjectArrayList<>();
		int seg = 0, sc = 0;
		for (int i = mark; i < end;) {
			if (seg < segStart.size() && segStart.getInt(seg) == i) {
				CellDraw c = segCell.get(seg++);
				c.visit = stamp;
				if (c instanceof BlockDraw b) {
					if (!b.inSet || b.recomputed) {
						b.settled = true;
						for (int k = 0; k < b.subs.size(); k++) {
							CellDraw s = b.subs.get(k);
							s.visit = stamp;
							if (!s.inSet || s.recomputed) {
								stampOn(s.nodes, stamp, nowMs);
							}
						}
						stampOn(b.upper, stamp, nowMs);
					}
					blockArrays(b);
				} else {
					if (!c.inSet || c.recomputed) {
						stampOn(c.nodes, stamp, nowMs);
					}
					cellArrays(c);
				}
				sc += c.slotCount;
				i += c.nodes.size();
			} else {
				LodNode n = drawNodes.get(i++);
				upperNow.add(n);
				n.drawStamp = stamp;
				if (!n.inDraw) {
					n.inDraw = true;
					n.drawnSinceMs = nowMs;
				}
				if (n.slots != null) {
					sc += n.slots.length;
				}
			}
		}
		// B: what was drawn and is not any more: the old nodes above the cells and blocks, recomputed cells' old nodes,
		// recomputed blocks' old nodes and cells, cells and blocks left out
		stampOff(rd.upper, stamp);
		for (int i = 0; i < recomputedCells.size(); i++) {
			CellDraw c = recomputedCells.get(i);
			if (c.inSet) {
				stampOff(c.old, stamp);
			}
			c.old.clear();
			c.recomputed = false;
			if (c.visit != stamp) {
				c.inSet = false; // recomputed, then left out (its parent is drawn instead)
			}
		}
		recomputedCells.clear();
		for (int i = 0; i < recomputedBlocks.size(); i++) {
			BlockDraw b = recomputedBlocks.get(i);
			if (b.inSet) {
				stampOff(b.oldUpper, stamp);
				for (int k = 0; k < b.oldSubs.size(); k++) {
					CellDraw s = b.oldSubs.get(k);
					if (s.visit != stamp && s.inSet) {
						stampOff(s.nodes, stamp);
						s.inSet = false;
					}
				}
			}
			b.oldSubs.clear();
			b.oldUpper.clear();
			b.recomputed = false;
			if (b.visit != stamp) {
				b.inSet = false;
			}
		}
		recomputedBlocks.clear();
		for (int i = 0; i < rd.cellsDrawn.size(); i++) {
			CellDraw c = rd.cellsDrawn.get(i);
			if (c.visit != stamp && c.inSet) {
				leaveSet(c, stamp);
			}
		}
		// the root's arrays: whole cells and blocks copied, the nodes above them one by one
		rd.cellsDrawn.clear();
		rd.upper.clear();
		rd.upper.addAll(upperNow);
		rd.nodes.clear();
		for (int i = mark; i < end; i++) {
			rd.nodes.add(drawNodes.get(i)); // (no elements(): a fastutil list's array is an Object[])
		}
		rd.keys.clear();
		if (rd.slots.length < sc) {
			rd.slots = new int[sc + (sc >> 2)];
		}
		int cnt = end - mark;
		if (rd.slotArrays.length < cnt) {
			rd.slotArrays = new int[cnt + (cnt >> 2)][];
		} else {
			java.util.Arrays.fill(rd.slotArrays, cnt, rd.slotArrays.length, null);
		}
		int p = 0;
		seg = 0;
		for (int i = mark; i < end;) {
			if (seg < segStart.size() && segStart.getInt(seg) == i) {
				CellDraw c = segCell.get(seg++);
				c.inSet = true;
				if (c instanceof BlockDraw b && b.settled) {
					b.settled = false;
					setSubs(b.subs, true);
				}
				rd.cellsDrawn.add(c);
				rd.keys.addElements(rd.keys.size(), c.keys.elements(), 0, c.keys.size());
				System.arraycopy(c.slotArrays, 0, rd.slotArrays, i - mark, c.nodes.size());
				System.arraycopy(c.slots, 0, rd.slots, p, c.slotCount);
				p += c.slotCount;
				i += c.nodes.size();
			} else {
				rd.slotArrays[i - mark] = drawNodes.get(i).slots;
				LodNode n = drawNodes.get(i++);
				rd.keys.add(n.key);
				if (n.slots != null) {
					System.arraycopy(n.slots, 0, rd.slots, p, n.slots.length);
					p += n.slots.length;
				}
			}
		}
		rd.slotCount = p;
		segStart.clear();
		segCell.clear();
	}

	/** render thread: a root leaves the view; its nodes leave the draw set */
	private void dropRoot(RootDraw rd) {
		for (int i = 0; i < rd.nodes.size(); i++) {
			LodNode n = rd.nodes.get(i);
			n.inDraw = false;
			if (n.level <= CELL_LEVEL) {
				int c = CELL_LEVEL - n.level;
				cells.remove(Levels.nodeKey(CELL_LEVEL, n.x >> c, n.z >> c)); // its nodes may be evicted now
			}
			if (n.level <= BLOCK_LEVEL) {
				int b = BLOCK_LEVEL - n.level;
				blocks.remove(Levels.nodeKey(BLOCK_LEVEL, n.x >> b, n.z >> b));
			}
		}
	}
	private final LongOpenHashSet dirtyRoots = new LongOpenHashSet();
	/** every root again next draw set */
	private boolean coverAll = true;
	private boolean zoomWasActive;
	private int rootDrawLevel = -1, rootX0, rootZ0, rootX1, rootZ1;
	private long lastEvictMs;
	/** harness: roots covered again / kept, draw sets checked against a whole one and how many differed */
	public long rootsCovered, rootsKept, drawChecks, drawCheckDiffs;
	/** harness (debugDrawCheck): draw sets whose copied slot arrays were checked against the nodes', and how many differed */
	public long slotArrayChecks, slotArrayDiffs;
	/** harness: draw set parts, total and worst ns: cover, slots + upload, retired meshes freed, eviction */
	public final long[] drawPartNs = new long[4], drawPartMax = new long[4];

	private long lastSlowLogMs;

	/** the slow-path notes go to the log at most every 10 s (a driver stall could fill it) */
	private boolean slowLogOk() {
		long now = System.currentTimeMillis();
		if (now - lastSlowLogMs < 10_000) {
			return false;
		}
		lastSlowLogMs = now;
		return true;
	}

	private long drawPart(int i, long t0) {
		long t = System.nanoTime(), d = t - t0;
		drawPartNs[i] += d;
		drawPartMax[i] = Math.max(drawPartMax[i], d);
		return t;
	}

	/** render thread: node {@code key}'s part of the draw set may have changed */
	private void markDrawDirty(long key) {
		int l = Levels.keyLevel(key);
		if (l > rootLevel) {
			coverAll = true;
		} else {
			int d = rootLevel - l;
			dirtyRoots.add(Levels.nodeKey(rootLevel, Levels.keyX(key) >> d, Levels.keyZ(key) >> d));
			if (l <= CELL_LEVEL) {
				int c = CELL_LEVEL - l;
				dirtyCells.add(Levels.nodeKey(CELL_LEVEL, Levels.keyX(key) >> c, Levels.keyZ(key) >> c));
			}
			if (l <= BLOCK_LEVEL && rootLevel >= BLOCK_LEVEL) {
				int b = BLOCK_LEVEL - l;
				dirtyBlocks.add(Levels.nodeKey(BLOCK_LEVEL, Levels.keyX(key) >> b, Levels.keyZ(key) >> b));
			}
		}
	}

	/**
	 * Within a root that is covered again, the subtrees at CELL_LEVEL whose nodes did not change are taken as they were:
	 * a root is 32k blocks, the near rings sit in one to four of them, and real chunks streaming in (explored land)
	 * had most of the tree covered again every draw set - 5-7 ms frames
	 */
	private static final int CELL_LEVEL = 4;

	private static class CellDraw {
		ObjectArrayList<LodNode> nodes = new ObjectArrayList<>();
		boolean result;
		/** its nodes' keys and sections, in order (a root drawn again copies these, it does not walk the nodes) */
		final it.unimi.dsi.fastutil.longs.LongArrayList keys = new it.unimi.dsi.fastutil.longs.LongArrayList();
		int[] slots = new int[0];
		int slotCount;
		/** its nodes' slots arrays, in node order (R152) */
		int[][] slotArrays = new int[0][];
		boolean arrays;
		/** the nodes before this root pass recomputed it (their drawn flags are settled after the pass) */
		ObjectArrayList<LodNode> old = new ObjectArrayList<>();
		boolean recomputed;
		/** its nodes are in the draw set (drawn flags set) */
		boolean inSet;
		long visit;
	}

	/**
	 * P3: a block - the cover of a node at BLOCK_LEVEL kept like a cell, with the cells in it. Flying at detail 64 the
	 * near roots were dirty in nearly every draw set (nodes of levels 5-8 built as the rings move) and each one walked
	 * its ~2-3k nodes above the cells again: 4-6 ms. A block is walked again only when something under it changed
	 */
	private static final class BlockDraw extends CellDraw {
		/** the cells in its run, where each starts in it, and its nodes outside them (in run order) */
		ObjectArrayList<CellDraw> subs = new ObjectArrayList<>();
		final it.unimi.dsi.fastutil.ints.IntArrayList subPos = new it.unimi.dsi.fastutil.ints.IntArrayList();
		ObjectArrayList<LodNode> upper = new ObjectArrayList<>();
		/** the cells and nodes it had before this root pass recomputed it (their flags are settled after the pass) */
		ObjectArrayList<CellDraw> oldSubs = new ObjectArrayList<>();
		ObjectArrayList<LodNode> oldUpper = new ObjectArrayList<>();
		/** its flags were set in this root pass (its cells go in the set with it) */
		boolean settled;
	}

	private static final int BLOCK_LEVEL = 7;
	private final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<BlockDraw> blocks = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
	private final LongOpenHashSet dirtyBlocks = new LongOpenHashSet();
	private final ObjectArrayList<BlockDraw> recomputedBlocks = new ObjectArrayList<>();
	/** a block's cell runs are recorded here while it is walked (the root's list gets the block as one run) */
	private final it.unimi.dsi.fastutil.ints.IntArrayList blockSegStart = new it.unimi.dsi.fastutil.ints.IntArrayList();
	private final ObjectArrayList<CellDraw> blockSegCell = new ObjectArrayList<>();
	public long blocksReused, blocksCovered;

	private static void stampOn(ObjectArrayList<LodNode> list, long stamp, long nowMs) {
		for (int k = 0; k < list.size(); k++) {
			LodNode n = list.get(k);
			n.drawStamp = stamp;
			if (!n.inDraw) {
				n.inDraw = true;
				n.drawnSinceMs = nowMs;
			}
		}
	}

	private static void stampOff(ObjectArrayList<LodNode> list, long stamp) {
		for (int k = 0; k < list.size(); k++) {
			LodNode n = list.get(k);
			if (n.drawStamp != stamp) {
				n.inDraw = false;
			}
		}
	}

	/** a cell or block of the last draw set left out of this one: its nodes not drawn now leave the set */
	private static void leaveSet(CellDraw c, long stamp) {
		if (c instanceof BlockDraw b) {
			for (int k = 0; k < b.subs.size(); k++) {
				CellDraw s = b.subs.get(k);
				if (s.inSet) {
					stampOff(s.nodes, stamp);
					s.inSet = false;
				}
			}
			stampOff(b.upper, stamp);
		} else {
			stampOff(c.nodes, stamp);
		}
		c.inSet = false;
	}

	/** a block's keys and sections in node order (its cells' copied whole) */
	private static void blockArrays(BlockDraw b) {
		if (b.arrays) {
			return;
		}
		int cnt = b.nodes.size(), sc = 0;
		for (int k = 0; k < b.subs.size(); k++) {
			CellDraw c = b.subs.get(k);
			cellArrays(c);
			sc += c.slotCount;
		}
		for (int k = 0; k < b.upper.size(); k++) {
			int[] ns = b.upper.get(k).slots;
			if (ns != null) {
				sc += ns.length;
			}
		}
		b.keys.clear();
		if (b.slotArrays.length < cnt) {
			b.slotArrays = new int[cnt + (cnt >> 2)][];
		} else {
			java.util.Arrays.fill(b.slotArrays, cnt, b.slotArrays.length, null);
		}
		if (b.slots.length < sc) {
			b.slots = new int[sc + (sc >> 2)];
		}
		int p = 0, seg = 0;
		for (int i = 0; i < cnt;) {
			if (seg < b.subs.size() && b.subPos.getInt(seg) == i) {
				CellDraw c = b.subs.get(seg++);
				int m = c.nodes.size();
				b.keys.addElements(b.keys.size(), c.keys.elements(), 0, c.keys.size());
				System.arraycopy(c.slotArrays, 0, b.slotArrays, i, m);
				System.arraycopy(c.slots, 0, b.slots, p, c.slotCount);
				p += c.slotCount;
				i += m;
			} else {
				LodNode n = b.nodes.get(i);
				b.keys.add(n.key);
				b.slotArrays[i] = n.slots;
				if (n.slots != null) {
					System.arraycopy(n.slots, 0, b.slots, p, n.slots.length);
					p += n.slots.length;
				}
				i++;
			}
		}
		b.slotCount = p;
		b.arrays = true;
	}

	/** while a root is covered with cells: the runs of drawNodes that are whole cells (start index, cell) */
	private it.unimi.dsi.fastutil.ints.IntArrayList segStart = new it.unimi.dsi.fastutil.ints.IntArrayList();
	private ObjectArrayList<CellDraw> segCell = new ObjectArrayList<>();
	private final ObjectArrayList<CellDraw> recomputedCells = new ObjectArrayList<>();
	private boolean recordSegs;

	/** a cell's keys and sections in node order (once per change of the cell) */
	private static void cellArrays(CellDraw c) {
		if (c.arrays) {
			return;
		}
		c.keys.clear();
		int sc = 0;
		if (c.slotArrays.length < c.nodes.size()) {
			c.slotArrays = new int[c.nodes.size() + (c.nodes.size() >> 2)][];
		}
		for (int i = 0; i < c.nodes.size(); i++) {
			LodNode n = c.nodes.get(i);
			c.keys.add(n.key);
			c.slotArrays[i] = n.slots;
			if (n.slots != null) {
				sc += n.slots.length;
			}
		}
		java.util.Arrays.fill(c.slotArrays, c.nodes.size(), c.slotArrays.length, null);
		if (c.slots.length < sc) {
			c.slots = new int[sc + (sc >> 2)];
		}
		int p = 0;
		for (int i = 0; i < c.nodes.size(); i++) {
			int[] ns = c.nodes.get(i).slots;
			if (ns != null) {
				System.arraycopy(ns, 0, c.slots, p, ns.length);
				p += ns.length;
			}
		}
		c.slotCount = p;
		c.arrays = true;
	}

	/** drawNodes back to mark, and the cell runs recorded after it */
	private void truncate(int mark) {
		drawNodes.size(mark);
		while (!segStart.isEmpty() && segStart.getInt(segStart.size() - 1) >= mark) {
			segStart.removeInt(segStart.size() - 1);
			segCell.remove(segCell.size() - 1);
		}
	}

	private final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<CellDraw> cells = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
	private final LongOpenHashSet dirtyCells = new LongOpenHashSet();
	/** the cells are not used (a whole draw set, the debug check) */
	private boolean cellsOff;
	public long cellsReused, cellsCovered;
	private int lastDrawSections;

	private LodManager(ClientLevel level, @Nullable SeedContext seed, dev.extremehorizons.gen.@Nullable NodeSource source, @Nullable ExactGenerator exact,
		boolean bigGlobe) {
		this.level = level;
		this.seed = seed;
		this.source = source;
		this.bigGlobe = bigGlobe;
		this.exact = exact;
		this.learning = exact != null ? new dev.extremehorizons.gen.exact.BiomeLearning(EhConfig.get().ingestChunks ? dataDir(level) : null) : null;
		if (exact != null) {
			exact.learning = learning;
		}
		if (seed != null) {
			seed.learning = learning;
		}
		if (source != null) {
			source.setLearning(learning);
		}
		this.exactPool = Executors.newFixedThreadPool(EhConfig.get().exactThreads, r -> {
			Thread t = new Thread(r, "EH Exact");
			t.setDaemon(true);
			t.setPriority(Thread.MIN_PRIORITY + 1);
			return t;
		});
		if (EhConfig.get().ingestChunks) {
			this.store = new RealStore(dataDir(level));
			if (exact != null && exact.wholeHeight()) {
				this.store.forgetPredicted("whole-tiles-1");
			}
			if (level.dimension() == net.minecraft.world.level.Level.END) {
				// stored before chorus plants were kept (their stems were air to the LODs): taken again
				this.store.forgetAll("chorus-1");
			}
		} else {
			this.store = null;
		}
		// with the seed, real data refines the near levels; without it (multiplayer) it is all there is
		boolean generated = seed != null || source != null;
		this.realMaxLevel = generated ? 4 : Levels.MAX_LEVELS;
		LodCache c = null;
		if (EhConfig.get().saveLods && (generated || store != null)) {
			try {
				// the End's saves from before R82 hold the void clouds' cave caps (huge flat walls): cleared, not shown while
				// they are built again (";end=1" is part of the key there)
				boolean end = !level.dimensionType().hasCeiling() && RealOverlay.noCaveLine(level);
				// structures in the nodes (R86): seed worlds without a roof only, and only their levels 0-5 changed
				boolean structs = seed != null && !level.dimensionType().hasCeiling() && EhConfig.get().structureLayer;
				// (";end=2": R89 - islands were blocks of stone down to the floor wherever exact generation had been)
				c = new LodCache(dataDir(level).resolve("lod"), cacheKey(generated) + (end ? ";end=2" : ""), level.dimensionType().hasCeiling() ? LOD_OUTPUT_ROOF
					: end ? (structs ? LOD_OUTPUT_END_STRUCTURES : LOD_OUTPUT_END) : structs ? LOD_OUTPUT_STRUCTURES : LOD_OUTPUT, LOD_OUTPUT_SAME_AS,
					olderOutputs(structs));
			} catch (java.io.IOException e) {
				ExtremeHorizons.LOG.warn("saved LODs unavailable", e);
			}
		}
		this.cache = c;
		this.ingestPool = Executors.newFixedThreadPool(2, r -> {
			Thread t = new Thread(r, "EH Ingest");
			t.setDaemon(true);
			t.setPriority(Thread.MIN_PRIORITY + 1);
			return t;
		});
		this.structures = exact != null && seed != null && !seed.hasCeiling && EhConfig.get().structureLayer
			? new dev.extremehorizons.gen.structure.StructureLayer(exact.level(), seed) : null;
		this.scout = exact != null && seed != null && structures == null ? new StructureScout(exact.level(), seed) : null;
		this.treeLayer = exact != null && seed != null && !seed.hasCeiling && !seed.floatingIslands && EhConfig.get().exactTrees && EhConfig.get().trees
			? new dev.extremehorizons.gen.structure.TreeLayer(exact.level(), seed) : null;
		// R152: the LOD terrain's ground of a biome from chunks decorated as the trees are (surface features included)
		dev.extremehorizons.gen.RuleGround.tops = treeLayer == null ? null : treeLayer::sampleTops;
		this.scoutPool = Executors.newSingleThreadExecutor(r -> {
			Thread t = new Thread(r, "EH Structure scout");
			t.setDaemon(true);
			t.setPriority(Thread.MIN_PRIORITY + 1);
			return t;
		});
		this.stampPool = Executors.newFixedThreadPool(2, r -> {
			Thread t = new Thread(r, "EH Structure stamp");
			t.setDaemon(true);
			t.setPriority(Thread.MIN_PRIORITY + 1);
			return t;
		});
		this.sortPool = Executors.newSingleThreadExecutor(r -> {
			Thread t = new Thread(r, "EH Sort");
			t.setDaemon(true);
			return t;
		});
		this.ringPool = Executors.newSingleThreadExecutor(r -> {
			Thread t = new Thread(r, "EH Rings");
			t.setDaemon(true);
			return t;
		});
		this.zoomPool = Executors.newSingleThreadExecutor(r -> {
			Thread t = new Thread(r, "EH Zoom plan");
			t.setDaemon(true);
			return t;
		});
		int threads = EhConfig.get().threads;
		for (int i = 0; i < threads; i++) {
			Thread t = new Thread(this::workerLoop, "EH Worker " + i);
			t.setDaemon(true);
			t.setPriority(Thread.MIN_PRIORITY + 1);
			t.start();
			workers.add(t);
		}
	}

	/** R135: the LOD distance used this frame (visibleChunks), for the fog */
	public static volatile int effectiveChunks;

	/**
	 * R135: the LOD distance, at most as far as anything can be seen from the camera's height. Terrain at distance d
	 * lies within (height + relief) / d radians of the horizon: past (height + 512) / (one pixel's angle) the whole
	 * world is in the horizon's row of pixels. From the ground the whole world's levels (millions of blocks out, under
	 * a pixel tall) cost a quarter of the frame rate and showed nothing; from high up they are the view. Four times
	 * that distance (zoom, a margin), rounded up to a power of two (no re-planning for every block flown up); never below
	 * 2^17 chunks (what the menu offered before R135).
	 */
	private int visibleChunks(EhConfig cfg, int chunks) {
		if (!cfg.heightLimitedDistance || chunks <= (1 << 17)) {
			return chunks;
		}
		Minecraft mc = Minecraft.getInstance();
		int sea = level != null ? level.getSeaLevel() : 63;
		double h = Math.max(0, camY - sea) + 512;
		int screenH = Math.max(1, mc.getWindow().getHeight());
		double pixel = 2 * Math.tan(Math.toRadians(mc.options.fov().get()) / 2) / screenH;
		double blocks = h / pixel * 4;
		long vis = Long.highestOneBit(Math.max(1L, (long) Math.ceil(blocks / 16)) - 1) << 1;
		return (int) Math.min(chunks, Math.max(1L << 17, vis));
	}

	public static LodManager get() {
		return current;
	}

	/** client level changed (join, leave, dimension change) */
	public static synchronized void onLevelChange(@Nullable ClientLevel level) {
		LodManager old = current;
		current = null;
		if (old != null) {
			old.close();
		}
		if (level == null || !EhConfig.get().enabled) {
			return;
		}
		SeedContext seed = null;
		dev.extremehorizons.gen.NodeSource source = null;
		ExactGenerator exact = null;
		boolean bigGlobeLevel = false;
		Minecraft mc = Minecraft.getInstance();
		if (mc.getSingleplayerServer() != null) {
			ServerLevel sl = mc.getSingleplayerServer().getLevel(level.dimension());
			if (sl != null) {
				boolean bigGlobe = dev.extremehorizons.compat.bigglobe.BigGlobeCompat.isBigGlobe(sl);
				bigGlobeLevel = bigGlobe;
				if (EhConfig.get().seedGeneration) {
					seed = SeedContext.create(sl);
					if (seed == null) {
						source = dev.extremehorizons.compat.bigglobe.BigGlobeCompat.source(sl);
						if (source == null) {
							source = dev.extremehorizons.gen.FlatSource.create(sl); // superflat: its layers (R106)
						}
					}
				}
				// not in Big Globe worlds: generating its 2048-tall chunks privately (8 threads, ~19 s per tile each) took
				// the CPU from the render thread - Bliss at a 60 cap: 19 late frames per 25 s standing, 0 without. Its
				// trees come from BigGlobeTrees (its own tree rule) instead
				exact = bigGlobe ? null : new ExactGenerator(sl, seed != null ? seed : SeedContext.create(sl));
			}
		}
		// Big Globe colours by position: real chunks of its levels get its colour scripts' tints (-1 elsewhere)
		dev.extremehorizons.ingest.ChunkIngestor.tints = dev.extremehorizons.compat.bigglobe.BigGlobeCompat.tints(level.dimension());
		current = new LodManager(level, seed, source, exact, bigGlobeLevel);
		ExtremeHorizons.LOG.info("LOD world started for {} (seed generation {})", level.dimension().identifier(),
			seed != null ? "on" : source != null ? source.name() : "off");
	}

	/** harness: a node as predicted (seed generation or the world's own NodeSource), no real data over it; false: neither */
	public boolean predict(int lvl, int nx, int nz, NodeVolume vol) {
		if (seed != null) {
			boolean xt = lvl <= exactTreeTop();
			SeedNodeGenerator.generate(seed, lvl, nx, nz, vol, xt);
			if (xt) {
				treeLayer.apply(vol, SeedNodeGenerator.scratch().topVoxel(), SeedNodeGenerator.scratch().biome());
			}
			if (structures != null) {
				structures.apply(vol, SeedNodeGenerator.scratch().topVoxel(), SeedNodeGenerator.scratch().biome());
			}
			return true;
		}
		if (source != null) {
			source.generate(lvl, nx, nz, vol);
			return true;
		}
		return false;
	}

	public ClientLevel level() {
		return level;
	}

	/** the server may pregenerate the band around the player for this world (not in Big Globe ones unless asked) */
	public boolean pregenAllowed() {
		return !bigGlobe || EhConfig.get().pregenBigGlobe;
	}

	private void close() {
		running = false;
		queue.clear();
		ingestPool.shutdownNow();
		// never interrupted: the threads that run the game's own world generation code (exact tiles, structures). A
		// structure template is read from the game's jar through one file channel shared by every thread, and Java
		// closes a channel for good when a thread is interrupted inside a read of it - seen: a worker interrupted while
		// it loaded a village piece, and from then on "Couldn't load structure ..." for every template not loaded
		// yet, on the server's own world generation threads too (real structures with pieces missing). Their tasks
		// check `running` and end by themselves
		exactPool.shutdown();
		zoomPool.shutdownNow();
		sortPool.shutdownNow();
		ringPool.shutdownNow();
		scoutPool.shutdown();
		stampPool.shutdown();
		if (structures != null) {
			structures.close();
		}
		dev.extremehorizons.gen.RuleGround.tops = null;
		if (treeLayer != null) {
			treeLayer.close();
		}
		nodeRanges.clear();
		nodeBands.clear();
		if (store != null) {
			store.close();
		}
		if (cache != null) {
			cache.close();
		}
		// (the workers are not interrupted either - they place structures: they leave their loop within a poll, 250 ms)
		LodRenderer r = LodRenderer.getIfCreated();
		if (r != null) {
			freeRetired(r);
			for (LodNode n : nodes.values()) {
				release(r, n);
			}
			r.setDrawList(new IntArrayList());
		}
		nodes.clear();
	}

	// ------------------------------------------------------------------ workers

	private record Task(LodNode node, int generation, double priority) implements Comparable<Task> {
		@Override
		public int compareTo(Task o) {
			return Double.compare(priority, o.priority);
		}
	}

	/**
	 * The workers' priority queue. Re-sorting is one lock acquisition and an O(n) heapify; draining a
	 * PriorityBlockingQueue and adding thousands of tasks back one by one, while 16 workers contended for its lock,
	 * cost the render thread several milliseconds whenever the LOD rings shifted.
	 */
	private static final class WorkQueue {
		private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
		private java.util.PriorityQueue<Task> heap = new java.util.PriorityQueue<>(4096);
		/**
		 * tasks the render thread adds, moved into the heap by the workers: adding never waits for the heap lock (with
		 * 22 workers polling, the render thread used to queue behind them for milliseconds while the rings moved)
		 */
		private final ConcurrentLinkedQueue<Task> incoming = new ConcurrentLinkedQueue<>();
		/** one permit per task added (a worker may find nothing when tasks were dropped meanwhile) */
		private final java.util.concurrent.Semaphore available = new java.util.concurrent.Semaphore(0);

		void add(Task t) {
			incoming.add(t);
			available.release();
		}

		/** roughly: tasks waiting (no lock) */
		int size() {
			return available.availablePermits();
		}

		/** harness: the waiting tasks (a copy, under the lock) */
		List<Task> snapshot() {
			lock.lock();
			try {
				drain();
				return new ArrayList<>(heap);
			} finally {
				lock.unlock();
			}
		}

		Task poll(long timeout, TimeUnit unit) throws InterruptedException {
			if (!available.tryAcquire(timeout, unit)) {
				return null;
			}
			lock.lockInterruptibly();
			try {
				drain();
				return heap.poll();
			} finally {
				lock.unlock();
			}
		}

		private void drain() {
			Task t;
			while ((t = incoming.poll()) != null) {
				heap.add(t);
			}
		}

		void clear() {
			lock.lock();
			try {
				incoming.clear();
				heap.clear();
				available.drainPermits();
			} finally {
				lock.unlock();
			}
		}

		/** replaces every task with {@code fn(task)} (null drops it) and rebuilds the heap; returns how many were dropped */
		int rebuild(java.util.function.Function<Task, Task> fn) {
			lock.lock();
			try {
				drain();
				List<Task> keep = new ArrayList<>(heap.size());
				int dropped = 0;
				for (Task t : heap) {
					Task n = fn.apply(t);
					if (n != null) {
						keep.add(n);
					} else {
						dropped++;
					}
				}
				heap = new java.util.PriorityQueue<>(Math.max(16, keep.size() * 2));
				heap.addAll(keep);
				available.tryAcquire(Math.min(dropped, available.availablePermits()));
				return dropped;
			} finally {
				lock.unlock();
			}
		}
	}

	/** {@code save}: new meshes to save with the world (not read from it); {@code guessed}: biomes guessed for them */
	/** a worker's "nothing new: keep showing what the node shows, it waits for its forest" (identity, not contents) */
	private static final List<SectionMesh> KEEP_MESH = new ArrayList<>(0);
	/** harness: stale rebuilds held until their forest was there (built once, not with stand-ins first) */
	public final AtomicLong staleHeld = new AtomicLong();
	/** nodes near the player built again for their exact trees while their lakes were still pending */
	private static final double TREES_FIRST_BLOCKS = 320;
	public long treesFirst;
	/**
	 * a real-only node is full height: its sections wholly under where a band would start (BigGlobeSource: the lowest
	 * ground, 4 voxels and 4 blocks down) are not meshed - sealed rock and the world's bottom, never seen from above (the
	 * real-only build is only used while the level does not carve), +25% LOD memory with them. Also the node's ground
	 * range for its descendants' bands
	 */
	private static void trimUnderBand(NodeVolume vol, int worldMinY) {
		MaterialRegistry mats = MaterialRegistry.get();
		byte[] cls = mats.classes();
		int h = vol.heightVoxels, s = 1 << vol.level;
		int lowestTop = Integer.MAX_VALUE, highestTop = Integer.MIN_VALUE;
		it.unimi.dsi.fastutil.ints.Int2BooleanOpenHashMap tree = new it.unimi.dsi.fastutil.ints.Int2BooleanOpenHashMap();
		for (int c = 0; c < NodeVolume.PLANE; c++) {
			// the column's ground: its top opaque voxel that is not a tree's (a forest's canopy covered every column of a
			// node and the ground under it was cut off) - and lower, any open (not cave) space under it: an overhang, a
			// cave mouth in a cliff seen from the side
			int top = -1, open = -1;
			int inWorld = Math.max(0, Math.floorDiv(worldMinY, s) - vol.worldVoxelBottom()); // rows under it: the void
			for (int py = h - 1; py >= inWorld; py--) {
				int i = c + py * NodeVolume.PLANE;
				int mat = vol.data[i] & dev.extremehorizons.data.Voxel.MATERIAL_MASK;
				boolean opaque = mat != 0 && (mat >= cls.length || cls[mat] == MaterialRegistry.CLASS_OPAQUE);
				if (opaque) {
					if (top < 0 && !tree.computeIfAbsent(mat, (int m) -> dev.extremehorizons.ingest.RealOverlay.treeBlock(mats, m))) {
						top = py;
					}
				} else if (top >= 0 && !(vol.anyCave && vol.isCave(i))) {
					open = py; // open space under the ground's top
				}
			}
			if (top < 0) {
				continue;
			}
			lowestTop = Math.min(lowestTop, open >= 0 ? Math.min(top, open - 1) : top);
			highestTop = Math.max(highestTop, top);
		}
		if (lowestTop == Integer.MAX_VALUE) {
			return;
		}
		int voxelBottom = vol.worldVoxelBottom();
		vol.groundMin = (voxelBottom + lowestTop) * s;
		vol.groundMax = (voxelBottom + highestTop) * s + s - 1;
		int bandLo = Math.max(worldMinY, vol.groundMin - 4 * s - 4);
		int sectionBlocks = Levels.sectionBlocks(vol.level);
		for (int k = 0; k < vol.sections; k++) {
			if ((vol.sectionMin + k + 1) * sectionBlocks <= bandLo) {
				vol.sectionState[k] = 1; // wholly under the band: nothing meshed
			}
		}
	}

	/** harness (realcheck): this thread builds with generation even where real chunks cover the node */
	private static final ThreadLocal<Boolean> NO_REAL_ONLY = ThreadLocal.withInitial(() -> false);

	/** harness (realcheck): null when the real chunks do not cover the node, else {real only, generated + overlay} */
	public java.util.@Nullable List<List<SectionMesh>> realCheck(int level, int x, int z, NodeVolume vol, GreedyMesher mesher) {
		if (store == null || !RealOverlay.coversAll(store, level, x, z)) {
			return null;
		}
		LodNode a = new LodNode(Levels.nodeKey(level, x, z));
		List<SectionMesh> real = build(a, vol, mesher);
		NO_REAL_ONLY.set(true);
		try {
			LodNode b = new LodNode(Levels.nodeKey(level, x, z));
			return List.of(real, build(b, vol, mesher));
		} finally {
			NO_REAL_ONLY.set(false);
		}
	}

	/** harness: nodes built from real chunks alone (nothing generated) */
	public final AtomicLong realOnlyNodes = new AtomicLong();

	private record Result(LodNode node, int generation, List<SectionMesh> meshes, int yLo, int yHi, boolean save,
		java.util.@Nullable BitSet guessed) {
		Result(LodNode node, int generation, List<SectionMesh> meshes, boolean save, java.util.@Nullable BitSet guessed) {
			this(node, generation, meshes, yRange(meshes, node.level, true), yRange(meshes, node.level, false), save, guessed);
		}
	}

	/**
	 * The y range of what can be seen of a node from outside: high = the top of its highest face, low = its lowest
	 * sky-lit upward face (the terrain surface; cave floors and walls deep below are dark and do not count, or every
	 * node with real cave data would look hundreds of blocks tall to the zoom refinement). Falls back to all faces.
	 */
	private static int yRange(List<SectionMesh> meshes, int level, boolean low) {
		int best = low ? Integer.MAX_VALUE : Integer.MIN_VALUE, any = Integer.MAX_VALUE;
		int shift = Levels.sectionBlockShift(level);
		for (SectionMesh m : meshes) {
			if (m.kind() == SectionMesh.KIND_CAVE) {
				continue; // never seen from outside
			}
			int base = m.sectionY() << shift;
			int[] q = m.quads();
			int n = m.quadCount();
			for (int i = 0; i < n; i++) {
				int w0 = q[i * 2];
				int y = (w0 >>> 5) & 31;
				int face = (w0 >>> 25) & 7;
				if (low) {
					any = Math.min(any, base + (y << level));
					if (face == 3 && ((q[i * 2 + 1] >>> 24) & 15) > 0) {
						best = Math.min(best, base + (y << level));
					}
				} else {
					int top = y + (face == 2 || face == 3 ? 1 : ((w0 >>> 20) & 31) + 1);
					best = Math.max(best, base + (top << level));
				}
			}
		}
		return low && best == Integer.MAX_VALUE ? any : best;
	}

	private void workerLoop() {
		NodeVolume vol = new NodeVolume();
		GreedyMesher mesher = new GreedyMesher();
		while (running) {
			Task t;
			try {
				t = queue.poll(250, TimeUnit.MILLISECONDS);
			} catch (InterruptedException e) {
				return;
			}
			if (t == null) {
				continue;
			}
			LodNode n = t.node;
			if (!n.wanted || n.generation != t.generation || !running) {
				inFlight.decrementAndGet();
				continue;
			}
			try {
				// saved with the world: shown as it was, nothing to generate
				// (not while caves are being carved at this level: a saved node may have been built filled)
				boolean carving = source != null && source.carves(n.level);
				if (n.filledStandIn && !carving) {
					n.skipCache = false; // carving is off again: the filled save is what the node needs
				}
				LodCache.Saved saved = cache != null && !n.stale && !n.skipCache ? cache.read(n.key) : null;
				boolean filled = false;
				if (saved != null && carving && (saved.flags() & LodCache.FLAG_CARVED) == 0) {
					// caves are being carved at this level and this one was saved filled. Deep down the carved one first;
					// otherwise (back up from a cave: carving stays on a minute) the filled one is shown now - from above
					// it is the same - and carved behind everything else. Rejected, the levels 0-3 around the player were
					// carved anew (60 ms a node) and the view stayed coarse for 30+ s after leaving a cave
					if (carveFirst) {
						saved = null;
					} else {
						filled = true;
					}
				}
				if (saved == null && cache != null && !n.cacheMiss && !n.stale && !n.skipCache) {
					// not saved: built after every queued node that may still be read from the save. Reads are ~1 ms,
					// builds 40-100: a warm join read its nodes at the rate builds left workers free (40 s)
					n.cacheMiss = true;
					inFlight.incrementAndGet();
					queue.add(new Task(n, t.generation, priority(n)));
					continue;
				}
				if (saved != null) {
					n.guessed = saved.guessed();
					// saved with stand-in trees / no plants yet: shown now, built again once they are there
					n.forestPending = (saved.flags() & LodCache.FLAG_FOREST) != 0;
					n.treesFar = (saved.flags() & LodCache.FLAG_TREES_FAR) != 0;
					n.exactTrees = !n.forestPending && !n.treesFar || n.level > 2;
					n.foliagePending = (saved.flags() & LodCache.FLAG_FOLIAGE) != 0;
					n.carved = (saved.flags() & LodCache.FLAG_CARVED) != 0;
					n.deepOnly = false; // saves are never deep-only (a deep node coming back up loads its surface version)
					n.caveWindow = Integer.MIN_VALUE;
					// made by an older build: shown now, built again behind everything else (processResults). Filled while
					// carving: shown now, carved by the caves check (updateCaves) behind everything else
					n.stale = (saved.flags() & LodCache.FLAG_STALE) != 0;
					n.filledStandIn = filled;
					loadedNodes.incrementAndGet();
					done.add(new Result(n, t.generation, saved.meshes(), false, null));
					continue;
				}
				vol.nearCamera = nearestBlocks(n) < EhConfig.get().lodNearBlocks;
				if (n.stale && n.ready && n.level <= 2 && source != null && !source.pendingReady(n.level, n.x, n.z)) {
					// shown already (a save of an older build, exact trees in it): built once its forest is there - not
					// now with stand-in trees and again when it comes (every level 0-2 node twice on the first join after
					// an update). pendingReady queued what it waits for; processForestPending rebuilds it then
					staleHeld.incrementAndGet();
					done.add(new Result(n, t.generation, KEEP_MESH, 0, 0, false, null));
					continue;
				}
				dev.extremehorizons.core.CpuBudget.lodAcquire(vol.nearCamera);
				long a = System.nanoTime();
				List<SectionMesh> meshes;
				try {
					meshes = build(n, vol, mesher);
				} finally {
					dev.extremehorizons.core.CpuBudget.lodRelease();
				}
				buildNanos.addAndGet(System.nanoTime() - a);
				builtNodes.incrementAndGet();
				builtByLevel.incrementAndGet(n.level * 4 + Math.min(3, n.wave));
				n.stale = false;
				n.filledStandIn = false;
				n.skipCache = false;
				// saved also with stand-in trees / without plants (flagged): a relog or a teleport back shows it at once
				// and builds it again when they are there - not saving those left most of a Big Globe world unsaved
				done.add(new Result(n, t.generation, meshes, !n.deepOnly, n.guessed)); // windowed caves: never saved
			} catch (Throwable e) {
				ExtremeHorizons.LOG.error("building {} failed", Levels.keyString(n.key), e);
				done.add(new Result(n, t.generation, List.of(), false, null));
			} finally {
				inFlight.decrementAndGet();
			}
		}
	}

	/** R125: how many nodes of the next level reach at random into the square with the world's own trees */
	static final int RAGGED_DEPTH = 4;

	/** R125: the finest levels draw the world's own trees - those whose ring reaches no farther than exactTreeChunks (-1: none) */
	int exactTreeTop() {
		return exactTreeTop(quality > 0 ? quality : qualityNow);
	}

	/** harness A/B (R149): the world's own trees for every level 0-2 node however far (a zoom's too), as before */
	public static volatile boolean debugZoomExactTrees;
	private long seedTreesCheckMs;

	/**
	 * R149, seed worlds: a node built with the stand-in trees because it lay past the exact trees' reach (a zoom's far
	 * nodes) is built again with the world's own once the camera is within reach of it
	 */
	private void processSeedTreesFar() {
		long now = System.currentTimeMillis();
		if (now - seedTreesCheckMs < 1000 || forestWaiting.isEmpty() || zoomActive && !zoomAdaptive && zoomReadyNanos == 0) {
			return; // (not while a zoom streams in: its stand-ins first, everywhere)
		}
		seedTreesCheckMs = now;
		double lim = (double) EhConfig.get().exactTreeChunks * 16;
		var it = forestWaiting.iterator();
		while (it.hasNext()) {
			LodNode n = it.next();
			if (n.state != LodNode.BUILT || !n.treesFar || nodes.get(n.key) != n) {
				it.remove();
				continue;
			}
			if (nearestBlocks(n) <= lim && n.wanted) {
				it.remove();
				n.treesFar = false;
				n.treesUpgrade = true;
				n.skipCache = true; // (its save has the stand-ins)
				dirtyFirst.put(n.key, 0L);
				dirtyLast.put(n.key, 0L);
			}
		}
	}

	/** harness A/B (R125): the hashed trees everywhere, as before */
	public static volatile boolean debugHashedTrees;

	private int exactTreeTop(int q) {
		if (treeLayer == null || !treeLayer.active() || debugHashedTrees) {
			return -1;
		}
		long lim = (long) EhConfig.get().exactTreeChunks * 16;
		long reach = (long) (q / 2) * Levels.SECTION;
		int l = 0;
		while (l < dev.extremehorizons.gen.structure.TreeLayer.MAX_LEVEL && (reach << 1) <= lim) {
			reach <<= 1;
			l++;
		}
		return l;
	}

	/** harness: the exact generator (null without an integrated server) */
	public @Nullable ExactGenerator exactGenerator() {
		return exact;
	}

	public dev.extremehorizons.gen.structure.@Nullable TreeLayer treeLayer() {
		return treeLayer;
	}

	/** stats: nodes whose band volume did not fit (built again at full height), of all band volumes */
	public final AtomicLong bandRetries = new AtomicLong(), bandBuilds = new AtomicLong();
	/** harness: nodes built per level x wave (0 final, 1, 2 mid, 3 coarse) */
	public final java.util.concurrent.atomic.AtomicLongArray builtByLevel = new java.util.concurrent.atomic.AtomicLongArray(Levels.MAX_LEVELS * 4);
	private final long[] builtByLevelSeen = new long[Levels.MAX_LEVELS * 4];
	/** harness: band builds and failures per band source (0 = worked out, 1-4 = ancestor levels up) x reason (bandFail) */
	public final java.util.concurrent.atomic.AtomicLongArray bandBy = new java.util.concurrent.atomic.AtomicLongArray(5),
		bandFailBy = new java.util.concurrent.atomic.AtomicLongArray(5 * 4), bandLevel = new java.util.concurrent.atomic.AtomicLongArray(Levels.MAX_LEVELS * 2);

	private List<SectionMesh> build(LodNode n, NodeVolume vol, GreedyMesher mesher) {
		vol.allowBand = true;
		List<SectionMesh> out = build1(n, vol, mesher);
		return out;
	}

	private List<SectionMesh> build1(LodNode n, NodeVolume vol, GreedyMesher mesher) {
		int minY = level.getMinY(), maxY = level.getMaxY() + 1;
		boolean realOnly = false;
		n.guessed = null;
		if (seed != null) {
			boolean xt = n.level <= exactTreeTop();
			// R149: the world's own trees only within exactTreeChunks of the camera - the rings never put these levels
			// farther, a zoom does: there its nodes decided the trees chunk by chunk from nothing (94% of a far zoom's
			// time: 26 s until a 10x zoom at 5000 blocks was detailed). Out there the stand-in trees, built again with the
			// world's own once the camera comes within reach (treesFar, processSeedTreesFar)
			// (a zoom's nodes nearer than that too, first: shown with the stand-ins at once, the world's own trees once the
			// zoom is in - those nearer nodes decided their trees chunk by chunk as well, and a split shows only when all
			// four children are ready: the middle of the view, at 3000-4000 blocks, stayed coarse to the end)
			boolean far = xt && !debugZoomExactTrees && (nearestBlocks(n) > (double) EhConfig.get().exactTreeChunks * 16
				|| n.zoomOnly && !n.treesUpgrade);
			n.treesFar = far;
			xt &= !far;
			SeedNodeGenerator.generate(seed, n.level, n.x, n.z, vol, xt);
			if (xt) {
				// the world's own trees (R125), before the structures: a house's box clears what grew there
				long tt = System.nanoTime();
				treeLayer.apply(vol, SeedNodeGenerator.scratch().topVoxel(), SeedNodeGenerator.scratch().biome());
				dev.extremehorizons.core.BuildPhases.add(dev.extremehorizons.core.BuildPhases.STRUCTURES, tt);
			}
			if (structures != null) {
				// the structures standing on it, made right here if no node asked for them before (R86)
				long ts = System.nanoTime();
				structures.apply(vol, SeedNodeGenerator.scratch().topVoxel(), SeedNodeGenerator.scratch().biome());
				dev.extremehorizons.core.BuildPhases.add(dev.extremehorizons.core.BuildPhases.STRUCTURES, ts);
			}
			// rebuilt when these palettes are learned (processLearned), and not saved meanwhile
			n.guessed = vol.guessed.isEmpty() ? null : (java.util.BitSet) vol.guessed.clone();
		} else if (source != null && store != null && n.level <= Math.min(2, realMaxLevel) && EhConfig.get().lodRealOnly && !NO_REAL_ONLY.get() && !source.carves(n.level)
			&& RealOverlay.coversAll(store, n.level, n.x, n.z)) {
			// every column real (RealOverlay would replace them all): nothing to generate - the real chunks alone, at
			// full height (their caves too). Explored land around the player was generated by Big Globe and thrown away
			realOnlyNodes.incrementAndGet();
			realOnly = true;
			n.exactTrees = true; // the real ones
			int sectionMin = Levels.minSectionY(n.level, minY);
			vol.reset(n.level, n.x, n.z, sectionMin, Levels.maxSectionY(n.level, maxY) - sectionMin);
			n.guessed = null;
			n.forestPending = false;
			n.treesFar = false;
			n.foliagePending = false;
			n.carved = false;
			n.deepOnly = false;
			n.caveWindow = Integer.MIN_VALUE;
		} else if (source != null) {
			// the terrain's height band from the nearest built ancestor (the coarse waves come first): its lowest ground
			// and highest face, widened by its voxel size (NodeVolume.band; bandOk catches anything outside)
			vol.bandHintLo = Integer.MIN_VALUE;
			vol.bandHintUp = 0;
			for (int up = 1; up <= 4 && n.level + up < Levels.MAX_LEVELS; up++) {
				Long r = nodeBands.get(Levels.nodeKey(n.level + up, n.x >> up, n.z >> up));
				if (r != null) {
					vol.bandHintUp = up;
					int lo = (int) (r >> 32), hi = (int) (long) r, s = 1 << (n.level + up);
					vol.bandHintLo = lo - 2 * s - 16;
					vol.bandHintHi = hi + 2 * s;
					break;
				}
			}
			vol.shown = n.ready;
			source.generate(n.level, n.x, n.z, vol);
			if (vol.groundMin <= vol.groundMax) {
				nodeBands.put(n.key, ((long) vol.groundMin << 32) | (vol.groundMax & 0xFFFFFFFFL));
			}
			n.guessed = vol.guessed.isEmpty() ? null : (java.util.BitSet) vol.guessed.clone();
			n.forestPending = vol.forestPending;
			n.treesFar = vol.treesFar;
			n.upgradePending = vol.upgradePending;
			n.foliagePending = vol.foliagePending;
			n.carved = vol.carved;
			n.deepOnly = vol.deepOnly;
			n.caveWindow = caveWindowY;
			n.exactTrees = vol.exactTrees || n.level > 2;
		} else {
			int sectionMin = Levels.minSectionY(n.level, minY);
			vol.reset(n.level, n.x, n.z, sectionMin, Levels.maxSectionY(n.level, maxY) - sectionMin);
			if (store == null) {
				return List.of();
			}
		}
		long tPhase = System.nanoTime();
		if (store != null && n.level <= realMaxLevel) {
			int replaced = RealOverlay.apply(vol, store, minY, maxY, level.getSeaLevel(), RealOverlay.noCaveLine(level));
			tPhase = dev.extremehorizons.core.BuildPhases.add(dev.extremehorizons.core.BuildPhases.OVERLAY, tPhase);
			if (replaced > 0) {
				vol.solidFloor = 0; // real columns (their caves) replaced the generated rock floor
			}
			if (replaced > 0 || seed == null && source == null) {
				vol.computeSectionStates(MaterialRegistry.get().classes());
			}
			if (realOnly) {
				trimUnderBand(vol, minY);
				if (vol.groundMin <= vol.groundMax) {
					nodeBands.put(n.key, ((long) vol.groundMin << 32) | (vol.groundMax & 0xFFFFFFFFL));
				}
			}
			tPhase = dev.extremehorizons.core.BuildPhases.add(dev.extremehorizons.core.BuildPhases.SECTIONS, tPhase);
		}
		if (vol.band) {
			bandBuilds.incrementAndGet();
			int src = Math.max(0, Math.min(4, vol.bandHintUp));
			bandBy.incrementAndGet(src);
			bandLevel.incrementAndGet(n.level * 2);
			if (!vol.bandOk(MaterialRegistry.get().classes())) {
				// something reached past the band (a real ravine under it, a tall tree, a floating rock): again, full height
				bandRetries.incrementAndGet();
				bandFailBy.incrementAndGet(src * 4 + vol.bandFail);
				bandLevel.incrementAndGet(n.level * 2 + 1);
				vol.allowBand = false;
				try {
					return build1(n, vol, mesher);
				} finally {
					vol.allowBand = true;
				}
			}
		}
		List<SectionMesh> out = new ArrayList<>(4);
		for (int k = 0; k < vol.sections; k++) {
			mesher.mesh(vol, k, out);
		}
		dev.extremehorizons.core.BuildPhases.add(dev.extremehorizons.core.BuildPhases.MESH, tPhase);
		return out;
	}

	/**
	 * harness (nodebench): builds the node at (level, x, z) as a worker would - generation, real overlay, meshing -
	 * without uploading it; returns its quads
	 */
	/** harness (bandcheck): the node's meshes, with a band volume allowed or not */
	public List<SectionMesh> benchMeshes(int level, int x, int z, NodeVolume vol, GreedyMesher mesher, boolean band) {
		LodNode n = new LodNode(Levels.nodeKey(level, x, z));
		vol.allowBand = band;
		try {
			return build1(n, vol, mesher);
		} finally {
			vol.allowBand = true;
		}
	}

	/** harness (meshcheck): the node's meshes with GreedyMesher's fast path on or off (this thread only) */
	public List<SectionMesh> benchMeshesWith(int level, int x, int z, NodeVolume vol, GreedyMesher mesher, boolean fast) {
		LodNode n = new LodNode(Levels.nodeKey(level, x, z));
		mesher.forceSlow = !fast;
		try {
			return build1(n, vol, mesher);
		} finally {
			mesher.forceSlow = false;
		}
	}

	public int benchBuild(int level, int x, int z, NodeVolume vol, GreedyMesher mesher) {
		LodNode n = new LodNode(Levels.nodeKey(level, x, z));
		int quads = 0;
		for (SectionMesh m : build(n, vol, mesher)) {
			quads += m.quadCount();
		}
		return quads;
	}

	private void enqueue(LodNode n) {
		n.state = LodNode.QUEUED;
		n.cacheMiss = false;
		n.priority = priority(n);
		inFlight.incrementAndGet();
		queue.add(new Task(n, n.generation, n.priority));
	}

	/** lower = sooner: distance in units of the node's own size, nodes in front of the camera first */
	/** any thread: the horizontal distance from the camera to the node's nearest point (camera fields may be a frame old) */
	private double nearestBlocks(LodNode n) {
		double size = Levels.sectionBlocks(n.level);
		double cx = (n.x + 0.5) * size - camX, cz = (n.z + 0.5) * size - camZ;
		double nx = Math.max(0, Math.abs(cx) - size / 2), nz = Math.max(0, Math.abs(cz) - size / 2);
		return Math.sqrt(nx * nx + nz * nz);
	}

	private double priority(LodNode n) {
		if (zoomActive && !zoomAdaptive) {
			// a zoomed view only shows its own narrow cone: that is all that matters while it lasts
			ZoomRefiner.Plan p = zoomPlan;
			boolean w = p.wanted.contains(n.key);
			if (w || p.split.contains(n.key)) {
				return p.priority(n, !w);
			}
		}
		boolean adaptiveOnly = zoomActive && zoomAdaptive && !desired.contains(n.key) && zoomPlan.wanted.contains(n.key);
		double size = Levels.sectionBlocks(n.level);
		double cx = (n.x + 0.5) * size - camX, cz = (n.z + 0.5) * size - camZ;
		double d = Math.sqrt(cx * cx + cz * cz);
		double len = Math.max(1e-3, d);
		double facing = (cx * lookX + cz * lookZ) / len;
		double p;
		if (EhConfig.get().lodWaves) {
			// waves: the coarse wave before anything (the whole view at once), then rings outwards by octaves of the
			// distance to the node's nearest point, the final rings WAVE_LAG octaves behind the middle wave
			double nx = Math.max(0, Math.abs(cx) - size / 2), nz = Math.max(0, Math.abs(cz) - size / 2);
			double octave = Math.log(Math.max(64.0, Math.sqrt(nx * nx + nz * nz))) / Math.log(2) - 6;
			if (facing > 0.3) {
				octave -= 0.5; // in view: half an octave ahead
			}
			p = n.wave >= WAVE_COARSE ? -1000 + octave : n.wave >= WAVE_MID ? octave : octave + WAVE_LAG;
		} else {
			p = d / size;
			if (facing > 0.3) {
				p *= 0.6;
			}
		}
		if (carveFirst && source != null && !source.carves(n.level)) {
			p += 1e6; // deep down: nothing of these levels is drawn - the carving first
		}
		if (n.stale || n.filledStandIn && !carveFirst) {
			p += 1e5; // shown already (an older build's save, a filled stand-in): after the nodes not shown yet (deep down a filled stand-in shows nothing)
		} else if (n.cacheMiss) {
			p += 1e4; // not in the save: after the nodes that are (reads first)
		}
		if (n.upgradePending && n.ready) {
			p += 1e5; // its quick first version is shown: the exact one after every node not shown yet
		}
		if (adaptiveOnly) {
			p += 5e4; // D: extra detail after every ring node not shown yet (their coarser node is shown meanwhile)
		}
		return p;
	}

	// ------------------------------------------------------------------ per frame (render thread)

	/** selection + uploads, once per frame on the render thread before drawing */
	public void frame(LodRenderer r, LodRenderer.Frame f) {
		frame++;
		camX = f.camX;
		// R147: ordered trees count the server's order from the camera
		dev.extremehorizons.gen.structure.TreeLayer.anchorX = f.camX;
		dev.extremehorizons.gen.structure.TreeLayer.anchorZ = f.camZ;
		camY = f.camY;
		camZ = f.camZ;
		lookX = f.lookX;
		lookZ = f.lookZ;
		EhConfig cfg = EhConfig.get();
		dev.extremehorizons.core.FrameStats.phase(7);
		if (!cfg.debugFreeze) {
			updateDesired(cfg);
			dev.extremehorizons.core.FrameStats.phase(13);
			updateZoom(cfg, f);
			dev.extremehorizons.core.FrameStats.phase(14);
			long now = System.nanoTime();
			if (reprioritizePending && now - lastReprioritizeNanos > 200_000_000L && sortBusy.compareAndSet(false, true)) {
				// re-sorting thousands of queued tasks under the queue lock took the render thread 8-18 ms while flying
				reprioritizePending = false;
				lastReprioritizeNanos = now;
				sortPool.execute(() -> {
					try {
						reprioritize();
					} finally {
						sortBusy.set(false);
					}
				});
			}
		}
		dev.extremehorizons.core.FrameStats.phase(0);
		tickIngest(600_000L);
		dev.extremehorizons.core.FrameStats.phase(15);
		processRealUpdates();
		processLearned();
		processForestPending();
		updateCaves(f.caveMode);
		updateBackstop(r, f, cfg);
		// R149: tunnels leaving the loaded chunks end in dark rock, not in the LODs seen through from inside (EdgeWalls)
		if (edgeWalls.update(r, f, f.caveMode == 0)) {
			drawDirty = true;
		}
		planExact(cfg);
		// moving: the game's own chunk loading needs the cores, LOD threads step back (CpuBudget)
		long nowMove = System.currentTimeMillis();
		if (velX * velX + velZ * velZ > 8 * 8) {
			movingUntilMs = nowMove + 1500;
		}
		dev.extremehorizons.core.CpuBudget.setMoving(nowMove < movingUntilMs);
		// (Big Globe generates in its own pool, inside the budget as urgent work)
		dev.extremehorizons.core.CpuBudget.setExternal(bigGlobe ? 0 : gameWorldgenThreads());
		if (nowMove - lastViewCheckMs >= 250) {
			lastViewCheckMs = nowMove;
			PregenBand.clientViewMissing = clientViewMissing();
		}
		dev.extremehorizons.core.FrameStats.phase(1);
		deferringUploads = cfg.deferDrawSet && cfg.deferUploads && drawSetOnce;
		if (!deferringUploads) {
			processResults(r, cfg);
		}
		updateFades(r);
		dev.extremehorizons.core.FrameStats.phase(2);
		long nowDraw = System.nanoTime();
		// deferred (EhConfig.deferDrawSet): drawSetAtFrameEnd works it out once the frame's GPU work is sent; here only
		// while there is no draw list at all yet
		deferringDraw = cfg.deferDrawSet;
		if ((!deferringDraw || !drawSetOnce) && (drawDirty || drawDirtyUploads && nowDraw - lastDrawSetNanos > cfg.drawSetUploadMs * 1_000_000L)) {
			drawDirty = false;
			drawDirtyUploads = false;
			lastDrawSetNanos = nowDraw;
			finishFadeOuts(r);
			computeDrawSet(r);
			drawSetOnce = true;
		}
		dev.extremehorizons.core.FrameStats.phase(3);
		if (isIdle() && firstIdleNanos == 0) {
			firstIdleNanos = System.nanoTime();
			ExtremeHorizons.LOG.info("LOD idle after {} s: {}", String.format(Locale.ROOT, "%.2f", (firstIdleNanos - startNanos) / 1e9), statsLine());
		}
	}

	/**
	 * The rings, worked out on the ring thread (Rings.compute, the waves' ancestors, the refined set and the difference
	 * to the last desired set); the render thread applies only what changed. Done here, every ring shift walked ~16k
	 * keys on the render thread: 4-6 ms spikes several times a second while flying.
	 */
	private record DesiredPlan(int quality, int lodChunks, int[] origins, int rootLevel, boolean waves, LongOpenHashSet next,
		LongOpenHashSet refined, LongArrayList added, LongArrayList removed, LongArrayList waveChanged,
		it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap waveOf) {
	}

	private volatile DesiredPlan readyPlan;
	private final java.util.concurrent.atomic.AtomicBoolean planBusy = new java.util.concurrent.atomic.AtomicBoolean();
	private int[] requestedOrigins = new int[0];
	private int requestedQuality = -1, requestedChunks = -1, requestedFallback = Integer.MIN_VALUE;
	private boolean requestedWaves;
	/** ring thread: the last plan's waves (to tell which kept nodes changed wave) */
	private it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap planWaveOf = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();

	/** the detail in use (the setting, capped by the screen): Big Globe's cave levels follow it */
	public static volatile int qualityNow = 32;
	/** LOD voxels at a ring's outer edge: at least this many pixels (measured: below ~1 px they shimmer) */
	private static final double CAP_EDGE_PX = 0.5; // R84: detail up to 80 on a 1440p screen (was 1.0: 44 at FOV 90)
	private static int loggedQuality = -1;

	/**
	 * The detail setting, capped so the LOD voxels at a ring's outer edge stay at least ~1 px on this screen (the
	 * window's height and the FOV setting, not its speed effects): at detail 64 on 1440p with FOV 90 they were 0.7 px,
	 * and sub-pixel terrain only crawled and shimmered whenever the camera moved (measured: ~0.9 px shimmered almost as
	 * little as 1.4 px, 0.7 px half again as much)
	 */
	private static int effectiveQuality(EhConfig cfg) {
		int q = cfg.quality;
		if (!cfg.capDetailByScreen) {
			return q;
		}
		Minecraft mc = Minecraft.getInstance();
		int h = mc.getWindow().getHeight();
		double fov = Math.toRadians(mc.options.fov().get());
		if (h <= 0 || !(fov > 0)) {
			return q;
		}
		double pxPerBlockAtOne = h * 0.5 / Math.tan(fov / 2);
		int cap = (int) (pxPerBlockAtOne / (16 * CAP_EDGE_PX)) & ~1;
		int eq = Math.max(8, Math.min(q, cap));
		if (eq != loggedQuality) {
			loggedQuality = eq;
			ExtremeHorizons.LOG.info("LOD detail {} (setting {}, capped for a {} px tall view at FOV {})", eq, q, h, mc.options.fov().get());
		}
		return eq;
	}

	private void updateDesired(EhConfig cfg) {
		DesiredPlan done = readyPlan;
		if (done != null) {
			readyPlan = null;
			applyPlan(done);
		}
		int q = effectiveQuality(cfg);
		qualityNow = q;
		int chunksNow = visibleChunks(cfg, cfg.distanceChunks());
		effectiveChunks = chunksNow;
		long dist = (long) chunksNow * 16;
		int top = Rings.topLevel(q, dist);
		int[] o = new int[(top + 1) * 2];
		for (int l = 0; l <= top; l++) {
			o[l * 2] = Rings.origin(camX, l, q);
			o[l * 2 + 1] = Rings.origin(camZ, l, q);
		}
		boolean waves = cfg.lodWaves;
		int fb = waves ? -1 : cfg.fallbackLevel;
		// R135: nodes wholly outside the world border are left out (Rings.compute)
		double[] border = null;
		if (cfg.clipAtWorldBorder && level != null) {
			var wb = level.getWorldBorder();
			border = new double[] {wb.getMinX(), wb.getMinZ(), wb.getMaxX(), wb.getMaxZ()};
		}
		// R135: high above the world the finest levels are left out (Rings.minLevel)
		double height = level != null ? Math.max(0, camY - level.getMaxY()) : 0;
		int minL = Rings.minLevel(q, top, height);
		if (q == requestedQuality && chunksNow == requestedChunks && waves == requestedWaves && fb == requestedFallback
			&& java.util.Arrays.equals(o, requestedOrigins) && java.util.Arrays.equals(border, requestedBorder) && minL == requestedMinLevel) {
			return;
		}
		if (!planBusy.compareAndSet(false, true)) {
			return; // one at a time (each is a difference to the last one applied): asked again next frame
		}
		requestedQuality = q;
		requestedChunks = chunksNow;
		requestedWaves = waves;
		requestedFallback = fb;
		requestedOrigins = o;
		requestedBorder = border;
		requestedMinLevel = minL;
		double cx = camX, cz = camZ;
		int chunks = chunksNow;
		LongOpenHashSet old = desired;
		double[] bd = border;
		ringPool.execute(() -> {
			try {
				readyPlan = computePlan(q, chunks, dist, top, o, waves, fb, cx, cz, old, bd, height);
			} catch (Throwable e) {
				ExtremeHorizons.LOG.error("LOD rings failed", e);
				requestedOrigins = new int[0];
				planBusy.set(false);
			}
		});
	}

	/** ring thread: the desired set for these rings and its difference to {@code old} */
	private double @org.jspecify.annotations.Nullable [] requestedBorder;
	private int requestedMinLevel;

	private DesiredPlan computePlan(int q, int chunks, long dist, int top, int[] o, boolean waves, int fb, double cx, double cz,
		LongOpenHashSet old, double @org.jspecify.annotations.Nullable [] border, double height) {
		LongArrayList keys = new LongArrayList(8192);
		// R125: the edge of the rings with the world's own trees is ragged
		int xt = exactTreeTop(q);
		Rings.compute(cx, cz, q, dist, keys, null, xt >= 0 && EhConfig.get().raggedRings ? xt + 1 : -1, RAGGED_DEPTH, border, height);
		int minL = Rings.minLevel(q, top, height);
		// the fallback level is built over its whole square, the part under the finer rings too: where the finer
		// nodes are not ready yet (a teleport, flying fast) it stands in for them instead of a hole (cover())
		if (fb >= 1 && fb > minL && fb <= top) {
			int fx = o[fb * 2], fz = o[fb * 2 + 1];
			int ix = o[(fb - 1) * 2] >> 1, iz = o[(fb - 1) * 2 + 1] >> 1, half = q / 2;
			for (int z = iz; z < iz + half; z++) {
				for (int x = ix; x < ix + half; x++) {
					if (x >= fx && z >= fz && x < fx + q && z < fz + q) {
						keys.add(Levels.nodeKey(fb, x, z));
					}
				}
			}
		}
		int finals = keys.size();
		it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap waveOf = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap(finals * 2);
		waveOf.defaultReturnValue(Integer.MAX_VALUE);
		LongOpenHashSet refinedNext = new LongOpenHashSet(finals);
		for (int i = 0; i < finals; i++) {
			waveOf.put(keys.getLong(i), 0);
		}
		int root = waves ? Math.min(Levels.MAX_LEVELS - 1, top + WAVE_COARSE) : top;
		for (int i = 0; i < finals; i++) {
			long k = keys.getLong(i);
			int l = Levels.keyLevel(k), x = Levels.keyX(k), z = Levels.keyZ(k);
			// every ancestor up to the root (cover() descends only through these); the waves' at WAVE_MID / WAVE_COARSE
			boolean chained = false;
			for (int up = 1; l + up <= root; up++) {
				long a = Levels.nodeKey(l + up, x >> up, z >> up);
				if (!chained && !refinedNext.add(a) && up > WAVE_COARSE) {
					chained = true; // the rest of this chain is there already
				}
				if (waves && (up == WAVE_COARSE || up == WAVE_MID) && waveOf.get(a) > up) {
					waveOf.put(a, up);
				}
				if (chained) {
					break;
				}
			}
		}
		LongOpenHashSet next = new LongOpenHashSet(waveOf.size() * 2);
		LongArrayList added = new LongArrayList(), removed = new LongArrayList(), waveChanged = new LongArrayList();
		it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap prevWave = planWaveOf;
		var wit = waveOf.long2IntEntrySet().fastIterator();
		while (wit.hasNext()) {
			var e = wit.next();
			long k = e.getLongKey();
			next.add(k);
			if (!old.contains(k)) {
				added.add(k);
			} else if (!prevWave.containsKey(k) || prevWave.get(k) != e.getIntValue()) {
				waveChanged.add(k);
			}
		}
		for (long k : old) {
			if (!next.contains(k)) {
				removed.add(k);
			}
		}
		planWaveOf = waveOf;
		return new DesiredPlan(q, chunks, o, root, waves, next, refinedNext, added, removed, waveChanged, waveOf);
	}

	/** render thread: a finished plan goes in - only the nodes that came, left or changed wave are touched */
	private void applyPlan(DesiredPlan p) {
		quality = p.quality();
		lodChunks = p.lodChunks();
		origins = p.origins();
		rootLevel = p.rootLevel();
		refinedKeys = p.refined();
		boolean diff = p.waves() && p.rootLevel() == rootDrawLevel;
		if (!diff) {
			coverAll = true;
		}
		boolean reprioritize = false;
		var waveOf = p.waveOf();
		LongArrayList added = p.added();
		for (int i = 0; i < added.size(); i++) {
			long k = added.getLong(i);
			LodNode n = nodes.get(k);
			if (n == null) {
				n = new LodNode(k);
				nodes.put(k, n);
			}
			n.wanted = true;
			n.zoomOnly = false;
			n.wave = waveOf.get(k);
			if (n.state == LodNode.NEW) {
				enqueue(n);
			} else if (n.state == LodNode.QUEUED) {
				reprioritize = true;
			}
			if (diff) {
				markDrawDirty(k);
			}
		}
		LongArrayList changed = p.waveChanged();
		for (int i = 0; i < changed.size(); i++) {
			long k = changed.getLong(i);
			LodNode n = nodes.get(k);
			if (n != null) {
				n.wave = waveOf.get(k);
				n.wanted = true;
				n.zoomOnly = false;
			}
		}
		LongArrayList removed = p.removed();
		for (int i = 0; i < removed.size(); i++) {
			long k = removed.getLong(i);
			if (diff) {
				markDrawDirty(k);
			}
			if (!zoomPlan.wanted.contains(k)) {
				LodNode n = nodes.get(k);
				if (n != null) {
					n.wanted = false; // kept while it may still be drawn as a fallback; evicted after the draw set
					listForEviction(n);
					if (n.state == LodNode.QUEUED) {
						n.generation++; // the queued task is now stale; a fresh one is made if it comes back
						n.state = LodNode.NEW;
					}
				}
			}
		}
		desired = p.next();
		// the camera moved: what is queued has other priorities now
		if (reprioritize || queue.size() > 0) {
			reprioritizePending = true;
		}
		drawDirty = true;
		zoomDirty = true;
		planBusy.set(false);
	}

	/**
	 * Zoom refinement: the zoom factor comes from this frame's projection against the field of view setting, so any
	 * zoom mod, the spyglass or a narrow field of view all count. A new plan is asked for (computed on the zoom thread)
	 * when the view moves past the margin, the rings change, or 4 times a second (nodes built since know their real
	 * height range); a finished plan is swapped in here. Nodes that leave are dropped from the queue, built ones linger.
	 */
	private void updateZoom(EhConfig cfg, LodRenderer.Frame f) {
		Minecraft mc = Minecraft.getInstance();
		int baseFov = mc.options.fov().get();
		zoomFactor = ZoomRefiner.zoomFactor(f.projBase, baseFov);
		boolean realZoom = cfg.zoomDetail && zoomFactor >= (zoomActive && !zoomAdaptive ? ZoomRefiner.ACTIVATE * 0.9 : ZoomRefiner.ACTIVATE);
		// D: unzoomed, the same refinement with its own slack and budget (adaptive detail)
		boolean adaptive = !realZoom && cfg.adaptiveDetail;
		boolean active = realZoom || adaptive;
		f.view.positiveZ(forward).negate().normalize();
		long now = System.nanoTime();
		if (zoomActive && active && zoomAdaptive != adaptive) {
			// the other mode: the old plan goes (its build order and draw set rules were the other mode's)
			stopZoom(now);
		}
		ZoomRefiner.Plan done = zoomPending;
		if (done != null) {
			zoomPending = null;
			if (zoomActive && active && zoomRequestAdaptive == zoomAdaptive) {
				applyZoomPlan(done, now);
				zoomPlanApplied = true;
			}
		}
		if (!active) {
			if (zoomActive) {
				stopZoom(now);
			}
			zoomDirty = false;
			return;
		}
		if (!zoomActive) {
			zoomActive = true;
			zoomAdaptive = adaptive;
			zoomPlanApplied = false;
			zoomRequested = null;
			zoomChangedNanos = now;
			zoomReadyNanos = 0;
			zoomCentreReadyNanos = 0;
		}
		// P1: the adaptive plan less often - its view is wider (ZoomRefiner.ADAPTIVE_MARGIN), it only needs a new plan once the
		// view has really turned or moved, and at most every ADAPTIVE_EVERY_NS (each new plan can rebuild parts of the draw set)
		// (and only once the view has held still a moment: moving or turning, the old plan stays - nothing is built,
		// uploaded or covered again for the detail while the camera moves; it comes in once it stops)
		double ddx = camX - steadyX, ddy = camY - steadyY, ddz = camZ - steadyZ;
		if (ddx * ddx + ddy * ddy + ddz * ddz > 0.25 * 0.25 || forward.dot(steadyFwd) < STEADY_COS) {
			steadySinceNanos = now;
			steadyX = camX;
			steadyY = camY;
			steadyZ = camZ;
			steadyFwd.set(forward);
		}
		boolean steady = now - steadySinceNanos > ADAPTIVE_STEADY_NS;
		boolean need = zoomAdaptive
			? zoomRequested == null || steady && now - zoomRequestNanos > ADAPTIVE_EVERY_NS && (zoomDirty || now - zoomRequestNanos > ADAPTIVE_REFRESH_NS
				|| ZoomRefiner.viewMovedAdaptive(zoomRequested, camX, camY, camZ, forward))
			: zoomRequested == null || zoomDirty || now - zoomRequestNanos > 250_000_000L
				|| ZoomRefiner.viewMoved(zoomRequested, camX, camY, camZ, forward, f.projBase);
		absorbVisibility();
		if (!need || !zoomBusy.compareAndSet(false, true)) {
			return;
		}
		// drawn for a while, never visible (frustum + occlusion on the GPU): not worth refining
		LongOpenHashSet hidden = new LongOpenHashSet();
		long nowMs = System.currentTimeMillis();
		if (visOnSinceMs > 0 && nowMs - visOnSinceMs > HIDDEN_MS) {
			for (LodNode n : drawNodes) {
				if (nowMs - n.drawnSinceMs > HIDDEN_MS && nowMs - n.lastVisibleMs > HIDDEN_MS) {
					hidden.add(n.key);
				}
			}
		}
		RenderTargetSize size = screenSize(f);
		ZoomRefiner.Input in = new ZoomRefiner.Input(desired, nodeRanges, camX, camY, camZ, new org.joml.Matrix4f(f.view),
			new org.joml.Matrix4f(f.projBase), size.w, size.h, Math.tan(Math.toRadians(baseFov) * 0.5), quality, level.getMinY(),
			level.getMaxY(), seed, level.getSeaLevel(), (double) cfg.distanceChunks() * 16, hidden,
			zoomAdaptive ? ZoomRefiner.ADAPTIVE_SLACK : ZoomRefiner.SLACK, zoomAdaptive ? ZoomRefiner.ADAPTIVE_NODES : ZoomRefiner.MAX_NODES,
			zoomAdaptive ? ZoomRefiner.ADAPTIVE_MARGIN : ZoomRefiner.MARGIN, zoomAdaptive && zoomPlanApplied ? zoomPlan.split : new LongOpenHashSet());
		zoomRequested = new ZoomRefiner.Plan(ZoomRefiner.Plan.NONE.split, ZoomRefiner.Plan.NONE.wanted, ZoomRefiner.Plan.NONE.centre,
			camX, camY, camZ, new org.joml.Vector3f(forward), 1.0 / Math.abs(f.projBase.m00()), 1.0 / Math.abs(f.projBase.m11()), false, now, 0, 0, 0, -1);
		zoomRequestNanos = now;
		zoomRequestAdaptive = zoomAdaptive;
		zoomDirty = false;
		zoomPool.execute(() -> {
			try {
				if (running) {
					zoomPending = ZoomRefiner.compute(in);
				}
			} catch (Throwable t) {
				ExtremeHorizons.LOG.warn("zoom refinement failed", t);
			} finally {
				zoomBusy.set(false);
			}
		});
	}

	/** P1: the adaptive plan at most this often, and every ADAPTIVE_REFRESH_NS anyway (nodes built since know their heights) */
	private static final long ADAPTIVE_EVERY_NS = 700_000_000L, ADAPTIVE_REFRESH_NS = 3_000_000_000L, ADAPTIVE_STEADY_NS = 400_000_000L;
	/** P1: the view counts as held still once it stayed within a quarter block and STEADY_COS (~0.6 degrees) */
	private static final double STEADY_COS = Math.cos(Math.toRadians(0.6));
	private double steadyX, steadyY, steadyZ;
	private final org.joml.Vector3f steadyFwd = new org.joml.Vector3f();
	private long steadySinceNanos;

	/** the mode a requested plan was made for (D: a plan of the other mode is not applied) */
	private volatile boolean zoomRequestAdaptive;

	/** render thread: refinement off (or the other mode next): its plan dropped, its nodes let go */
	private void stopZoom(long now) {
		applyZoomPlan(ZoomRefiner.Plan.NONE, now);
		zoomActive = false;
		zoomAdaptive = false;
		zoomRequested = null;
		zoomPlanApplied = false;
		if (r() != null) {
			r().visOn = false;
		}
		visOnSinceMs = 0;
	}

	/** render thread: swap in a zoom plan (diff against the current one) */
	private void applyZoomPlan(ZoomRefiner.Plan p, long now) {
		ZoomRefiner.Plan old = zoomPlan;
		zoomPlan = p;
		if (zoomAdaptive) {
			// D: the draw set stays incremental - every node whose split changed is covered again (with its root and cell)
			for (long key : p.split) {
				if (!old.split.contains(key)) {
					markDrawDirty(key);
				}
			}
			for (long key : old.split) {
				if (!p.split.contains(key)) {
					markDrawDirty(key);
				}
			}
		}
		focusX = p.aimX;
		focusZ = p.aimZ;
		focusDist = p.aimDist;
		long nowMs = System.currentTimeMillis();
		boolean linger = r() != null && r().arena().used() < r().arena().capacity() * LINGER_MAX_FILL;
		boolean grew = false;
		for (long key : p.wanted) {
			if (old.wanted.contains(key)) {
				continue;
			}
			LodNode n = nodes.get(key);
			if (n == null) {
				n = new LodNode(key);
				nodes.put(key, n);
			}
			n.wanted = true;
			n.zoomOnly = !desired.contains(key);
			if (n.state == LodNode.NEW) {
				enqueue(n);
			} else if (n.state == LodNode.QUEUED) {
				reprioritizePending = true;
			}
			grew |= !n.ready;
		}
		for (long key : old.wanted) {
			if (p.wanted.contains(key) || desired.contains(key)) {
				continue;
			}
			LodNode n = nodes.get(key);
			if (n == null) {
				continue;
			}
			n.wanted = false;
			listForEviction(n);
			if (n.state == LodNode.QUEUED) {
				n.generation++;
				n.state = LodNode.NEW;
			}
			n.lingerUntilMs = linger && n.ready ? nowMs + LINGER_MS : 0;
		}
		// ring nodes in view that are still queued move up too
		for (long key : p.split) {
			LodNode n = nodes.get(key);
			if (n != null && n.state == LodNode.QUEUED) {
				reprioritizePending = true;
				break;
			}
		}
		if (grew && zoomReadyNanos > 0) {
			// something new to stream in (the view turned): time it again
			zoomChangedNanos = now;
			zoomReadyNanos = 0;
			zoomCentreReadyNanos = 0;
		}
		drawDirty = true;
	}

	/** render thread: the GPU's section visibility (a few frames old) stamped onto the nodes */
	private void absorbVisibility() {
		LodRenderer r = r();
		if (r == null) {
			return;
		}
		if (!r.visOn) {
			r.visOn = true;
			visOnSinceMs = System.currentTimeMillis();
			lastVisSeq = r.visibleSeq();
			return;
		}
		if (r.visibleSeq() == lastVisSeq) {
			return;
		}
		lastVisSeq = r.visibleSeq();
		long now = System.currentTimeMillis();
		int[] bits = r.visibleBits();
		for (int w = 0; w < bits.length; w++) {
			int b = bits[w];
			while (b != 0) {
				int slot = (w << 5) | Integer.numberOfTrailingZeros(b);
				b &= b - 1;
				LodNode n = slotOwner[slot];
				if (n != null) {
					n.lastVisibleMs = now;
				}
			}
		}
	}

	private record RenderTargetSize(int w, int h) {
	}

	private static RenderTargetSize screenSize(LodRenderer.Frame f) {
		return f.main != null ? new RenderTargetSize(f.main.width, f.main.height) : new RenderTargetSize(1920, 1080);
	}

	private static LodRenderer r() {
		return LodRenderer.getIfCreated();
	}

	/** harness / stats: zoom factor, nodes split / wanted / ready, ms from the zoom change to the centre and all ready */
	public String zoomStats() {
		int ready = 0;
		for (long key : zoomPlan.wanted) {
			LodNode n = nodes.get(key);
			if (n != null && n.ready) {
				ready++;
			}
		}
		int[] byLevel = new int[Levels.MAX_LEVELS];
		for (long key : zoomPlan.wanted) {
			byLevel[Levels.keyLevel(key)]++;
		}
		StringBuilder lv = new StringBuilder();
		for (int l = 0; l < byLevel.length; l++) {
			if (byLevel[l] > 0) {
				lv.append(" L").append(l).append('=').append(byLevel[l]);
			}
		}
		return String.format(Locale.ROOT, "zoom %.2fx %s split=%d wanted=%d [%s ]%s ready=%d centre=%d%s%s focus=%s", zoomFactor, zoomActive ? "on" : "off",
			zoomPlan.split.size(), zoomPlan.wanted.size(), lv, zoomPlan.budgetHit ? " (budget)" : "", ready, zoomPlan.centre.size(),
			zoomCentreReadyNanos > 0 ? String.format(Locale.ROOT, " centre ready after %.0f ms", (zoomCentreReadyNanos - zoomChangedNanos) / 1e6) : "",
			zoomReadyNanos > 0 ? String.format(Locale.ROOT, " all ready after %.0f ms", (zoomReadyNanos - zoomChangedNanos) / 1e6) : "",
			focusDist < 0 ? "-" : String.format(Locale.ROOT, "%.0f,%.0f (%.0f blocks)", focusX, focusZ, focusDist));
	}

	/** harness (zoom timeline): the zoom's nodes ready / wanted, its centre's, and the build pipeline's state */
	public String zoomProgress() {
		int ready = 0, centreReady = 0, pendingForest = 0;
		for (long key : zoomPlan.wanted) {
			LodNode n = nodes.get(key);
			if (n != null && n.ready) {
				ready++;
				if (n.forestPending) {
					pendingForest++;
				}
			}
		}
		for (long key : zoomPlan.centre) {
			LodNode n = nodes.get(key);
			if (n != null && n.ready) {
				centreReady++;
			}
		}
		return String.format(Locale.ROOT, "ready %d/%d centre %d/%d (forest pending %d) | queue %d in flight %d upload %d built %d | %s", ready,
			zoomPlan.wanted.size(), centreReady, zoomPlan.centre.size(), pendingForest, queue.size(), inFlight.get(), pendingUpload.size(),
			builtNodes.get(), dev.extremehorizons.compat.bigglobe.BigGlobeCompat.LOADED ? dev.extremehorizons.compat.bigglobe.BigGlobeCompat.forestQueue() : "");
	}

	/** harness: a zoom is on and its first plan is in (D: a real zoom, not the unzoomed adaptive detail) */
	public boolean zoomOn() {
		return zoomActive && !zoomAdaptive && zoomPlanApplied;
	}

	/** every node the current zoom wants is on the GPU (false until the zoom's first plan is in) */
	public boolean zoomReady() {
		return !zoomActive || zoomPlanApplied && allReady(zoomPlan.wanted);
	}

	private boolean allReady(LongOpenHashSet keys) {
		for (long key : keys) {
			LodNode n = nodes.get(key);
			if (n == null || !n.ready) {
				return false;
			}
		}
		return true;
	}

	/**
	 * sort thread: re-sorts the queue for where the camera is now; stale tasks (unwanted or superseded nodes, whose
	 * state the render thread already reset) are dropped
	 */
	private void reprioritize() {
		int dropped = queue.rebuild(t -> {
			if (t.node.wanted && t.node.generation == t.generation) {
				double p = priority(t.node);
				return new Task(t.node, t.generation, p);
			}
			return null;
		});
		inFlight.addAndGet(-dropped);
	}

	private static final long UPLOAD_EXTRA_NANOS = 1_200_000L;
	private static final int UPLOAD_EXTRA_FACTOR = 8;

	private void processResults(LodRenderer r, EhConfig cfg) {
		Result res;
		while ((res = done.poll()) != null) {
			pendingUpload.add(res);
		}
		long budget = (long) cfg.uploadKiBPerFrame * 1024;
		long spent = 0;
		// past the budget while this frame spent under UPLOAD_EXTRA_NANOS on it (memcpy into the staging ring at
		// several GB/s: a join's saved LODs, ~350 MiB at quality 64, took 6 s at 1 MiB a frame)
		long uploadStart = System.nanoTime();
		long tUpload = 0, tSave = 0;
		int nodesUp = 0;
		while (!pendingUpload.isEmpty()) {
			Result rr = pendingUpload.peek();
			LodNode n = rr.node;
			if (rr.generation != n.generation || !nodes.containsKey(n.key) || nodes.get(n.key) != n) {
				pendingUpload.poll();
				continue;
			}
			if (!n.wanted && !n.ready) {
				// no longer needed: let it be rebuilt if it comes back
				n.state = LodNode.NEW;
				pendingUpload.poll();
				continue;
			}
			if (rr.meshes == KEEP_MESH) {
				pendingUpload.poll();
				n.state = LodNode.BUILT;
				n.forestPending = true; // built again by processForestPending once its forest is there
				forestWaiting.add(n);
				continue;
			}
			int bytes = 0;
			for (SectionMesh m : rr.meshes) {
				bytes += m.quads().length * 4;
			}
			if (spent > 0 && spent + bytes > budget
				&& (spent + bytes > budget * UPLOAD_EXTRA_FACTOR || System.nanoTime() - uploadStart > UPLOAD_EXTRA_NANOS)) {
				break;
			}
			long tu = System.nanoTime();
			boolean ok = upload(r, n, rr.meshes);
			tUpload += System.nanoTime() - tu;
			if (!ok) {
				break; // staging ring or arena full: retry next frame
			}
			nodesUp++;
			n.yLo = rr.yLo;
			n.yHi = rr.yHi;
			if (rr.yLo <= rr.yHi) {
				nodeRanges.put(n.key, ((long) rr.yLo << 32) | (rr.yHi & 0xFFFFFFFFL));
			} else {
				nodeRanges.remove(n.key);
			}
			pendingUpload.poll();
			spent += bytes;
			n.state = LodNode.BUILT;
			if (n.forestPending || n.foliagePending || n.treesFar) {
				forestWaiting.add(n);
			}
			if (rr.save && cache != null) {
				long tw = System.nanoTime();
				cache.write(n.key, rr.meshes, rr.guessed, (n.forestPending ? LodCache.FLAG_FOREST : 0) | (n.foliagePending ? LodCache.FLAG_FOLIAGE : 0)
					| (n.carved ? LodCache.FLAG_CARVED : 0) | (n.treesFar ? LodCache.FLAG_TREES_FAR : 0));
				tSave += System.nanoTime() - tw;
			}
			if (n.stale && n.wanted) {
				n.generation++;
				rebuilds[6]++;
				enqueue(n); // an older build's save: built again, after every node not shown yet (priority())
			}
			markDrawDirty(n.key);
			drawDirtyUploads = true;
		}
		long total = System.nanoTime() - uploadStart;
		if (total > 5_000_000L && slowLogOk()) {
			ExtremeHorizons.LOG.info("slow upload: {} ms for {} nodes ({} ms in upload, {} ms saving), {} still pending", String.format(Locale.ROOT, "%.1f", total / 1e6),
				nodesUp, String.format(Locale.ROOT, "%.1f", tUpload / 1e6), String.format(Locale.ROOT, "%.1f", tSave / 1e6), pendingUpload.size());
		}
	}

	private boolean upload(LodRenderer r, LodNode n, List<SectionMesh> meshes) {
		int count = meshes.size();
		int[] slots = new int[count];
		long[] offsets = new long[count];
		int[] quadCounts = new int[count];
		long totalBytes = 0;
		for (SectionMesh m : meshes) {
			totalBytes += (long) m.quadCount() * 8;
		}
		if (totalBytes + r.arena().reserve() > r.arena().stagingRoom()) {
			return false;
		}
		for (int i = 0; i < count; i++) {
			SectionMesh m = meshes.get(i);
			long off = r.arena().alloc(m.quadCount());
			if (off < 0) {
				// arena full: undo this node's allocations
				for (int j = 0; j < i; j++) {
					r.arena().free(offsets[j], quadCounts[j]);
					r.freeSlot(slots[j]);
				}
				r.reportArenaFull();
				return false;
			}
			if (!r.arena().upload(m.quads(), 0, m.quadCount(), off)) {
				// staging ring full after all (skipping the ring's end costs room the check above does not count): the
				// range would keep whatever geometry was there before, so undo this node and retry next frame
				r.arena().free(off, m.quadCount());
				for (int j = 0; j < i; j++) {
					r.arena().free(offsets[j], quadCounts[j]);
					r.freeSlot(slots[j]);
					slotOwner[slots[j]] = null;
				}
				return false;
			}
			int slot = r.allocSlot();
			int shift = Levels.sectionBlockShift(n.level);
			r.setSection(slot, n.x << shift, m.sectionY() << shift, n.z << shift, n.level, 0, off, m.counts(), m.kind() | m.bounds() << 2);
			if (slotHash != null && dev.extremehorizons.harness.Harness.slotHashes) {
				slotHash[slot] = quadHash(m.quads(), 0, m.quadCount() * 2);
				slotCanon[slot] = canonHash(m.quads(), m.quadCount());
			}
			slotOwner[slot] = n;
			slots[i] = slot;
			offsets[i] = off;
			quadCounts[i] = m.quadCount();
			uploadedQuads += m.quadCount();
		}
		// swap in the new mesh. The old one stays on the GPU until the draw list has switched (the draw set is rebuilt
		// at most every 25 ms for uploads): freeing it here left the node out of the picture for a frame or two, a
		// mountain blinking into sky whenever chunks loaded and nodes were rebuilt
		if (n.slots != null) {
			retired.add(new Retired(n.slots, n.offsets, n.quadCounts));
		}
		n.slots = slots;
		n.offsets = offsets;
		n.quadCounts = quadCounts;
		n.ready = true;
		return true;
	}

	private record Retired(int[] slots, long[] offsets, int[] quadCounts) {
	}

	/** meshes replaced by a rebuild, freed once the draw list stopped referencing them */
	private final ArrayList<Retired> retired = new ArrayList<>();

	private void freeRetired(LodRenderer r) {
		for (Retired m : retired) {
			for (int i = 0; i < m.slots.length; i++) {
				r.arena().free(m.offsets[i], m.quadCounts[i]);
				r.freeSlot(m.slots[i]);
				slotOwner[m.slots[i]] = null;
			}
		}
		retired.clear();
	}

	private static void release(LodRenderer r, LodNode n) {
		if (n.slots != null) {
			for (int i = 0; i < n.slots.length; i++) {
				r.arena().free(n.offsets[i], n.quadCounts[i]);
				r.freeSlot(n.slots[i]);
			}
		}
		n.slots = null;
		n.offsets = null;
		n.quadCounts = null;
		n.ready = false;
	}

	// ------------------------------------------------------------------ real chunks

	/**
	 * Where a dimension's LOD data lives: singleplayer in the world's own folder ({@code <world>/extremehorizons/<dim>},
	 * it goes wherever the world goes and is deleted with it), multiplayer in the game folder per server. Data of a
	 * world from before (game folder, {@code sp_<world>}) is moved over once.
	 */
	static Path dataDir(ClientLevel level) {
		Minecraft mc = Minecraft.getInstance();
		String dim = sanitize(level.dimension().identifier().toString());
		Path games = mc.gameDirectory.toPath().resolve("extremehorizons");
		if (mc.getSingleplayerServer() != null) {
			Path root = mc.getSingleplayerServer().getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
			Path dir = root.resolve("extremehorizons").resolve(dim);
			Path old = games.resolve("sp_" + sanitize(String.valueOf(root.getFileName()))).resolve(dim);
			if (!Files.exists(dir) && Files.isDirectory(old)) {
				try {
					Files.createDirectories(dir.getParent());
					Files.move(old, dir);
					ExtremeHorizons.LOG.info("LOD data of this world moved into the world folder: {}", dir);
				} catch (java.io.IOException e) {
					ExtremeHorizons.LOG.warn("could not move LOD data from {} into the world; starting there anew", old, e);
				}
			}
			return dir;
		}
		String world = mc.getCurrentServer() != null ? "mp_" + sanitize(mc.getCurrentServer().ip) : "unknown";
		return games.resolve(world).resolve(dim);
	}

	/**
	 * Saved meshes are only valid for the settings that shape them: trees, seed generation, real chunks... (another
	 * build of the mod: shown, then built again - LodCache.FLAG_STALE)
	 */
	private static String cacheKey(boolean seedGen) {
		EhConfig c = EhConfig.get();
		return "trees=" + c.trees + ";seed=" + seedGen + ";real=" + c.ingestChunks + ";exact=" + c.exactGeneration
			+ ";tints=" + c.bigGlobeTints + "/" + c.tintStep + ";dither=" + c.canopyDither + (c.exactTrees ? "" : ";xtrees=off");
	}

	private static String buildId;

	/** bug reports: the mod jar's CRC */
	public static String buildIdForReport() {
		return buildId();
	}

	/**
	 * bug reports: the node over (x, z) at every level - state, pending work, and each of its drawn sections (y, kind,
	 * coverage flags, quads per face, water, plants) from the renderer's section table
	 */
	/** distance bands of detailSample (blocks from the camera, upper bounds) */
	public static final int[] DETAIL_BANDS = {512, 2048, 8192, Integer.MAX_VALUE};

	/**
	 * render thread (harness detailwatch): how far the drawn LODs are from their final detail, per distance band: per band
	 * {area drawn, area at the final level, area times levels too coarse, area with nothing drawn}. The final level at
	 * a point is the finest ring that contains it
	 */
	public double[] detailSample(double camX, double camZ) {
		int nb = DETAIL_BANDS.length;
		double[] out = new double[nb * 4];
		int levels = origins.length / 2;
		if (levels == 0) {
			return out;
		}
		int q = quality;
		double drawnArea = 0;
		for (LodNode n : drawNodes) {
			double size = Levels.sectionBlocks(n.level);
			double cx = (n.x + 0.5) * size, cz = (n.z + 0.5) * size;
			int f = levels - 1;
			for (int l = 0; l < levels; l++) {
				int shift = Levels.sectionBlockShift(l);
				int nx = (int) Math.floor(cx) >> shift, nz = (int) Math.floor(cz) >> shift;
				int ox = origins[l * 2], oz = origins[l * 2 + 1];
				if (nx >= ox && nx < ox + q && nz >= oz && nz < oz + q) {
					f = l;
					break;
				}
			}
			double dx = Math.max(0, Math.abs(cx - camX) - size / 2), dz = Math.max(0, Math.abs(cz - camZ) - size / 2);
			double d = Math.sqrt(dx * dx + dz * dz);
			int b = 0;
			while (b < nb - 1 && d >= DETAIL_BANDS[b]) {
				b++;
			}
			double area = size * size;
			int excess = Math.max(0, n.level - f);
			out[b * 4] += area;
			if (excess == 0) {
				out[b * 4 + 1] += area;
			}
			out[b * 4 + 2] += area * excess;
			drawnArea += area;
		}
		// nothing drawn: the whole view's area minus what is drawn (into the last band)
		double view = (double) q * Levels.sectionBlocks(levels - 1);
		out[(nb - 1) * 4 + 3] = Math.max(0, view * view - drawnArea);
		return out;
	}

	/**
	 * harness (neardiag): the drawn nodes within {@code radius} blocks that are coarser than their final level, and
	 * what their final nodes are doing (missing, not wanted, queued with what priority, built but not shown...)
	 */
	public String nearDiag(double camX, double camZ, double radius) {
		int levels = origins.length / 2;
		if (levels == 0) {
			return "no rings";
		}
		int q = quality;
		int coarse = 0, finals = 0;
		java.util.Map<String, Integer> st = new java.util.TreeMap<>();
		double pMin = Double.MAX_VALUE, pMax = -Double.MAX_VALUE;
		StringBuilder ex = new StringBuilder();
		for (LodNode n : drawNodes) {
			double size = Levels.sectionBlocks(n.level);
			double cx = (n.x + 0.5) * size, cz = (n.z + 0.5) * size;
			double dx = Math.max(0, Math.abs(cx - camX) - size / 2), dz = Math.max(0, Math.abs(cz - camZ) - size / 2);
			if (dx * dx + dz * dz > radius * radius) {
				continue;
			}
			int f = levels - 1;
			for (int l = 0; l < levels; l++) {
				int shift = Levels.sectionBlockShift(l);
				int nx = (int) Math.floor(cx) >> shift, nz = (int) Math.floor(cz) >> shift;
				int ox = origins[l * 2], oz = origins[l * 2 + 1];
				if (nx >= ox && nx < ox + q && nz >= oz && nz < oz + q) {
					f = l;
					break;
				}
			}
			if (n.level <= f) {
				finals++;
				continue;
			}
			coarse++;
			int d = n.level - f;
			for (int j = 0; j < (1 << d); j++) {
				for (int i = 0; i < (1 << d); i++) {
					long k = Levels.nodeKey(f, (n.x << d) + i, (n.z << d) + j);
					LodNode c = nodes.get(k);
					String s;
					if (c == null) {
						s = desired.contains(k) ? "missing (desired)" : "missing";
					} else if (!c.wanted) {
						s = "not wanted";
					} else if (c.state == LodNode.QUEUED) {
						s = "queued" + (c.cacheMiss ? " (cache miss)" : "") + " wave " + c.wave;
						pMin = Math.min(pMin, c.priority);
						pMax = Math.max(pMax, c.priority);
						if (ex.length() < 400) {
							ex.append(' ').append(Levels.keyString(k)).append(" p=").append(String.format(Locale.ROOT, "%.2f", c.priority))
								.append(" now=").append(String.format(Locale.ROOT, "%.2f", priority(c)));
						}
					} else if (c.state == LodNode.BUILT && !c.ready) {
						s = "built, not uploaded";
					} else if (c.ready) {
						s = c.deepOnly ? "ready (deep only)" : "ready";
					} else {
						s = "state " + c.state;
					}
					st.merge(s, 1, Integer::sum);
				}
			}
		}
		// built since the last call, per level and wave; the queue by level, wave and priority band
		StringBuilder built = new StringBuilder(" | built since last:");
		for (int l = 0; l < Levels.MAX_LEVELS; l++) {
			for (int w = 0; w < 4; w++) {
				long v = builtByLevel.get(l * 4 + w), d = v - builtByLevelSeen[l * 4 + w];
				builtByLevelSeen[l * 4 + w] = v;
				if (d > 0) {
					built.append(" L").append(l).append(w == 0 ? "" : "w" + w).append('=').append(d);
				}
			}
		}
		java.util.Map<String, Integer> qh = new java.util.TreeMap<>();
		for (Task t : queue.snapshot()) {
			LodNode n = t.node;
			if (n.generation != t.generation || !n.wanted) {
				qh.merge("stale task", 1, Integer::sum);
				continue;
			}
			String band = t.priority < 0 ? "coarse" : t.priority < 1e4 ? "unchecked" : t.priority < 1e5 ? "miss" : "stale/carve";
			qh.merge(band + " L" + n.level + (n.wave == 0 ? "" : "w" + n.wave), 1, Integer::sum);
		}
		return String.format(Locale.ROOT, "neardiag r=%.0f: drawn final %d, coarser %d; their finals: %s; queued priority %.2f..%.2f; queue %d, pending upload %d, in flight %d;%s%s | queue: %s",
			radius, finals, coarse, st, pMin, pMax, queue.size(), pendingUpload.size(), inFlight.get(), ex, built, qh);
	}

	/** harness (forestnear): drawn nodes within radius waiting for their exact forest / their plants */
	public String forestNear(double camX, double camZ, double radius) {
		int drawn = 0, forest = 0, plants = 0;
		for (LodNode n : drawNodes) {
			double size = Levels.sectionBlocks(n.level);
			double cx = (n.x + 0.5) * size, cz = (n.z + 0.5) * size;
			double dx = Math.max(0, Math.abs(cx - camX) - size / 2), dz = Math.max(0, Math.abs(cz - camZ) - size / 2);
			if (dx * dx + dz * dz > radius * radius || n.level > 2) {
				continue;
			}
			drawn++;
			if (!n.exactTrees) {
				forest++;
			}
			if (n.foliagePending) {
				plants++;
			}
		}
		String pool;
		try {
			pool = dev.extremehorizons.compat.bigglobe.BigGlobeTints.forestStats();
		} catch (LinkageError | RuntimeException e) {
			pool = "-";
		}
		return String.format(Locale.ROOT, "forestnear r=%.0f: %d drawn levels 0-2, %d with stand-in trees, %d without their plants | %s", radius, drawn, forest, plants, pool);
	}

	private String rebuildStats() {
		StringBuilder sb = new StringBuilder(" | stale held for their forest " + staleHeld.get() + " | real only " + realOnlyNodes.get() + " | trees first " + treesFirst
			+ " | band by source (builds: overflow/bottom/top fails):");
		for (int s = 0; s < 5; s++) {
			sb.append(s == 0 ? " own " : " up" + s + " ").append(bandBy.get(s)).append(": ").append(bandFailBy.get(s * 4 + 1)).append('/')
				.append(bandFailBy.get(s * 4 + 2)).append('/').append(bandFailBy.get(s * 4 + 3));
		}
		sb.append(" | band fails per level:");
		for (int l = 0; l < Levels.MAX_LEVELS; l++) {
			if (bandLevel.get(l * 2) > 0) {
				sb.append(" L").append(l).append(' ').append(bandLevel.get(l * 2 + 1)).append('/').append(bandLevel.get(l * 2));
			}
		}
		sb.append(" | built again:");
		for (int b = 0; b < rebuilds.length; b++) {
			sb.append(' ').append(REBUILD_WHY[b]).append(' ').append(rebuilds[b]);
		}
		return sb.toString();
	}

	private String describeNode(LodNode n) {
		return "wave " + n.wave + (desired.contains(n.key) ? " desired" : "") + (refinedKeys.contains(n.key) ? " refined" : "") + " state " + n.state
			+ (n.ready ? " ready" : "") + (n.wanted ? " wanted" : "") + " fade " + n.fadeMode;
	}

	public String describeAt(double x, double z) {
		StringBuilder sb = new StringBuilder();
		LodRenderer r = LodRenderer.getIfCreated();
		int[] mirror = r != null ? r.sectionMirror() : null;
		for (int l = 0; l < Levels.MAX_LEVELS; l++) {
			int shift = Levels.sectionBlockShift(l);
			long key = Levels.nodeKey(l, (int) Math.floor(x) >> shift, (int) Math.floor(z) >> shift);
			LodNode n = nodes.get(key);
			if (n == null) {
				continue;
			}
			sb.append(Levels.keyString(key)).append(" wave ").append(n.wave).append(desired.contains(key) ? " desired" : "").append(refinedKeys.contains(key) ? " refined" : "")
				.append(drawNodes.contains(n) ? " DRAWN" : "").append(" state ").append(n.state).append(n.ready ? " ready" : "").append(n.wanted ? " wanted" : "")
				.append(n.forestPending ? " forestPending" : "").append(n.foliagePending ? " foliagePending" : "").append(" quads ").append(n.quads())
				.append(" y ").append(n.yLo).append("..").append(n.yHi).append('\n');
			if (n.slots != null && mirror != null) {
				for (int slot : n.slots) {
					int o = slot * 12;
					sb.append(String.format(java.util.Locale.ROOT, "   y %d kind %d flags %d faces %d %d %d %d %d %d water %d plants %d%n", mirror[o + 1],
						mirror[o + 9], mirror[o + 3] >>> 8, mirror[o + 5] & 0xFFFF, mirror[o + 5] >>> 16, mirror[o + 6] & 0xFFFF, mirror[o + 6] >>> 16,
						mirror[o + 7] & 0xFFFF, mirror[o + 7] >>> 16, mirror[o + 8], mirror[o + 10]));
				}
			}
		}
		return sb.toString();
	}

	/**
	 * What saved LODs look like: bump it whenever a change alters the meshes a node gets (a new value = every save is
	 * shown at once and built again in the background, once). It used to be the jar's CRC: every update rebuilt the
	 * whole saved world on the first join, minutes of background CPU, also for builds whose meshes were the same
	 */
	// 3: R78 nether (soul lava, rock layers, decoration, trees, structures, light); 4: R89 lava ends at its surface (the
	// faces are marked in the mesh: only levels 0-2 are built again, a ninth of a block shows no farther out)
	// 5: R102 faces beside water no longer lit by the water's surface code (every level: all of it built again)
	// 6: R108 redstone parts drawn (levels 0-2)
	// 7: R109 the cap's wall along node edges (every level with a cave line), R110 kelp, R111 ambient occlusion (level 0)
	// 8: R113 the cave line under water lies under the sea floor (every level, where chunks are stored over deep water)
	static final String LOD_OUTPUT = "lod-output-18"; // 18: R152 trees on the surface rules' ground with every step's features, plants at level 0, ground of modded biomes from the rules; 17: R149 frozen-water curtains on chunk borders, overhangs over cliffs; 16: R148 ice shows the biome's water (faces no longer merged across water colours); 15: R147 ordered trees out to level 2, coarse tree voxels by the half rule; 14: R147 shattered terrain (windswept savanna) as floating rock; 13: R146 thin snow folded into the ground at the coarse levels; 9: R121 snow on predicted trees; 10: R123 / R124 water and ground at the far levels; 11: R125 the world's own trees (levels 0-1); 12: R128 faces merged across biomes that look alike (same pixels, fewer quads: far water -20..-47%)
	/** dimensions with a roof (the nether): their own, so a nether-only change rebuilds no overworld saves */
	// 4: R79 far nether decoration; 5: R80 explored nether no longer cave (holes); 6: R89 exact tiles kept whole (were stone under the roof)
	// 7: R111 ambient occlusion (level 0)
	static final String LOD_OUTPUT_ROOF = "lod-output-7-roof";
	/** the End (and levels without sky light, no roof): their own, so an End-only change rebuilds nothing else */
	static final String LOD_OUTPUT_END = "lod-output-7-end"; // 7: R135 coarse islands sampled over each voxel's area (levels 6+) // 5: R124 islands kept at coarse levels (rounded under y 0 before: no outer islands past ~65k blocks), NaN density is air (the rings) // 3: R111 ambient occlusion (level 0) // 1: R82 explored End no longer cave (void cloud walls); 2: R95 the light under islands (every level)
	/** seed worlds with the structure layer (R86): the same as LOD_OUTPUT / LOD_OUTPUT_END above level 5 */
	// 6: R94 the ground under a house is raised to its ground level, not to its eaves (houses in shells of grass blocks):
	// seen where a house is drawn block by block or nearly, levels 0-2
	// 7: R102 (see LOD_OUTPUT)
	// 8: R108 (see LOD_OUTPUT)
	// 9 / end 4: R109-R111 (see LOD_OUTPUT)
	// 15: R146 thin snow folded at every level + R147 shattered terrain as floating rock (see LOD_OUTPUT; 1.0.1 left this at 14)
	// 18: R149 (see LOD_OUTPUT)
	// 19: R152 (see LOD_OUTPUT)
	static final String LOD_OUTPUT_STRUCTURES = "lod-output-19-structures", LOD_OUTPUT_END_STRUCTURES = "lod-output-8-end-structures"; // end 8: R135 (see LOD_OUTPUT_END)
	/**
	 * saves of older builds that differ from this one's only up to a level: the nodes above it are kept as they are
	 * (the R86-R88 structure saves again up to the structures' level, not 2: one of them may still be half way through
	 * its own rebuild)
	 */
	private static java.util.Map<String, Integer> olderOutputs(boolean structs) {
		int structureLevels = dev.extremehorizons.gen.structure.StructureModel.MAX_LEVEL;
		// (nothing older than R102 is partial: its change is in every level's meshes)
		// (overworld saves older than R109 are built again whole: the cap's wall is in every level's meshes; the End's and
		// the nether's only where the ambient occlusion is - level 0, the End's up to the structures' level to be safe)
		// (R125: the world's own trees are in levels 0-1 only)
		return java.util.Map.of(LOD_OUTPUT_END, structureLevels, "lod-output-2-end", structureLevels,
			"lod-output-3-end-structures", structureLevels, "lod-output-6-roof", 0, "lod-output-10", 1, "lod-output-12-structures", 1);
	}
	/**
	 * builds (jar CRCs) whose saves are lod-output-1: 959a73db (md5) and the R67 builds after it - checked to give the
	 * same meshes (band, band params, fast mesher, real-only: bandcheck / meshcheck / realcheck; the band only drops
	 * sealed geometry under the ground and the world's underside)
	 */
	static final java.util.Set<String> LOD_OUTPUT_SAME_AS = java.util.Set.of("5cd4ecdc", "eb75ce1f", "dd36d1d", "80b49e8c", "3aa7ecdc", "c4d7bfde");

	private static synchronized String buildId() {
		if (buildId == null) {
			buildId = "dev";
			try {
				var mod = net.fabricmc.loader.api.FabricLoader.getInstance().getModContainer(ExtremeHorizons.MOD_ID).orElse(null);
				if (mod != null) {
					for (Path p : mod.getOrigin().getPaths()) {
						if (Files.isRegularFile(p)) {
							java.util.zip.CRC32 crc = new java.util.zip.CRC32();
							crc.update(Files.readAllBytes(p));
							buildId = Long.toHexString(crc.getValue());
						}
					}
				}
			} catch (java.io.IOException | RuntimeException e) {
				ExtremeHorizons.LOG.debug("mod jar not readable for the LOD save key", e);
			}
		}
		return buildId;
	}

	private static String sanitize(String s) {
		return s.replaceAll("[^A-Za-z0-9._-]", "_");
	}

	/** any thread: is the manager running with a store (real chunks can be taken)? */
	public boolean acceptsRealChunks() {
		return store != null && running;
	}

	/** any thread: has (cx, cz) data from the world itself? */
	public boolean hasRealChunk(int cx, int cz) {
		return store != null && store.hasReal(cx, cz);
	}

	/** any thread: a snapshot of a real chunk (from the server: pregenerated ahead of the player) */
	public void acceptRealChunk(ChunkIngestor.Snapshot snap) {
		if (store == null || !running) {
			return;
		}
		int cx = snap.cx(), cz = snap.cz();
		ingestPool.execute(() -> {
			if (!running) {
				return;
			}
			try {
				RealChunk rc = ChunkIngestor.convert(snap);
				rc.stamp = System.currentTimeMillis();
				store.put(rc);
				ingested.incrementAndGet();
				realUpdate(rc);
			} catch (Throwable t) {
				ExtremeHorizons.LOG.warn("ingesting pregenerated chunk {},{} failed", cx, cz, t);
			}
		});
	}

	/** client thread: (re)read chunk (cx, cz) after {@code delayMs} (coalesced) */
	public void scheduleIngest(int cx, int cz, long delayMs) {
		if (store == null || !running) {
			return;
		}
		long now = System.currentTimeMillis();
		long k = ChunkPos.pack(cx, cz);
		// (a chunk that keeps changing - a running machine - is read again every 12 s at most: each read rebuilds its
		// LOD nodes at every level)
		long due = Math.max(now + delayMs, ingestRead.get(k) + 12_000L);
		long cur = ingestDue.getOrDefault(k, 0L);
		// the earliest wins: every further change used to push the read back (max) - a chunk whose blocks never stop
		// changing (a running farm, a redstone clock, growing kelp) was never read, and from afar a working machine stayed
		// the bare ground it was built on (R108). Now it is read when the first change is due and, if blocks changed
		// since, once more after the last of them (tickIngest)
		if (cur == 0L || due < cur || debugIngestPostpone) {
			ingestDue.put(k, debugIngestPostpone ? Math.max(cur, due) : due);
		}
		ingestChanged.put(k, now);
	}

	/** client thread: a chunk arrived - its first read, once its light has */
	public void chunkLoaded(int cx, int cz) {
		if (store == null || !running) {
			return;
		}
		long k = ChunkPos.pack(cx, cz);
		ingestFresh.add(k);
		// (not through scheduleIngest: arriving is no block change - counted as one, the first read took the chunk for
		// a running machine and put the next read 20 s out, past a build placed right after)
		long due = System.currentTimeMillis() + 1500L, cur = ingestDue.getOrDefault(k, 0L);
		if (cur == 0L || due < cur) {
			ingestDue.put(k, due);
		}
	}

	/** chunks that arrived and were not read yet (their light is applied a moment after their blocks) */
	private final it.unimi.dsi.fastutil.longs.LongOpenHashSet ingestFresh = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();

	/** harness A/B (R108): every change postpones a chunk's read, as before */
	public static volatile boolean debugIngestPostpone;
	/** per chunk waiting to be read: when a block of it last changed */
	private final Long2LongOpenHashMap ingestChanged = new Long2LongOpenHashMap();
	/** per chunk whose blocks were still changing when it was read: when that was */
	private final Long2LongOpenHashMap ingestRead = new Long2LongOpenHashMap();

	/**
	 * client thread: the chunk is being unloaded. A read that was still waiting is dropped, not done now: at this point
	 * the client's light for the chunk is no longer readable - a chunk read here was stored with sky light 0 under every
	 * overhang (the vines under a floating island: a black column from afar; the ground of a chunk that came and went
	 * within a second: black strips). It is read again 1.5 s after it loads the next time
	 */
	public void ingestBeforeUnload(LevelChunk chunk) {
		long k = ChunkPos.pack(chunk.getPos().x(), chunk.getPos().z());
		ingestChanged.remove(k);
		ingestRead.remove(k);
		ingestFresh.remove(k);
		ingestDue.remove(k);
	}

	/** client thread, once per tick: snapshot due chunks (cheap copies) and convert them off-thread */
	/**
	 * render thread, every frame: snapshots of chunks due for ingestion (a copy of their sections and light, which
	 * only the client thread may read), within a time budget: up to 24 per client tick used to cost 5-12 ms whenever a
	 * burst of chunks loaded while flying - the regular stutter. The rest waits for the next frames.
	 */
	public void tickIngest(long budgetNanos) {
		if (store == null || ingestDue.isEmpty()) {
			return;
		}
		long now = System.currentTimeMillis();
		long start = System.nanoTime();
		var it = ingestDue.long2LongEntrySet().fastIterator();
		int captured = 0;
		it.unimi.dsi.fastutil.longs.LongArrayList again = null;
		// time and count: one snapshot copies every section and light layer of a chunk (more in tall worlds)
		while (it.hasNext() && System.nanoTime() - start < budgetNanos && captured < 6) {
			var e = it.next();
			if (e.getLongValue() > now) {
				continue;
			}
			long k = e.getLongKey();
			it.remove();
			int cx = ChunkPos.getX(k), cz = ChunkPos.getZ(k);
			LevelChunk chunk = level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
			long changed = ingestChanged.remove(k);
			ingestFresh.remove(k);
			if (chunk == null) {
				continue;
			}
			if (changed != 0L && now - changed < 5000L) {
				// blocks changed after this read was scheduled: once more when they (and their light) have settled
				if (again == null) {
					again = new it.unimi.dsi.fastutil.longs.LongArrayList();
				}
				again.add(k);
				again.add(Math.max(changed + 6000L, now + 12_000L));
				ingestRead.put(k, now);
			} else {
				ingestRead.remove(k);
			}
			ChunkIngestor.Snapshot snap = ChunkIngestor.capture(level, chunk);
			captured++;
			ingestSnapshot(cx, cz, snap);
		}
		if (again != null) {
			for (int i = 0; i < again.size(); i += 2) {
				ingestDue.put(again.getLong(i), again.getLong(i + 1));
			}
		}
	}

	private void ingestSnapshot(int cx, int cz, ChunkIngestor.Snapshot snap) {
		{
			ingestPool.execute(() -> {
				if (!running) {
					return;
				}
				try {
					RealChunk rc = ChunkIngestor.convert(snap);
					rc.stamp = System.currentTimeMillis();
					RealChunk before = store.get(cx, cz);
					if (before != null && (before.stamp < 0 || EhConfig.get().debugCompareIngest)) {
						exactCheck(before, rc);
					}
					ingested.incrementAndGet();
					if (before != null && before.stamp >= 0 && before.sameData(rc)) {
						// the chunk as it was stored last time: its nodes (and their saved meshes) are up to date
						return;
					}
					store.put(rc);
					realUpdate(rc);
				} catch (Throwable t) {
					ExtremeHorizons.LOG.warn("ingesting chunk {},{} failed", cx, cz, t);
				}
			});
		}
	}

	/**
	 * render thread, 4 times a second: keep the exact-generation threads fed with the most useful tiles - nearest to
	 * where the camera will be in a few seconds, those in view first - inside exactRadiusChunks, skipping tiles the
	 * game itself is loading (they are ingested as real chunks) and tiles already known.
	 */
	private void planExact(EhConfig cfg) {
		long now = System.nanoTime();
		// camera velocity (blocks/s), smoothed: generation runs ahead of where the player is heading
		if (!Double.isNaN(lastVelX)) {
			double dt = (now - lastVelNanos) / 1e9;
			if (dt > 0.05) {
				double vx = (camX - lastVelX) / dt, vz = (camZ - lastVelZ) / dt;
				if (Math.abs(vx) < 500 && Math.abs(vz) < 500) {
					velX = velX * 0.7 + vx * 0.3;
					velZ = velZ * 0.7 + vz * 0.3;
				}
				lastVelX = camX;
				lastVelZ = camZ;
				lastVelNanos = now;
			}
		} else {
			lastVelX = camX;
			lastVelZ = camZ;
			lastVelNanos = now;
		}
		if (exact == null || store == null || !cfg.exactGeneration || now - lastExactPlan < 250_000_000L) {
			return;
		}
		lastExactPlan = now;
		for (Long k; (k = exactReturned.poll()) != null; ) {
			exactTiles.remove((long) k);
		}
		// moving: one tile at a time (exact generation is the heaviest background work, and the server is busy
		// generating the player's own chunks then; flying at full exact speed doubled the frame hitches)
		boolean moving = System.currentTimeMillis() < movingUntilMs;
		double speed = Math.sqrt(velX * velX + velZ * velZ);
		// the integrated server falling behind (heavy world gen mods generating the player's own chunks): exact
		// generation steps back to one tile until its ticks are comfortable again
		var server = Minecraft.getInstance().getSingleplayerServer();
		float tickMs = server != null ? server.getCurrentSmoothedTickTime() : 0f;
		serverBusy = serverBusy ? tickMs > 25f : tickMs > 38f;
		// flying fast: one tile; walking or normal flight: a third of the threads, so the area near the player keeps up
		// the player's own chunks behind (flew faster than the server generates): nothing new until they are in
		int cap = PregenBand.playerChunksBehind ? 0 : serverBusy ? 1 : !moving ? cfg.exactThreads * 2 : speed > 30 ? 1 : Math.max(2, cfg.exactThreads / 3);
		planStamps(cfg, Mth.floor(camX) >> 4, Mth.floor(camZ) >> 4, moving);
		int want = cap - exactInFlight.get();
		if (want <= 0) {
			exactPending = true;
			return;
		}
		int T = ExactGenerator.TILE;
		double px = camX + velX * 4, pz = camZ + velZ * 4;
		int ccx = Mth.floor(camX) >> 4, ccz = Mth.floor(camZ) >> 4;
		int rd = Minecraft.getInstance().options.getEffectiveRenderDistance();
		int r = cfg.exactRadiusChunks > 0 ? cfg.exactRadiusChunks : rd + 32;
		int t0x = Math.floorDiv(ccx - r, T), t1x = Math.floorDiv(ccx + r, T);
		int t0z = Math.floorDiv(ccz - r, T), t1z = Math.floorDiv(ccz + r, T);
		LongArrayList cand = new LongArrayList();
		DoubleArrayList prio = new DoubleArrayList();
		boolean bandCovers = cfg.exactSkipBand && cfg.pregen && pregenAllowed() && !moving && speed < 4 && !bigGlobe;
		// while a zoom is still streaming in, the CPU goes to it (and to exact tiles where it is aimed, below)
		int tzFirst = zoomActive && !zoomAdaptive && !zoomReady() ? t1z + 1 : t0z;
		for (int tz = tzFirst; tz <= t1z; tz++) {
			for (int tx = t0x; tx <= t1x; tx++) {
				long key = ChunkPos.pack(tx, tz);
				if (exactTiles.contains(key)) {
					continue;
				}
				double mx = (tx * T + T * 0.5) * 16, mz = (tz * T + T * 0.5) * 16;
				double dChunks = Math.sqrt((mx - camX) * (mx - camX) + (mz - camZ) * (mz - camZ)) / 16;
				if (dChunks > r + T) {
					continue;
				}
				// fully inside the render distance: the game loads these chunks itself
				int far = Math.max(Math.max(Math.abs(tx * T - ccx), Math.abs(tx * T + T - 1 - ccx)),
					Math.max(Math.abs(tz * T - ccz), Math.abs(tz * T + T - 1 - ccz)));
				if (far < rd - 1) {
					continue;
				}
				if (allKnown(tx * T, tz * T, T)) {
					exactTiles.add(key);
					continue;
				}
				// standing still, the band of real chunks (PregenBand) takes this tile's place within the minute: generating
				// it here first as well was a third of the LOD threads' time while an area loaded, for a stand-in. Looked at
				// again once the player moves (the band falls behind then)
				if (bandCovers && far <= cfg.pregenRadiusChunks) {
					continue;
				}
				double ex = mx - px, ez = mz - pz;
				double d = Math.sqrt(ex * ex + ez * ez);
				double facing = ((mx - camX) * lookX + (mz - camZ) * lookZ) / Math.max(1, Math.sqrt((mx - camX) * (mx - camX) + (mz - camZ) * (mz - camZ)));
				cand.add(key);
				prio.add(facing > 0.3 ? d * 0.6 : d);
			}
		}
		// zoomed in: the world's own generator where the view is aimed, nearest to the aim point first, before anything
		// else (zooming at a far mountain shows its real trees and surface after a few seconds)
		double fd = focusDist;
		if (zoomActive && !zoomAdaptive && fd > 0) {
			double fx = focusX, fz = focusZ;
			double radius = Math.max(48, Math.min(384, fd * zoomPlan.tanX * 1.1));
			int f0x = Math.floorDiv((int) Math.floor((fx - radius) / 16), T), f1x = Math.floorDiv((int) Math.floor((fx + radius) / 16), T);
			int f0z = Math.floorDiv((int) Math.floor((fz - radius) / 16), T), f1z = Math.floorDiv((int) Math.floor((fz + radius) / 16), T);
			for (int tz = f0z; tz <= f1z; tz++) {
				for (int tx = f0x; tx <= f1x; tx++) {
					long key = ChunkPos.pack(tx, tz);
					if (exactTiles.contains(key) || cand.contains(key)) {
						continue;
					}
					double mx = (tx * T + T * 0.5) * 16, mz = (tz * T + T * 0.5) * 16;
					double d = Math.sqrt((mx - fx) * (mx - fx) + (mz - fz) * (mz - fz));
					if (d > radius + T * 8 * 1.5) {
						continue;
					}
					int far = Math.max(Math.max(Math.abs(tx * T - ccx), Math.abs(tx * T + T - 1 - ccx)),
						Math.max(Math.abs(tz * T - ccz), Math.abs(tz * T + T - 1 - ccz)));
					if (far < rd - 1) {
						continue;
					}
					if (allKnown(tx * T, tz * T, T)) {
						exactTiles.add(key);
						continue;
					}
					cand.add(key);
					prio.add(-1e9 + d);
				}
			}
		}
		exactPending = !cand.isEmpty();
		if (cand.size() < want && learning != null) {
			// spare capacity: one exact tile where seed generation met a biome it can only guess
			long[] at = learning.takeSample();
			if (at != null) {
				long key = ChunkPos.pack(Math.floorDiv((int) at[0] >> 4, T), Math.floorDiv((int) at[1] >> 4, T));
				if (!exactTiles.contains(key)) {
					exactTiles.add(key);
					exactInFlight.incrementAndGet();
					int stx = ChunkPos.getX(key), stz = ChunkPos.getZ(key);
					double rx = at[0], rz = at[1];
					exactPool.execute(() -> runExact(stx, stz, rx, rz));
				}
			}
		}
		if (cand.isEmpty()) {
			return;
		}
		Integer[] order = new Integer[cand.size()];
		for (int i = 0; i < order.length; i++) {
			order[i] = i;
		}
		java.util.Arrays.sort(order, (a, b) -> Double.compare(prio.getDouble(a), prio.getDouble(b)));
		for (int i = 0; i < Math.min(want, order.length); i++) {
			long key = cand.getLong(order[i]);
			boolean structure = prio.getDouble(order[i]) >= 1e7 - 1;
			if (structure && structureInFlight.get() >= 2) {
				continue; // structure tiles: two at a time, a quiet background job (more made frames hitch while standing still)
			}
			exactTiles.add(key);
			exactInFlight.incrementAndGet();
			if (structure) {
				structureInFlight.incrementAndGet();
			}
			int tx = ChunkPos.getX(key), tz = ChunkPos.getZ(key);
			double rx = camX, rz = camZ;
			exactPool.execute(() -> {
				try {
					runExact(tx, tz, rx, rz);
				} finally {
					if (structure) {
						structureInFlight.decrementAndGet();
					}
				}
			});
		}
	}

	/** the tiles around surface structure sites (scanned on the scout thread when the player moved far enough) */
	// structure stamps: every surface structure within structureRadiusChunks, its pieces placed onto the predicted
	// ground (cheap: no world generation around it), nearest and most visible first, also while moving
	private final it.unimi.dsi.fastutil.longs.LongOpenHashSet stampedSites = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
	private final AtomicInteger stampInFlight = new AtomicInteger();
	private final AtomicInteger stampsDone = new AtomicInteger(), stampChunks = new AtomicInteger();
	private final AtomicLong stampNanos = new AtomicLong();

	/** nodes waiting to be built (any thread) */
	public int queuedNodes() {
		return queue.size();
	}

	/** threads of the game's own world generation busy now: Minecraft's worker pool and the generation steps */
	private static int gameWorldgenThreads() {
		int n = dev.extremehorizons.core.ParallelSteps.running();
		if (net.minecraft.util.Util.backgroundExecutor().service() instanceof java.util.concurrent.ForkJoinPool pool) {
			n += pool.getActiveThreadCount();
		}
		return n;
	}

	/** harness (nodecol): the stored real chunks laid over a volume as a build does; columns replaced */
	public int overlayForHarness(NodeVolume vol) {
		if (store == null || vol.level > realMaxLevel) {
			return 0;
		}
		return RealOverlay.apply(vol, store, level.getMinY(), level.getMaxY() + 1, level.getSeaLevel(), RealOverlay.noCaveLine(level));
	}

	/** harness: the seed context (null: no seed generation here) */
	public @Nullable SeedContext seedContext() {
		return seed;
	}

	/** the dimension is made of floating islands (the End): nothing is underground there */
	public boolean floatingIslands() {
		return seed != null && seed.floatingIslands;
	}

	/** harness A/B (R135): floating islands drawn as tall as their voxels, as before */
	public static volatile boolean debugNoYTop;

	/**
	 * R135: floating islands: the highest island's top (SeedContext.islandCeil) - no LOD geometry above it (a coarse voxel
	 * is thousands of blocks tall, the islands tens); 1e30 elsewhere
	 */
	public float yTop() {
		if (debugNoYTop) {
			return 1e30f;
		}
		SeedContext s = seed;
		if (s != null && s.floatingIslands) {
			int c = s.islandCeilIfKnown();
			if (c != Integer.MIN_VALUE) {
				return c + 1f;
			}
		}
		// R136b: every other world - nothing is above the build limit: a coarse voxel's top above it is rounding (land a
		// cube 16,000 blocks tall at level 14 next to flat sea, twice as tall a level further out: the levels' squares
		// from high up in the overworld too)
		return level != null ? level.getMaxY() + 1f : 1e30f;
	}

	/** harness: the structure layer (null: off) */
	public dev.extremehorizons.gen.structure.@Nullable StructureLayer structureLayer() {
		return structures;
	}

	public String stampStats() {
		if (structures != null) {
			return structures.stats();
		}
		List<StructureScout.Site> s = structureSites;
		return "structure stamps: sites " + (s == null ? 0 : s.size()) + ", done " + stampsDone.get() + ", chunks " + stampChunks.get()
			+ ", in flight " + stampInFlight.get() + String.format(Locale.ROOT, ", %.0f ms each", stampsDone.get() == 0 ? 0 : stampNanos.get() / 1e6 / stampsDone.get());
	}

	private void planStamps(EhConfig cfg, int ccx, int ccz, boolean moving) {
		if (cfg.structureRadiusChunks <= 0 || exact == null || store == null || structures != null) {
			return; // (with the structure layer the nodes hold their structures: nothing to scan for or stamp)
		}
		ensureSites(cfg, ccx, ccz);
		List<StructureScout.Site> s = structureSites;
		if (s == null) {
			return;
		}
		int cap = serverBusy || PregenBand.playerChunksBehind ? 0 : moving ? 1 : 2;
		for (StructureScout.Site site : s) {
			if (stampInFlight.get() >= cap) {
				break;
			}
			long k = ChunkPos.pack(site.cx(), site.cz());
			if (stampedSites.contains(k)) {
				continue;
			}
			stampedSites.add(k);
			if (store.hasReal(site.cx(), site.cz())) {
				continue;
			}
			stampInFlight.incrementAndGet();
			int sx = site.cx(), sz = site.cz();
			stampPool.execute(() -> runStamp(sx, sz));
		}
	}

	/** exact-generation thread */
	private void runStamp(int cx, int cz) {
		try {
			if (!running) {
				return;
			}
			List<RealChunk> out;
			dev.extremehorizons.core.CpuBudget.exactAcquire();
			long t0 = System.nanoTime();
			try {
				out = exact.stampStructures(cx, cz);
			} finally {
				stampNanos.addAndGet(System.nanoTime() - t0);
				dev.extremehorizons.core.CpuBudget.exactRelease();
			}
			for (RealChunk rc : out) {
				// never over the world's own data or a full prediction of the area (it has the structure already)
				if (running && !store.has(rc.cx, rc.cz)) {
					rc.stamp = -1;
					store.put(rc);
					stampChunks.incrementAndGet();
					realUpdate(rc);
				}
			}
			stampsDone.incrementAndGet();
		} catch (Throwable t) {
			if (running && !(t instanceof java.util.concurrent.CancellationException)) {
				ExtremeHorizons.LOG.warn("structure stamp at chunk {},{} failed", cx, cz, t);
			}
		} finally {
			stampInFlight.decrementAndGet();
		}
	}

	/** the structure sites around (ccx, ccz), rescanned on the scout thread after the player moved 32 chunks */
	private void ensureSites(EhConfig cfg, int ccx, int ccz) {
		List<StructureScout.Site> s = structureSites;
		long dx = ccx - scanCx, dz = ccz - scanCz;
		if ((s == null || dx * dx + dz * dz > 32L * 32) && scout != null && scoutBusy.compareAndSet(false, true)) {
			int rx = ccx, rz = ccz, radius = cfg.structureRadiusChunks;
			scanCx = ccx;
			scanCz = ccz;
			scoutPool.execute(() -> {
				try {
					if (running) {
						structureSites = scout.scan(rx, rz, radius);
						List<StructureScout.Site> found = structureSites;
						StringBuilder first = new StringBuilder();
						for (int i = 0; i < Math.min(6, found.size()); i++) {
							StructureScout.Site st = found.get(i);
							first.append(' ').append(st.name()).append('@').append(st.cx() * 16 + 8).append(',').append(st.cz() * 16 + 8);
						}
						ExtremeHorizons.LOG.info("structure sites within {} chunks: {} (nearest:{})", radius, found.size(), first);
					}
				} catch (Throwable t) {
					ExtremeHorizons.LOG.warn("structure scan failed", t);
				} finally {
					scoutBusy.set(false);
				}
			});
		}
	}

	private boolean allKnown(int cx0, int cz0, int n) {
		for (int cz = cz0; cz < cz0 + n; cz++) {
			for (int cx = cx0; cx < cx0 + n; cx++) {
				if (!store.has(cx, cz)) {
					return false;
				}
			}
		}
		return true;
	}

	private long forestCheck;

	/**
	 * render thread, twice a second: nodes built with stand-in trees while the exact forest (Big Globe) was being
	 * computed are rebuilt once it is there (asking also gets the missing parts computed)
	 */
	private LodNode[] pendingScan = new LodNode[256];
	/** built nodes whose forest or plants were pending when they were built (render thread) */
	private final it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet<LodNode> forestWaiting = new it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet<>();
	private int pendingCursor, pendingCount;

	private void processForestPending() {
		if (source == null) {
			processSeedTreesFar();
			return;
		}
		long now = System.currentTimeMillis();
		if (pendingCursor >= pendingCount) {
			if (now - forestCheck < 500) {
				return;
			}
			forestCheck = now;
			// the pending nodes, then checked a slice a frame: thousands of them (saved pending nodes, lakes still
			// being looked up) checked in one go stalled frames for up to 300 ms
			// (from the nodes built with their forest or plants pending - a walk over every node was 2-4 ms every half
			// second at detail 64)
			int k = 0;
			var wit = forestWaiting.iterator();
			while (wit.hasNext()) {
				LodNode n = wit.next();
				if (n.state != LodNode.BUILT || !(n.forestPending || n.foliagePending || n.treesFar) || nodes.get(n.key) != n) {
					wit.remove(); // built again (it comes back when it is built again) or gone
					continue;
				}
				if (k == pendingScan.length) {
					pendingScan = java.util.Arrays.copyOf(pendingScan, k * 2);
				}
				pendingScan[k++] = n;
			}
			pendingCount = k;
			pendingCursor = 0;
		}
		long t0 = System.nanoTime();
		while (pendingCursor < pendingCount && System.nanoTime() - t0 < 300_000L) { // 0.3 ms a frame: a full pass in ~0.5 s
			LodNode n = pendingScan[pendingCursor];
			pendingScan[pendingCursor++] = null;
			if (n.state != LodNode.BUILT) {
				continue;
			}
			if (n.treesFar && source.exactForestNear(n.level, n.x, n.z)) {
				// the player came within reach of the exact forest: from now on it waits for that like a node built with
				// stand-in trees (its regions are computed when pendingReady asks for them)
				n.treesFar = false;
				n.forestPending = true;
			}
			// each on its own: plants are not held back by a forest still being computed (it is rebuilt again for that)
			boolean forest = n.forestPending && source.pendingReady(n.level, n.x, n.z);
			// near the player its exact trees as soon as they are there, its lakes later: flying, lakes are looked up only
			// once the player slows down, and the stand-in trees stayed until then - swapped for other trees right as the
			// real chunks came in (trees appearing). The forest there is computed for the real chunks' trees anyway
			if (!forest && n.forestPending && !n.exactTrees && n.level <= 2 && nearestBlocks(n) < TREES_FIRST_BLOCKS
				&& source.treesReady(n.level, n.x, n.z)) {
				treesFirst++;
				why(n.key, 0);
				n.skipCache = true;
				dirtyFirst.put(n.key, 0L);
				dirtyLast.put(n.key, 0L);
				continue;
			}
			boolean plants = n.foliagePending && source.foliageReady(n.level, n.x, n.z);
			if (forest || plants) {
				if (forest) {
					why(n.key, 0);
				}
				if (plants) {
					why(n.key, 1);
				}
				n.forestPending &= !forest;
				n.foliagePending &= !plants;
				// saved with the stand-ins: the rebuild must not read it back. Not deleted: for a deep-only node the save is
				// its surface version (deep ones are never saved) - deleting it left the whole view around a cave to be
				// carved anew, minutes of coarse LODs after coming back up
				n.skipCache = true;
				dirtyFirst.put(n.key, 0L);
				dirtyLast.put(n.key, 0L);
			}
		}
	}

	// ------------------------------------------------------------------ deep-cave backstop

	private int backstopSlot = -1, backstopLevel = -1, backstopX, backstopY, backstopZ;
	private long backstopOff = -1;
	/**
	 * the backstop's roof and floor just outside the carved band (one quad each, own sections): the cube's own roof, 7000
	 * blocks up, was above the shaderpack's cloud layer - Bliss drew its sunlit clouds in front of it, and every gap in a
	 * cavern's ceiling glowed like daylight
	 */
	private int roofSlot = -1, floorSlot = -1, roofY = Integer.MIN_VALUE, floorY = Integer.MIN_VALUE;
	private long roofOff = -1, floorOff = -1;
	private boolean backstopOn;

	/**
	 * render thread, every frame: deep underground (cave mode 2) a box of dark rock far out around the camera, its six
	 * walls facing in, drawn as a cave mesh (only then) behind everything. Where neither the real chunks nor the LODs
	 * have anything - a gap a coarse level leaves in a cave, the caves past the carved levels - Bliss drew its sunny
	 * sky (light with no source); now it is rock far away, lit like the cave (sky light 0). The walls stand
	 * ~7000 blocks out, past the carved caves (CAVE_REACH 4096): nothing a cave shows is cut off.
	 */
	private void updateBackstop(LodRenderer r, LodRenderer.Frame f, EhConfig cfg) {
		// shaderpacks only: they draw their sky in gaps; the vanilla path's fog already is the dark (with night vision
		// the far wall showed as a grey box)
		boolean want = f.caveMode == 2 && cfg.caveBackstop && dev.extremehorizons.compat.IrisCompat.packInUse();
		if (want) {
			// just past the carved caves (4096 blocks): farther out, a shaderpack's distance fog turned the wall into its
			// sky colour (Bliss: the gaps still glowed)
			double dist = 6000.0;
			int level = Math.max(4, Math.min(15, (int) Math.ceil(Math.log(dist / 14.0) / Math.log(2))));
			int vox = 1 << level;
			// the camera stays near the box's middle (voxel 16 of 32): walls at voxels 2 and 30, 14 voxels out
			int ox = Math.floorDiv((int) Math.floor(f.camX), vox) * vox - 16 * vox;
			int oy = Math.floorDiv((int) Math.floor(f.camY), vox) * vox - 16 * vox;
			int oz = Math.floorDiv((int) Math.floor(f.camZ), vox) * vox - 16 * vox;
			if (backstopOff < 0) {
				var mats = dev.extremehorizons.data.MaterialRegistry.get();
				int v = mats.voxel(mats.idOf(net.minecraft.world.level.block.Blocks.DEEPSLATE.defaultBlockState()), 0, 0) & dev.extremehorizons.data.Voxel.SURFACE_MASK;
				int span = (31 << 15) | (31 << 20);
				int[] q = {
					30 | span | (0 << 25), v, // -X wall at x 30, facing the camera
					1 | span | (1 << 25), v, // +X at x 2
					(30 << 5) | span | (2 << 25), v, // -Y (the roof) at y 30
					(1 << 5) | span | (3 << 25), v, // +Y (the floor) at y 2
					(30 << 10) | span | (4 << 25), v,
					(1 << 10) | span | (5 << 25), v};
				long off = r.arena().alloc(6);
				if (off < 0) {
					return;
				}
				if (!r.arena().upload(q, 0, 6, off)) {
					r.arena().free(off, 6);
					return; // staging full this frame: again next frame
				}
				backstopOff = off;
				backstopSlot = r.allocSlot();
			}
			boolean moved = level != backstopLevel || ox != backstopX || oy != backstopY || oz != backstopZ;
			if (moved) {
				backstopLevel = level;
				backstopX = ox;
				backstopY = oy;
				backstopZ = oz;
				r.setSection(backstopSlot, ox, oy, oz, level, 0, backstopOff, new int[] {1, 1, 1, 1, 1, 1, 0, 0}, SectionMesh.KIND_CAVE);
			}
			if (roofOff < 0) {
				var mats = dev.extremehorizons.data.MaterialRegistry.get();
				int v = mats.voxel(mats.idOf(net.minecraft.world.level.block.Blocks.DEEPSLATE.defaultBlockState()), 0, 0) & dev.extremehorizons.data.Voxel.SURFACE_MASK;
				int span = (31 << 15) | (31 << 20);
				long ro = r.arena().alloc(1), fo = r.arena().alloc(1);
				if (ro < 0 || fo < 0) {
					if (ro >= 0) {
						r.arena().free(ro, 1);
					}
					if (fo >= 0) {
						r.arena().free(fo, 1);
					}
					return;
				}
				// the cube's roof quad (voxel y 30, facing down) and floor quad (voxel y 1, facing up), alone
				if (!r.arena().upload(new int[] {(30 << 5) | span | (2 << 25), v}, 0, 1, ro) || !r.arena().upload(new int[] {(1 << 5) | span | (3 << 25), v}, 0, 1, fo)) {
					r.arena().free(ro, 1);
					r.arena().free(fo, 1);
					return; // staging full this frame: again next frame
				}
				roofOff = ro;
				floorOff = fo;
				roofSlot = r.allocSlot();
				floorSlot = r.allocSlot();
			}
			// above / below everything the windowed carving draws (CAVE_WINDOW 160 around the window, 32-block steps)
			int wc = caveWindowY != Integer.MIN_VALUE ? caveWindowY : Math.floorDiv((int) Math.floor(f.camY), 32) * 32;
			int ry = wc + 160 + 48, fy = wc - 160 - 48;
			if (moved || ry != roofY || fy != floorY) {
				roofY = ry;
				floorY = fy;
				// roof plane = the bottom of voxel 30, floor plane = the top of voxel 1
				r.setSection(roofSlot, ox, ry - 30 * vox, oz, level, 0, roofOff, new int[] {0, 0, 1, 0, 0, 0, 0, 0}, SectionMesh.KIND_CAVE);
				r.setSection(floorSlot, ox, fy - 2 * vox, oz, level, 0, floorOff, new int[] {0, 0, 0, 1, 0, 0, 0, 0}, SectionMesh.KIND_CAVE);
				drawDirty = true;
			}
		}
		if (want != backstopOn) {
			backstopOn = want;
			drawDirty = true;
		}
	}

	private long lastDeepMs, lastReallyDeepMs, cavesCheckMs;
	private volatile boolean carveFirst;
	private boolean cavesOn;

	/**
	 * render thread, every frame: deep underground (LodHooks cave mode 2) the source carves caves into the nearest levels
	 * (Big Globe: its own caves; the LOD underground is otherwise filled, and from inside a cave other caves' pieces
	 * showed through the rock and the cave ended where the real chunks did). The nodes built filled are rebuilt, nearest
	 * first, every 2 s while wanted; a minute after the camera came up new nodes are filled again (cheaper, half the
	 * build time), carved ones stay.
	 */
	private void updateCaves(int caveMode) {
		if (source == null) {
			return;
		}
		long now = System.currentTimeMillis();
		if (caveMode == 2 || dev.extremehorizons.core.LodHooks.belowGround) {
			lastDeepMs = now; // carving starts as soon as the camera is under ground, not only once it is deep
		}
		if (caveMode == 2) {
			lastReallyDeepMs = now;
		}
		// deep down only the carved levels' cave meshes are drawn: they go before every level that does not carve
		// (3 s hysteresis, none once the camera is out in the open sky: a jump up from a cavern switched back 3 s late)
		boolean deepFirst = lastReallyDeepMs != 0 && now - lastReallyDeepMs < 3000 && caveMode != 0;
		if (deepFirst != carveFirst) {
			carveFirst = deepFirst;
			reprioritizePending = true;
			drawDirty = true;
			coverAll = true;
			if (!deepFirst) {
				// up again: the windowed nodes (rock outside their band) are not shown any more and built again
				caveWindowY = Integer.MIN_VALUE;
				source.setCaveWindow(Integer.MIN_VALUE);
				for (LodNode n : nodes.values()) {
					if (n.deepOnly) {
						why(n.key, 5);
						dirtyFirst.put(n.key, 0L);
						dirtyLast.put(n.key, 0L);
					}
				}
			}
		}
		if (deepFirst && caveMode == 2) {
			// the band follows the camera in 32-block steps while it is deep; nodes made for a band it left are built again
			// (not on the way out: it followed the camera up to the surface and queued the whole carved ring there)
			int wc = Math.floorDiv((int) Math.floor(camY), 32) * 32;
			if (caveWindowY == Integer.MIN_VALUE || Math.abs(wc - caveWindowY) > 96) {
				caveWindowY = wc;
				source.setCaveWindow(wc);
				cavesCheckMs = 0;
			}
		}
		// carving stays a minute after being under ground (in and out of a cave entrance), but not once the camera is out
		// in the open for a few seconds: the surface view does not need it, and every level 0-3 node was carved at full
		// height (300+ ms each) for that minute after leaving a cave
		if (caveMode == 0 && !dev.extremehorizons.core.LodHooks.belowGround) {
			if (outsideSinceMs == 0) {
				outsideSinceMs = now;
			}
		} else {
			outsideSinceMs = 0;
		}
		boolean want = lastDeepMs != 0 && now - lastDeepMs < 60_000 && (outsideSinceMs == 0 || now - outsideSinceMs < OUTSIDE_CAVES_OFF_MS);
		if (want != cavesOn) {
			cavesOn = want;
			source.setCavesWanted(want);
			cavesCheckMs = 0;
		}
		if (!cavesOn || now - cavesCheckMs < 2000) {
			return;
		}
		cavesCheckMs = now;
		for (LodNode n : nodes.values()) {
			if (n.state == LodNode.BUILT && source.carves(n.level) && (!n.carved || n.deepOnly && n.caveWindow != caveWindowY)) {
				why(n.key, 4);
				if (!n.carved) {
					n.skipCache = true; // its save is filled: carved now
				}
				dirtyFirst.put(n.key, 0L);
				dirtyLast.put(n.key, 0L);
			}
		}
	}

	private volatile int caveWindowY = Integer.MIN_VALUE;
	private long outsideSinceMs;
	private static final long OUTSIDE_CAVES_OFF_MS = 8000;

	/** harness (cavestate): cave carving state and the nodes around the camera */
	public String caveStats() {
		int deep = 0, carved = 0, built = 0, ready = 0, pending = 0, drawnDeep = 0;
		for (LodNode n : nodes.values()) {
			if (n.level > 3 || !n.wanted) {
				continue;
			}
			if (n.deepOnly) {
				deep++;
			}
			if (n.carved) {
				carved++;
			}
			if (n.state == LodNode.BUILT) {
				built++;
			}
			if (n.ready) {
				ready++;
			}
			if (n.state == LodNode.QUEUED) {
				pending++;
			}
			if (n.inDraw && n.deepOnly) {
				drawnDeep++;
			}
		}
		return "carveFirst " + carveFirst + ", window " + caveWindowY + ", backstop " + backstopOn + " level " + backstopLevel + " | levels 0-3 wanted: "
			+ deep + " windowed, " + carved + " carved, " + built + " built, " + ready + " ready, " + pending + " queued, " + drawnDeep + " windowed drawn";
	}

	/** drawn: on the GPU, and a windowed cave node only while deep underground */
	private boolean shown(LodNode n) {
		return n != null && n.ready && (!n.deepOnly || carveFirst);
	}

	/** render thread: nodes built with a guessed palette for a biome that has just been learned are rebuilt */
	private void processLearned() {
		if (learning == null) {
			return;
		}
		Integer b;
		while ((b = learning.learned.poll()) != null) {
			for (LodNode n : nodes.values()) {
				java.util.BitSet g = n.guessed;
				if (g != null && g.get(b)) {
					why(n.key, 3);
					dirtyFirst.put(n.key, 0L); // no more data is coming for it: rebuild at the next flush
					dirtyLast.put(n.key, 0L);
				}
			}
		}
	}

	/** exact-generation thread */
	private void runExact(int tx, int tz, double refX, double refZ) {
		try {
			if (!running) {
				return;
			}
			if (PregenBand.playerChunksBehind) {
				// queued while all was well, and now the player's own chunks are behind: not now
				exactReturned.add(ChunkPos.pack(tx, tz));
				return;
			}
			long a = System.nanoTime();
			List<RealChunk> out = exact.generate(tx, tz, refX, refZ);
			exactNanos.addAndGet(System.nanoTime() - a);
			exactTilesDone.incrementAndGet();
			for (RealChunk rc : out) {
				// chunks the player has seen (or the server pregenerated) are real; never replace them with generated ones
				if (running && !store.hasReal(rc.cx, rc.cz)) {
					rc.stamp = -1; // made by exact generation (a real chunk later replaces it and is compared with it)
					store.put(rc);
					exactChunks.incrementAndGet();
					realUpdate(rc);
				}
			}
		} catch (Throwable t) {
			if (running && !(t instanceof java.util.concurrent.CancellationException)) {
				ExtremeHorizons.LOG.warn("exact LOD generation of tile {},{} failed", tx, tz, t);
			}
		} finally {
			exactInFlight.decrementAndGet();
		}
	}

	// exact-generation check: real chunks compared with their generated version, column by column
	private final AtomicLong checkChunks = new AtomicLong(), checkColumns = new AtomicLong(), checkHeight = new AtomicLong(), checkMaterial = new AtomicLong();

	private final AtomicLong checkGround = new AtomicLong(), checkTrees = new AtomicLong();
	/** columns where the generated version is filled solid 8+ blocks higher / lower than the real one */
	private final AtomicLong checkCutHigh = new AtomicLong(), checkCutLow = new AtomicLong();
	private final AtomicLong[] checkTreesByEdge = {new AtomicLong(), new AtomicLong(), new AtomicLong(), new AtomicLong()};
	private final AtomicLong[] checkColsByEdge = {new AtomicLong(), new AtomicLong(), new AtomicLong(), new AtomicLong()};
	private final java.util.concurrent.atomic.AtomicBoolean checkDumped = new java.util.concurrent.atomic.AtomicBoolean();

	private void exactCheck(RealChunk gen, RealChunk real) {
		int height = 0, material = 0, ground = 0, trees = 0, cutHigh = 0, cutLow = 0;
		for (int c = 0; c < 256; c++) {
			int[] g = gen.column(c), r = real.column(c);
			if (gen.cut[c] > real.cut[c] + 8) {
				cutHigh++;
			} else if (gen.cut[c] < real.cut[c] - 8) {
				cutLow++;
			}
			int gy = topSolid(g), ry = topSolid(r);
			if (gy != ry) {
				height++;
			} else if (gy != Integer.MIN_VALUE && topMaterial(g) != topMaterial(r)) {
				material++;
			}
			if (groundY(g) != groundY(r)) {
				ground++;
			}
			if (treeTop(g) != treeTop(r)) {
				trees++;
			}
		}
		checkChunks.incrementAndGet();
		checkColumns.addAndGet(256);
		checkHeight.addAndGet(height);
		checkMaterial.addAndGet(material);
		checkGround.addAndGet(ground);
		checkTrees.addAndGet(trees);
		checkCutHigh.addAndGet(cutHigh);
		checkCutLow.addAndGet(cutLow);
		// by distance from the generation tile's edge (0 = border chunk): does an error come in from the tile ring?
		int T = ExactGenerator.TILE, lx = Math.floorMod(gen.cx, T), lz = Math.floorMod(gen.cz, T);
		int d = Math.min(Math.min(lx, T - 1 - lx), Math.min(lz, T - 1 - lz));
		checkTreesByEdge[d].addAndGet(trees);
		checkColsByEdge[d].addAndGet(256);
		if (height > 40 && dev.extremehorizons.harness.Harness.active() && checkDumped.compareAndSet(false, true)) {
			StringBuilder sb = new StringBuilder("chunk " + gen.cx + "," + gen.cz + ": generated / real, per column: topY:material groundY\n");
			for (int z = 0; z < 16; z++) {
				for (int x = 0; x < 16; x++) {
					int c = RealChunk.index(x, z);
					sb.append(String.format(Locale.ROOT, "%3d:%-4d/%3d:%-4d  ", topSolid(gen.column(c)), topMaterial(gen.column(c)),
						topSolid(real.column(c)), topMaterial(real.column(c))));
				}
				sb.append('\n');
			}
			for (int z = 0; z < 16; z++) {
				for (int x = 0; x < 16; x++) {
					int c = RealChunk.index(x, z);
					sb.append(String.format(Locale.ROOT, "%3d/%-3d ", groundY(gen.column(c)), groundY(real.column(c))));
				}
				sb.append('\n');
			}
			sb.append("generated runs of column 0: ").append(java.util.Arrays.toString(gen.column(0))).append('\n');
			sb.append("real runs of column 0:      ").append(java.util.Arrays.toString(real.column(0))).append('\n');
			dev.extremehorizons.harness.Harness.dump("exact-check.txt", sb.toString());
		}
	}

	/** highest solid that is not leaves or a log (the ground under trees) */
	private static int groundY(int[] col) {
		MaterialRegistry mats = MaterialRegistry.get();
		for (int i = 0; i + 1 < col.length; i += 2) {
			int m = col[i] & dev.extremehorizons.data.Voxel.MATERIAL_MASK;
			if (m != 0 && !mats.isPlant(m) && (mats.flagsOf(m) & MaterialRegistry.FLAG_LEAVES) == 0 && !mats.isLog(m)) {
				return col[i + 1];
			}
		}
		return Integer.MIN_VALUE;
	}

	/** top of leaves/logs in the column, MIN_VALUE when none */
	private static int treeTop(int[] col) {
		MaterialRegistry mats = MaterialRegistry.get();
		for (int i = 0; i + 1 < col.length; i += 2) {
			int m = col[i] & dev.extremehorizons.data.Voxel.MATERIAL_MASK;
			if (m != 0 && !mats.isPlant(m)) {
				return (mats.flagsOf(m) & MaterialRegistry.FLAG_LEAVES) != 0 || mats.isLog(m) ? col[i + 1] : Integer.MIN_VALUE;
			}
		}
		return Integer.MIN_VALUE;
	}

	/** world y of the first non-air run's top in a column (runs are value, top pairs from the top down) */
	private static int topSolid(int[] col) {
		for (int i = 0; i + 1 < col.length; i += 2) {
			int m = col[i] & dev.extremehorizons.data.Voxel.MATERIAL_MASK;
			if (m != 0 && !MaterialRegistry.get().isPlant(m)) {
				return col[i + 1];
			}
		}
		return Integer.MIN_VALUE;
	}

	private static int topMaterial(int[] col) {
		for (int i = 0; i + 1 < col.length; i += 2) {
			int m = col[i] & dev.extremehorizons.data.Voxel.MATERIAL_MASK;
			if (m != 0 && !MaterialRegistry.get().isPlant(m)) {
				return m;
			}
		}
		return 0;
	}

	/** exact generation has nothing left to do around the camera */
	public boolean exactIdle() {
		return exact == null || !EhConfig.get().exactGeneration
			|| (exactInFlight.get() == 0 && !exactPending && lastExactPlan != 0 && (learning == null || learning.pendingSamples() == 0));
	}

	private static double pct(long a, long b) {
		return b == 0 ? 0 : 100.0 * a / b;
	}

	/** what the LOD had for a chunk against the real chunk that replaced it */
	public String checkStats() {
		return String.format(Locale.ROOT, "check vs real: %d chunks, surface height differs %.2f%%, top block differs %.2f%%, ground differs %.2f%%, tree top differs %.2f%%, filled higher %.2f%% lower %.2f%%",
			checkChunks.get(), pct(checkHeight.get(), checkColumns.get()), pct(checkMaterial.get(), checkColumns.get()),
			pct(checkGround.get(), checkColumns.get()), pct(checkTrees.get(), checkColumns.get()), pct(checkCutHigh.get(), checkColumns.get()),
			pct(checkCutLow.get(), checkColumns.get()));
	}

	public String exactStats() {
		long tiles = exactTilesDone.get();
		return exact == null ? "exact generation off (no integrated server)" : String.format(Locale.ROOT,
			"exact tiles=%d chunks=%d (%.1f ms/tile, %d threads) inflight=%d samples pending=%d learned=%d | check vs real: %d chunks, surface height differs %.2f%%, top block differs %.2f%%, ground differs %.2f%%, tree top differs %.2f%%, filled higher %.2f%% lower %.2f%%",
			tiles, exactChunks.get(), tiles == 0 ? 0 : exactNanos.get() / 1e6 / tiles, EhConfig.get().exactThreads, exactInFlight.get(),
			learning == null ? 0 : learning.pendingSamples(), dev.extremehorizons.gen.SurfacePalette.learnedEntries().size(),
			checkChunks.get(), pct(checkHeight.get(), checkColumns.get()), pct(checkMaterial.get(), checkColumns.get()),
			pct(checkGround.get(), checkColumns.get()), pct(checkTrees.get(), checkColumns.get()), pct(checkCutHigh.get(), checkColumns.get()),
			pct(checkCutLow.get(), checkColumns.get())) + String.format(Locale.ROOT, " | tree top differs by tile edge distance 0..3: %.1f%% %.1f%% %.1f%% %.1f%%",
				pct(checkTreesByEdge[0].get(), checkColsByEdge[0].get()), pct(checkTreesByEdge[1].get(), checkColsByEdge[1].get()),
				pct(checkTreesByEdge[2].get(), checkColsByEdge[2].get()), pct(checkTreesByEdge[3].get(), checkColsByEdge[3].get()))
			+ " | ms " + exact.timings();
	}

	/** render thread: nodes that contain freshly stored real chunks are rebuilt (at most twice a second) */
	private void dirtyNode(long nk) {
		long now = System.currentTimeMillis();
		dirtyFirst.putIfAbsent(nk, now);
		dirtyLast.put(nk, now);
		why(nk, 2);
		if (cache != null) {
			cache.invalidate(nk); // also when the node is not shown now: its saved mesh is out of date
		}
	}

	/** the dirty nodes' flush ran out of its frame budget: it goes on next frame */
	private boolean dirtyFlushing;

	private void processRealUpdates() {
		RealUpdate u;
		// at most ~1 ms a frame (a burst of real chunks was a 6 ms frame); the nodes wait for quiet anyway (DIRTY_QUIET_MS)
		long t0 = System.nanoTime();
		while (System.nanoTime() - t0 < 1_000_000L && (u = realUpdates.poll()) != null) {
			int cx = ChunkPos.getX(u.key()), cz = ChunkPos.getZ(u.key());
			// a chunk on a node's edge is also the border column of the node next to it: where a cave crosses that
			// edge, the next node's wall against it is out of date too (the surface has skirts; caves do not)
			int edges = u.edges();
			for (int l = 0; l <= Math.min(realMaxLevel, Levels.MAX_LEVELS - 1); l++) {
				int nx = cx >> (l + 1), nz = cz >> (l + 1), last = (1 << (l + 1)) - 1;
				dirtyNode(Levels.nodeKey(l, nx, nz));
				int rx = cx - (nx << (l + 1)), rz = cz - (nz << (l + 1));
				if (rx == 0 && (edges & RealChunk.EDGE_WEST) != 0) {
					dirtyNode(Levels.nodeKey(l, nx - 1, nz));
				} else if (rx == last && (edges & RealChunk.EDGE_EAST) != 0) {
					dirtyNode(Levels.nodeKey(l, nx + 1, nz));
				}
				if (rz == 0 && (edges & RealChunk.EDGE_NORTH) != 0) {
					dirtyNode(Levels.nodeKey(l, nx, nz - 1));
				} else if (rz == last && (edges & RealChunk.EDGE_SOUTH) != 0) {
					dirtyNode(Levels.nodeKey(l, nx, nz + 1));
				}
			}
		}
		long now = System.currentTimeMillis();
		if (dirtyFirst.isEmpty() || !dirtyFlushing && now - lastDirtyFlush < 500) {
			return;
		}
		if (!dirtyFlushing) {
			lastDirtyFlush = now;
		}
		// ~1 ms a frame as well: flying, hundreds of nodes came due at once and were queued in one frame (3-7 ms); what is
		// left goes on next frame (handled entries leave the map, a new pass skips them)
		long tFlush = System.nanoTime();
		dirtyFlushing = false;
		var it = dirtyFirst.long2LongEntrySet().fastIterator();
		while (it.hasNext()) {
			if (System.nanoTime() - tFlush > 1_000_000L) {
				dirtyFlushing = true;
				break;
			}
			var e = it.next();
			long key = e.getLongKey();
			if (now - dirtyLast.get(key) < DIRTY_QUIET_MS && now - e.getLongValue() < DIRTY_MAX_WAIT_MS) {
				continue; // more chunks are still arriving around it
			}
			it.remove();
			dirtyLast.remove(key);
			int w = dirtyWhy.remove(key);
			LodNode n = nodes.get(key);
			if (n != null && n.wanted && n.state != LodNode.QUEUED && n.state != LodNode.NEW) {
				for (int b = 0; b < rebuilds.length; b++) {
					if ((w & (1 << b)) != 0) {
						rebuilds[b]++;
					}
				}
				n.generation++;
				enqueue(n);
			} else if (n != null && !n.wanted) {
				// a kept node (zoom, linger) out of date now: its part of the draw set again - the whole tree for it was
				// 8-18 ms frames every few seconds while flying at detail 64 (nodes left behind get dirty all the time)
				n.lingerUntilMs = 0;
				drawDirty = true;
				markDrawDirty(n.key);
			}
		}
	}

	// ------------------------------------------------------------------ draw set

	private void computeDrawSet(LodRenderer r) {
		drawNodes.clear();
		drawRenderer = r;
		drawNowMs = System.currentTimeMillis();
		if (origins.length == 0) {
			r.setDrawList(new IntArrayList());
			return;
		}
		long tPart = System.nanoTime();
		int top = origins.length / 2 - 1;
		int q = quality;
		int ox = origins[top * 2], oz = origins[top * 2 + 1];
		int up = Math.max(0, rootLevel - top);
		int rl = top + up;
		int rx0 = ox >> up, rz0 = oz >> up, rx1 = (ox + q - 1) >> up, rz1 = (oz + q - 1) >> up;
		EhConfig cfg = EhConfig.get();
		// the whole tree again: asked for, zoomed (its plan reaches across roots), no waves (refined() follows the rings'
		// origins: any move changes every root), or the roots changed level
		boolean realZoom = zoomActive && !zoomAdaptive;
		boolean full = coverAll || realZoom || zoomWasActive || !cfg.lodWaves || !cfg.incrementalDraw || rl != rootDrawLevel;
		if (full) {
			cells.clear();
			dirtyCells.clear();
			blocks.clear();
			dirtyBlocks.clear();
		}
		String why = !full ? null : coverAll ? "asked" : realZoom || zoomWasActive ? "zoom" : rl != rootDrawLevel ? "root level" : "config";
		int dirtyCount = dirtyRoots.size();
		coverAll = false;
		zoomWasActive = realZoom;
		rootDrawLevel = rl;
		long coverMs = System.currentTimeMillis();
		if (full || rx0 != rootX0 || rz0 != rootZ0 || rx1 != rootX1 || rz1 != rootZ1) {
			var rit = rootDraw.long2ObjectEntrySet().fastIterator();
			while (rit.hasNext()) {
				var e = rit.next();
				long rk = e.getLongKey();
				int x = Levels.keyX(rk), z = Levels.keyZ(rk);
				if (Levels.keyLevel(rk) != rl || x < rx0 || x > rx1 || z < rz0 || z > rz1) {
					dropRoot(e.getValue());
					rit.remove();
				}
			}
		}
		rootX0 = rx0;
		rootZ0 = rz0;
		rootX1 = rx1;
		rootZ1 = rz1;
		drawSlots.clear();
		drawKeys.clear();
		drawSlotArrays.clear();
		for (int z = rz0; z <= rz1; z++) {
			for (int x = rx0; x <= rx1; x++) {
				long rk = Levels.nodeKey(rl, x, z);
				RootDraw rd = rootDraw.get(rk);
				if (rd == null || full || dirtyRoots.contains(rk)) {
					if (rd == null) {
						rd = new RootDraw();
						rootDraw.put(rk, rd);
					}
					coverRoot(rd, rl, x, z, coverMs, full);
					rootsCovered++;
				} else {
					drawNodes.addAll(rd.nodes);
					rootsKept++;
				}
				drawSlots.addElements(drawSlots.size(), rd.slots, 0, rd.slotCount);
				drawKeys.addElements(drawKeys.size(), rd.keys.elements(), 0, rd.keys.size());
				drawSlotArrays.addElements(drawSlotArrays.size(), rd.slotArrays, 0, rd.nodes.size());
			}
		}
		dirtyRoots.clear();
		if (cfg.debugDrawCheck && !full && !cfg.lodFade) {
			// the whole tree again, compared (no fades: cover() has no other side effects)
			ObjectArrayList<LodNode> inc = new ObjectArrayList<>(drawNodes);
			drawNodes.clear();
			cellsOff = true;
			for (int z = rz0; z <= rz1; z++) {
				for (int x = rx0; x <= rx1; x++) {
					cover(rl, x, z);
				}
			}
			cellsOff = false;
			it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet<LodNode> a = new it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet<>(inc);
			it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet<LodNode> b = new it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet<>(drawNodes);
			drawChecks++;
			if (!a.equals(b) || inc.size() != drawNodes.size()) {
				drawCheckDiffs++;
				if (drawCheckDiffs <= 5) {
					int onlyInc = 0, onlyFull = 0;
					for (LodNode n : a) {
						if (!b.contains(n)) {
							onlyInc++;
							if (onlyInc <= 3) {
								ExtremeHorizons.LOG.info("draw check: only incremental {} {}", Levels.keyString(n.key), describeNode(n));
							}
						}
					}
					for (LodNode n : b) {
						if (!a.contains(n)) {
							onlyFull++;
							if (onlyFull <= 3) {
								ExtremeHorizons.LOG.info("draw check: only whole {} {}", Levels.keyString(n.key), describeNode(n));
							}
						}
					}
					ExtremeHorizons.LOG.info("draw check differs: {} only incremental, {} only whole", onlyInc, onlyFull);
				}
			}
			drawNodes.clear();
			drawNodes.addAll(inc);
			// the drawn flags: set on exactly the drawn nodes (eviction trusts them)
			int flagWrong = 0;
			for (LodNode n : nodes.values()) {
				if (n.inDraw != a.contains(n)) {
					flagWrong++;
				}
			}
			for (LodNode n : inc) {
				if (!n.inDraw) {
					flagWrong++;
				}
			}
			if (flagWrong > 0) {
				drawCheckDiffs++;
				if (drawCheckDiffs <= 5) {
					ExtremeHorizons.LOG.info("draw check: {} nodes with a wrong drawn flag", flagWrong);
				}
			}
			// the sections drawn (copied from the roots' and cells' arrays) = the drawn nodes' sections now
			int[] want = inc.stream().filter(n -> n.slots != null).flatMapToInt(n -> java.util.Arrays.stream(n.slots)).sorted().toArray();
			int[] have = drawSlots.toIntArray();
			java.util.Arrays.sort(have);
			if (!java.util.Arrays.equals(want, have)) {
				drawCheckDiffs++;
				if (drawCheckDiffs <= 5) {
					ExtremeHorizons.LOG.info("draw check: sections differ ({} drawn, {} from the nodes)", have.length, want.length);
				}
			}
		}
		long coverNs = System.nanoTime() - tPart;
		if (coverNs > 8_000_000L && slowLogOk()) {
			ExtremeHorizons.LOG.info("slow cover: {} ms, {} ({} dirty roots of {}), {} nodes drawn", String.format(Locale.ROOT, "%.1f", coverNs / 1e6),
				full ? "whole tree: " + why : "incremental", dirtyCount, rootDraw.size(), drawNodes.size());
		}
		tPart = drawPart(0, tPart);
		dev.extremehorizons.core.GpuMarks.markOnly(dev.extremehorizons.core.GpuMarks.DS_COVER);
		lastDrawNodes = drawNodes.size();
		// R129: the sections each drawn node is drawn with now (its slots array at this moment): a node rebuilt before the
		// next draw set gets new slots, but the draw list keeps drawing these until then - the coverage flags must go on
		// these (VanillaCoverage), or the drawn ones lost theirs: the LOD's water over real water for a frame, flashes of
		// paler chunk-shaped squares while flying
		// (drawSlotArrays: copied root by root above, in drawNodes' order - R152)
		if (cfg.debugDrawCheck) {
			// R152: the copied slot arrays are the drawn nodes' own (the same array objects)
			int bad = drawSlotArrays.size() != drawNodes.size() ? 1 : 0;
			for (int i = 0; bad == 0 && i < drawNodes.size(); i++) {
				if (drawSlotArrays.get(i) != drawNodes.get(i).slots) {
					bad = i + 2;
				}
			}
			slotArrayChecks++;
			if (bad != 0) {
				slotArrayDiffs++;
				if (slotArrayDiffs <= 5) {
					ExtremeHorizons.LOG.info("draw check: slot arrays differ ({} arrays, {} nodes, first at {})", drawSlotArrays.size(), drawNodes.size(), bad - 2);
				}
			}
		}
		lastDrawSections = drawSlots.size();
		if (backstopOn && backstopSlot >= 0) {
			drawSlots.add(backstopSlot);
			if (roofSlot >= 0) {
				drawSlots.add(roofSlot);
				drawSlots.add(floorSlot);
			}
		}
		dev.extremehorizons.core.GpuMarks.markOnly(dev.extremehorizons.core.GpuMarks.DS_ARRAYS);
		edgeWalls.addSlots(drawSlots);
		dev.extremehorizons.core.GpuMarks.markOnly(dev.extremehorizons.core.GpuMarks.DS_WALLS);
		r.setDrawList(drawSlots);
		dev.extremehorizons.core.GpuMarks.markOnly(dev.extremehorizons.core.GpuMarks.DS_LIST);
		tPart = drawPart(1, tPart);
		freeRetired(r);
		edgeWalls.freeRetired(r);
		tPart = drawPart(2, tPart);
		if (zoomActive && zoomPlanApplied) {
			if (zoomCentreReadyNanos == 0 && allReady(zoomPlan.centre)) {
				zoomCentreReadyNanos = System.nanoTime();
			}
			if (zoomReadyNanos == 0 && allReady(zoomPlan.wanted)) {
				zoomReadyNanos = System.nanoTime();
				ExtremeHorizons.LOG.debug("zoom refined: {}", zoomStats());
			}
		}
		// evict what is neither wanted nor drawn (zoom nodes linger a while, so zooming back in is instant); at most
		// every 100 ms (a walk over every node)
		long nowMs = System.currentTimeMillis();
		if (nowMs - lastEvictMs < 100) {
			return;
		}
		lastEvictMs = nowMs;
		long tEvict = System.nanoTime();
		// a backstop only (every unwanted node is listed): every node checked once a minute, a slice each time (the whole
		// walk at once was 10 ms at detail 64)
		if (sweepAt >= sweepNodes.size() && nowMs - lastSweepMs >= 60_000) {
			lastSweepMs = nowMs;
			sweepNodes.clear();
			sweepNodes.addAll(nodes.values());
			sweepAt = 0;
		}
		for (int end = Math.min(sweepNodes.size(), sweepAt + 2048); sweepAt < end; sweepAt++) {
			LodNode n = sweepNodes.get(sweepAt);
			sweepNodes.set(sweepAt, null);
			if (!n.wanted && nodes.get(n.key) == n) {
				listForEviction(n);
			}
		}
		if (sweepAt >= sweepNodes.size() && !sweepNodes.isEmpty()) {
			sweepNodes.clear();
			sweepAt = 0;
		}
		// at most ~1.5 ms a pass (7000 nodes left behind at once were 14 ms): the rest goes on 100 ms later
		int keep = 0;
		int i = 0;
		for (; i < evictList.size(); i++) {
			if ((i & 63) == 0 && System.nanoTime() - tEvict > 1_500_000L) {
				break;
			}
			LodNode n = evictList.get(i);
			if (n.wanted || nodes.get(n.key) != n) {
				n.evictListed = false; // wanted again, or gone
				continue;
			}
			if (!n.inDraw && n.lingerUntilMs <= nowMs) {
				if (n.slots != null) {
					for (int s : n.slots) {
						slotOwner[s] = null;
					}
				}
				release(r, n);
				nodeRanges.remove(n.key);
				nodeBands.remove(n.key);
				n.generation++;
				nodes.remove(n.key);
				if (n.level <= CELL_LEVEL) {
					// a cell out of the draw set that still lists it is made again when it is next drawn
					int cs = CELL_LEVEL - n.level;
					long ck = Levels.nodeKey(CELL_LEVEL, n.x >> cs, n.z >> cs);
					CellDraw cd = cells.get(ck);
					if (cd != null && !cd.inSet) {
						cells.remove(ck);
					}
				}
				if (n.level <= BLOCK_LEVEL) {
					int bs = BLOCK_LEVEL - n.level;
					long bk = Levels.nodeKey(BLOCK_LEVEL, n.x >> bs, n.z >> bs);
					BlockDraw bd = blocks.get(bk);
					if (bd != null && !bd.inSet) {
						blocks.remove(bk);
					}
				}
				n.evictListed = false;
				continue;
			}
			evictList.set(keep++, n);
		}
		for (; i < evictList.size(); i++) {
			evictList.set(keep++, evictList.get(i));
		}
		evictList.size(keep);
		long evictNs = System.nanoTime() - tPart;
		if (evictNs > 5_000_000L && slowLogOk()) {
			ExtremeHorizons.LOG.info("slow eviction: {} ms, {} listed", String.format(Locale.ROOT, "%.1f", evictNs / 1e6), evictList.size());
		}
		drawPart(3, tPart);
	}

	/** level cross-fade: a coarser node on screen fades out over the finer nodes replacing it, which fade in */
	public static final int FADE_IN = 1, FADE_OUT = 2;
	private static final long FADE_MS = 600;
	/** nodes with a cross-fade running (render thread) */
	private final java.util.ArrayList<LodNode> fading = new java.util.ArrayList<>();

	/** harness: nodes in a level cross-fade right now, and how many fades started so far */
	public int fadingNow() {
		return fading.size();
	}

	public long fadesStarted, fadeRepeats, fadeRepeatsOut;
	private final it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap lastFadeMs = new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap();
	private long drawNowMs;

	private void setFade(LodRenderer r, LodNode n, int mode, long start) {
		if (mode != 0) {
			fadesStarted++;
			// harness: the same node fading again within 5 s (a level going back and forth)
			long prev = lastFadeMs.put(n.key, start);
			if (prev != lastFadeMs.defaultReturnValue() && start - prev < 5000) {
				fadeRepeats++;
				if (mode == FADE_OUT) {
					fadeRepeatsOut++;
				}
			}
			if (lastFadeMs.size() > 200_000) {
				lastFadeMs.clear();
			}
		}
		n.fadeMode = mode;
		n.fadeStartMs = start;
		int v = mode == 0 ? 0 : mode | (int) ((start & 0x3FFFFFFFL) << 2);
		if (n.slots != null) {
			for (int s : n.slots) {
				r.setSectionFade(s, v);
			}
		}
		if (mode != 0 && !n.inFading) {
			n.inFading = true;
			fading.add(n);
		}
	}

	/** render thread, every frame: ends finished cross-fades (a node that faded out leaves the draw set) */
	private void updateFades(LodRenderer r) {
		if (fading.isEmpty()) {
			return;
		}
		long now = System.currentTimeMillis();
		// (one pass keeping the ones still fading: remove(i) moved the rest of a list of thousands each time)
		int w = 0;
		for (int i = 0; i < fading.size(); i++) {
			LodNode n = fading.get(i);
			if (now - n.fadeStartMs < FADE_MS) {
				fading.set(w++, n);
				continue;
			}
			n.inFading = false;
			if (n.fadeMode == FADE_OUT) {
				drawDirty = true;
				markDrawDirty(n.key);
				if (deferringDraw && drawSetOnce) {
					// stays in the draw list, fully faded out, until the deferred draw set leaves it out
					fadeOutsDone.add(n);
					continue;
				}
				n.inDraw = false; // off screen now: no new fade-out for it next draw set
			}
			n.fadeMode = 0;
			if (n.slots != null) {
				for (int s : n.slots) {
					r.setSectionFade(s, 0);
				}
			}
		}
		fading.subList(w, fading.size()).clear();
	}

	private LodRenderer drawRenderer;

	private boolean cover(int l, int x, int z) {
		if (l != CELL_LEVEL && l != BLOCK_LEVEL || cellsOff || zoomActive && !zoomAdaptive || !EhConfig.get().incrementalDraw) {
			return coverNode(l, x, z);
		}
		if (l == BLOCK_LEVEL) {
			return EhConfig.get().drawBlocks ? coverBlock(x, z) : coverNode(l, x, z);
		}
		long key = Levels.nodeKey(l, x, z);
		CellDraw c = cells.get(key);
		if (c != null && !dirtyCells.contains(key)) {
			if (recordSegs) {
				segStart.add(drawNodes.size());
				segCell.add(c);
			}
			drawNodes.addAll(c.nodes);
			cellsReused++;
			return c.result;
		}
		int mark = drawNodes.size();
		boolean r = coverNode(l, x, z);
		if (c == null) {
			c = new CellDraw();
			cells.put(key, c);
		}
		if (recordSegs && !c.recomputed) {
			// the nodes it had: their drawn flags are settled once the root is done (fades read the old flags meanwhile)
			ObjectArrayList<LodNode> t = c.old;
			c.old = c.nodes;
			c.nodes = t;
			c.recomputed = true;
			recomputedCells.add(c);
		}
		c.nodes.clear();
		for (int i = mark; i < drawNodes.size(); i++) {
			c.nodes.add(drawNodes.get(i));
		}
		c.arrays = false; // keys and sections when a root takes the cell whole (cellArrays)
		c.result = r;
		dirtyCells.remove(key);
		cellsCovered++;
		if (recordSegs) {
			segStart.add(mark);
			segCell.add(c);
		}
		return r;
	}

	/** P3: a block's cover - kept whole while nothing under it changed, else walked with its cells kept */
	private boolean coverBlock(int x, int z) {
		long key = Levels.nodeKey(BLOCK_LEVEL, x, z);
		BlockDraw b = blocks.get(key);
		if (b != null && !dirtyBlocks.contains(key)) {
			if (recordSegs) {
				segStart.add(drawNodes.size());
				segCell.add(b);
			}
			drawNodes.addAll(b.nodes);
			blocksReused++;
			return b.result;
		}
		if (b == null) {
			b = new BlockDraw();
			blocks.put(key, b);
		}
		int mark = drawNodes.size();
		// its cells' runs go on a list of its own (the root's list gets the block as one run)
		it.unimi.dsi.fastutil.ints.IntArrayList outerStart = segStart;
		ObjectArrayList<CellDraw> outerCell = segCell;
		boolean nested = outerStart == blockSegStart; // (a block inside a block: never, levels differ)
		it.unimi.dsi.fastutil.ints.IntArrayList inStart = nested ? new it.unimi.dsi.fastutil.ints.IntArrayList() : blockSegStart;
		ObjectArrayList<CellDraw> inCell = nested ? new ObjectArrayList<>() : blockSegCell;
		inStart.clear();
		inCell.clear();
		segStart = inStart;
		segCell = inCell;
		boolean r = coverNode(BLOCK_LEVEL, x, z);
		segStart = outerStart;
		segCell = outerCell;
		if (recordSegs && !b.recomputed) {
			// the cells and nodes it had: their drawn flags are settled once the root is done
			ObjectArrayList<CellDraw> ts = b.oldSubs;
			b.oldSubs = b.subs;
			b.subs = ts;
			ObjectArrayList<LodNode> tu = b.oldUpper;
			b.oldUpper = b.upper;
			b.upper = tu;
			b.recomputed = true;
			recomputedBlocks.add(b);
		}
		b.subs.clear();
		b.subPos.clear();
		b.upper.clear();
		b.nodes.clear();
		int end = drawNodes.size(), seg = 0;
		for (int i = mark; i < end;) {
			if (seg < inStart.size() && inStart.getInt(seg) == i) {
				CellDraw c = inCell.get(seg++);
				b.subs.add(c);
				b.subPos.add(i - mark);
				i += c.nodes.size();
			} else {
				b.upper.add(drawNodes.get(i++));
			}
		}
		for (int i = mark; i < end; i++) {
			b.nodes.add(drawNodes.get(i));
		}
		inStart.clear();
		inCell.clear();
		b.arrays = false;
		b.result = r;
		dirtyBlocks.remove(key);
		blocksCovered++;
		if (recordSegs) {
			segStart.add(mark);
			segCell.add(b);
		}
		return r;
	}

	private boolean coverNode(int l, int x, int z) {
		long key = Levels.nodeKey(l, x, z);
		LodNode n = nodes.get(key);
		if (l > 0 && zoomActive && zoomPlan.split.contains(key)) {
			// zoomed view: the 4 finer children once they are all ready, else this node as it is
			int mark = drawNodes.size();
			boolean all = true;
			for (int c = 0; c < 4 && all; c++) {
				all = cover(l - 1, x * 2 + (c & 1), z * 2 + (c >> 1));
			}
			if (all) {
				return true;
			}
			truncate(mark);
			if (!desired.contains(key)) {
				// a zoom node between the ring and the final level: itself if it is on the GPU, else the coarser
				// node above takes the place (in-between levels are only built near the centre of the view)
				if (shown(n)) {
					drawNodes.add(n);
					return true;
				}
				return false;
			}
		}
		if (zoomActive && !desired.contains(key) && zoomPlan.wanted.contains(key)) {
			if (shown(n)) {
				drawNodes.add(n);
				return true;
			}
			return false;
		}
		// under the finer rings (the fallback level is wanted there too): the finer nodes when they are all ready,
		// else this one if it is
		if (l > 0 && (EhConfig.get().lodWaves ? refinedKeys.contains(key) : l <= origins.length / 2 - 1 && refined(l, x, z))) {
			int mark = drawNodes.size();
			boolean all = true;
			for (int c = 0; c < 4; c++) {
				all &= cover(l - 1, x * 2 + (c & 1), z * 2 + (c >> 1));
			}
			if (all) {
				// this node was on screen: it fades out over the finer nodes now replacing it, which fade in (trees and
				// detail used to pop in at once when the finer levels of a new area were built)
				LodRenderer r = drawRenderer;
				if (r != null && EhConfig.get().lodFade && shown(n) && n.fadeMode != FADE_IN
					&& (n.fadeMode == FADE_OUT || n.inDraw)) {
					if (n.fadeMode != FADE_OUT) {
						setFade(r, n, FADE_OUT, drawNowMs);
						for (int i = mark; i < drawNodes.size(); i++) {
							LodNode c = drawNodes.get(i);
							if (!c.inDraw && c.fadeMode == 0) {
								setFade(r, c, FADE_IN, drawNowMs);
							}
						}
					}
					if (drawNowMs - n.fadeStartMs < FADE_MS) {
						drawNodes.add(n);
					}
				}
				return true;
			}
			if (shown(n)) {
				truncate(mark);
				drawNodes.add(n);
				return true;
			}
			return false;
		}
		if (desired.contains(key)) {
			if (shown(n)) {
				drawNodes.add(n);
				return true;
			}
			if (l > 0) {
				// the camera moved away: the finer children may still be on the GPU
				int mark = drawNodes.size();
				boolean all = true;
				for (int c = 0; c < 4 && all; c++) {
					LodNode ch = nodes.get(Levels.nodeKey(l - 1, x * 2 + (c & 1), z * 2 + (c >> 1)));
					if (shown(ch)) {
						drawNodes.add(ch);
					} else {
						all = false;
					}
				}
				if (all) {
					return true;
				}
				truncate(mark);
			}
			return false;
		}
		return true;
	}

	/** does node (l, x, z) lie inside level l-1's square? */
	private boolean refined(int l, int x, int z) {
		int ix = origins[(l - 1) * 2] >> 1, iz = origins[(l - 1) * 2 + 1] >> 1;
		int half = quality / 2;
		return x >= ix && x < ix + half && z >= iz && z < iz + half;
	}

	/** harness: the last structure scan (null before the first one) */
	public @Nullable List<StructureScout.Site> structureSites() {
		return structureSites;
	}

	/** harness: exact tiles generated so far, and how many are still running */
	public String exactProgress() {
		return "exact tiles done " + exactTilesDone.get() + ", in flight " + exactInFlight.get();
	}

	/** harness: keys of built nodes whose faces reach within {@code margin} blocks of the build limit */
	public java.util.List<Long> tallNodes(int margin) {
		java.util.List<Long> out = new ArrayList<>();
		for (LodNode n : nodes.values()) {
			if (n.ready && n.yHi >= level.getMaxY() + 1 - margin) {
				out.add(n.key);
			}
		}
		return out;
	}

	/** nodes drawn this frame (render thread only) */
	public List<LodNode> drawnNodes() {
		return drawNodes;
	}

	private final ObjectArrayList<int @org.jspecify.annotations.Nullable []> drawSlotArrays = new ObjectArrayList<>();

	/** render thread: drawnNodes().get(i) is drawn with drawnSlotArrays().get(i) (its slots at the last draw set) */
	public List<int @org.jspecify.annotations.Nullable []> drawnSlotArrays() {
		return drawSlotArrays;
	}

	// ------------------------------------------------------------------ status

	public boolean isIdle() {
		return inFlight.get() == 0 && done.isEmpty() && pendingUpload.isEmpty() && !drawDirty && !drawDirtyUploads && realUpdates.isEmpty()
			&& dirtyFirst.isEmpty();
	}

	public double secondsToFirstIdle() {
		return firstIdleNanos == 0 ? -1 : (firstIdleNanos - startNanos) / 1e9;
	}

	public void resetTimer() {
		startNanos = System.nanoTime();
		firstIdleNanos = 0;
	}

	private long lastViewCheckMs;

	/** render thread: chunks inside the render distance (one ring in) the client does not have yet */
	private int clientViewMissing() {
		var mc = Minecraft.getInstance();
		if (mc.player == null) {
			return 0;
		}
		int r = Math.max(1, mc.options.getEffectiveRenderDistance() - 1), r2 = r * r, missing = 0;
		int pcx = mc.player.blockPosition().getX() >> 4, pcz = mc.player.blockPosition().getZ() >> 4;
		var chunks = level.getChunkSource();
		for (int dz = -r; dz <= r; dz++) {
			for (int dx = -r; dx <= r; dx++) {
				if (dx * dx + dz * dz <= r2 && chunks.getChunk(pcx + dx, pcz + dz, false) == null) {
					missing++;
				}
			}
		}
		return missing;
	}

	/** harness: background backlog in one line */
	public String loadLine() {
		int ingestQueue = ingestPool instanceof java.util.concurrent.ThreadPoolExecutor t ? t.getQueue().size() : -1;
		return String.format(Locale.ROOT, "lod queued %d, exact in flight %d, stamps %d, ingest due %d queue %d, ingested %d | view missing %d/%d%s", inFlight.get(),
			exactInFlight.get(), stampInFlight.get(), ingestDue.size(), ingestQueue, ingested.get(), PregenBand.viewMissing, PregenBand.viewTotal,
			PregenBand.playerChunksBehind ? " BEHIND" : "");
	}

	/** harness: nodes showing a quick first version, their exact rebuild still to come */
	public int shownCount() {
		int c = 0;
		for (LodNode n : nodes.values()) {
			if (n.wanted && n.ready) {
				c++;
			}
		}
		return c;
	}

	public int upgradesPending() {
		int c = 0;
		for (LodNode n : nodes.values()) {
			if (n.upgradePending) {
				c++;
			}
		}
		return c;
	}

	public String statsLine() {
		LodRenderer r = LodRenderer.getIfCreated();
		long built = builtNodes.get();
		return String.format(Locale.ROOT,
			"nodes=%d desired=%d queued=%d built=%d (%.1f ms/node cpu) drawn=%d nodes/%d sections, gpu quads=%d (%.1f MiB), uploaded=%d%s",
			nodes.size(), desired.size(), inFlight.get(), built, built == 0 ? 0 : buildNanos.get() / 1e6 / built,
			lastDrawNodes, lastDrawSections, r == null ? 0 : r.arena().used(), r == null ? 0 : r.arena().used() * 8 / 1048576.0,
			uploadedQuads, seed == null && source == null ? " (no seed generation)" : "")
			+ String.format(Locale.ROOT, " | band %d (%d full again) | budget %s | draw roots %d covered %d kept, checked %d (%d differ), slot arrays checked %d (%d differ), ms total/worst: cover %.0f/%.1f slots %.0f/%.1f retired %.0f/%.1f evict %.0f/%.1f",
				bandBuilds.get(), bandRetries.get(), dev.extremehorizons.core.CpuBudget.stats() + " cells " + cellsCovered + " covered " + cellsReused + " reused, blocks " + blocksCovered + " covered " + blocksReused + " reused", rootsCovered,
				rootsKept, drawChecks, drawCheckDiffs, slotArrayChecks, slotArrayDiffs,
				drawPartNs[0] / 1e6, drawPartMax[0] / 1e6, drawPartNs[1] / 1e6, drawPartMax[1] / 1e6, drawPartNs[2] / 1e6, drawPartMax[2] / 1e6,
				drawPartNs[3] / 1e6, drawPartMax[3] / 1e6) + rebuildStats()
			+ (store == null ? "" : String.format(Locale.ROOT, " | real chunks ingested %d", ingested.get()))
			+ (cache == null ? "" : " | " + cache.stats())
			+ (zoomActive ? " | " + zoomStats() : "")
			+ String.format(Locale.ROOT, " | coverage %s: %d columns, sections covered %d partial %d, water still building %d (frames %d)",
			dev.extremehorizons.render.VanillaCoverage.active ? "on" : "off", dev.extremehorizons.render.VanillaCoverage.statColumns,
			dev.extremehorizons.render.VanillaCoverage.statCovered, dev.extremehorizons.render.VanillaCoverage.statPartial,
			dev.extremehorizons.compat.SodiumCompat.buildingWaterTotal, dev.extremehorizons.compat.SodiumCompat.buildingWaterFrames);
	}

	public void invalidateAll() {
		for (LodNode n : nodes.values()) {
			n.generation++;
			if (n.wanted) {
				n.state = LodNode.NEW;
			}
		}
		origins = new int[0];
		resetTimer();
	}
}
