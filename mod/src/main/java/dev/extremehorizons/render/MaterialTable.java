package dev.extremehorizons.render;

import dev.extremehorizons.ExtremeHorizons;
import dev.extremehorizons.data.BiomeRegistry;
import dev.extremehorizons.data.MaterialRegistry;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL45;
import org.lwjgl.system.MemoryUtil;

/**
 * GPU tables: per material the sprite rectangles of its top / side / bottom faces in the block atlas, tint modes and
 * emission (resolved from the real block models and block colours); per biome the grass / foliage / water / dry
 * foliage colours.
 * New materials are built and uploaded incrementally (a full rebuild of thousands of block states took 80 ms on the
 * render thread - a freeze whenever a new block appeared in view while flying); everything again after a resource
 * reload.
 */
public final class MaterialTable {
	public static final int TINT_NONE = 0, TINT_GRASS = 1, TINT_FOLIAGE = 2, TINT_WATER = 3, TINT_FIXED = 4, TINT_DRY_FOLIAGE = 5;
	/**
	 * plant flags in info.x (plant.glsl and lod.fsh read them): the model's quads have shade off (no vanilla face
	 * shading); a wall patch 0.1 / 16 off the wall (glow lichen, sculk vein, resin clump; vines 0.8 / 16); upright
	 * planes' height in pixels (bits 24-27, 0 = a full block); crossed planes along x and z (bamboo leaves); a 3 pixel
	 * bamboo stalk (else 2)
	 */
	public static final int FLAG_PLANT_NO_SHADE = 4, FLAG_PLANT_THIN_WALL = 8, PLANT_HEIGHT_SHIFT = 24, FLAG_PLANT_PLUS = 1 << 28,
		FLAG_PLANT_THICK = 1 << 29;
	/** lava and fluids drawn like it (MaterialRegistry.FLAG_FLUID_TOP): faces marked by the mesher end 1/9 block lower */
	public static final int FLAG_FLUID_SURFACE = 1 << 22;
	/**
	 * ice (R148): translucent in the world - drawn over the water under it, its texture 3/4 opaque - but an opaque voxel in
	 * the LODs; the shaders mix dark water (0.15 x the biome's water colour: deep water under ice is nearly unlit) into
	 * it by the texture's alpha (opaque it is a whiter sheet than the real ice; over 177/255 water a bluer one)
	 */
	public static final int FLAG_ICE = 1 << 30;
	/**
	 * vec4 top, side, bottom, side overlay sprite rects; uvec4 info (flags|tints, fixed tint, emission, DH material);
	 * uvec4 average colours (top, side, bottom, overlay). The overlay is a second full-face layer drawn over the side
	 * (grass block: the biome-tinted grass fringe over the dirt side); rect 0 = none.
	 */
	public static final int MATERIAL_BYTES = 96;
	/** vec4-sized texels per material in the texture-buffer views */
	public static final int MATERIAL_TEXELS = MATERIAL_BYTES / 16;
	public static final int DH_UNKNOWN = 0, DH_LEAVES = 1, DH_STONE = 2, DH_WOOD = 3, DH_METAL = 4, DH_DIRT = 5, DH_LAVA = 6,
		DH_DEEPSLATE = 7, DH_SNOW = 8, DH_SAND = 9, DH_TERRACOTTA = 10, DH_NETHER_STONE = 11, DH_WATER = 12, DH_GRASS = 13,
		DH_ILLUMINATED = 15;
	private Shader averageShader;
	private boolean averagesDirty;
	/** first material whose average colours still have to be computed */
	private int averagesFrom;

	private int materialBuffer;
	private int materialCapacity;
	private int biomeBuffer;
	private int builtMaterials = -1;
	private int builtMaterialVersion = -1;
	private int builtBiomeVersion = -1;
	private int resourceGeneration;
	private int builtResourceGeneration = -1;
	/** the shaderpack block id map the DH materials were built for (another pack: everything again) */
	private Object builtBlockIds;
	private it.unimi.dsi.fastutil.objects.Object2IntMap<BlockState> blockIds;
	private final List<float[]> rects = new ArrayList<>();

