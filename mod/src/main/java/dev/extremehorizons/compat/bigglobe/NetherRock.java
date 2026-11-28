package dev.extremehorizons.compat.bigglobe;

import builderb0y.bigglobe.chunkgen.BigGlobeScriptedChunkGenerator;
import builderb0y.bigglobe.chunkgen.scripted.BlockSegmentList;
import builderb0y.bigglobe.columns.scripted.ScriptedColumn;
import builderb0y.bigglobe.features.BedrockFeature;
import builderb0y.bigglobe.features.RockLayerFeature;
import builderb0y.bigglobe.features.RockReplacerFeature;
import builderb0y.bigglobe.math.BigGlobeMath;
import builderb0y.bigglobe.math.Interpolator;
import builderb0y.bigglobe.noise.Permuter;
import builderb0y.bigglobe.randomLists.DelegatingContainedRandomList;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.Nullable;

/**
 * Big Globe's rock replacers - the bedrock at the world's floor and roof, the rock layer bands (soul sand, soul soil,
 * smooth basalt, blackstone, gravel through the nether's netherrack) - on one column's block segments. Its chunk
 * generator runs them on the raw chunk right after the terrain layers; its own LOD and Distant Horizons paths skip them,
 * so the LOD walls were plain netherrack / soul soil where the real ones are banded. Same seeds, same order, same
 * per-block rules as the generator (RockLayerFeature / BedrockFeature.replaceRocks), one column at a time. Ores (small
 * spheres in the rock, a few per section) are left out.
 */
final class NetherRock {
	/** one replacer in run order: a bedrock band or a rock layer set */
	private sealed interface Step permits Bedrock, Layers, Ore {
	}

	/** an ore (OreFeature: spheres of ore in what its map names), per chunk section (applyOres) */
	private record Ore(builderb0y.bigglobe.features.OreFeature.Config config, long seed, Map<BlockState, BlockState> map) implements Step {
	}

	private record Bedrock(BlockState state, int minY, int maxY, int fullY, int emptyY) implements Step {
	}

	private record Layers(RockLayerFeature.Config config, DelegatingContainedRandomList.RandomAccessDelegatingContainedRandomList<RockLayerFeature.Entry> entries,
		long seed) implements Step {
	}

	private final long columnSeed;
	private final Step[] steps;
	private final int worldMinY, worldMaxY;
	private final boolean ores;
	private final ScriptedColumn.Params oreParams;
	/** per thread: the column at a vein's centre (its chance and radius read it) */
	private final ThreadLocal<ScriptedColumn> oreColumn;

	private NetherRock(BigGlobeScriptedChunkGenerator gen, long columnSeed, Step[] steps, int worldMinY, int worldMaxY) {
		this.columnSeed = columnSeed;
		this.steps = steps;
		this.worldMinY = worldMinY;
		this.worldMaxY = worldMaxY;
		boolean o = false;
		for (Step st : steps) {
			o |= st instanceof Ore;
		}
		this.ores = o;
		this.oreParams = new ScriptedColumn.Params(gen, 0, 0, ScriptedColumn.ColumnUsage.RAW_GENERATION.normalHints());
		this.oreColumn = ThreadLocal.withInitial(() -> gen.columnEntryRegistry.columnFactory.create(oreParams));
	}

