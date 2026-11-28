package dev.extremehorizons.compat.bigglobe;

import builderb0y.bigglobe.chunkgen.scripted.BlockSegmentList;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.material.FluidState;
import org.jspecify.annotations.Nullable;

/**
 * A chunk whose blocks are 256 column segment lists (BigGlobeSource.rawChunk's): what Big Globe's raw structure
 * placement (pockets' lava, quartz geodes) reads and writes through - every block access a ChunkDelegator makes goes
 * through getBlockState / setBlockState, which land in the columns. Its sections stay empty.
 */
final class ColumnChunk extends ProtoChunk {
	private final BlockSegmentList[] columns;
	private final int x0, z0;

	ColumnChunk(ChunkPos pos, ServerLevel level, BlockSegmentList[] columns) {
		super(pos, UpgradeData.EMPTY, level, level.palettedContainerFactory(), null);
		this.columns = columns;
		this.x0 = pos.getMinBlockX();
		this.z0 = pos.getMinBlockZ();
	}

	private @Nullable BlockSegmentList column(BlockPos pos) {
		int x = pos.getX() - x0, z = pos.getZ() - z0;
		return x < 0 || z < 0 || x > 15 || z > 15 ? null : columns[z << 4 | x];
	}

	@Override
	public BlockState getBlockState(BlockPos pos) {
		BlockSegmentList c = column(pos);
		if (c == null || pos.getY() < c.minY() || pos.getY() >= c.maxY()) {
			return Blocks.AIR.defaultBlockState();
		}
		BlockState s = c.getBlockState(pos.getY());
		return s == null ? Blocks.AIR.defaultBlockState() : s;
	}

	@Override
	public FluidState getFluidState(BlockPos pos) {
		return getBlockState(pos).getFluidState();
	}

	@Override
	public @Nullable BlockState setBlockState(BlockPos pos, BlockState state, int flags) {
		BlockSegmentList c = column(pos);
		if (c == null || pos.getY() < c.minY() || pos.getY() >= c.maxY()) {
			return null;
		}
		BlockState old = getBlockState(pos);
		c.setBlockState(pos.getY(), state);
		return old;
	}
}