	public MaterialTable() {
		biomeBuffer = GL45.glCreateBuffers();
		GL45.glNamedBufferStorage(biomeBuffer, BiomeRegistry.MAX * 16L, GL45.GL_DYNAMIC_STORAGE_BIT);
	}

	public void resourcesReloaded() {
		resourceGeneration++;
	}

	public int materialBuffer() {
		return materialBuffer;
	}

	public int biomeBuffer() {
		return biomeBuffer;
	}

	/** render thread, once per frame: cheap unless something changed */
	public void update() {
		MaterialRegistry mats = MaterialRegistry.get();
		int version = mats.version();
		blockIds = dev.extremehorizons.compat.IrisCompat.blockIds();
		if (version != builtMaterialVersion || builtResourceGeneration != resourceGeneration || blockIds != builtBlockIds) {
			long t0 = System.nanoTime();
			int before = builtMaterials;
			boolean full = builtResourceGeneration != resourceGeneration || builtMaterials < 0 || blockIds != builtBlockIds;
			builtBlockIds = blockIds;
			rebuildMaterials(mats, full);
			long ms = (System.nanoTime() - t0) / 1_000_000L;
			if (ms >= 5) {
				ExtremeHorizons.LOG.info("material table: {} -> {} materials{} in {} ms", before, builtMaterials, full ? " (full)" : "", ms);
			}
			builtMaterialVersion = version;
			builtResourceGeneration = resourceGeneration;
		}
		BiomeRegistry biomes = BiomeRegistry.get();
		if (biomes.version() != builtBiomeVersion) {
			long tb = System.nanoTime();
			int n = biomes.count();
			ByteBuffer b = MemoryUtil.memAlloc(n * 16);
			for (int i = 0; i < n; i++) {
				b.putInt(biomes.grass(i)).putInt(biomes.foliage(i)).putInt(biomes.water(i)).putInt(biomes.dryFoliage(i));
			}
			b.flip();
			GL45.glNamedBufferSubData(biomeBuffer, 0, b);
			MemoryUtil.memFree(b);
			builtBiomeVersion = biomes.version();
			long ms = (System.nanoTime() - tb) / 1_000_000L;
			if (ms >= 5) {
				ExtremeHorizons.LOG.info("biome table: {} biomes in {} ms", n, ms);
			}
		}
	}

