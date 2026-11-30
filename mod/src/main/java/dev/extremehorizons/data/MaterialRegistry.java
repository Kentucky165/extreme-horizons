package dev.extremehorizons.data;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.core.Direction;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * BlockState -> LOD material id. Visually equivalent states share one id (stairs facing, leaf distance, ...), which
 * keeps greedy merging effective. Thread safe; lookups are lock free.
 *
 * Classes: AIR (not drawn), OPAQUE (drawn as a full cube), WATER (translucent surface), PLANT (grass, flowers, vines,
 * lily pads...: their own small quads at level 0, see {@link #plantShape}; air for everything else).
 */
public final class MaterialRegistry {
	public static final byte CLASS_AIR = 0;
	public static final byte CLASS_OPAQUE = 1;
	public static final byte CLASS_WATER = 2;
	public static final byte CLASS_PLANT = 3;

	/**
	 * plant shapes (bits): crossed quads, a flat quad on the floor (top texture), wall quads, ceiling, floor (side
	 * texture); crop.json's four planes (wheat, carrots...); a sunflower's head (with its upper half's cross); a bamboo
	 * stalk (with SHAPE_CROSS when it has leaves); small dripleaf's leaf pads (with SHAPE_CROSS for the stem)
	 */
	public static final int SHAPE_CROSS = 1, SHAPE_FLAT = 2, SHAPE_WEST = 4, SHAPE_EAST = 8, SHAPE_NORTH = 16, SHAPE_SOUTH = 32,
		SHAPE_UP = 64, SHAPE_DOWN = 128, SHAPE_CROP = 256, SHAPE_HEAD = 512, SHAPE_STALK = 1024, SHAPE_PADS = 2048;
	/**
	 * a chorus plant: its 8-pixel stem towards every side it joins (plantParams: PARAM_CONN_SHIFT). It filled a
	 * quarter of its box and was no plant: air to the LODs - of every chorus tree only its flowers were left, cubes
	 * hanging in the air (R89)
	 */
	public static final int SHAPE_BEAMS = 4096;
	/**
	 * clear glass (R108), with all six SHAPE_WALLS: its faces as cut-out quads, a face left out where the next block is
	 * the same glass or a cube (GreedyMesher) - as the game draws it. A cube to the LODs before: every glass-cased
	 * machine was a pale box with nothing inside
	 */
	public static final int SHAPE_BOX = 8192;
	public static final int SHAPE_WALLS = SHAPE_WEST | SHAPE_EAST | SHAPE_NORTH | SHAPE_SOUTH | SHAPE_UP | SHAPE_DOWN;

	/**
	 * plant parameters ({@link #plantParams}): the blockstate's y rotation in 90 degree steps (facing north 0, east 1,
	 * south 2, west 3; bits 0-1), how many quadrants a segmented plant covers (leaf litter, flowerbeds; 0 = not
	 * segmented; bits 2-4), flowerbed layout (else leaf litter's; bit 5), flat height in quarter pixels (bits 8-11)
	 */
	public static final int PARAM_ROT_MASK = 3, PARAM_AMOUNT_SHIFT = 2, PARAM_FLOWERBED = 32, PARAM_HEIGHT_SHIFT = 8;
	/** SHAPE_BEAMS: the sides the stem joins, 6 bits in WALLS order (west, east, north, south, up, down) */
	public static final int PARAM_CONN_SHIFT = 12;

	public static final int FLAG_LEAVES = 1;
	public static final int FLAG_EMISSIVE = 2;
	/** colour depends on the biome (grass, leaves, water, vines): voxels keep the biome index only for these */
	public static final int FLAG_TINTED = 4;
	/**
	 * a snow-topped variant (snowyOf): the material's own sides and bottom, snow's texture on top - a block with a thin
	 * snow layer on it, the layer folded into it (SnowTops)
	 */
	public static final int FLAG_SNOW_TOP = 8;
	/**
	 * a thin plant that stands out from afar (chorus plants and their flowers): a coarse voxel holding a stem's worth
	 * of it shows it (thinStandIn), where the half-full rule would leave nothing of a chorus forest
	 */
	public static final int FLAG_THIN = 16;
	/**
	 * lava (and other fluids drawn like it): a voxel of it with open air above ends 1/9 of a block under its top, as
	 * the real fluid does (GreedyMesher marks those faces, the shaders lower them). As full cubes the LOD lava stood a
	 * ninth of a block over the real lava: a step along the edge of the real chunks across every lava sea (R89)
	 */
	public static final int FLAG_FLUID_TOP = 32;
	/** ice / frosted ice (R149): the mesher hangs dark-water curtains under it on chunk borders (GreedyMesher.iceCurtains) */
	public static final int FLAG_ICE = 64;
	/** the block's light emission (0-15) in flag bits 24-27 */
	public static final int EMISSION_SHIFT = 24;

	private static final MaterialRegistry INSTANCE = new MaterialRegistry();

	private final ConcurrentHashMap<BlockState, Integer> ids = new ConcurrentHashMap<>();
	private volatile BlockState[] states = new BlockState[256];
	private volatile byte[] classes = new byte[256];
	private volatile int[] flags = new int[256];
	private volatile int[] shapes = new int[256];
	private volatile int[] params = new int[256];
	private volatile int count = 1;
	/** bumped whenever a material is added, so the GPU table knows to grow */
	private volatile int version;

	private MaterialRegistry() {
		states[0] = Blocks.AIR.defaultBlockState();
		classes[0] = CLASS_AIR;
		ids.put(states[0], 0);
	}

	public static MaterialRegistry get() {
		return INSTANCE;
	}

	public int idOf(BlockState state) {
		Integer id = ids.get(state);
		return id != null ? id : register(state);
	}

	private static BlockState chorus(boolean west, boolean east, boolean north, boolean south, boolean up, boolean down) {
		return Blocks.CHORUS_PLANT.defaultBlockState().setValue(BlockStateProperties.WEST, west).setValue(BlockStateProperties.EAST, east)
			.setValue(BlockStateProperties.NORTH, north).setValue(BlockStateProperties.SOUTH, south).setValue(BlockStateProperties.UP, up)
			.setValue(BlockStateProperties.DOWN, down);
	}

	/**
	 * the cube that stands for FLAG_THIN plants in voxels bigger than a block: a chorus plant joined on all six sides
	 * (no plant grows like that; it fills half its box: an opaque block with the stem's texture)
	 */
	public int thinStandIn() {
		return idOf(chorus(true, true, true, true, true, true));
	}

	/** an upright piece of chorus stem (far model plants: Vegetation.CHORUS) */
	public int chorusStem() {
		return idOf(chorus(false, false, false, false, true, true));
	}

	/** a chorus flower as world generation leaves it at the tips: dead (age 5) */
	public int chorusFlower() {
		return idOf(Blocks.CHORUS_FLOWER.defaultBlockState().setValue(BlockStateProperties.AGE_5, 5));
	}

	/** class lookup table; may be replaced by a longer copy when materials are added */
	public byte[] classes() {
		return classes;
	}

	public byte classOf(int id) {
		byte[] c = classes;
		return id < c.length ? c[id] : CLASS_AIR;
	}

	/** voxel value for a material: the biome index is only kept where it changes the colour (better merging) */
	public int voxel(int id, int biome, int sky) {
		return id | ((flagsOf(id) & FLAG_TINTED) != 0 ? biome << Voxel.BIOME_SHIFT : 0) | (sky << Voxel.SKY_SHIFT);
	}

	public boolean isPlant(int id) {
		return classOf(id) == CLASS_PLANT;
	}

	/** SHAPE_* bits of a plant material (0 for everything else) */
	public int plantShape(int id) {
		int[] s = shapes;
		return id < s.length ? s[id] : 0;
	}

	/** PARAM_* fields of a plant material (0 for everything else) */
	public int plantParams(int id) {
		int[] p = params;
		return id < p.length ? p[id] : 0;
	}

	/** the block's light emission (0-15) */
	public int emissionOf(int id) {
		return (flagsOf(id) >>> EMISSION_SHIFT) & 15;
	}

	/**
	 * R128: per material the tint modes its faces use (1 << MaterialTable.TINT_*, | 1 << 31 once known; 0 = not built
	 * yet). Written on the render thread when the material's GPU record is made, read by the mesher
	 */
	private volatile int[] tintModes = new int[256];

	public void setTintModes(int id, int modes) {
		int[] t = tintModes;
		if (id >= t.length) {
			synchronized (this) {
				t = tintModes;
				if (id >= t.length) {
					t = java.util.Arrays.copyOf(t, Math.max(id + 1, t.length * 2));
					tintModes = t;
				}
			}
		}
		t[id] = modes | 1 << 31;
	}

	/** the tint modes of a material (see setTintModes), 0 while unknown */
	public int tintModes(int id) {
		int[] t = tintModes;
		return id < t.length ? t[id] : 0;
	}

	public int flagsOf(int id) {
		int[] f = flags;
		return id < f.length ? f[id] : 0;
	}

	/** logs and stems (tree trunks) */
	public boolean isLog(int id) {
		return stateOf(id).is(BlockTags.LOGS);
	}

	public BlockState stateOf(int id) {
		BlockState[] s = states;
		return id < s.length && s[id] != null ? s[id] : Blocks.AIR.defaultBlockState();
	}

	public int count() {
		return count;
	}

	/** snow-topped variant per material id (0 = none yet), and the material each variant tops */
	private volatile int[] snowy = new int[256], snowBase = new int[256];
	private volatile int snowLayerId = -1;

	/** the thin snow layer (Blocks.SNOW, any number of layers: one material) */
	/** the snow layer's material id (registered when first asked for) */
	public int snowLayerId() {
		int s = snowLayerId;
		if (s < 0) {
			s = snowLayerId = idOf(Blocks.SNOW.defaultBlockState());
		}
		return s;
	}

	public boolean isSnowLayer(int id) {
		int s = snowLayerId;
		if (s < 0) {
			s = snowLayerId = idOf(Blocks.SNOW.defaultBlockState());
		}
		return id == s && id != 0;
	}

	public boolean isSnowTop(int id) {
		return (flagsOf(id) & FLAG_SNOW_TOP) != 0;
	}

	/** the material a snow-topped variant tops (itself for any other) */
	public int baseOf(int id) {
		int[] b = snowBase;
		return id < b.length && b[id] != 0 ? b[id] : id;
	}

	/**
	 * the snow-topped variant of an opaque material: same block, class, sides and tint, snow's texture on top. Its
	 * own id (they merge like any material), made when first asked for; a variant's variant is itself
	 */
	public int snowyOf(int id) {
		if (id == 0 || isSnowTop(id)) {
			return id;
		}
		int[] s = snowy;
		if (id < s.length && s[id] != 0) {
			return s[id];
		}
		return registerSnowy(id);
	}

	private synchronized int registerSnowy(int id) {
		if (id < snowy.length && snowy[id] != 0) {
			return snowy[id];
		}
		int sid = count;
		if (sid >= 0xFFFF) {
			return id;
		}
		int n = sid >= states.length ? states.length * 2 : states.length;
		if (n != states.length) {
			states = java.util.Arrays.copyOf(states, n);
			flags = java.util.Arrays.copyOf(flags, n);
			shapes = java.util.Arrays.copyOf(shapes, n);
			params = java.util.Arrays.copyOf(params, n);
		}
		if (snowy.length < n) {
			snowy = java.util.Arrays.copyOf(snowy, n);
			snowBase = java.util.Arrays.copyOf(snowBase, n);
		}
		states[sid] = states[id];
		flags[sid] = flags[id] | FLAG_SNOW_TOP;
		shapes[sid] = shapes[id];
		params[sid] = params[id];
		snowBase[sid] = id;
		// the class last (as register does): whoever sees the new id as drawable finds the rest in place
		byte[] c2 = classes.length < n ? java.util.Arrays.copyOf(classes, n) : classes;
		c2[sid] = classes[id];
		classes = c2;
		snowy[id] = sid;
		count = sid + 1;
		version++;
		return sid;
	}

	public int version() {
		return version;
	}

	/** the materials with FLAG_FLUID_TOP (lava, modded fluids): a handful at most */
	public synchronized int[] fluidIds() {
		it.unimi.dsi.fastutil.ints.IntArrayList l = new it.unimi.dsi.fastutil.ints.IntArrayList();
		for (int id = 1; id < count; id++) {
			if ((flags[id] & FLAG_FLUID_TOP) != 0) {
				l.add(id);
			}
		}
		return l.toIntArray();
	}

	private synchronized int register(BlockState state) {
		Integer existing = ids.get(state);
		if (existing != null) {
			return existing;
		}
		BlockState canonical = canonical(state);
		Integer canonicalId = ids.get(canonical);
		if (canonicalId != null) {
			ids.put(state, canonicalId);
			return canonicalId;
		}
		byte cls = classify(canonical, state);
		if (cls == CLASS_AIR) {
			ids.put(state, 0);
			return 0;
		}
		int id = count;
		if (id >= 0xFFFF) {
			ids.put(state, 0);
			return 0;
		}
		if (id >= states.length) {
			int n = states.length * 2;
			BlockState[] s2 = java.util.Arrays.copyOf(states, n);
			byte[] c2 = java.util.Arrays.copyOf(classes, n);
			int[] f2 = java.util.Arrays.copyOf(flags, n);
			int[] p2 = java.util.Arrays.copyOf(shapes, n);
			int[] q2 = java.util.Arrays.copyOf(params, n);
			s2[id] = canonical;
			c2[id] = cls;
			f2[id] = flagsFor(canonical, cls);
			p2[id] = cls == CLASS_PLANT ? shapeOf(canonical) : 0;
			q2[id] = cls == CLASS_PLANT ? paramsOf(canonical) : 0;
			states = s2;
			flags = f2;
			shapes = p2;
			params = q2;
			classes = c2;
		} else {
			states[id] = canonical;
			flags[id] = flagsFor(canonical, cls);
			shapes[id] = cls == CLASS_PLANT || isKelp(canonical) ? shapeOf(canonical) : 0;
			params[id] = cls == CLASS_PLANT ? paramsOf(canonical) : 0;
			classes[id] = cls;
		}
		count = id + 1;
		ids.put(canonical, id);
		ids.put(state, id);
		version++;
		return id;
	}

	private static BlockState canonical(BlockState state) {
		if (isKelp(state) && !debugNoKelp) {
			return state.getBlock().defaultBlockState(); // (water with a plant in it, see isKelp)
		}
		if (state.getFluidState().is(FluidTags.WATER) && !state.isSolidRender() && !state.is(Blocks.WATER)) {
			// seagrass, waterlogged plants: a water surface from far away
			BlockState w = Blocks.WATER.defaultBlockState();
			if (volume(state) < 0.45 || noCollision(state)) {
				// (kelp and tall seagrass fill more than half their box but are plants in water all the same)
				return w;
			}
		}
		BlockState c = state.getBlock().defaultBlockState();
		if (state.getBlock() instanceof net.minecraft.world.level.block.ChorusPlantBlock) {
			// which sides it joins is its whole shape (all six: the coarse stand-in, thinStandIn)
			for (Property<?> p : WALLS) {
				c = copy(state, c, p);
			}
			return c;
		}
		if (state.is(Blocks.CHORUS_FLOWER)) {
			// dead (age 5: what world generation leaves at the tips) or alive: two models
			return state.getValue(BlockStateProperties.AGE_5) == 5 ? c.setValue(BlockStateProperties.AGE_5, 5) : c;
		}
		if (redstoneKind(state.getBlock()) != 0 && shapeOf(state) != 0) {
			// redstone parts: which way they point, and on or off (dust: lit at any power)
			c = copy(state, c, BlockStateProperties.HORIZONTAL_FACING);
			c = copy(state, c, BlockStateProperties.LIT);
			c = copy(state, c, BlockStateProperties.POWERED);
			if (state.hasProperty(BlockStateProperties.POWER) && state.getValue(BlockStateProperties.POWER) > 0) {
				c = c.setValue(BlockStateProperties.POWER, 15);
			}
			return c;
		}
		if (shapeOf(state) != 0) {
			// plants keep what changes their look: which half, how grown (bamboo: how thick), the walls a vine hangs
			// on, how many segments of leaf litter / petals and which way they are turned
			for (Property<?> p : PLANT_KEEP) {
				c = copy(state, c, p);
			}
			Block b = state.getBlock();
			if (b instanceof net.minecraft.world.level.block.VegetationBlock || b instanceof net.minecraft.world.level.block.BambooStalkBlock) {
				for (Property<?> p : state.getProperties()) {
					if (p.getName().equals("age")) {
						c = copy(state, c, p);
					}
				}
			}
			if (b instanceof net.minecraft.world.level.block.SegmentableBlock || b instanceof net.minecraft.world.level.block.SmallDripleafBlock) {
				c = copy(state, c, BlockStateProperties.HORIZONTAL_FACING);
			}
			return c;
		}
		if (state.hasProperty(BlockStateProperties.AXIS)) {
			c = c.setValue(BlockStateProperties.AXIS, state.getValue(BlockStateProperties.AXIS));
		}
		if (state.hasProperty(BlockStateProperties.SNOWY)) {
			c = c.setValue(BlockStateProperties.SNOWY, state.getValue(BlockStateProperties.SNOWY));
		}
		return c;
	}

	/** harness A/B (R110): kelp is plain water to the LODs, as before (this run's materials only) */
	public static volatile boolean debugNoKelp;

	/**
	 * Kelp (R110): water to everything - the class, the faces the mesher makes of it (drawn as the water material),
	 * the light it keeps - that also has a plant shape: at level 0 its crossed planes are drawn in the water. It used
	 * to be plain water: no LOD ever showed a kelp forest.
	 */
	public static boolean isKelp(BlockState s) {
		return s.is(Blocks.KELP) || s.is(Blocks.KELP_PLANT);
	}

	private static byte classify(BlockState c, BlockState original) {
		if (c.isAir()) {
			return CLASS_AIR;
		}
		if (isKelp(c)) {
			return CLASS_WATER;
		}
		if (c.is(Blocks.WATER) || c.getFluidState().is(FluidTags.WATER) && !original.isSolidRender() && volume(original) < 0.45) {
			return CLASS_WATER;
		}
		if (c.is(Blocks.LAVA) || c.is(BlockTags.LEAVES) || c.is(Blocks.SNOW) || c.isSolidRender()) {
			return CLASS_OPAQUE;
		}
		// other fluids drawn like lava (Big Globe's soul lava: no collision, so it fell through to air below - its
		// whole lava sea missing from the LODs)
		if (c.getBlock() instanceof net.minecraft.world.level.block.LiquidBlock && !c.getFluidState().isEmpty()) {
			return CLASS_OPAQUE;
		}
		if (c.getBlock() instanceof net.minecraft.world.level.block.ChorusPlantBlock) {
			return shapeOf(c) != 0 ? CLASS_PLANT : CLASS_OPAQUE; // (all six sides joined: thinStandIn's cube)
		}
		// plants before anything else (flowers, saplings and bamboo used to be left out as air here, ahead of this
		// test: never drawn). Azaleas have no plant shape: leafy cubes, the volume test below makes them blocks
		if (shapeOf(c) != 0 && (noCollision(c) || volume(c) < 0.45 || (shapeOf(c) & SHAPE_BOX) != 0)) {
			return CLASS_PLANT;
		}
		if (c.getBlock() instanceof net.minecraft.world.level.block.HopperBlock && !debugNoRedstone) {
			return CLASS_OPAQUE; // (a funnel fills 40% of its box: air to the LODs, and with it every item line of a farm)
		}
		if (c.is(Blocks.POWDER_SNOW)) {
			return CLASS_OPAQUE;
		}
		// plants you walk through (short/tall grass, ferns, crops, vines, bushes, sugar cane): never a cube in the LOD.
		// Short grass fills 46% of its box, which the volume test alone counted as a block.
		if (noCollision(c)) {
			return CLASS_AIR;
		}
		return volume(c) >= 0.45 ? CLASS_OPAQUE : CLASS_AIR;
	}

	private static final Property<?>[] PLANT_KEEP = {BlockStateProperties.DOUBLE_BLOCK_HALF, BlockStateProperties.BERRIES,
		BlockStateProperties.BAMBOO_LEAVES, BlockStateProperties.NORTH, BlockStateProperties.EAST, BlockStateProperties.SOUTH,
		BlockStateProperties.WEST, BlockStateProperties.UP, BlockStateProperties.DOWN, BlockStateProperties.FLOWER_AMOUNT,
		BlockStateProperties.SEGMENT_AMOUNT};
	private static final BooleanProperty[] WALLS = {BlockStateProperties.WEST, BlockStateProperties.EAST, BlockStateProperties.NORTH,
		BlockStateProperties.SOUTH, BlockStateProperties.UP, BlockStateProperties.DOWN};

	private static <T extends Comparable<T>> BlockState copy(BlockState from, BlockState to, Property<T> p) {
		return from.hasProperty(p) && to.hasProperty(p) ? to.setValue(p, from.getValue(p)) : to;
	}

	/**
	 * How a plant is drawn (SHAPE_* bits), 0 when the block is no plant. Vines and lichen: a quad on every wall they
	 * cover; lily pads, carpets, petals, leaf litter: flat on the floor; wheat, carrots, potatoes, beetroots, nether
	 * wart: crop.json's four planes; bamboo: its stalk (and leaves); every other plant crossed quads. Azaleas are leafy
	 * cubes, no plant.
	 */
	public static int shapeOf(BlockState s) {
		Block b = s.getBlock();
		int rs = redstoneKind(b);
		if (rs != 0 && !debugNoRedstone) {
			// redstone parts (R108): what lies on the floor as a pad with its top's picture, what stands as crossed planes
			return rs == RS_UPRIGHT ? SHAPE_CROSS : SHAPE_FLAT;
		}
		if (!debugNoRedstone && isClearGlass(s)) {
			return SHAPE_WALLS | SHAPE_BOX;
		}
		if (isKelp(s)) {
			return SHAPE_CROSS;
		}
		if (b instanceof net.minecraft.world.level.block.ChorusPlantBlock) {
			for (BooleanProperty p : WALLS) {
				if (!s.getValue(p)) {
					return SHAPE_BEAMS;
				}
			}
			return 0;
		}
		if (b instanceof net.minecraft.world.level.block.VineBlock || b instanceof net.minecraft.world.level.block.MultifaceBlock) {
			int bits = 0;
			for (int i = 0; i < WALLS.length; i++) {
				if (s.hasProperty(WALLS[i]) && s.getValue(WALLS[i])) {
					bits |= SHAPE_WEST << i;
				}
			}
			return bits;
		}
		if (b instanceof net.minecraft.world.level.block.LilyPadBlock || b instanceof net.minecraft.world.level.block.CarpetBlock
			|| b instanceof net.minecraft.world.level.block.MossyCarpetBlock || b instanceof net.minecraft.world.level.block.SegmentableBlock) {
			return SHAPE_FLAT;
		}
		if (b instanceof net.minecraft.world.level.block.AzaleaBlock) {
			return 0;
		}
		if (b instanceof net.minecraft.world.level.block.SporeBlossomBlock) {
			return SHAPE_UP; // a flower spread under the ceiling (its sprite, MaterialTable): no upright cross
		}
		if (b == Blocks.WHEAT || b == Blocks.CARROTS || b == Blocks.POTATOES || b == Blocks.BEETROOTS || b == Blocks.NETHER_WART) {
			return SHAPE_CROP;
		}
		if (b instanceof net.minecraft.world.level.block.BambooStalkBlock) {
			return SHAPE_STALK | (s.getValue(BlockStateProperties.BAMBOO_LEAVES) != net.minecraft.world.level.block.state.properties.BambooLeaves.NONE
				? SHAPE_CROSS : 0);
		}
		boolean upper = s.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)
			&& s.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == net.minecraft.world.level.block.state.properties.DoubleBlockHalf.UPPER;
		if (b == Blocks.SUNFLOWER && upper) {
			return SHAPE_CROSS | SHAPE_HEAD;
		}
		if (b instanceof net.minecraft.world.level.block.SmallDripleafBlock && upper) {
			return SHAPE_CROSS | SHAPE_PADS;
		}
		if (b instanceof net.minecraft.world.level.block.VegetationBlock || b instanceof net.minecraft.world.level.block.GrowingPlantBlock
			|| b instanceof net.minecraft.world.level.block.SugarCaneBlock || b instanceof net.minecraft.world.level.block.BambooSaplingBlock
			|| b instanceof net.minecraft.world.level.block.HangingRootsBlock || b instanceof net.minecraft.world.level.block.HangingMossBlock
			|| s.is(BlockTags.FLOWERS) || s.is(BlockTags.SAPLINGS)
			|| s.is(BlockTags.CROPS)) {
			return SHAPE_CROSS;
		}
		return 0;
	}

	/**
	 * quadrant order in which leaf litter and flowerbeds fill a block (x | z << 1, unrotated, as their models: both
	 * go north-west, south-west, south-east, north-east)
	 */
	public static final int[] SEGMENT_ORDER = {0, 2, 3, 1};
	/** flowerbed_1..4.json: each quadrant's height in quarter pixels (2.99, 1, 2, 2 pixels) */
	public static final int[] FLOWERBED_HEIGHT = {12, 4, 8, 8};

	/** harness A/B (R108): redstone parts are nothing to the LODs, as before (new worlds only: materials are made once) */
	public static volatile boolean debugNoRedstone;
	private static final int RS_WIRE = 1, RS_DIODE = 2, RS_RAIL = 3, RS_PLATE = 4, RS_UPRIGHT = 5;

	/**
	 * Redstone parts no LOD drew (R108): dust, repeaters and comparators, rails, pressure plates, redstone torches and
	 * levers - thin things that are a machine's whole look. 0: none of them. Full blocks of a circuit (pistons,
	 * observers, hoppers, lamps, redstone blocks) were drawn already
	 */
	static int redstoneKind(Block b) {
		if (b instanceof net.minecraft.world.level.block.RedStoneWireBlock) {
			return RS_WIRE;
		}
		if (b instanceof net.minecraft.world.level.block.DiodeBlock) {
			return RS_DIODE;
		}
		if (b instanceof net.minecraft.world.level.block.BaseRailBlock) {
			return RS_RAIL;
		}
		if (b instanceof net.minecraft.world.level.block.BasePressurePlateBlock) {
			return RS_PLATE;
		}
		if (b instanceof net.minecraft.world.level.block.RedstoneTorchBlock || b instanceof net.minecraft.world.level.block.LeverBlock) {
			return RS_UPRIGHT;
		}
		return 0;
	}

	/**
	 * the cube standing for a FLAG_THIN material in 2- and 4-block voxels: redstone parts by what they read as from
	 * afar - dust and torches the red of a redstone block, repeaters and comparators their stone base, rails iron,
	 * plates and levers stone -, chorus its joined stem
	 */
	public int standInOf(int id) {
		BlockState st = stateOf(id);
		switch (redstoneKind(st.getBlock())) {
			case RS_WIRE:
				return idOf(Blocks.REDSTONE_BLOCK.defaultBlockState());
			case RS_UPRIGHT:
				return idOf((st.getBlock() instanceof net.minecraft.world.level.block.LeverBlock ? Blocks.COBBLESTONE : Blocks.REDSTONE_BLOCK).defaultBlockState());
			case RS_DIODE:
				return idOf(Blocks.SMOOTH_STONE.defaultBlockState());
			case RS_RAIL:
				return idOf(Blocks.IRON_BLOCK.defaultBlockState());
			case RS_PLATE:
				return idOf(Blocks.STONE.defaultBlockState());
			default:
				return thinStandIn();
		}
	}

	private static final net.minecraft.tags.TagKey<Block> CLEAR_GLASS = net.minecraft.tags.TagKey.create(
		net.minecraft.core.registries.Registries.BLOCK, net.minecraft.resources.Identifier.fromNamespaceAndPath("c", "glass_blocks/colorless"));

	/** glass you see through whole (not stained, not tinted: those stay coloured cubes; panes were air already) */
	static boolean isClearGlass(BlockState s) {
		return s.is(Blocks.GLASS) || s.is(CLEAR_GLASS) && !s.isSolidRender() && s.getFluidState().isEmpty();
	}

	/** is the FLAG_THIN material a redstone part (its stand-in also colours a voxel that is solid: dust on a floor) */
	public boolean isRedstone(int id) {
		return redstoneKind(stateOf(id).getBlock()) != 0;
	}

	/** PARAM_* fields: rotation, segments and flat height (see {@link #plantParams}) */
	private static int paramsOf(BlockState s) {
		Block b = s.getBlock();
		int p = 0;
		if (b instanceof net.minecraft.world.level.block.ChorusPlantBlock) {
			for (int i = 0; i < WALLS.length; i++) {
				if (s.getValue(WALLS[i])) {
					p |= 1 << (PARAM_CONN_SHIFT + i);
				}
			}
			return p;
		}
		if (s.hasProperty(BlockStateProperties.HORIZONTAL_FACING)) {
			// blockstates turn these models by facing: north 0, east 90, south 180, west 270
			p |= (s.getValue(BlockStateProperties.HORIZONTAL_FACING).get2DDataValue() + 2) & PARAM_ROT_MASK;
		}
		int height = 4; // carpets: 1 pixel
		switch (redstoneKind(b)) {
			case RS_WIRE -> height = 1; // dust: a quarter pixel
			case RS_DIODE -> height = 8; // repeaters, comparators: their 2-pixel slab
			default -> {
			}
		}
		if (b instanceof net.minecraft.world.level.block.LilyPadBlock) {
			height = 1; // 0.25 pixels
		}
		if (b instanceof net.minecraft.world.level.block.SegmentableBlock seg) {
			height = 1; // leaf litter: 0.25 pixels
			try {
				p |= Math.max(1, Math.min(4, s.getValue(seg.getSegmentAmountProperty()))) << PARAM_AMOUNT_SHIFT;
			} catch (RuntimeException e) {
				p |= 4 << PARAM_AMOUNT_SHIFT;
			}
			if (b instanceof net.minecraft.world.level.block.FlowerBedBlock) {
				p |= PARAM_FLOWERBED;
			}
		}
		return p | height << PARAM_HEIGHT_SHIFT;
	}

	private static int flagsFor(BlockState c, byte cls) {
		int f = cls == CLASS_PLANT ? FLAG_TINTED : 0; // grass, ferns, vines, ...: the biome is kept (plants never merge anyway)
		if (c.getBlock() instanceof net.minecraft.world.level.block.ChorusPlantBlock && cls == CLASS_PLANT || c.is(Blocks.CHORUS_FLOWER)) {
			f |= FLAG_THIN;
		}
		if (cls == CLASS_PLANT && redstoneKind(c.getBlock()) != 0) {
			f = (f | FLAG_THIN) & ~FLAG_TINTED; // (no biome in its colour)
		}
		if (cls == CLASS_PLANT && isClearGlass(c)) {
			f &= ~FLAG_TINTED;
		}
		if (isKelp(c)) {
			f |= FLAG_TINTED; // (the water it stands in keeps its biome's colour)
		}
		if (cls == CLASS_OPAQUE && (c.is(Blocks.LAVA) || c.getBlock() instanceof net.minecraft.world.level.block.LiquidBlock && !c.getFluidState().isEmpty())) {
			f |= FLAG_FLUID_TOP;
		}
		if (c.is(BlockTags.LEAVES)) {
			f |= FLAG_LEAVES;
		}
		if (c.is(Blocks.ICE) || c.is(Blocks.FROSTED_ICE)) {
			f |= FLAG_ICE;
		}
		if (c.getLightEmission() > 0) {
			f |= FLAG_EMISSIVE | Math.min(15, c.getLightEmission()) << EMISSION_SHIFT;
		}
		if (c.is(BlockTags.LEAVES) || c.is(Blocks.GRASS_BLOCK) || c.is(Blocks.WATER) || c.is(Blocks.VINE) || c.is(Blocks.LILY_PAD)
			|| c.is(Blocks.SUGAR_CANE)) {
			f |= FLAG_TINTED;
		}
		return f;
	}

	/** nothing to stand on (plants); false when the shape needs a real level (some modded blocks) */
	private static boolean noCollision(BlockState s) {
		try {
			return s.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty();
		} catch (RuntimeException e) {
			return false;
		}
	}

	private static double volume(BlockState s) {
		try {
			VoxelShape shape = s.getShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
			if (shape.isEmpty()) {
				shape = s.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
			}
			double v = 0;
			List<AABB> boxes = shape.toAabbs();
			for (AABB b : boxes) {
				v += b.getXsize() * b.getYsize() * b.getZsize();
			}
			return Math.min(1.0, v);
		} catch (RuntimeException e) {
			return 1.0;
		}
	}
}
