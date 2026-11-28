package dev.extremehorizons.gen;

import java.lang.reflect.Field;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.synth.ImprovedNoise;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;

/**
 * The game's NormalNoise.getValue(x, y, z), the same arithmetic in the same order (so the same bits), without what the
 * original pays per sample for its shape: a byte[] permutation read through two masks (14 reads a sample), gradients as
 * an int[][] whose rows are converted to double at every one of the 8 corners, octaves behind a DoubleList and a
 * method per step. Half of a far LOD node's build time is this function (Tectonic: ~360 samples per quart column).
 * Built from the game's own noise objects (their permutation tables and offsets); checked against them (harness
 * noisecheck: equal bits at random points) and by the voxels of whole nodes (seedhash).
 */
public final class FastNoise {
	/**
	 * the game's own NormalNoise.getValue through this class as well (NormalNoiseFastMixin): world generation - the
	 * player's chunks, the band of real chunks, exact tiles - samples the same noises, with the same bits out
	 */
	public static volatile boolean vanillaOn = true;
	/** night 2: the game's own BlendedNoise.compute through Blended as well (BlendedNoiseFastMixin; blendcheck turns it off) */
	public static volatile boolean vanillaBlendedOn = true;
	/** night 2: the game's own End island function through FastEndIslands (EndIslandsFastMixin; endcheck turns it off) */
	public static volatile boolean vanillaEndOn = true;

	private static final double INPUT_FACTOR = 1.0181268882175227;
	/** SimplexNoise.GRADIENT as doubles, by component */
	private static final double[] GX = {1, -1, 1, -1, 1, -1, 1, -1, 0, 0, 0, 0, 1, 0, -1, 0};
	private static final double[] GY = {1, 1, -1, -1, 0, 0, 0, 0, 1, -1, 1, -1, 1, -1, 1, -1};
	private static final double[] GZ = {0, 0, 0, 0, 1, 1, -1, -1, 1, 1, -1, -1, 0, 1, 0, -1};

	private final Octaves first, second;
	private final double valueFactor;

	private FastNoise(Octaves first, Octaves second, double valueFactor) {
		this.first = first;
		this.second = second;
		this.valueFactor = valueFactor;
	}

	/** null when the noise cannot be read (the caller keeps the original) or the holder has none (always 0) */
	static FastNoise of(DensityFunction.NoiseHolder holder) {
		return of(holder.noise());
	}

	/** null when the noise cannot be read (the caller keeps the original) */
	public static FastNoise of(NormalNoise n) {
		if (n == null || !gradientsMatch()) {
			return null;
		}
		try {
			Octaves a = octaves((PerlinNoise) field(NormalNoise.class, "first").get(n));
			Octaves b = octaves((PerlinNoise) field(NormalNoise.class, "second").get(n));
			double vf = field(NormalNoise.class, "valueFactor").getDouble(n);
			return a == null || b == null ? null : new FastNoise(a, b, vf);
		} catch (ReflectiveOperationException | RuntimeException e) {
			return null;
		}
	}

	private static Boolean gradientsOk;

	/** the game's gradient table is the one copied above */
	private static boolean gradientsMatch() {
		Boolean ok = gradientsOk;
		if (ok == null) {
			boolean same = false;
			try {
				int[][] g = (int[][]) field(net.minecraft.world.level.levelgen.synth.SimplexNoise.class, "GRADIENT").get(null);
				same = g.length == 16;
				for (int i = 0; same && i < 16; i++) {
					same = g[i].length == 3 && g[i][0] == GX[i] && g[i][1] == GY[i] && g[i][2] == GZ[i];
				}
			} catch (ReflectiveOperationException | RuntimeException e) {
				same = false;
			}
			gradientsOk = ok = same;
		}
		return ok;
	}

	private static Field field(Class<?> c, String name) throws NoSuchFieldException {
		Field f = c.getDeclaredField(name);
		f.setAccessible(true);
		return f;
	}