	/** the generator's rock replacers (null when it has none this knows) */
	static @Nullable NetherRock create(BigGlobeScriptedChunkGenerator gen, int minY, int maxY) {
		if (gen.feature_dispatcher == null) {
			return null;
		}
		List<Step> out = new ArrayList<>();
		for (RockReplacerFeature.ConfiguredRockReplacerFeature<?> r : gen.feature_dispatcher.getFlattenedRockReplacers()) {
			if (r.config() instanceof BedrockFeature.Config b) {
				int adjustedEmptyY = b.empty_y + Integer.signum(b.full_y - b.empty_y);
				int lo = Math.max(Math.min(b.full_y, adjustedEmptyY), minY);
				int hi = Math.min(Math.max(b.full_y, adjustedEmptyY), maxY - 1);
				if (hi >= lo) {
					out.add(new Bedrock(b.state, lo, hi, b.full_y, b.empty_y));
				}
			} else if (r.config() instanceof RockLayerFeature.Config c && c.entries != null && c.entries.elements != null && !c.entries.elements.isEmpty()) {
				out.add(new Layers(c, new DelegatingContainedRandomList.RandomAccessDelegatingContainedRandomList<>(c.entries.elements), c.seed.xor(gen.columnSeed)));
			}
			else if (r.config() instanceof builderb0y.bigglobe.features.OreFeature.Config o && o.blocks != null) {
				out.add(new Ore(o, o.seed.xor(gen.columnSeed), o.blocks.runtimeStates));
			}
		}
		return out.isEmpty() ? null : new NetherRock(gen, gen.columnSeed, out.toArray(Step[]::new), minY, maxY);
	}

	/** harness: time spent, columns done */
	static final java.util.concurrent.atomic.LongAdder NANOS = new java.util.concurrent.atomic.LongAdder(), COLUMNS = new java.util.concurrent.atomic.LongAdder();

	/**
	 * the replacers on column (x, z)'s segments ({@code column}: a Big Globe column at (x, z), the layers' restrictions
	 * read it); only blocks inside [lo, hi] (the list's range) can change
	 */
	void apply(BlockSegmentList list, int x, int z, ScriptedColumn column, int lo, int hi) {
		apply(list, x, z, column, lo, hi, null);
	}

	/** the same with the layers' grids read for the whole chunk already ({@code p}: prepare(), same lo / hi) */
	void apply(BlockSegmentList list, int x, int z, ScriptedColumn column, int lo, int hi, @Nullable Prepared p) {
		long t0 = System.nanoTime();
		for (int k = 0; k < steps.length; k++) {
			Step s = steps[k];
			if (s instanceof Bedrock b) {
				bedrock(list, b, x, z, lo, hi);
			} else if (s instanceof Layers l) {
				if (p != null) {
					layersPrepared(list, l, k, p, x, z, column, lo, hi);
				} else {
					layers(list, l, x, z, column, lo, hi);
				}
			}
		}
		NANOS.add(System.nanoTime() - t0);
		COLUMNS.increment();
	}

	/**
	 * a chunk's rock layer grids (each layer's entry, centre and thickness for its 256 columns), read a row of 16 at a
	 * time as the generator reads them (RockLayerFeature: getBulkX) - one column at a time they were 15% of a cold
	 * nether build
	 */
	static final class Prepared {
		int[] minLayer = new int[0], count = new int[0], offset = new int[0];
		RockLayerFeature.Entry[] entries = new RockLayerFeature.Entry[0];
		int[] entryOffset = new int[0];
		double[] values = new double[0];
	}

	private final ThreadLocal<Prepared> prepared = ThreadLocal.withInitial(Prepared::new);
	private final ThreadLocal<builderb0y.bigglobe.noise.NumberArray> rowSamples = ThreadLocal.withInitial(() -> builderb0y.bigglobe.noise.NumberArray.allocateDoublesHeap(16));