	private void rebuildMaterials(MaterialRegistry mats, boolean full) {
		int n = mats.count();
		int from = full ? 0 : Math.max(0, Math.min(builtMaterials, n));
		if (n > materialCapacity) {
			int old = materialBuffer;
			materialCapacity = Math.max(1024, Integer.highestOneBit(n) * 2);
			materialBuffer = GL45.glCreateBuffers();
			GL45.glNamedBufferStorage(materialBuffer, (long) materialCapacity * MATERIAL_BYTES, GL45.GL_DYNAMIC_STORAGE_BIT);
			if (old != 0) {
				if (from > 0) {
					// keep what was built (GPU-side copy, averages included)
					GL45.glCopyNamedBufferSubData(old, materialBuffer, 0, 0, (long) from * MATERIAL_BYTES);
				}
				GL15.glDeleteBuffers(old);
			}
		}
		if (from >= n) {
			builtMaterials = n;
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		TextureAtlas atlas = (TextureAtlas) mc.getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS);
		BlockColors colors = mc.getBlockColors();
		RandomSource rnd = RandomSource.create(42L);
		List<BlockStateModelPart> parts = new ArrayList<>();
		ByteBuffer b = MemoryUtil.memAlloc((n - from) * MATERIAL_BYTES);
		for (int id = from; id < n; id++) {
			BlockState s = mats.stateOf(id);
			TextureAtlasSprite top = null, side = null, bottom = null, overlay = null;
			// plants whose planes show only part of a sprite: that part (atlas u0 v0 u1 v1), else the whole sprite
			float[] rTop = null, rSide = null, rBottom = null, rOver = null;
			int tTop = TINT_NONE, tSide = TINT_NONE, tBottom = TINT_NONE, tOverlay = TINT_NONE;
			int fixed = 0xFFFFFF;
			int flags = (mats.flagsOf(id) & MaterialRegistry.FLAG_FLUID_TOP) != 0 ? FLAG_FLUID_SURFACE : 0;
			boolean ice = s.is(Blocks.ICE) || s.is(Blocks.FROSTED_ICE);
			if (ice) {
				flags |= FLAG_ICE;
			}
			try {
				if (s.is(Blocks.WATER)) {
					TextureAtlasSprite w = atlas.getSprite(Identifier.withDefaultNamespace("block/water_still"));
					top = side = bottom = w;
					tTop = tSide = tBottom = TINT_WATER;
					flags |= 2;
				} else if (s.is(Blocks.LAVA)) {
					TextureAtlasSprite l = atlas.getSprite(Identifier.withDefaultNamespace("block/lava_still"));
					top = side = bottom = l;
				} else if (s.getBlock() instanceof net.minecraft.world.level.block.LiquidBlock && !s.getFluidState().isEmpty()) {
					// a modded fluid (Big Globe's soul lava): its fluid model's still sprite, as the real chunks draw it
					TextureAtlasSprite l = mc.getModelManager().getFluidStateModelSet().get(s.getFluidState()).stillMaterial().sprite();
					top = side = bottom = l;
				} else {
					BlockStateModel model = mc.getModelManager().getBlockStateModelSet().get(s);
					parts.clear();
					rnd.setSeed(42L);
					model.collectParts(rnd, parts);
					BakedQuad qUp = firstQuad(parts, Direction.UP);
					BakedQuad qSide = firstQuad(parts, Direction.NORTH);
					if (qSide == null) {
						qSide = firstQuad(parts, Direction.EAST);
					}
					BakedQuad qDown = firstQuad(parts, Direction.DOWN);
					if (s.hasProperty(BlockStateProperties.AXIS) && s.getValue(BlockStateProperties.AXIS) != Direction.Axis.Y) {
						// lying along x or z: the end faces point along the axis, every other face shows the side
						// (the shaders pick "top" for the end faces and turn the side texture with the axis)
						boolean x = s.getValue(BlockStateProperties.AXIS) == Direction.Axis.X;
						BakedQuad end = firstQuad(parts, x ? Direction.EAST : Direction.SOUTH);
						BakedQuad bark = firstQuad(parts, x ? Direction.NORTH : Direction.EAST);
						if (end != null && bark != null) {
							qUp = end;
							qDown = end;
							qSide = bark;
							flags |= x ? 1 << 20 : 2 << 20;
						}
					}
					// (kelp: class water, with a plant's planes)
					boolean plant = mats.classOf(id) == MaterialRegistry.CLASS_PLANT || mats.plantShape(id) != 0;
					if (plant && qSide == null) {
						// plants without a side face (vines on the ceiling only, spore blossoms): their planes show the up /
						// down face's sprite and tint, not the untinted particle
						qSide = largest(parts, Direction.UP, Direction.DOWN);
					}
					BakedQuad qOver = qSide != null && !plant ? overlayQuad(parts, qSide) : null;
					TextureAtlasSprite particle = model.particleMaterial().sprite();
					top = qUp != null ? qUp.materialInfo().sprite() : particle;
					side = qSide != null ? qSide.materialInfo().sprite() : particle;
					bottom = qDown != null ? qDown.materialInfo().sprite() : particle;
					int tint = tintMode(s, colors);
					if (tint == TINT_FIXED) {
						BlockTintSource src = colors.getTintSource(s, 0);
						// lily pads: vanilla's in-world colour, not the in-hand one color() gives
						fixed = s.is(Blocks.LILY_PAD) ? BlockColors.LILY_PAD_IN_WORLD & 0xFFFFFF : src != null ? src.color(s) & 0xFFFFFF : 0xFFFFFF;
					}
					tTop = qUp != null && qUp.materialInfo().isTinted() ? tint : TINT_NONE;
					tSide = qSide != null && qSide.materialInfo().isTinted() ? tint : TINT_NONE;
					tBottom = qDown != null && qDown.materialInfo().isTinted() ? tint : TINT_NONE;
					if (qOver != null) {
						overlay = qOver.materialInfo().sprite();
						tOverlay = qOver.materialInfo().isTinted() ? tint : TINT_NONE;
					}
					if (s.is(BlockTags.LEAVES)) {
						flags |= 1;
						if (tint != TINT_NONE) {
							tTop = tSide = tBottom = tint;
						}
					}
					if (plant) {
						int shape = mats.plantShape(id);
						// the quad the plant's planes are made of: its shade setting is theirs
						BakedQuad main = qSide != null ? qSide : qUp;
						if ((shape & MaterialRegistry.SHAPE_HEAD) != 0 && qSide != null) {
							// sunflower top: its cross reaches half way up (the lower half of its sprite); the head is a plane
							// of its own, front sprite in top, back sprite in bottom
							int h = Math.round(maxY(qSide) * 16f);
							if (h >= 1 && h < 16) {
								flags |= h << PLANT_HEIGHT_SHIFT;
								rSide = uvRect(qSide);
							}
							BakedQuad front = otherSprite(parts, Direction.EAST, side), back = otherSprite(parts, Direction.WEST, side);
							if (front != null) {
								top = front.materialInfo().sprite();
								tTop = front.materialInfo().isTinted() ? tint : TINT_NONE;
							}
							if (back != null) {
								bottom = back.materialInfo().sprite();
								tBottom = back.materialInfo().isTinted() ? tint : TINT_NONE;
							}
						}
						if ((shape & MaterialRegistry.SHAPE_STALK) != 0) {
							// bamboo: the stalk's strip of its sprite in overlay (its column is 2 or 3 pixels thick), the
							// leaves' sprite (when it has any) on its crossed planes
							BakedQuad stalk = null, leafQuad = null;
							for (BakedQuad q : allQuads(parts)) {
								if (q.direction().getAxis() == Direction.Axis.Y) {
									continue;
								}
								float span = horizontalSpan(q);
								if (span < 0.3f && stalk == null) {
									stalk = q;
								} else if (span > 0.5f && leafQuad == null) {
									leafQuad = q;
								}
							}
							if (stalk != null) {
								overlay = stalk.materialInfo().sprite();
								rOver = uvRect(stalk);
								tOverlay = stalk.materialInfo().isTinted() ? tint : TINT_NONE;
								if (horizontalSpan(stalk) > 2.5f / 16f) {
									flags |= FLAG_PLANT_THICK;
								}
							}
							if (leafQuad != null) {
								side = leafQuad.materialInfo().sprite();
								rSide = null;
								tSide = leafQuad.materialInfo().isTinted() ? tint : TINT_NONE;
								flags |= FLAG_PLANT_PLUS;
								main = leafQuad;
							}
						}
						if ((shape & MaterialRegistry.SHAPE_PADS) != 0) {
							// small dripleaf top: the pads show the top sprite's leaf quarter, the cross the stem - its
							// biggest upright quad (the first side quad was a pad's 1 pixel edge)
							if (qUp != null) {
								rTop = uvRect(qUp);
							}
							BakedQuad stem = largest(parts, Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST);
							if (stem != null) {
								side = stem.materialInfo().sprite();
								tSide = stem.materialInfo().isTinted() ? tint : TINT_NONE;
								main = stem;
							}
						}
						if (main != null && !main.materialInfo().shade()) {
							flags |= FLAG_PLANT_NO_SHADE;
						}
						if ((shape & MaterialRegistry.SHAPE_WALLS) != 0 && qSide != null && wallInset(qSide) < 0.025f) {
							flags |= FLAG_PLANT_THIN_WALL;
						}
					}
				}
			} catch (RuntimeException e) {
				ExtremeHorizons.LOG.debug("material {} fallback", s, e);
			}
			if (mats.isSnowTop(id)) {
				// a block with a thin snow layer on it (SnowTops): snow's texture on top, untinted, its own sides; a log
				// lying along x / z no longer shows its end on top
				try {
					top = atlas.getSprite(Identifier.withDefaultNamespace("block/snow"));
					rTop = null;
					tTop = TINT_NONE;
					flags &= ~(3 << 20);
				} catch (RuntimeException e) {
					ExtremeHorizons.LOG.debug("snow top of {}", s, e);
				}
			}
			putRect(b, rTop, top);
			putRect(b, rSide, side);
			putRect(b, rBottom, bottom);
			putRect(b, rOver, overlay);
			b.putInt(flags | tTop << 4 | tSide << 8 | tBottom << 12 | tOverlay << 16);
			// R128: which of the biome's colours this material shows (GreedyMesher merges faces of biomes alike in those)
			mats.setTintModes(id, 1 << tTop | 1 << tSide | 1 << tBottom | 1 << tOverlay | (ice ? 1 << TINT_WATER : 0));
			b.putInt(fixed);
			b.putInt(Math.min(15, s.getLightEmission()) | (emissive(s) ? 16 : 0));
			b.putInt(dhMaterial(s, blockIds));
			b.putInt(0).putInt(0).putInt(0).putInt(0); // average colours, filled on the GPU
		}
		b.flip();
		GL45.glNamedBufferSubData(materialBuffer, (long) from * MATERIAL_BYTES, b);
		MemoryUtil.memFree(b);
		builtMaterials = n;
		averagesFrom = averagesDirty ? Math.min(averagesFrom, from) : from;
		averagesDirty = true;
	}