	private static Octaves octaves(PerlinNoise p) throws ReflectiveOperationException {
		ImprovedNoise[] levels = (ImprovedNoise[]) field(PerlinNoise.class, "noiseLevels").get(p);
		it.unimi.dsi.fastutil.doubles.DoubleList amps = (it.unimi.dsi.fastutil.doubles.DoubleList) field(PerlinNoise.class, "amplitudes").get(p);
		double inF = field(PerlinNoise.class, "lowestFreqInputFactor").getDouble(p);
		double valF = field(PerlinNoise.class, "lowestFreqValueFactor").getDouble(p);
		int n = levels.length;
		if (amps.size() < n) {
			return null;
		}
		Octaves o = new Octaves(n, inF, valF);
		for (int i = 0; i < n; i++) {
			ImprovedNoise in = levels[i];
			o.amps[i] = amps.getDouble(i);
			if (in == null) {
				continue;
			}
			byte[] p8 = (byte[]) field(ImprovedNoise.class, "p").get(in);
			if (p8.length != 256) {
				return null;
			}
			// twice over: an index that is the sum of two bytes needs no mask
			int[] perm = new int[512];
			for (int k = 0; k < 512; k++) {
				perm[k] = p8[k & 255] & 0xFF;
			}
			o.perm[i] = perm;
			o.xo[i] = in.xo;
			o.yo[i] = in.yo;
			o.zo[i] = in.zo;
			// y = 0 (every 2D noise): the octave's y is its own offset, whatever the input factor (0 * e = 0, wrap(0) = 0,
			// 0 + yo = yo; a negative zero gives the same sum)
			double e = 0.0 + in.yo;
			int j = (int) Math.floor(e);
			double h = e - (double) j;
			o.flatJ[i] = j & 255;
			o.flatH[i] = h - 0.0;
			o.flatSy[i] = h * h * h * (h * (h * 6.0 - 15.0) + 10.0);
		}
		return o;
	}

	/** harness (night 2): count this thread's samples (flatcount; counting is checked first - a plain field) */
	public static boolean counting;
	public static volatile Thread countThread;
	public static long countCalls, countFlat;
	public static final java.util.HashSet<String> countKeys = new java.util.HashSet<>();

	/** night 2: the game's own 2D samples (NormalNoiseFastMixin) through a per-thread FlatMemo */
	public static volatile boolean vanillaMemoOn = true;

	/**
	 * Night 2: DensityWrap.NoiseMemo for the game's own sampling (NormalNoiseFastMixin keeps one per noise per thread):
	 * recent answers at y = 0 by the exact bits of x and z - the flat path never reads y - pausing where it answers
	 * under 1 in 32. The cellular functions' 5-point stencils round neighbouring cell centres repeat between columns
	 */
	public static final class FlatMemo {
		private static final int MASK = 255;
		private final FastNoise noise;
		private final long[] keys = new long[2 * (MASK + 1)];
		private final double[] values = new double[MASK + 1];
		private int calls, hits, skip;
		/** harness: samples and hits over all memos (racy, rough) */
		public static long statCalls, statHits;

		public FlatMemo(FastNoise noise) {
			this.noise = noise;
			for (int j = 0; j <= MASK; j++) {
				keys[2 * j] = 0x7FF0DEADBEEF0001L; // (a signalling NaN pattern: no arithmetic result has it)
			}
		}

		public double getValue(double x, double y, double z) {
			if (skip > 0) {
				skip--;
				return noise.getValue(x, y, z);
			}
			if (++calls == 4096) {
				// (harness: racy totals, a rough rate)
				statCalls += 4096;
				statHits += hits;
				if (hits < 128) {
					skip = 65536;
				}
				calls = hits = 0;
			}
			long xb = Double.doubleToRawLongBits(x), zb = Double.doubleToRawLongBits(z);
			int i = (int) ((xb * 0x9E3779B97F4A7C15L + zb * 0xC2B2AE3D27D4EB4FL) >>> 40) & MASK;
			int k = 2 * i;
			if (keys[k] == xb && keys[k + 1] == zb) {
				hits++;
				return values[i];
			}
			double v = noise.getValue(x, y, z);
			keys[k] = xb;
			keys[k + 1] = zb;
			values[i] = v;
			return v;
		}
	}