	Prepared prepare(int cx, int cz, int lo, int hi) {
		long t0 = System.nanoTime();
		Prepared p = prepared.get();
		int n = steps.length;
		if (p.minLayer.length < n) {
			p.minLayer = new int[n];
			p.count = new int[n];
			p.offset = new int[n];
			p.entryOffset = new int[n];
		}
		int total = 0, entries = 0;
		for (int k = 0; k < n; k++) {
			p.count[k] = 0;
			if (steps[k] instanceof Layers l) {
				RockLayerFeature.Config c = l.config();
				int minLayer = BigGlobeMath.ceilI((Math.max(lo, worldMinY) - c.maxWindow) / c.repeat);
				int maxLayer = BigGlobeMath.floorI((Math.min(hi + 1, worldMaxY) - c.minWindow) / c.repeat);
				p.minLayer[k] = minLayer;
				p.count[k] = Math.max(0, maxLayer - minLayer + 1);
				p.offset[k] = total;
				p.entryOffset[k] = entries;
				total += p.count[k] * 512;
				entries += p.count[k];
			}
		}
		if (p.values.length < total) {
			p.values = new double[total];
		}
		if (p.entries.length < entries) {
			p.entries = new RockLayerFeature.Entry[entries];
		}
		builderb0y.bigglobe.noise.NumberArray row = rowSamples.get();
		int startX = cx << 4, startZ = cz << 4;
		for (int k = 0; k < n; k++) {
			if (!(steps[k] instanceof Layers l)) {
				continue;
			}
			for (int li = 0; li < p.count[k]; li++) {
				long layerSeed = Permuter.permute(l.seed(), p.minLayer[k] + li);
				RockLayerFeature.Entry entry = l.entries().getRandomElement(layerSeed);
				p.entries[p.entryOffset[k] + li] = entry;
				int base = p.offset[k] + li * 512;
				for (int rz = 0; rz < 16; rz++) {
					entry.center().getBulkX(layerSeed, startX, startZ | rz, row);
					for (int rx = 0; rx < 16; rx++) {
						p.values[base + (rz << 4 | rx)] = row.implGetD(rx);
					}
					entry.thickness().getBulkX(layerSeed, startX, startZ | rz, row);
					for (int rx = 0; rx < 16; rx++) {
						p.values[base + 256 + (rz << 4 | rx)] = row.implGetD(rx);
					}
				}
			}
		}
		NANOS.add(System.nanoTime() - t0);
		return p;
	}

	/** layers() from a prepared chunk */
	private void layersPrepared(BlockSegmentList list, Layers l, int k, Prepared p, int x, int z, ScriptedColumn column, int lo, int hi) {
		RockLayerFeature.Config c = l.config();
		int h = (z & 15) << 4 | (x & 15);
		for (int li = 0; li < p.count[k]; li++) {
			int layer = p.minLayer[k] + li;
			RockLayerFeature.Entry entry = p.entries[p.entryOffset[k] + li];
			int base = p.offset[k] + li * 512;
			double center = p.values[base + h] + layer * c.repeat;
			double thickness = p.values[base + 256 + h]
				- (1.0 - entry.restrictions().getRestriction(column, BigGlobeMath.floorI(center))) * entry.thickness().maxValue();
			int y0 = Math.max(BigGlobeMath.floorI(center - thickness), lo), y1 = Math.min(BigGlobeMath.floorI(center + thickness), hi);
			if (y1 < y0) {
				continue;
			}
			replace(list, y0, y1, entry.blocks().runtimeStates);
		}
	}

	/** harness: time spent on ores, chunks done */
	static final java.util.concurrent.atomic.LongAdder ORE_NANOS = new java.util.concurrent.atomic.LongAdder(), ORE_CHUNKS = new java.util.concurrent.atomic.LongAdder(),
		ORE_BLOCKS = new java.util.concurrent.atomic.LongAdder();