	/**
	 * Average colour of every face sprite, read from the atlas' smallest mip on the GPU and stored next to the
	 * material: the shaderpack path colours LOD vertices with it (no texture sampling there).
	 */
	void compileShaders() {
		if (averageShader == null) {
			averageShader = Shader.compute("eh_material_avg", "material_avg.comp", "");
		}
	}

	public void computeAverages(int atlasTexture, int sampler) {
		if (!averagesDirty || builtMaterials <= 0) {
			return;
		}
		averagesDirty = false;
		if (averageShader == null) {
			averageShader = Shader.compute("eh_material_avg", "material_avg.comp", "");
		}
		org.lwjgl.opengl.GL20.glUseProgram(averageShader.id);
		org.lwjgl.opengl.GL30.glBindBufferBase(org.lwjgl.opengl.GL43.GL_SHADER_STORAGE_BUFFER, LodRenderer.B_MATERIALS, materialBuffer);
		GL45.glBindTextureUnit(LodRenderer.U_ATLAS, atlasTexture);
		org.lwjgl.opengl.GL33.glBindSampler(LodRenderer.U_ATLAS, sampler);
		org.lwjgl.opengl.GL30.glUniform1ui(averageShader.uniform("uCount"), builtMaterials);
		org.lwjgl.opengl.GL30.glUniform1ui(averageShader.uniform("uFirst"), averagesFrom);
		org.lwjgl.opengl.GL43.glDispatchCompute((builtMaterials - averagesFrom + 63) / 64, 1, 1);
		averagesFrom = builtMaterials;
		org.lwjgl.opengl.GL42.glMemoryBarrier(org.lwjgl.opengl.GL43.GL_SHADER_STORAGE_BARRIER_BIT | org.lwjgl.opengl.GL42.GL_TEXTURE_FETCH_BARRIER_BIT);
	}

