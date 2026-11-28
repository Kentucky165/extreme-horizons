package dev.extremehorizons.gen;

import dev.extremehorizons.data.NodeVolume;

/**
 * Far terrain of a node from a world generator that has no noise router to sample (another mod's own chunk generator,
 * Big Globe): fills the node volume the way {@link SeedNodeGenerator} does, real chunks are laid over it afterwards.
 * Called from LOD worker threads, any number at once.
 */
public interface NodeSource {
	void generate(int level, int nx, int nz, NodeVolume vol);

	/** a node built with stand-in data (NodeVolume.forestPending) can now be built for real */
	/** a node built with model trees as too far for the exact forest (treesFar): near enough for it now */
	default boolean exactForestNear(int level, int nx, int nz) {
		return true;
	}

	default boolean pendingReady(int level, int nx, int nz) {
		return true;
	}

	/** the node's exact trees can be had now (its lakes may still be pending: pendingReady) */
	default boolean treesReady(int level, int nx, int nz) {
		return pendingReady(level, nx, nz);
	}

	/** caves wanted in the LODs (the camera went deep underground): a source that can carve them does from now on */
	default void setCavesWanted(boolean wanted) {
	}

	/**
	 * deep underground: caves carved only in a band of heights around this y (fast; NodeVolume.deepOnly - rock
	 * outside it, drawn only while deep), MIN_VALUE = whole columns
	 */
	default void setCaveWindow(int centerY) {
	}

	/** would a node built now at this level get its caves carved (NodeVolume.carved)? */
	default boolean carves(int level) {
		return false;
	}

	/** a node built without its plants (NodeVolume.foliagePending) can now be built with them */
	default boolean foliageReady(int level, int nx, int nz) {
		return true;
	}

	/** for the log */
	String name();

	/** exact generation's biome learning (trees and surfaces of modded biomes), when there is one */
	default void setLearning(dev.extremehorizons.gen.exact.@org.jspecify.annotations.Nullable BiomeLearning learning) {
	}
}
