package dev.extremehorizons.harness;

import dev.extremehorizons.data.BiomeRegistry;
import dev.extremehorizons.data.Levels;
import dev.extremehorizons.data.MaterialRegistry;
import dev.extremehorizons.data.NodeVolume;
import dev.extremehorizons.mesh.GreedyMesher;
import dev.extremehorizons.mesh.SectionMesh;
import dev.extremehorizons.world.LodManager;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * harness "mergecheck <levels> <radius nodes>" (R128): are meshes made with a change that should only merge faces
 * (BiomeRegistry.canon) drawn the same? The nodes around the player (seed prediction + the stored real chunks, as
 * built) are meshed with the change off and on; every quad is cut back into its unit faces, each with what decides its
 * look - material, the colours of its biome (all four tints), light, the quad's high nibble (ambient occlusion / water
 * surface code) - and the two multisets must be equal. Also counts the quads either way.
 */
final class MergeCheck {
	private MergeCheck() {
	}

	static String run(int[] levels, int radius, double camX, double camZ) {
		LodManager m = LodManager.get();
		if (m == null) {
			return "mergecheck: no LOD world";
		}
		MaterialRegistry mats = MaterialRegistry.get();
		GreedyMesher off = new GreedyMesher(), on = new GreedyMesher();
		off.canonMode = 0;
		on.canonMode = 1;
		NodeVolume vol = new NodeVolume();
		StringBuilder sb = new StringBuilder("mergecheck:");
		long allOff = 0, allOn = 0, allWaterOff = 0, allWaterOn = 0, differ = 0, nodes = 0;
		for (int l : levels) {
			int shift = Levels.sectionBlockShift(l);
			int cx = (int) Math.floor(camX) >> shift, cz = (int) Math.floor(camZ) >> shift;
			long qOff = 0, qOn = 0, wOff = 0, wOn = 0, n = 0, bad = 0;
			for (int nz = cz - radius; nz <= cz + radius; nz++) {
				for (int nx = cx - radius; nx <= cx + radius; nx++) {
					vol.shown = true;
					if (!m.predict(l, nx, nz, vol)) {
						return "mergecheck: no prediction here";
					}
					m.overlayForHarness(vol);
					vol.computeSectionStates(mats.classes());
					List<SectionMesh> a = new ArrayList<>(), b = new ArrayList<>();
					for (int k = 0; k < vol.sections; k++) {
						off.mesh(vol, k, a);
						on.mesh(vol, k, b);
					}
					long[] ca = cells(a), cb = cells(b);
					n++;
					if (!java.util.Arrays.equals(ca, cb)) {
						bad++;
					}
					for (SectionMesh s : a) {
						qOff += s.quadCount();
						wOff += s.counts()[6];
					}
					for (SectionMesh s : b) {
						qOn += s.quadCount();
						wOn += s.counts()[6];
					}
				}
			}
			sb.append(String.format(Locale.ROOT, "%n  L%d: %d nodes, %d differ | quads %d -> %d (%.1f%%), water quads %d -> %d (%.1f%%)", l, n, bad, qOff, qOn,
				qOff == 0 ? 0 : 100.0 * (qOn - qOff) / qOff, wOff, wOn, wOff == 0 ? 0 : 100.0 * (wOn - wOff) / wOff));
			allOff += qOff;
			allOn += qOn;
			allWaterOff += wOff;
			allWaterOn += wOn;
			differ += bad;
			nodes += n;
		}
		sb.append(String.format(Locale.ROOT, "%n  all: %d nodes, %s | quads %d -> %d (%.1f%%), water %d -> %d", nodes, differ == 0 ? "ALL THE SAME" : differ + " DIFFER",
			allOff, allOn, allOff == 0 ? 0 : 100.0 * (allOn - allOff) / allOff, allWaterOff, allWaterOn));
		return sb.toString();
	}