	/**
	 * DH's block material categories (shaderpacks branch on them: leaves, water, lava glow, ...). {@code packIds}: the
	 * pack's block ids, or null.
	 */
	/** harness: the DH material a block state maps to */
	public static int dhMaterialOf(BlockState s, it.unimi.dsi.fastutil.objects.Object2IntMap<BlockState> packIds) {
		return dhMaterial(s, packIds);
	}

	static int dhMaterial(BlockState s, it.unimi.dsi.fastutil.objects.Object2IntMap<BlockState> packIds) {
		if (s.is(Blocks.WATER)) {
			return DH_WATER;
		}
		if (s.is(Blocks.LAVA) || s.getBlock() instanceof net.minecraft.world.level.block.LiquidBlock && !s.getFluidState().isEmpty()
			&& !s.getFluidState().is(net.minecraft.tags.FluidTags.WATER)) {
			return DH_LAVA;
		}
		if (s.is(BlockTags.LEAVES) || s.getBlock() instanceof net.minecraft.world.level.block.AzaleaBlock) {
			return DH_LEAVES; // azaleas: leafy cubes in the LOD
		}
		// packs glow the whole of an "illuminated" LOD face. A pack with a block list makes only the light sources it
		// lists glow on real terrain (Bliss: an active sculk sensor, not an idle one at light 1, nor a catalyst): an
		// unlisted one glowed on LODs only - bright cyan sculk sensors in the deep dark next to dark real ones
		if (s.getLightEmission() > 0 && (packIds == null || packIds.containsKey(s))) {
			return DH_ILLUMINATED;
		}
		if (s.is(Blocks.GRASS_BLOCK) || s.is(Blocks.MYCELIUM) || s.is(Blocks.PODZOL) || s.is(Blocks.MOSS_BLOCK)) {
			return DH_GRASS;
		}
		if (dev.extremehorizons.data.MaterialRegistry.shapeOf(s) != 0) {
			return DH_LEAVES; // plants: foliage to the pack (its leaf lighting)
		}
		if (s.is(BlockTags.LOGS) || s.is(BlockTags.PLANKS) || s.is(BlockTags.WOODEN_STAIRS) || s.is(BlockTags.WOODEN_SLABS)) {
			return DH_WOOD;
		}
		if (s.is(BlockTags.SNOW) || s.is(Blocks.SNOW_BLOCK) || s.is(Blocks.SNOW) || s.is(BlockTags.ICE) || s.is(Blocks.POWDER_SNOW)) {
			return DH_SNOW;
		}
		if (s.is(BlockTags.SAND) || s.is(Blocks.GRAVEL) || s.is(Blocks.SANDSTONE) || s.is(Blocks.RED_SANDSTONE)) {
			return DH_SAND;
		}
		if (s.is(BlockTags.TERRACOTTA)) {
			return DH_TERRACOTTA;
		}
		if (s.is(BlockTags.DIRT) || s.is(Blocks.MUD) || s.is(Blocks.CLAY) || s.is(Blocks.FARMLAND) || s.is(Blocks.DIRT_PATH)) {
			return DH_DIRT;
		}
		if (s.is(Blocks.DEEPSLATE) || s.is(Blocks.COBBLED_DEEPSLATE) || s.is(Blocks.TUFF)) {
			return DH_DEEPSLATE;
		}
		if (s.is(BlockTags.BASE_STONE_NETHER) || s.is(BlockTags.NYLIUM) || s.is(Blocks.SOUL_SAND) || s.is(Blocks.SOUL_SOIL)) {
			return DH_NETHER_STONE;
		}
		if (s.is(Blocks.IRON_BLOCK) || s.is(Blocks.GOLD_BLOCK) || s.is(Blocks.COPPER_BLOCK) || s.is(Blocks.NETHERITE_BLOCK)
			|| s.is(Blocks.DIAMOND_BLOCK) || s.is(Blocks.EMERALD_BLOCK)) {
			return DH_METAL;
		}
		if (s.is(BlockTags.BASE_STONE_OVERWORLD) || s.is(BlockTags.STONE_BRICKS) || s.is(Blocks.COBBLESTONE) || s.is(Blocks.CALCITE)) {
			return DH_STONE;
		}
		return DH_UNKNOWN;
	}

