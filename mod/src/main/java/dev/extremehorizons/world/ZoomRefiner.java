package dev.extremehorizons.world;

import dev.extremehorizons.data.Levels;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.PriorityQueue;
import java.util.concurrent.ConcurrentHashMap;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.joml.Vector4f;

/**
 * Zoom (any zoom mod, the spyglass, a narrow field of view): the clipmap rings are sized for the normal field of view,
 * so a zoomed view would show far voxels magnified. While zoomed, nodes in view are split into finer children wherever
 * their voxels cover more pixels than the rings give unzoomed (times {@link #SLACK}), measured on screen from the node's
 * real box (its faces' height range): flat ground squeezed into a thin band near the horizon needs little, a mountain
 * or the spot being looked at gets full detail. Splitting is a restricted quadtree (a split node has all 4 children
 * wanted), best first: biggest voxels nearest the centre of the view first, until the node budget is used up. The draw
 * set keeps a split node's own mesh until all its children are ready, so zooming never opens holes or stalls.
 *
 * A {@link Plan} is computed off the render thread (from the immutable ring set and the height ranges of built nodes)
 * and swapped in by the render thread.
 */
public final class ZoomRefiner {
	/** zoom factors below this leave the rings alone (sprinting, speed effects widen the view; that needs nothing) */
	static final double ACTIVATE = 1.35;
	/** voxels may be this much bigger on screen than the rings give unzoomed before a node splits */
	static final double SLACK = 1.75;
	/** the view tested for splitting is this much wider (in tan) than the zoomed view: small turns need nothing new */
	static final double MARGIN = 1.15;
	/**
	 * P1 (adaptive detail): its view is this much wider than the screen, nodes split before stay split out to
	 * ADAPTIVE_KEEP_MARGIN and down to ADAPTIVE_KEEP of the split size - turning the camera a little changes nothing,
	 * a split does not flip back and forth (each flip is a build, an upload and a draw set rebuild on the render thread)
	 */
	static final double ADAPTIVE_MARGIN = 1.6, ADAPTIVE_KEEP_MARGIN = 2.2, ADAPTIVE_KEEP = 0.75;
	/**
	 * R149: how much the angle from the centre of the view counts against a zoom node (per half-diagonal). At 1.5 the
	 * coarse nodes at the view's edges came before the finest ones in the middle (-0.5 a level): what the zoom is aimed at
	 * was detailed last (10x at 5000 blocks: the middle after 26 s)
	 */
	static volatile double ANGLE_WEIGHT = 5.0;

	/** harness */
	public static void setAngleWeight(double w) {
		ANGLE_WEIGHT = w;
	}
	/** upper bound on nodes wanted by the zoom */
	static final int MAX_NODES = 6000;
	/**
	 * D (adaptive detail, unzoomed): voxels may be this much bigger on screen than the rings give in the middle of a ring
	 * before a node splits (a mountain's box is tall on screen, flat ground's thin). Measured on a mountain view (Mellow,
	 * detail 64): 0.85 / 3000 nodes -9% fps, 1.1 / 1800 -7%, 1.3 / 1200 -3% with the far mountains still visibly finer
	 */
	static volatile double ADAPTIVE_SLACK = 1.3;
	/** D: node budget unzoomed (a zoom has MAX_NODES) */
	static volatile int ADAPTIVE_NODES = 1200;

	/** harness */
	public static void setAdaptive(double slack, int nodes) {
		ADAPTIVE_SLACK = slack;
		ADAPTIVE_NODES = nodes;
	}
	/** nodes this close to the centre of the view (in half-diagonals) are the ones timed as "the centre" */
	static final double CENTRE = 0.35;

	/** a zoomed view's refinement: nodes split, children wanted, the view it was made for */
	static final class Plan {
		static final Plan NONE = new Plan(new LongOpenHashSet(), new LongOpenHashSet(), new LongOpenHashSet(), 0, 0, 0,
			new Vector3f(0, 0, -1), 1, 1, false, 0, 0, 0, 0, -1);
		/** nodes split by the zoom (their 4 children are wanted) */
		final LongOpenHashSet split;
		/** children wanted because of the zoom */
		final LongOpenHashSet wanted;
		/** the wanted nodes near the centre of the view */
		final LongOpenHashSet centre;
		final double cx, cy, cz;
		final Vector3f fwd;
		final double tanX, tanY;
		/** the node budget ran out (the edges of the view stay coarser) */
		final boolean budgetHit;
		final long nanos;
		/** where the centre of the view meets the terrain (world), and how far; aimDist <= 0: nowhere (sky, no seed) */
		final double aimX, aimY, aimZ, aimDist;

