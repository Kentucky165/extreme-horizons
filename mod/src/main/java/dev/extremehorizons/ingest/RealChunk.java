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
	public final int cx, cz;
	public final int[][] columns = new int[256][];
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
		int[] col = columns[c];
		if (col == null) {
			return false;
		}
		int n = col.length / 2;
		for (int r = 0; r < n; r++) {
			int bottom = r + 1 < n ? col[(r + 1) * 2 + 1] + 1 : Integer.MIN_VALUE;
			if (bottom <= cut[c] && (col[r * 2] & 0xFFFF) == 0) {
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
		for (int c = 0; c < 256; c++) {
			if (!java.util.Arrays.equals(columns[c], o.columns[c])) {
				return false;
			}
		}
		return true;
	}

	public int bytes() {
		int n = 64;
		for (int[] c : columns) {
			n += c == null ? 4 : 16 + c.length * 4;
		}
		return n;
	}

	public void write(DataOutputStream out) throws IOException {
		out.writeByte(full ? VERSION : 1);
		out.writeLong(stamp);
		for (int c = 0; c < 256; c++) {
			int[] col = columns[c];
			out.writeShort(cut[c]);
			int n = col == null ? 0 : col.length;
			out.writeShort(n / 2);
			for (int i = 0; i < n; i++) {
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
		return r;
	}
}