	/** NormalNoise.getValue */
	public double getValue(double x, double y, double z) {
		if (counting && countThread == Thread.currentThread()) {
			countCalls++;
			if (y == 0.0) {
				countFlat++;
				int i = 0;
				while (first.perm[i] == null) {
					i++;
				}
				countKeys.add(first.xo[i] + "/" + first.zo[i] + "/" + x + "/" + z);
			}
		}
		double d = x * INPUT_FACTOR;
		double e = y * INPUT_FACTOR;
		double f = z * INPUT_FACTOR;
		return (first.getValue(x, y, z) + second.getValue(d, e, f)) * valueFactor;
	}

	/** one PerlinNoise: its octaves (ImprovedNoise each; null = an octave left out) */
	private static final class Octaves {
		final int[][] perm;
		final double[] xo, yo, zo, amps;
		final double inputFactor, valueFactor;
		/** per octave at y = 0: the y cell (masked), the position in it, its smoothstep */
		final int[] flatJ;
		final double[] flatH, flatSy;

		Octaves(int n, double inputFactor, double valueFactor) {
			this.perm = new int[n][];
			this.xo = new double[n];
			this.yo = new double[n];
			this.zo = new double[n];
			this.amps = new double[n];
			this.flatJ = new int[n];
			this.flatH = new double[n];
			this.flatSy = new double[n];
			this.inputFactor = inputFactor;
			this.valueFactor = valueFactor;
		}

		/** PerlinNoise.getValue(x, y, z) = getValue(x, y, z, 0, 0): the y scale is 0, so ImprovedNoise's y snapping is off */
		double getValue(double x, double y, double z) {
			double d = 0.0;
			double e = inputFactor;
			double f = valueFactor;
			final int[][] perms = perm;
			if (y == 0.0) {
				for (int i = 0; i < perms.length; i++) {
					int[] p = perms[i];
					if (p != null) {
						double g = sampleFlat(p, wrap(x * e) + xo[i], wrap(z * e) + zo[i], flatJ[i], flatH[i], flatSy[i]);
						d += amps[i] * g * f;
					}
					e *= 2.0;
					f /= 2.0;
				}
				return d;
			}
			for (int i = 0; i < perms.length; i++) {
				int[] p = perms[i];
				if (p != null) {
					double g = sample(p, wrap(x * e) + xo[i], wrap(y * e) + yo[i], wrap(z * e) + zo[i]);
					d += amps[i] * g * f;
				}
				e *= 2.0;
				f /= 2.0;
			}
			return d;
		}
	}

	/**
	 * PerlinNoise.wrap: d - lfloor(d / 2^25 + 0.5) * 2^25. Within a quarter of the period on either side of zero the
	 * floor is 0 for certain (d / 2^25 + 0.5 lies in (0.25, 0.75)), and d - 0.0 is d, bit for bit: no division there
	 */
	private static double wrap(double d) {
		if (d > -8388608.0 && d < 8388608.0) {
			return d;
		}
		return d - (double) (long) Math.floor(d / 3.3554432E7 + 0.5) * 3.3554432E7;
	}