		Plan(LongOpenHashSet split, LongOpenHashSet wanted, LongOpenHashSet centre, double cx, double cy, double cz, Vector3f fwd,
			double tanX, double tanY, boolean budgetHit, long nanos, double aimX, double aimY, double aimZ, double aimDist) {
			this.aimX = aimX;
			this.aimY = aimY;
			this.aimZ = aimZ;
			this.aimDist = aimDist;
			this.split = split;
			this.wanted = wanted;
			this.centre = centre;
			this.cx = cx;
			this.cy = cy;
			this.cz = cz;
			this.fwd = fwd;
			this.tanX = tanX;
			this.tanY = tanY;
			this.budgetHit = budgetHit;
			this.nanos = nanos;
		}

		/**
		 * Build order inside the zoomed view (lower = sooner, always before the rings): what the view is aimed at first
		 * (near the centre of the view and near the point where the centre meets the terrain: nodes far behind it are
		 * hidden by it), coarser children before finer ones (a split shows only once all 4 children are ready), a missing
		 * ring node in view before anything else.
		 */
		double priority(LodNode n, boolean ringNode) {
			double fd = aimDist, fx = aimX - cx, fy = aimY - cy, fz = aimZ - cz;
			int size = Levels.sectionBlocks(n.level);
			double mx = (n.x + 0.5) * size - cx, mz = (n.z + 0.5) * size - cz;
			double my = (n.ready && n.yLo <= n.yHi ? (n.yLo + n.yHi) * 0.5 : cy) - cy;
			double a = Math.min(3, angleOf(mx, my, mz, fwd, tanX, tanY));
			if (ringNode) {
				return -60 + a;
			}
			if (fd <= 0) {
				return -50 + ANGLE_WEIGHT * a - n.level;
			}
			double footprint = Math.max(32, fd * tanX);
			double dx = mx - fx, dy = my - fy, dz = mz - fz;
			double df = Math.min(4, Math.sqrt(dx * dx + dy * dy + dz * dz) / footprint);
			return -50 + ANGLE_WEIGHT * a + 1.5 * df - 0.5 * n.level;
		}
	}

	/**
	 * What a plan is computed from (copies or immutable: read on the zoom thread). seed: the dimension's seed sampler
	 * for finding where the view is aimed (null: no aim point, multiplayer).
	 */
	record Input(LongOpenHashSet ringDesired, dev.extremehorizons.core.ChunkKeyMap<Long> ranges, double cx, double cy, double cz, Matrix4fc view,
		Matrix4fc proj, int screenW, int screenH, double baseTanY, int quality, int minY, int maxY,
		dev.extremehorizons.gen.@org.jspecify.annotations.Nullable SeedContext seed, int seaLevel, double maxDist, LongOpenHashSet hidden,
		double slack, int maxNodes, double margin, LongOpenHashSet prevSplit) {
	}

	/** tan(base fov / 2) / tan(current fov / 2): how much the current view is magnified */
	static double zoomFactor(Matrix4fc proj, double baseFovDegrees) {
		double tanCur = 1.0 / Math.max(1e-6, Math.abs(proj.m11()));
		double tanBase = Math.tan(Math.toRadians(baseFovDegrees) * 0.5);
		return tanBase / tanCur;
	}

	/** angle between the view direction and a camera-relative point, in half-diagonals of the view */
	static double angleOf(double x, double y, double z, Vector3f fwd, double tanX, double tanY) {
		double len = Math.sqrt(x * x + y * y + z * z);
		double cos = len < 1e-3 ? 1 : (x * fwd.x + y * fwd.y + z * fwd.z) / len;
		return Math.acos(Math.max(-1, Math.min(1, cos))) / Math.max(1e-4, Math.atan(Math.sqrt(tanX * tanX + tanY * tanY)));
	}

	/**
	 * P1: the adaptive plan's view is ADAPTIVE_MARGIN wide: a new one once the camera turned past a third of that slack or
	 * moved 32 blocks
	 */
	static boolean viewMovedAdaptive(Plan p, double x, double y, double z, Vector3f forward) {
		double dx = x - p.cx, dy = y - p.cy, dz = z - p.cz;
		if (dx * dx + dy * dy + dz * dz > 32 * 32) {
			return true;
		}
		double cos = Math.max(-1, Math.min(1, forward.dot(p.fwd)));
		double half = Math.atan(Math.min(p.tanX, p.tanY));
		return Math.acos(cos) > (Math.atan(Math.tan(half) * ADAPTIVE_MARGIN) - half) / 3;
	}