	/**
	 * the ores (OreFeature.replaceRocks / AbstractOreFeature.generateAllIntersecting) on a whole chunk's columns
	 ({@code cols}: index (z & 15) << 4 | (x & 15)), after the bedrock and rock layers as the generator runs them: per
	 * ore, per section, the veins centred in the 3 x 3 x 3 sections around it, their radius (read with the section's own
	 * y, as the generator does), chance and per-block rolls, replacing what the ore's map names
	 */
	void applyOres(BlockSegmentList[] cols, int cx, int cz) {
		if (!ores) {
			return;
		}
		long t0 = System.nanoTime();
		ScriptedColumn col = oreColumn.get();
		int startX = cx << 4, startZ = cz << 4;
		for (Step st : steps) {
			if (!(st instanceof Ore o)) {
				continue;
			}
			for (int sy = worldMinY >> 4; sy <= (worldMaxY - 1) >> 4; sy++) {
				int startY = sy << 4;
				for (int offX = -16; offX <= 16; offX += 16) {
					long seedX = Permuter.permute(o.seed(), startX + offX);
					for (int offZ = -16; offZ <= 16; offZ += 16) {
						long seedXZ = Permuter.permute(seedX, startZ + offZ);
						for (int offY = -16; offY <= 16; offY += 16) {
							long seedXYZ = Permuter.permute(seedXZ, startY + offY);
							double cxr = Permuter.nextPositiveDouble(seedXYZ ^ 6079154426071119184L) * 16.0 + offX;
							double cyr = Permuter.nextPositiveDouble(seedXYZ ^ 9141269703802348676L) * 16.0 + offY;
							double czr = Permuter.nextPositiveDouble(seedXYZ ^ -6286276106816116339L) * 16.0 + offZ;
							vein(cols, o, col, cxr, cyr, czr, startX, startY, startZ, seedXYZ);
						}
					}
				}
			}
		}
		ORE_CHUNKS.increment();
		ORE_NANOS.add(System.nanoTime() - t0);
	}

	private void vein(BlockSegmentList[] cols, Ore o, ScriptedColumn col, double cxr, double cyr, double czr, int startX, int startY, int startZ, long seed) {
		boolean placed = false;
		double radius = Double.NaN;
		int minX = 0, minY = 0, minZ = 0, maxX = -1, maxY = -1, maxZ = -1;
		// the radius reads the column (a script may): set it where the vein's centre is first
		col.setParamsUnchecked(oreParams.at(startX + BigGlobeMath.floorI(cxr), startZ + BigGlobeMath.floorI(czr)));
		radius = o.config().radius.get(col, startY, Permuter.stafford(seed ^ 7222896014886267944L));
		minX = Math.max(0, BigGlobeMath.ceilI(cxr - radius));
		minY = Math.max(0, BigGlobeMath.ceilI(cyr - radius));
		minZ = Math.max(0, BigGlobeMath.ceilI(czr - radius));
		maxX = Math.min(15, BigGlobeMath.floorI(cxr + radius));
		maxY = Math.min(15, BigGlobeMath.floorI(cyr + radius));
		maxZ = Math.min(15, BigGlobeMath.floorI(czr + radius));
		if (maxX < minX || maxY < minY || maxZ < minZ) {
			return;
		}
		double chance = o.config().chance.get(col, BigGlobeMath.floorI(startY + cyr));
		if (!Permuter.nextChancedBoolean(seed ^ -1415826448130632439L, chance)) {
			return;
		}
		double r2 = radius * radius, rr = 1.0 / r2;
		for (int y = minY; y <= maxY; y++) {
			double dy2 = BigGlobeMath.squareD(y - cyr);
			int wy = startY + y;
			for (int z = minZ; z <= maxZ; z++) {
				double dyz2 = BigGlobeMath.squareD(z - czr) + dy2;
				if (dyz2 >= r2) {
					continue;
				}
				for (int x = minX; x <= maxX; x++) {
					double d2 = BigGlobeMath.squareD(x - cxr) + dyz2;
					if (d2 >= r2) {
						continue;
					}
					int index = y << 8 | z << 4 | x;
					double rng = Permuter.toPositiveDouble(Permuter.permute(seed ^ -3728800640999373403L, index));
					if (rng >= BigGlobeMath.squareD(1.0 - d2 * rr)) {
						continue;
					}
					BlockSegmentList l = cols[z << 4 | x];
					if (l == null || wy < l.minY() || wy >= l.maxY()) {
						continue;
					}
					BlockState old = l.getBlockState(wy);
					BlockState nw = old == null ? null : o.map().get(old);
					if (nw != null && nw != old) {
						l.setBlockState(wy, nw);
						ORE_BLOCKS.increment();
					}
				}
			}
		}
	}