	/** ImprovedNoise.noise + sampleAndLerp (d, e, f: the point with the octave's offsets added) */
	private static double sample(int[] p, double d, double e, double f) {
		int i = (int) Math.floor(d);
		int j = (int) Math.floor(e);
		int k = (int) Math.floor(f);
		double g = d - (double) i;
		double h = e - (double) j;
		double l = f - (double) k;
		double hh = h - 0.0;
		// (p holds the permutation twice: p[u + v] = the game's p((u + v) & 255) for two bytes u, v)
		int im = i & 255, jm = j & 255, km = k & 255;
		int a = p[im];
		int b = p[im + 1];
		int n = p[a + jm];
		int o = p[a + jm + 1];
		int q = p[b + jm];
		int r = p[b + jm + 1];
		double g1 = g - 1.0, h1 = hh - 1.0, l1 = l - 1.0;
		int c;
		c = p[n + km] & 15;
		double v000 = GX[c] * g + GY[c] * hh + GZ[c] * l;
		c = p[q + km] & 15;
		double v100 = GX[c] * g1 + GY[c] * hh + GZ[c] * l;
		c = p[o + km] & 15;
		double v010 = GX[c] * g + GY[c] * h1 + GZ[c] * l;
		c = p[r + km] & 15;
		double v110 = GX[c] * g1 + GY[c] * h1 + GZ[c] * l;
		c = p[n + km + 1] & 15;
		double v001 = GX[c] * g + GY[c] * hh + GZ[c] * l1;
		c = p[q + km + 1] & 15;
		double v101 = GX[c] * g1 + GY[c] * hh + GZ[c] * l1;
		c = p[o + km + 1] & 15;
		double v011 = GX[c] * g + GY[c] * h1 + GZ[c] * l1;
		c = p[r + km + 1] & 15;
		double v111 = GX[c] * g1 + GY[c] * h1 + GZ[c] * l1;
		double sx = g * g * g * (g * (g * 6.0 - 15.0) + 10.0);
		double sy = h * h * h * (h * (h * 6.0 - 15.0) + 10.0);
		double sz = l * l * l * (l * (l * 6.0 - 15.0) + 10.0);
		// Mth.lerp3(sx, sy, sz, v000, v100, v010, v110, v001, v101, v011, v111)
		double x00 = v000 + sx * (v100 - v000);
		double x10 = v010 + sx * (v110 - v010);
		double y0 = x00 + sy * (x10 - x00);
		double x01 = v001 + sx * (v101 - v001);
		double x11 = v011 + sx * (v111 - v011);
		double y1 = x01 + sy * (x11 - x01);
		return y0 + sz * (y1 - y0);
	}
	/** sample() for an octave whose y is fixed (y = 0): its y cell jm, the position hh in it and its smoothstep sy are the octave's */
	private static double sampleFlat(int[] p, double d, double f, int jm, double hh, double sy) {
		int i = (int) Math.floor(d);
		int k = (int) Math.floor(f);
		double g = d - (double) i;
		double l = f - (double) k;
		int im = i & 255, km = k & 255;
		int a = p[im];
		int b = p[im + 1];
		int n = p[a + jm];
		int o = p[a + jm + 1];
		int q = p[b + jm];
		int r = p[b + jm + 1];
		double g1 = g - 1.0, h1 = hh - 1.0, l1 = l - 1.0;
		int c;
		c = p[n + km] & 15;
		double v000 = GX[c] * g + GY[c] * hh + GZ[c] * l;
		c = p[q + km] & 15;
		double v100 = GX[c] * g1 + GY[c] * hh + GZ[c] * l;
		c = p[o + km] & 15;
		double v010 = GX[c] * g + GY[c] * h1 + GZ[c] * l;
		c = p[r + km] & 15;
		double v110 = GX[c] * g1 + GY[c] * h1 + GZ[c] * l;
		c = p[n + km + 1] & 15;
		double v001 = GX[c] * g + GY[c] * hh + GZ[c] * l1;
		c = p[q + km + 1] & 15;
		double v101 = GX[c] * g1 + GY[c] * hh + GZ[c] * l1;
		c = p[o + km + 1] & 15;
		double v011 = GX[c] * g + GY[c] * h1 + GZ[c] * l1;
		c = p[r + km + 1] & 15;
		double v111 = GX[c] * g1 + GY[c] * h1 + GZ[c] * l1;
		double sx = g * g * g * (g * (g * 6.0 - 15.0) + 10.0);
		double sz = l * l * l * (l * (l * 6.0 - 15.0) + 10.0);
		double x00 = v000 + sx * (v100 - v000);
		double x10 = v010 + sx * (v110 - v010);
		double y0 = x00 + sy * (x10 - x00);
		double x01 = v001 + sx * (v101 - v001);
		double x11 = v011 + sx * (v111 - v011);
		double y1 = x01 + sy * (x11 - x01);
		return y0 + sz * (y1 - y0);
	}

	/**
	 * Night 2: BlendedNoise (base_3d_noise: the End's and the nether's terrain, a part of the overworld's), the same
	 * numbers faster - BlendedNoise.compute with ImprovedNoise.noise(x, y, z, yScale, yFudge) and sampleAndLerp written
	 * out over int permutation tables (as sample() above), in vanilla's order of operations. null where the game's
	 * fields are not what this expects (the game's own then)
	 */
	public static final class Blended {
		private final int[][] minP, maxP, mainP;
		private final double[][] minO, maxO, mainO;
		private final double xzMultiplier, yMultiplier, xzFactor, yFactor, smearScaleMultiplier;