	/** does a view differ enough from the one a plan was made for to need a new plan? */
	static boolean viewMoved(Plan p, double x, double y, double z, Vector3f forward, Matrix4fc proj) {
		// a smooth zoom animation: the field of view drifts
		double tanNow = 1.0 / Math.abs(proj.m11());
		if (Math.abs(tanNow / p.tanY - 1) > 0.08) {
			return true;
		}
		double dx = x - p.cx, dy = y - p.cy, dz = z - p.cz;
		if (dx * dx + dy * dy + dz * dz > 8 * 8) {
			return true;
		}
		double cos = Math.max(-1, Math.min(1, forward.dot(p.fwd)));
		return Math.acos(cos) > Math.atan(Math.min(p.tanX, p.tanY)) * 0.1;
	}

	private record Candidate(int l, int x, int z, int yLo, int yHi, double score) implements Comparable<Candidate> {
		@Override
		public int compareTo(Candidate o) {
			return Double.compare(o.score, score); // biggest first
		}
	}

	// ---- one computation (zoom thread)
	private final Input in;
	private final Vector3f fwd = new Vector3f();
	private final double tanX, tanY, targetPx, width, height;
	private final double[] planes = new double[16];
	/** P1: the wider view nodes split before are kept in */
	private final double[] keepPlanes = new double[16];
	private final Matrix4f projView = new Matrix4f();
	private final Vector4f tmp = new Vector4f();
	private final LongOpenHashSet split = new LongOpenHashSet(), wanted = new LongOpenHashSet(), centre = new LongOpenHashSet();
	/** children close enough to the centre of the view to be built at every level on the way down */
	private final LongOpenHashSet stepped = new LongOpenHashSet();
	private static final double STEPPED = 0.6;

	private ZoomRefiner(Input in) {
		this.in = in;
		in.view().positiveZ(fwd).negate().normalize();
		tanY = 1.0 / Math.abs(in.proj().m11());
		tanX = 1.0 / Math.abs(in.proj().m00());
		width = Math.max(1, in.screenW());
		height = Math.max(1, in.screenH());
		projView.set(in.proj()).mul(in.view());
		// what a voxel covers unzoomed: ring nodes sit 1/4..1/2 of the square's width away; take the middle
		double focalBase = height / (2 * in.baseTanY());
		targetPx = in.slack() * focalBase / (32.0 * 0.35 * in.quality());
		// side planes of the (slightly widened) view; no near/far: LODs reach far beyond the vanilla far plane
		sidePlanes(planes, in.margin());
		// (a zoom has no hysteresis: its prevSplit is empty)
		sidePlanes(keepPlanes, in.prevSplit().isEmpty() ? in.margin() : Math.max(in.margin(), ADAPTIVE_KEEP_MARGIN));
	}

	private void sidePlanes(double[] out, double margin) {
		Matrix4fc proj = in.proj();
		Matrix4f wide = new Matrix4f().set(
			(float) (proj.m00() / margin), 0, 0, 0,
			0, (float) (proj.m11() / margin), 0, 0,
			proj.m20(), proj.m21(), -1, -1,
			0, 0, -0.1f, 0).mul(in.view());
		setPlane(out, 0, wide.m03() + wide.m00(), wide.m13() + wide.m10(), wide.m23() + wide.m20(), wide.m33() + wide.m30());
		setPlane(out, 1, wide.m03() - wide.m00(), wide.m13() - wide.m10(), wide.m23() - wide.m20(), wide.m33() - wide.m30());
		setPlane(out, 2, wide.m03() + wide.m01(), wide.m13() + wide.m11(), wide.m23() + wide.m21(), wide.m33() + wide.m31());
		setPlane(out, 3, wide.m03() - wide.m01(), wide.m13() - wide.m11(), wide.m23() - wide.m21(), wide.m33() - wide.m31());
	}

	static Plan compute(Input in) {
		return new ZoomRefiner(in).run();
	}

	/**
	 * Where the centre of the view meets the terrain: the seed's surface height along the view ray (coarse steps
	 * growing with distance, then bisection). -1 when it meets nothing (sky) or there is no seed.
	 */
	private double aim() {
		dev.extremehorizons.gen.SeedContext ctx = in.seed();
		if (ctx == null) {
			return aimByRanges();
		}
		if (ctx.hasCeiling) {
			return -1;
		}
		dev.extremehorizons.gen.SeedContext.ColumnSampler s = ctx.sampler();
		double ox = in.cx(), oy = in.cy(), oz = in.cz(), dx = fwd.x, dy = fwd.y, dz = fwd.z;
		double prev = 0, t = 16;
		while (t < in.maxDist()) {
			if (below(s, ox + dx * t, oy + dy * t, oz + dz * t)) {
				double lo = prev, hi = t;
				for (int i = 0; i < 6; i++) {
					double mid = (lo + hi) * 0.5;
					if (below(s, ox + dx * mid, oy + dy * mid, oz + dz * mid)) {
						hi = mid;
					} else {
						lo = mid;
					}
				}
				return hi;
			}
			if (oy + dy * t > ctx.searchTop + 64 && dy >= 0) {
				return -1; // above every surface and climbing: sky
			}
			prev = t;
			t += Math.max(8, t * 0.02);
		}
		return -1;
	}