	private static BakedQuad firstQuad(List<BlockStateModelPart> parts, Direction dir) {
		for (BlockStateModelPart p : parts) {
			List<BakedQuad> q = p.getQuads(dir);
			if (!q.isEmpty()) {
				return q.get(0);
			}
		}
		for (BlockStateModelPart p : parts) {
			for (BakedQuad q : p.getQuads(null)) {
				if (q.direction() == dir) {
					return q;
				}
			}
		}
		return null;
	}

	/**
	 * A second full-face quad on the side face with another sprite, drawn over the first (grass block's tinted
	 * side overlay; modded blocks use the same pattern for ores and moss).
	 */
	private static BakedQuad overlayQuad(List<BlockStateModelPart> parts, BakedQuad base) {
		Direction dir = base.direction();
		boolean seen = false;
		for (BlockStateModelPart p : parts) {
			for (int pass = 0; pass < 2; pass++) {
				for (BakedQuad q : p.getQuads(pass == 0 ? dir : null)) {
					if (pass == 1 && q.direction() != dir) {
						continue;
					}
					if (q == base) {
						seen = true;
						continue;
					}
					if (seen && q.materialInfo().sprite() != base.materialInfo().sprite() && fullFace(q)) {
						return q;
					}
				}
			}
		}
		return null;
	}