		private Blended(int[][] minP, double[][] minO, int[][] maxP, double[][] maxO, int[][] mainP, double[][] mainO, double xzMultiplier,
			double yMultiplier, double xzFactor, double yFactor, double smearScaleMultiplier) {
			this.minP = minP;
			this.minO = minO;
			this.maxP = maxP;
			this.maxO = maxO;
			this.mainP = mainP;
			this.mainO = mainO;
			this.xzMultiplier = xzMultiplier;
			this.yMultiplier = yMultiplier;
			this.xzFactor = xzFactor;
			this.yFactor = yFactor;
			this.smearScaleMultiplier = smearScaleMultiplier;
		}

		public static Blended of(net.minecraft.world.level.levelgen.synth.BlendedNoise b) {
			if (b == null || !gradientsMatch()) {
				return null;
			}
			try {
				Class<?> c = net.minecraft.world.level.levelgen.synth.BlendedNoise.class;
				PerlinNoise min = (PerlinNoise) field(c, "minLimitNoise").get(b), max = (PerlinNoise) field(c, "maxLimitNoise").get(b),
					main = (PerlinNoise) field(c, "mainNoise").get(b);
				int[][] minP = new int[16][], maxP = new int[16][], mainP = new int[8][];
				double[][] minO = new double[16][], maxO = new double[16][], mainO = new double[8][];
				if (!octaves(min, minP, minO) || !octaves(max, maxP, maxO) || !octaves(main, mainP, mainO)) {
					return null;
				}
				return new Blended(minP, minO, maxP, maxO, mainP, mainO, field(c, "xzMultiplier").getDouble(b), field(c, "yMultiplier").getDouble(b),
					field(c, "xzFactor").getDouble(b), field(c, "yFactor").getDouble(b), field(c, "smearScaleMultiplier").getDouble(b));
			} catch (ReflectiveOperationException | RuntimeException e) {
				return null;
			}
		}

		/** the octaves as BlendedNoise reads them: getOctaveNoise(i) for i = 0.. (null where the game has none) */
		private static boolean octaves(PerlinNoise n, int[][] perms, double[][] offs) throws ReflectiveOperationException {
			ImprovedNoise[] levels = (ImprovedNoise[]) field(PerlinNoise.class, "noiseLevels").get(n);
			if (levels.length < perms.length) {
				return false;
			}
			for (int i = 0; i < perms.length; i++) {
				ImprovedNoise in = n.getOctaveNoise(i);
				if (in == null) {
					continue;
				}
				byte[] p8 = (byte[]) field(ImprovedNoise.class, "p").get(in);
				if (p8.length != 256) {
					return false;
				}
				int[] perm = new int[512];
				for (int k = 0; k < 512; k++) {
					perm[k] = p8[k & 255] & 0xFF;
				}
				perms[i] = perm;
				offs[i] = new double[] {in.xo, in.yo, in.zo};
			}
			return true;
		}

		/** ImprovedNoise.noise(_x, _y, _z, yScale, yFudge) */
		private static double noise(int[] p, double[] o, double _x, double _y, double _z, double yScale, double yFudge) {
			double x = _x + o[0];
			double y = _y + o[1];
			double z = _z + o[2];
			int xf = (int) Math.floor(x);
			int yf = (int) Math.floor(y);
			int zf = (int) Math.floor(z);
			double xr = x - xf;
			double yr = y - yf;
			double zr = z - zf;
			double yrFudge;
			if (yScale != 0.0) {
				double fudgeLimit;
				if (yFudge >= 0.0 && yFudge < yr) {
					fudgeLimit = yFudge;
				} else {
					fudgeLimit = yr;
				}
				yrFudge = (int) Math.floor(fudgeLimit / yScale + (double) 1.0E-7F) * yScale;
			} else {
				yrFudge = 0.0;
			}
			return sampleAndLerp(p, xf, yf, zf, xr, yr - yrFudge, zr, yr);
		}