	/**
	 * No seed sampler (Big Globe, multiplayer): where the view ray first goes under the top of a built node's height range
	 * (the finest node there) - the terrain's highest point in that node, so a little early on rough ground; enough to
	 * build what the view is aimed at before what lies hidden behind it. -1: nothing built along the ray
	 */
	private double aimByRanges() {
		double ox = in.cx(), oy = in.cy(), oz = in.cz(), dx = fwd.x, dy = fwd.y, dz = fwd.z;
		for (double t = 8; t < in.maxDist(); t += Math.max(4, t * 0.01)) {
			double x = ox + dx * t, y = oy + dy * t, z = oz + dz * t;
			if (y > in.maxY() && dy >= 0) {
				return -1;
			}
			for (int l = 0; l < Levels.MAX_LEVELS; l++) {
				int size = Levels.sectionBlocks(l);
				Long r = in.ranges().get(Levels.nodeKey(l, (int) Math.floor(x / size), (int) Math.floor(z / size)));
				if (r != null) {
					if (y <= (int) (long) r) {
						return t;
					}
					break; // the finest node built here says the ray is still above the ground
				}
			}
		}
		return -1;
	}

	private boolean below(dev.extremehorizons.gen.SeedContext.ColumnSampler s, double x, double y, double z) {
		int h = Math.max(s.surface((int) Math.floor(x), (int) Math.floor(z), 4), in.seaLevel() - 1);
		return y <= h + 1;
	}

	private Plan run() {
		double aimDist = aim();
		PriorityQueue<Candidate> queue = new PriorityQueue<>();
		// D: coarse nodes of the waves under finer rings (wanted there too, shown until the finer ones are ready) are not
		// split: their children would be drawn in the place of the finer ring nodes under them - only the ring nodes
		// nothing finer is wanted in
		LongOpenHashSet above = new LongOpenHashSet();
		for (long key : in.ringDesired()) {
			int l = Levels.keyLevel(key), x = Levels.keyX(key), z = Levels.keyZ(key);
			for (int up = 1; l + up < Levels.MAX_LEVELS; up++) {
				if (!above.add(Levels.nodeKey(l + up, x >> up, z >> up))) {
					break; // (its ancestors are in already)
				}
			}
		}
		for (long key : in.ringDesired()) {
			int l = Levels.keyLevel(key);
			if (l == 0 || above.contains(key)) {
				continue;
			}
			long r = range(key, ((long) in.minY() << 32) | (in.maxY() & 0xFFFFFFFFL));
			offer(queue, l, Levels.keyX(key), Levels.keyZ(key), (int) (r >> 32), (int) r);
		}
		boolean budgetHit = false;
		Candidate c;
		while ((c = queue.poll()) != null) {
			if (wanted.size() + 4 > in.maxNodes()) {
				budgetHit = true;
				break;
			}
			split.add(Levels.nodeKey(c.l, c.x, c.z));
			long parentRange = ((long) c.yLo << 32) | (c.yHi & 0xFFFFFFFFL);
			for (int i = 0; i < 4; i++) {
				int chx = c.x * 2 + (i & 1), chz = c.z * 2 + (i >> 1);
				long ck = Levels.nodeKey(c.l - 1, chx, chz);
				wanted.add(ck);
				// a built child knows its own height range; otherwise the parent's bounds it
				long r = range(ck, parentRange);
				int size = Levels.sectionBlocks(c.l - 1);
				double mx = (chx + 0.5) * size - in.cx(), mz = (chz + 0.5) * size - in.cz(), my = ((int) (r >> 32) + (int) r) * 0.5 - in.cy();
				// "the centre": what is seen around the middle of the view (not what lies hidden behind the aim point)
				double ang = angleOf(mx, my, mz, fwd, tanX, tanY);
				if (ang <= CENTRE && (aimDist <= 0 || Math.sqrt(mx * mx + my * my + mz * mz) <= aimDist * 1.3 + size)) {
					centre.add(ck);
				}
				if (ang <= STEPPED) {
					stepped.add(ck);
				}
				if (c.l - 1 > 0) {
					offer(queue, c.l - 1, chx, chz, (int) (r >> 32), (int) r);
				}
			}
		}
		// in-between levels (split nodes that are children themselves) only near the centre of the view: there they show
		// the detail coming in step by step, elsewhere the coarse node waits for the final level (a quarter less work)
		for (long key : split) {
			if (!stepped.contains(key)) {
				wanted.remove(key);
			}
		}
		return new Plan(split, wanted, centre, in.cx(), in.cy(), in.cz(), new Vector3f(fwd), tanX, tanY, budgetHit, System.nanoTime(),
			in.cx() + fwd.x * aimDist, in.cy() + fwd.y * aimDist, in.cz() + fwd.z * aimDist, aimDist);
	}

