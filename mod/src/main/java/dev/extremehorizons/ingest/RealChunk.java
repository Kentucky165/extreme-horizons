package dev.extremehorizons.ingest;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/**
 * A real chunk reduced to what a LOD needs: per block column, runs of identical voxels from the top down. Runs merge
 * air with different light (the light of the lowest air block, the one that lights the surface, is kept).
 * <p>
 * The cut is the cave line: everything at or below cut[c] can only be seen from inside a cave (it lies 16+ blocks
 * under the lowest surface or open air around). A {@link #full} chunk keeps it all, down to the bottom of the world
 * (caves are drawn from it; hidden rock takes the material above it so it costs no runs); an old version-1 chunk
 * stops at the cut and counts everything below as solid stone.
 *
 * columns[c] = { value0, top0, value1, top1, ... }: run i spans (top(i+1), top(i)], the last run ends at the bottom
 * of the world (full) or at cut[c] + 1.
 */
public final class RealChunk {
	public static final int VERSION = 2;
	private static final int[] NO_RUNS = new int[0];
	public final int cx, cz;
	/**
	 * while it is being made: the columns one by one ({value0, top0, value1, top1, ...}). {@link #seal} packs them
	 * into one array and drops these
	 */
	public int @org.jspecify.annotations.Nullable [] @org.jspecify.annotations.Nullable [] columns = new int[256][];
	/**
	 * every column's runs back to back: column c is runs[start[c] .. start[c + 1]). One array a chunk instead of 257:
	 * G1 copies the objects it keeps one by one in its pauses, and the stored chunks (thousands, coming and going while
	 * flying) were a good part of a 20-40 ms pause about once a second
	 */
	private int[] runs = NO_RUNS;
	private int[] start = new int[257];
	public final int[] cut = new int[256];
	public long stamp;
	/** runs reach the bottom of the world (version 2), not just the cut */
	public boolean full;

	public RealChunk(int cx, int cz) {
		this.cx = cx;
		this.cz = cz;
	}

	public static int index(int x, int z) {
		return (z << 4) | x;
	}

	/** packs the columns made one by one into the runs array (the chunk is read from other threads only after this) */
	public void seal() {
		int[][] cols = columns;
		if (cols == null) {
			return;
		}
		int n = 0;
		for (int[] col : cols) {
			n += col == null ? 0 : col.length;
		}
		int[] r = new int[n];
		int[] st = new int[257];
		int o = 0;
		for (int c = 0; c < 256; c++) {
			st[c] = o;
			int[] col = cols[c];
			if (col != null) {
				System.arraycopy(col, 0, r, o, col.length);
				o += col.length;
			}
		}
		st[256] = o;
		runs = r;
		start = st;
		columns = null;
	}

	/** made in one piece (ChunkIngestor): runs and the 257 column starts */
	public void setRuns(int[] r, int[] st) {
		runs = r;
		start = st;
		columns = null;
	}

	/** all runs ({value, top} pairs; column c from {@link #from} to {@link #to}) */
	public int[] runs() {
		return runs;
	}

	public int from(int c) {
		return start[c];
	}

	public int to(int c) {
		return start[c + 1];
	}

	/** a copy of column c's runs (harness and logs) */
	public int[] column(int c) {
		return java.util.Arrays.copyOfRange(runs, start[c], start[c + 1]);
	}

	/** these runs with every value mapped (StoreDictionary: runtime ids <-> stored ids); the column bounds are shared */
	void copyRunsMapped(RealChunk src, java.util.function.IntUnaryOperator map) {
		int[] r = src.runs.clone();
		for (int k = 0; k < r.length; k += 2) {
			r[k] = map.applyAsInt(r[k]);
		}
		runs = r;
		start = src.start;
		columns = null;
	}

	/** every value mapped in place (a chunk just read, before anyone else sees it) */
	void mapRuns(java.util.function.IntUnaryOperator map) {
		int[] r = runs;
		for (int k = 0; k < r.length; k += 2) {
			r[k] = map.applyAsInt(r[k]);
		}
	}

	public static final int EDGE_WEST = 1, EDGE_EAST = 2, EDGE_NORTH = 4, EDGE_SOUTH = 8;

	/** the edges (EDGE_*) where an air run reaches below the cave line: a cave meets the neighbour chunk there */
	public int caveEdges() {
		if (!full) {
			return 0;
		}
		int e = 0;
		for (int i = 0; i < 16; i++) {
			if (caveIn(index(0, i))) {
				e |= EDGE_WEST;
			}
			if (caveIn(index(15, i))) {
				e |= EDGE_EAST;
			}
			if (caveIn(index(i, 0))) {
				e |= EDGE_NORTH;
			}
			if (caveIn(index(i, 15))) {
				e |= EDGE_SOUTH;
			}
		}
		return e;
	}

	/** an air run (material 0) reaching below the cave line in column c */
	private boolean caveIn(int c) {
		int[] col = runs;
		int b = start[c];
		int n = (start[c + 1] - b) / 2;
		for (int r = 0; r < n; r++) {
			int bottom = r + 1 < n ? col[b + (r + 1) * 2 + 1] + 1 : Integer.MIN_VALUE;
			if (bottom <= cut[c] && (col[b + r * 2] & 0xFFFF) == 0) {
				return true;
			}
		}
		return false;
	}

	/** same columns and cut (the stamp aside) */
	public boolean sameData(RealChunk o) {
		if (full != o.full || !java.util.Arrays.equals(cut, o.cut)) {
			return false;
		}
		return java.util.Arrays.equals(start, o.start) && java.util.Arrays.equals(runs, o.runs);
	}

	public int bytes() {
		return 64 + 16 + 257 * 4 + 16 + runs.length * 4;
	}

	public void write(DataOutputStream out) throws IOException {
		out.writeByte(full ? VERSION : 1);
		out.writeLong(stamp);
		int[] col = runs;
		for (int c = 0; c < 256; c++) {
			out.writeShort(cut[c]);
			int b = start[c], e = start[c + 1];
			out.writeShort((e - b) / 2);
			for (int i = b; i < e; i++) {
				out.writeInt(col[i]);
			}
		}
	}

	public static RealChunk read(int cx, int cz, DataInputStream in) throws IOException {
		int v = in.readByte();
		if (v != VERSION && v != 1) {
			throw new IOException("unknown real chunk version " + v);
		}
		RealChunk r = new RealChunk(cx, cz);
		r.full = v >= 2;
		r.stamp = in.readLong();
		for (int c = 0; c < 256; c++) {
			r.cut[c] = in.readShort();
			int runs = in.readUnsignedShort();
			int[] col = new int[runs * 2];
			for (int i = 0; i < col.length; i++) {
				col[i] = in.readInt();
			}
			r.columns[c] = col;
		}
		r.seal();
		return r;
	}
}