	/** BedrockFeature.replaceRocks for one column (its index loop included: row 0 of the first section is visited from index minYRelative) */
	private void bedrock(BlockSegmentList list, Bedrock b, int x, int z, int lo, int hi) {
		if (b.maxY() < lo || b.minY() > hi) {
			return;
		}
		long chunkSeed = Permuter.permute(columnSeed ^ 7707482166912382505L, x >> 4, z >> 4);
		int h = (z & 15) << 4 | (x & 15);
		for (int sy = b.minY() >> 4; sy <= b.maxY() >> 4; sy++) {
			int startY = sy << 4;
			long sectionSeed = Permuter.permute(chunkSeed, sy);
			int minRel = Math.max(b.minY() - startY, 0), maxRel = Math.min(b.maxY() - startY, 15);
			for (int ry = 0; ry <= maxRel; ry++) {
				int index = ry << 8 | h;
				if (index < minRel) {
					continue;
				}
				int y = startY | ry;
				if (y < lo || y > hi) {
					continue;
				}
				long blockSeed = Permuter.permute(sectionSeed, index);
				double chance = BigGlobeMath.squareD(Interpolator.unmixLinear((double) b.emptyY(), (double) b.fullY(), (double) y));
				if (Permuter.nextChancedBoolean(blockSeed, chance)) {
					list.setBlockState(y, b.state());
				}
			}
		}
	}

	/** RockLayerFeature.replaceRocks for one column: every layer whose band reaches the column, in ascending order */
	private void layers(BlockSegmentList list, Layers l, int x, int z, ScriptedColumn column, int lo, int hi) {
		RockLayerFeature.Config c = l.config();
		int minLayer = BigGlobeMath.ceilI((Math.max(lo, worldMinY) - c.maxWindow) / c.repeat);
		int maxLayer = BigGlobeMath.floorI((Math.min(hi + 1, worldMaxY) - c.minWindow) / c.repeat);
		for (int layer = minLayer; layer <= maxLayer; layer++) {
			long layerSeed = Permuter.permute(l.seed(), layer);
			RockLayerFeature.Entry entry = l.entries().getRandomElement(layerSeed);
			double center = entry.center().getValue(layerSeed, x, z) + layer * c.repeat;
			double thickness = entry.thickness().getValue(layerSeed, x, z)
				- (1.0 - entry.restrictions().getRestriction(column, BigGlobeMath.floorI(center))) * entry.thickness().maxValue();
			int y0 = Math.max(BigGlobeMath.floorI(center - thickness), lo), y1 = Math.min(BigGlobeMath.floorI(center + thickness), hi);
			if (y1 < y0) {
				continue;
			}
			replace(list, y0, y1, entry.blocks().runtimeStates);
		}
	}

	/** every block in [y0, y1] whose state the map names becomes its replacement */
	private static void replace(BlockSegmentList list, int y0, int y1, Map<BlockState, BlockState> map) {
		// collect first: setBlockStates splits and merges the segments being walked
		int n = 0;
		int[] lo = SCRATCH_LO.get(), hi = SCRATCH_HI.get();
		BlockState[] to = SCRATCH_TO.get();
		for (int k = list.getSegmentIndex(y0, false), size = list.size(); k < size && n < lo.length; k++) {
			BlockSegmentList.LitSegment seg = list.get(k);
			if (seg.minY > y1) {
				break;
			}
			if (seg.maxY < y0 || seg.value == null) {
				continue;
			}
			BlockState r = map.get(seg.value);
			if (r != null && r != seg.value) {
				lo[n] = Math.max(seg.minY, y0);
				hi[n] = Math.min(seg.maxY, y1);
				to[n] = r;
				n++;
			}
		}
		for (int k = 0; k < n; k++) {
			list.setBlockStates(lo[k], hi[k] + 1, to[k]); // (exclusive top)
		}
	}

	private static final ThreadLocal<int[]> SCRATCH_LO = ThreadLocal.withInitial(() -> new int[512]), SCRATCH_HI = ThreadLocal.withInitial(() -> new int[512]);
	private static final ThreadLocal<BlockState[]> SCRATCH_TO = ThreadLocal.withInitial(() -> new BlockState[512]);
}
