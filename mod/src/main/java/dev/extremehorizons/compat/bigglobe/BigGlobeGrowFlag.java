package dev.extremehorizons.compat.bigglobe;

/**
 * Set while Extreme Horizons grows one of Big Globe's trees for the LODs (BigGlobeTreeGrower): Big Globe's tree
 * features then grow the tree at once instead of leaving a delayed-generation marker - what they do when its marker
 * ticks in the real world (mixin/bigglobe/BigGlobeGrow*Mixin) - and share one column lookup per thread
 * (BigGlobeGrowLookupMixin).
 */
public final class BigGlobeGrowFlag {
	/**
	 * Big Globe's feature dispatchers whose draws from the chunk's shared random are handed back
	 * (mixin.bigglobe.BigGlobeTreeOrderMixin; BigGlobeExactTrees skips them)
	 */
	public static final java.util.Set<String> ISOLATED = java.util.Set.of("bigglobe:overworld/small_dungeons", "bigglobe:overworld/cave_decorators");

	private static final ThreadLocal<Boolean> GROWING = ThreadLocal.withInitial(() -> Boolean.FALSE);
	/** per thread: the hints and the column lookup made for them */
	private static final ThreadLocal<Object[]> SHARED = new ThreadLocal<>();

	private BigGlobeGrowFlag() {
	}

	public static boolean growing() {
		return GROWING.get();
	}

	/** a stand-in world is in use on this thread (growing or decorating for the LODs) */
	public static boolean standIn() {
		return GROWING.get();
	}

	static void set(boolean on) {
		GROWING.set(on);
	}

	/**
	 * while Extreme Horizons runs Big Globe's nether decoration for the LODs (NetherDecor): the stand-in world as while
	 * growing, but delayed features (trees) are delayed as in the real feature step - their markers recorded here
	 * (origin, configured feature, the block the marker replaced) instead of growing at once
	 */
	private static final ThreadLocal<java.util.List<Object[]>> DECORATING = new ThreadLocal<>();

	public static boolean decorating() {
		return DECORATING.get() != null;
	}

	static void decorating(java.util.@org.jspecify.annotations.Nullable List<Object[]> spawns) {
		if (spawns == null) {
			DECORATING.remove();
		} else {
			DECORATING.set(spawns);
		}
	}

	/** a delayed feature's marker while decorating (ScriptedFeature.delay) */
	public static void spawn(net.minecraft.core.BlockPos origin, Object feature, Object oldState) {
		java.util.List<Object[]> l = DECORATING.get();
		if (l != null) {
			l.add(new Object[] {origin.immutable(), feature, oldState});
		}
	}

	/** this thread's shared column lookup for these hints, or null */
	public static Object sharedLookup(Object hints) {
		Object[] s = SHARED.get();
		return s != null && s[0].equals(hints) ? s[1] : null;
	}

	public static void setSharedLookup(Object hints, Object lookup) {
		SHARED.set(new Object[] {hints, lookup});
	}

	/** forget this thread's shared lookup (its columns): a new region begins */
	static void resetShared() {
		SHARED.remove();
	}
}
