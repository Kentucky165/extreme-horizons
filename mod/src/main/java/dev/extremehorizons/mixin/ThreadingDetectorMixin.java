package dev.extremehorizons.mixin;

import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import net.minecraft.ReportedException;
import net.minecraft.util.ThreadingDetector;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Every PalettedContainer (two per chunk section: blocks and biomes) has a ThreadingDetector, the check that crashes
 * the game when two threads write one container at once. Vanilla builds it from five objects (the detector, a
 * Semaphore and a ReentrantLock with their inner sync objects): 431,000 detectors and 1.7 million lock objects live in
 * a flight, and every chunk on its way through the server, the client and exact generation carries 240 of them. G1
 * copies young objects one by one in its pauses, so these small objects were a good part of the copying - a 20-40 ms
 * pause about once a second, a stutter while flying.
 * <p>
 * The same check from two objects: one AtomicInteger holds what the Semaphore (bit 0, its one permit) and the
 * ReentrantLock (bit 1) held, with the same steps in the same order - a second writer still records itself, waits for
 * the first to finish, and both throw the same "Accessing PalettedContainer from multiple threads" crash report.
 */
@Mixin(ThreadingDetector.class)
public abstract class ThreadingDetectorMixin {
	@Shadow
	@Final
	private String name;
	@Shadow
	@Nullable
	private volatile Thread threadThatFailedToAcquire;
	@Shadow
	@Nullable
	private volatile ReportedException fullException;

	/**
	 * bit 0: the permit is taken (vanilla's Semaphore); bit 1: vanilla's stackTraceLock is held. Set at the end of the
	 * constructor (an initialiser on a mixin's field did not reach it: null in the first flight); seen by other threads
	 * through the container's final field, as vanilla's own lock fields are
	 */
	@Unique
	private AtomicInteger eh$state;

	@Inject(method = "<init>", at = @At("RETURN"))
	private void eh$init(String name, CallbackInfo ci) {
		this.eh$state = new AtomicInteger();
	}

	/** what the detectors' own Semaphore / ReentrantLock fields point to now: one of each, never used (Mixin's constructor redirects may not return null) */
	@Unique
	private static final Semaphore EH$UNUSED_SEMAPHORE = new Semaphore(1);
	@Unique
	private static final ReentrantLock EH$UNUSED_LOCK = new ReentrantLock();

	@Redirect(method = "<init>", at = @At(value = "NEW", target = "java/util/concurrent/Semaphore"), require = 0)
	private Semaphore eh$noSemaphore(int permits) {
		return EH$UNUSED_SEMAPHORE;
	}

	@Redirect(method = "<init>", at = @At(value = "NEW", target = "java/util/concurrent/locks/ReentrantLock"), require = 0)
	private ReentrantLock eh$noLock() {
		return EH$UNUSED_LOCK;
	}

	/**
	 * @author Extreme Horizons
	 * @reason the same check without the Semaphore and ReentrantLock objects (see the class)
	 */
	@Overwrite
	public void checkAndLock() {
		boolean failed = false;
		eh$guard();
		try {
			if (!eh$tryTake()) {
				this.threadThatFailedToAcquire = Thread.currentThread();
				failed = true;
				eh$unguard();
				eh$take();
				throw this.fullException;
			}
		} finally {
			if (!failed) {
				eh$unguard();
			}
		}
	}

	/**
	 * @author Extreme Horizons
	 * @reason the same check without the Semaphore and ReentrantLock objects (see the class)
	 */
	@Overwrite
	public void checkAndUnlock() {
		eh$guard();
		try {
			Thread thread = this.threadThatFailedToAcquire;
			if (thread != null) {
				ReportedException e = ThreadingDetector.makeThreadingException(this.name, thread);
				this.fullException = e;
				eh$release();
				throw e;
			}
			eh$release();
		} finally {
			eh$unguard();
		}
	}

	/** stackTraceLock.lock() (nobody holds it for long: a spin) */
	@Unique
	private void eh$guard() {
		AtomicInteger s = this.eh$state;
		while (true) {
			int v = s.get();
			if ((v & 2) == 0 && s.compareAndSet(v, v | 2)) {
				return;
			}
			Thread.onSpinWait();
		}
	}

	@Unique
	private void eh$unguard() {
		this.eh$state.getAndAdd(-2);
	}

	/** lock.tryAcquire() */
	@Unique
	private boolean eh$tryTake() {
		AtomicInteger s = this.eh$state;
		while (true) {
			int v = s.get();
			if ((v & 1) != 0) {
				return false;
			}
			if (s.compareAndSet(v, v | 1)) {
				return true;
			}
		}
	}

	/** lock.acquire(): waits until the other thread lets go */
	@Unique
	private void eh$take() {
		AtomicInteger s = this.eh$state;
		while (true) {
			int v = s.get();
			if ((v & 1) == 0 && s.compareAndSet(v, v | 1)) {
				return;
			}
			LockSupport.parkNanos(20_000L);
		}
	}

	/** lock.release() */
	@Unique
	private void eh$release() {
		this.eh$state.getAndAdd(-1);
	}
}
