package dev.extremehorizons.world;

import dev.extremehorizons.data.Levels;

/** One node (column of sections at one level). Mutable state is owned by the render thread except where noted. */
public final class LodNode {
	public static final int NEW = 0, QUEUED = 1, BUILT = 2;

	public final long key;
	public final int level, x, z;
	/** set by the render thread, read by workers to skip stale work */
	public volatile boolean wanted;
	/** bumped when the node must be rebuilt; results of older generations are dropped */
	public volatile int generation;
	public int state = NEW;
	/** GPU residency of the currently shown mesh (null = nothing uploaded yet) */
	public int[] slots;
	public long[] offsets;
	public int[] quadCounts;
	public boolean ready;
	public long lastDrawnFrame;
	public double priority;
	/** world y range of the shown mesh's faces (yLo > yHi: unknown / empty) */
	public int yLo = Integer.MAX_VALUE, yHi = Integer.MIN_VALUE;
	/** a zoom-only node no longer wanted is kept on the GPU until then (ms), so zooming back in is instant */
	public long lingerUntilMs;
	/** zoom: when the GPU last drew one of this node's sections, and since when the node is in the draw set (ms) */
	public long lastVisibleMs, drawnSinceMs;
	public long lastDrawSet;
	/** render thread: in the draw set (LodManager's per-root lists), and the root recompute that last put it there */
	public boolean inDraw;
	public long drawStamp;
	/** render thread: on LodManager's eviction list (no longer wanted) */
	public boolean evictListed;
	/** shown from a filled save while its level carves: carved behind everything else (deep down: with the rest) */
	public volatile boolean filledStandIn;
	/** the next build must not read the save (it is out of date for what the node needs now: exact trees, carving) */
	public volatile boolean skipCache;
	/** built with its exact trees (or real ones): no trees-only rebuild while its lakes are still pending */
	public volatile boolean exactTrees;
	/** built with stand-in trees while the exact forest is computed (worker writes, render thread reads) */
	public volatile boolean forestPending;
	/** built with the tree model as too far for the exact forest (NodeVolume.treesFar) */
	public volatile boolean treesFar;
	/** R149: wanted by a zoom only (not by the rings): built first with the stand-in trees */
	public volatile boolean zoomOnly;
	/** R149: being built again for its exact trees (a zoom node's stand-ins replaced once the zoom is in) */
	public volatile boolean treesUpgrade;
	/** shows a quick first version: its exact rebuild comes after every node not shown yet (priority) */
	public volatile boolean upgradePending;
	/** built without its plants while they are computed (worker writes, render thread reads) */
	public volatile boolean foliagePending;
	/** built with its caves carved (NodeVolume.carved) */
	public volatile boolean carved;
	/** NodeVolume.deepOnly: drawn only while the camera is deep underground, never saved */
	public volatile boolean deepOnly;
	/** shown from an older build's save: built again in the background (LodCache.FLAG_STALE) */
	public volatile boolean stale;
	/** the worker found it not saved: queued again behind the nodes that may be (reset by every enqueue) */
	public volatile boolean cacheMiss;
	/** level cross-fade (render thread): LodManager.FADE_IN / FADE_OUT / 0, and when it started (ms) */
	public int fadeMode;
	/** render thread: on LodManager's fading list (a flag: the list was searched for every fade started) */
	public boolean inFading;
	/**
	 * which wave builds it (LodManager): 0 = the final rings, else its levels above a final node it stands in for
	 * (the coarse wave over the whole view first, then the finer ones outwards from the camera)
	 */
	public volatile int wave;
	public long fadeStartMs;
	public volatile int caveWindow;
	/** biomes whose palette was guessed when this node was built (worker writes, render thread reads) */
	public volatile java.util.BitSet guessed;

	public LodNode(long key) {
		this.key = key;
		this.level = Levels.keyLevel(key);
		this.x = Levels.keyX(key);
		this.z = Levels.keyZ(key);
	}

	public int quads() {
		if (quadCounts == null) {
			return 0;
		}
		int n = 0;
		for (int q : quadCounts) {
			n += q;
		}
		return n;
	}
}