	private static boolean fullFace(BakedQuad q) {
		float minX = 9, minY = 9, minZ = 9, maxX = -9, maxY = -9, maxZ = -9;
		for (int i = 0; i < 4; i++) {
			var v = q.position(i);
			minX = Math.min(minX, v.x());
			maxX = Math.max(maxX, v.x());
			minY = Math.min(minY, v.y());
			maxY = Math.max(maxY, v.y());
			minZ = Math.min(minZ, v.z());
			maxZ = Math.max(maxZ, v.z());
		}
		int full = (maxX - minX > 0.99f ? 1 : 0) + (maxY - minY > 0.99f ? 1 : 0) + (maxZ - minZ > 0.99f ? 1 : 0);
		return full >= 2;
	}

	private static int tintMode(BlockState s, BlockColors colors) {
		if (colors.getTintSource(s, 0) == null) {
			return TINT_NONE;
		}
		Block b = s.getBlock();
		if (b == Blocks.GRASS_BLOCK || b == Blocks.SHORT_GRASS || b == Blocks.TALL_GRASS || b == Blocks.FERN || b == Blocks.LARGE_FERN
			|| b == Blocks.SUGAR_CANE || b == Blocks.BUSH) {
			return TINT_GRASS;
		}
		if (b == Blocks.SPRUCE_LEAVES || b == Blocks.BIRCH_LEAVES) {
			return TINT_FIXED;
		}
		if (s.is(BlockTags.LEAVES) || b == Blocks.VINE) {
			return TINT_FOLIAGE;
		}
		if (b == Blocks.WATER || b == Blocks.WATER_CAULDRON) {
			return TINT_WATER;
		}
		if (b == Blocks.LEAF_LITTER) {
			return TINT_DRY_FOLIAGE; // BlockTintSources.dryFoliage: the biome's dry foliage colour
		}
		return TINT_FIXED;
	}

	/** {@code r} (part of a sprite) when given, else the whole sprite */
	private static void putRect(ByteBuffer b, float[] r, TextureAtlasSprite s) {
		if (r != null) {
			b.putFloat(r[0]).putFloat(r[1]).putFloat(r[2]).putFloat(r[3]);
		} else if (s == null) {
			b.putFloat(0).putFloat(0).putFloat(0).putFloat(0);
		} else {
			b.putFloat(s.getU0()).putFloat(s.getV0()).putFloat(s.getU1()).putFloat(s.getV1());
		}
	}

