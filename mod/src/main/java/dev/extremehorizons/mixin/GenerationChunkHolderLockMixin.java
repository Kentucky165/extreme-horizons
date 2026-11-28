package dev.extremehorizons.mixin;

import dev.extremehorizons.core.ParallelSteps;
import java.util.concurrent.locks.ReentrantLock;
import net.minecraft.server.level.GenerationChunkHolder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** the lock a parallel generation step holds on each chunk it may write (ParallelSteps) */
@Mixin(GenerationChunkHolder.class)
public abstract class GenerationChunkHolderLockMixin implements ParallelSteps.HolderLock {
	@Unique
	private final ReentrantLock eh$lock = new ReentrantLock();

	@Override
	public ReentrantLock eh$genLock() {
		return this.eh$lock;
	}
}