	/** harness "waterstats <levels> <radius>": the water quads of the nodes around the player by face, and how big */
	static String waterStats(int[] levels, int radius, double camX, double camZ) {
		LodManager m = LodManager.get();
		if (m == null) {
			return "waterstats: no LOD world";
		}
		MaterialRegistry mats = MaterialRegistry.get();
		GreedyMesher mesher = new GreedyMesher();
		NodeVolume vol = new NodeVolume();
		StringBuilder sb = new StringBuilder("waterstats:");
		for (int l : levels) {
			int shift = Levels.sectionBlockShift(l);
			int cx = (int) Math.floor(camX) >> shift, cz = (int) Math.floor(camZ) >> shift;
			long[] byFace = new long[8], area = new long[8], codes = new long[16];
			long nodes = 0, waterCols = 0;
			java.util.Map<Integer, Integer> bio = new java.util.TreeMap<>();
			for (int nz = cz - radius; nz <= cz + radius; nz++) {
				for (int nx = cx - radius; nx <= cx + radius; nx++) {
					vol.shown = true;
					if (!m.predict(l, nx, nz, vol)) {
						return "waterstats: no prediction";
					}
					m.overlayForHarness(vol);
					vol.computeSectionStates(mats.classes());
					List<SectionMesh> out = new ArrayList<>();
					for (int k = 0; k < vol.sections; k++) {
						mesher.mesh(vol, k, out);
					}
					nodes++;
					for (SectionMesh sm : out) {
						int[] q = sm.quads();
						int[] c = sm.counts();
						int opaque = c[0] + c[1] + c[2] + c[3] + c[4] + c[5];
						for (int i = opaque; i < opaque + c[6]; i++) {
							int w0 = q[i * 2];
							int face = (w0 >> 25) & 7;
							byFace[face]++;
							area[face] += (long) (((w0 >> 15) & 31) + 1) * (((w0 >> 20) & 31) + 1);
							if (face == 3) {
								codes[w0 >>> 28]++;
								bio.merge((q[i * 2 + 1] >>> 16) & 0xFF, 1, Integer::sum);
							}
						}
					}
				}
			}
			sb.append(String.format(Locale.ROOT, "%n  L%d: %d nodes, water quads by face -x %d +x %d -y %d +y %d -z %d +z %d (other %d); mean area +y %.1f, sides %.1f; +y codes %s",
				l, nodes, byFace[0], byFace[1], byFace[2], byFace[3], byFace[4], byFace[5], byFace[6] + byFace[7],
				byFace[3] == 0 ? 0 : (double) area[3] / byFace[3], (double) (area[0] + area[1] + area[4] + area[5]) / Math.max(1, byFace[0] + byFace[1] + byFace[4] + byFace[5]),
				java.util.Arrays.toString(codes)));
			dev.extremehorizons.data.BiomeRegistry br = dev.extremehorizons.data.BiomeRegistry.get();
			bio.entrySet().stream().sorted((x, y) -> y.getValue() - x.getValue()).limit(8).forEach(e -> sb.append(String.format(Locale.ROOT,
				"%n      %s (#%d, canon #%d, water %06x grass %06x): %d", br.nameOf(e.getKey()), e.getKey(), br.canonTable()[e.getKey()], br.water(e.getKey()),
				br.grass(e.getKey()), e.getValue())));
		}
		return sb.toString();
	}

	/** every quad's unit faces, each hashed with its section, mesh kind, list and look; sorted */
	private static long[] cells(List<SectionMesh> meshes) {
		BiomeRegistry bio = BiomeRegistry.get();
		LongArrayList out = new LongArrayList();
		for (SectionMesh s : meshes) {
			int[] q = s.quads();
			int[] c = s.counts();
			int opaque = c[0] + c[1] + c[2] + c[3] + c[4] + c[5];
			for (int i = 0; i < q.length / 2; i++) {
				int list = i < opaque ? 0 : i < opaque + c[6] ? 1 : 2;
				int w0 = q[i * 2], w1 = q[i * 2 + 1];
				int x = w0 & 31, y = (w0 >> 5) & 31, z = (w0 >> 10) & 31;
				int du = ((w0 >> 15) & 31) + 1, dv = ((w0 >> 20) & 31) + 1;
				int face = (w0 >> 25) & 7, hi = w0 >>> 28;
				int b = (w1 >>> 16) & 0xFF;
				long look = (w1 & 0xFF00FFFFL) * 0x9E3779B97F4A7C15L;
				if (b == 0xFF) {
					look ^= 0x5555L; // the lava surface mark
				} else {
					// what the face shows of its biome: the colours its material's tint modes read (all four while unknown)
					int modes = list == 1 ? 1 << 3 : MaterialRegistry.get().tintModes(w1 & 0xFFFF);
					if (modes == 0) {
						modes = 1 << 1 | 1 << 2 | 1 << 3 | 1 << 5;
					}
					look ^= ((modes & 2) != 0 ? bio.grass(b) : -1L) * 0xC2B2AE3D27D4EB4FL ^ ((modes & 4) != 0 ? bio.foliage(b) : -1L) * 0x27D4EB2F165667C5L
						^ ((modes & 8) != 0 ? bio.water(b) : -1L) * 0x165667B19E3779F9L ^ ((modes & 32) != 0 ? bio.dryFoliage(b) : -1L) * 0x9E3779B97F4A7C15L;
				}
				look ^= (long) hi * 0x27D4EB2F165667C5L;
				long base = ((long) s.sectionY() & 0xFFFF) << 40 | (long) s.kind() << 36 | (long) list << 34 | (long) face << 30;
				if (list == 2) {
					// plants: whole quads (their planes are no grid of unit faces)
					out.add(mix(base ^ ((long) (w0 & 0x0FFFFFFF) << 2)) ^ look);
					continue;
				}
				for (int j = 0; j < dv; j++) {
					for (int k = 0; k < du; k++) {
						int cx, cy, cz;
						if (face < 2) {
							cx = x;
							cy = y + j;
							cz = z + k;
						} else if (face < 4) {
							cx = x + k;
							cy = y;
							cz = z + j;
						} else {
							cx = x + k;
							cy = y + j;
							cz = z;
						}
						out.add(mix(base | (long) cx << 12 | (long) cy << 6 | cz) ^ look);
					}
				}
			}
		}
		long[] a = out.toLongArray();
		java.util.Arrays.sort(a);
		return a;
	}

	private static long mix(long h) {
		h ^= h >>> 33;
		h *= 0xFF51AFD7ED558CCDL;
		h ^= h >>> 33;
		h *= 0xC4CEB9FE1A85EC53L;
		return h ^ (h >>> 33);
	}
}