	/** the part of its sprite a quad shows (atlas u0 v0 u1 v1; flips and turns of the uvs are not kept) */
	private static float[] uvRect(BakedQuad q) {
		float u0 = Float.MAX_VALUE, v0 = Float.MAX_VALUE, u1 = -Float.MAX_VALUE, v1 = -Float.MAX_VALUE;
		for (int i = 0; i < 4; i++) {
			long p = q.packedUV(i);
			float u = UVPair.unpackU(p), v = UVPair.unpackV(p);
			u0 = Math.min(u0, u);
			v0 = Math.min(v0, v);
			u1 = Math.max(u1, u);
			v1 = Math.max(v1, v);
		}
		return new float[] {u0, v0, u1, v1};
	}

	/** every quad of the model, culled ones included */
	private static List<BakedQuad> allQuads(List<BlockStateModelPart> parts) {
		List<BakedQuad> out = new ArrayList<>();
		for (BlockStateModelPart p : parts) {
			out.addAll(p.getQuads(null));
			for (Direction d : Direction.values()) {
				out.addAll(p.getQuads(d));
			}
		}
		return out;
	}

	/** the biggest quad facing one of {@code dirs}, null if none (the first of equal ones) */
	private static BakedQuad largest(List<BlockStateModelPart> parts, Direction... dirs) {
		BakedQuad best = null;
		float bestArea = 0;
		for (BakedQuad q : allQuads(parts)) {
			if (!java.util.Arrays.asList(dirs).contains(q.direction())) {
				continue;
			}
			org.joml.Vector3f a = new org.joml.Vector3f(q.position(1)).sub(q.position(0));
			org.joml.Vector3f c = new org.joml.Vector3f(q.position(3)).sub(q.position(0));
			float area = a.cross(c).length();
			if (best == null || area > bestArea) {
				best = q;
				bestArea = area;
			}
		}
		return best;
	}

	/** the first quad facing {@code dir} with another sprite than {@code not} */
	private static BakedQuad otherSprite(List<BlockStateModelPart> parts, Direction dir, TextureAtlasSprite not) {
		for (BakedQuad q : allQuads(parts)) {
			if (q.direction() == dir && q.materialInfo().sprite() != not) {
				return q;
			}
		}
		return null;
	}

	/** how wide a quad is across x / z (blocks) */
	private static float horizontalSpan(BakedQuad q) {
		float minX = 9, minZ = 9, maxX = -9, maxZ = -9;
		for (int i = 0; i < 4; i++) {
			var v = q.position(i);
			minX = Math.min(minX, v.x());
			maxX = Math.max(maxX, v.x());
			minZ = Math.min(minZ, v.z());
			maxZ = Math.max(maxZ, v.z());
		}
		return Math.max(maxX - minX, maxZ - minZ);
	}

	private static float maxY(BakedQuad q) {
		float y = -9;
		for (int i = 0; i < 4; i++) {
			y = Math.max(y, q.position(i).y());
		}
		return y;
	}

	/** how far a wall plant's quad sits from the nearest block face along its facing axis (blocks) */
	private static float wallInset(BakedQuad q) {
		Direction.Axis axis = q.direction().getAxis();
		float d = 1;
		for (int i = 0; i < 4; i++) {
			float c = (float) axis.choose(q.position(i).x(), q.position(i).y(), q.position(i).z());
			d = Math.min(d, Math.min(Math.abs(c), Math.abs(1 - c)));
		}
		return d;
	}

	public int builtMaterials() {
		return builtMaterials;
	}

	public void close() {
		if (materialBuffer != 0) {
			GL15.glDeleteBuffers(materialBuffer);
		}
		GL15.glDeleteBuffers(biomeBuffer);
	}

	/** vanilla draws these full-bright (lightmap 15 / 15) whatever the light around them: magma blocks and the like */
	private static boolean emissive(net.minecraft.world.level.block.state.BlockState s) {
		try {
			return s.emissiveRendering(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, net.minecraft.core.BlockPos.ZERO);
		} catch (RuntimeException e) {
			return false;
		}
	}
}