		/** ImprovedNoise.sampleAndLerp (p holds the permutation twice, as in sample()) */
		private static double sampleAndLerp(int[] p, int x, int y, int z, double xr, double yr, double zr, double yrOriginal) {
			int x0 = p[x & 255];
			int x1 = p[(x + 1) & 255];
			int ym = y & 255, zm = z & 255;
			int xy00 = p[x0 + ym];
			int xy01 = p[x0 + ym + 1];
			int xy10 = p[x1 + ym];
			int xy11 = p[x1 + ym + 1];
			double xr1 = xr - 1.0, yr1 = yr - 1.0, zr1 = zr - 1.0;
			int c;
			c = p[xy00 + zm] & 15;
			double d000 = GX[c] * xr + GY[c] * yr + GZ[c] * zr;
			c = p[xy10 + zm] & 15;
			double d100 = GX[c] * xr1 + GY[c] * yr + GZ[c] * zr;
			c = p[xy01 + zm] & 15;
			double d010 = GX[c] * xr + GY[c] * yr1 + GZ[c] * zr;
			c = p[xy11 + zm] & 15;
			double d110 = GX[c] * xr1 + GY[c] * yr1 + GZ[c] * zr;
			c = p[xy00 + zm + 1] & 15;
			double d001 = GX[c] * xr + GY[c] * yr + GZ[c] * zr1;
			c = p[xy10 + zm + 1] & 15;
			double d101 = GX[c] * xr1 + GY[c] * yr + GZ[c] * zr1;
			c = p[xy01 + zm + 1] & 15;
			double d011 = GX[c] * xr + GY[c] * yr1 + GZ[c] * zr1;
			c = p[xy11 + zm + 1] & 15;
			double d111 = GX[c] * xr1 + GY[c] * yr1 + GZ[c] * zr1;
			double xa = xr * xr * xr * (xr * (xr * 6.0 - 15.0) + 10.0);
			double ya = yrOriginal * yrOriginal * yrOriginal * (yrOriginal * (yrOriginal * 6.0 - 15.0) + 10.0);
			double za = zr * zr * zr * (zr * (zr * 6.0 - 15.0) + 10.0);
			// Mth.lerp3(xa, ya, za, d000, d100, d010, d110, d001, d101, d011, d111)
			double x00 = d000 + xa * (d100 - d000);
			double x10 = d010 + xa * (d110 - d010);
			double y0 = x00 + ya * (x10 - x00);
			double x01 = d001 + xa * (d101 - d001);
			double x11 = d011 + xa * (d111 - d011);
			double y1 = x01 + ya * (x11 - x01);
			return y0 + za * (y1 - y0);
		}

		/** BlendedNoise.compute, operation for operation */
		public double compute(int bx, int by, int bz) {
			double limitX = bx * this.xzMultiplier;
			double limitY = by * this.yMultiplier;
			double limitZ = bz * this.xzMultiplier;
			double mainX = limitX / this.xzFactor;
			double mainY = limitY / this.yFactor;
			double mainZ = limitZ / this.xzFactor;
			double limitSmear = this.yMultiplier * this.smearScaleMultiplier;
			double mainSmear = limitSmear / this.yFactor;
			double blendMin = 0.0;
			double blendMax = 0.0;
			double mainNoiseValue = 0.0;
			double pow = 1.0;
			for (int i = 0; i < 8; i++) {
				int[] p = mainP[i];
				if (p != null) {
					mainNoiseValue += noise(p, mainO[i], wrap(mainX * pow), wrap(mainY * pow), wrap(mainZ * pow), mainSmear * pow, mainY * pow) / pow;
				}
				pow /= 2.0;
			}
			double factor = (mainNoiseValue / 10.0 + 1.0) / 2.0;
			boolean isMax = factor >= 1.0;
			boolean isMin = factor <= 0.0;
			pow = 1.0;
			for (int i = 0; i < 16; i++) {
				double wx = wrap(limitX * pow);
				double wy = wrap(limitY * pow);
				double wz = wrap(limitZ * pow);
				double yScalePow = limitSmear * pow;
				if (!isMax) {
					int[] p = minP[i];
					if (p != null) {
						blendMin += noise(p, minO[i], wx, wy, wz, yScalePow, limitY * pow) / pow;
					}
				}
				if (!isMin) {
					int[] p = maxP[i];
					if (p != null) {
						blendMax += noise(p, maxO[i], wx, wy, wz, yScalePow, limitY * pow) / pow;
					}
				}
				pow /= 2.0;
			}
			return net.minecraft.util.Mth.clampedLerp(factor, blendMin / 512.0, blendMax / 512.0) / 128.0;
		}
	}
}