	private long range(long key, long fallback) {
		Long r = in.ranges().get(key);
		return r != null ? r : fallback;
	}

	/**
	 * queues node (l, x, z) for splitting if it is in view and its voxels are too big on screen, unless the GPU has
	 * been drawing it without any of it passing the frustum and occlusion tests (behind a hill, off screen)
	 */
	private void offer(PriorityQueue<Candidate> queue, int l, int x, int z, int yLo, int yHi) {
		if (in.hidden().contains(Levels.nodeKey(l, x, z))) {
			return;
		}
		int size = Levels.sectionBlocks(l);
		double x0 = (double) x * size - in.cx(), x1 = x0 + size, z0 = (double) z * size - in.cz(), z1 = z0 + size;
		double y0 = yLo - in.cy(), y1 = yHi + 1 - in.cy();
		boolean was = in.prevSplit().contains(Levels.nodeKey(l, x, z));
		if (!inView(was ? keepPlanes : planes, x0, y0, z0, x1, y1, z1)) {
			return;
		}
		double px = voxelPixels(x0, y0, z0, x1, y1, z1);
		if (px <= targetPx * (was ? ADAPTIVE_KEEP : 1.0)) {
			return;
		}
		// centre of the view first when the budget runs out
		double a = angleOf((x0 + x1) * 0.5, (y0 + y1) * 0.5, (z0 + z1) * 0.5, fwd, tanX, tanY);
		queue.add(new Candidate(l, x, z, yLo, yHi, px / targetPx / (1 + 2 * Math.min(a, 3))));
	}

	/**
	 * Pixels per voxel of a node's box on screen: the projected box shared by its 32 x 32 voxels, with the height
	 * counted as at least a third of the width (side faces of flat ground still show). 0 when it is off screen.
	 */
	private double voxelPixels(double x0, double y0, double z0, double x1, double y1, double z1) {
		double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE, maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
		for (int i = 0; i < 8; i++) {
			tmp.set((float) ((i & 1) != 0 ? x1 : x0), (float) ((i & 2) != 0 ? y1 : y0), (float) ((i & 4) != 0 ? z1 : z0), 1f);
			projView.transform(tmp);
			if (tmp.w < 0.5f) {
				return Double.MAX_VALUE; // reaches the camera: as big as it gets
			}
			double sx = (tmp.x / tmp.w * 0.5 + 0.5) * width, sy = (tmp.y / tmp.w * 0.5 + 0.5) * height;
			minX = Math.min(minX, sx);
			maxX = Math.max(maxX, sx);
			minY = Math.min(minY, sy);
			maxY = Math.max(maxY, sy);
		}
		if (Math.min(maxX, width) <= Math.max(minX, 0) || Math.min(maxY, height) <= Math.max(minY, 0)) {
			return 0;
		}
		// the full box, not the on-screen part: a node half off screen still has voxels of its full size
		double fullW = maxX - minX, fullH = maxY - minY;
		return Math.sqrt(fullW * Math.max(fullH, fullW / 3)) / 32.0;
	}

	private static void setPlane(double[] planes, int i, double a, double b, double c, double d) {
		double len = Math.sqrt(a * a + b * b + c * c);
		planes[i * 4] = a / len;
		planes[i * 4 + 1] = b / len;
		planes[i * 4 + 2] = c / len;
		planes[i * 4 + 3] = d / len;
	}

	private static boolean inView(double[] planes, double x0, double y0, double z0, double x1, double y1, double z1) {
		for (int i = 0; i < 4; i++) {
			double a = planes[i * 4], b = planes[i * 4 + 1], c = planes[i * 4 + 2], d = planes[i * 4 + 3];
			double px = a >= 0 ? x1 : x0, py = b >= 0 ? y1 : y0, pz = c >= 0 ? z1 : z0;
			if (a * px + b * py + c * pz + d < 0) {
				return false;
			}
		}
		return true;
	}
}
