package net.solecraft.networkcompression.chunkcodec;

/** Chunk bodies that differ from a real one in a known number of blocks, for tests in other packages too. */
public final class TestTerrain {
    private TestTerrain() {}

    /**
     * A copy of {@code body} in which exactly {@code cells} block cells hold another state of their section's
     * palette, taken from the lowest sections with a palette of two or more states.
     */
    public static byte[] withBlocksChanged(byte[] body, int cells) {
        byte[] out = body.clone();
        int left = cells;
        for (ChunkBodyCodec.Sec section : ChunkBodyCodec.parse(body).sections) {
            ChunkBodyCodec.Container block = section.block;
            if (left == 0) break;
            if (block.bits == 0 || block.palette == null || block.palette.length < 2) continue;
            int per = 64 / block.bits;
            long mask = (1L << block.bits) - 1;
            for (int cell = 0; cell < ChunkBodyCodec.CELLS && left > 0; cell++, left--) {
                int at = block.dataStart + (cell / per) * 8, shift = (cell % per) * block.bits;
                long word = 0;
                for (int k = 0; k < 8; k++) word = (word << 8) | (out[at + k] & 0xFFL);
                long index = (word >>> shift) & mask;
                word = (word & ~(mask << shift)) | ((index == 0 ? 1L : 0L) << shift);
                for (int k = 7; k >= 0; k--) { out[at + k] = (byte) word; word >>>= 8; }
            }
        }
        if (left > 0) throw new IllegalArgumentException("not enough mixed sections for " + cells + " cells");
        return out;
    }

    /** How many cells {@link #withBlocksChanged} can change in {@code body}. */
    public static int changeableCells(byte[] body) {
        int cells = 0;
        for (ChunkBodyCodec.Sec section : ChunkBodyCodec.parse(body).sections) {
            ChunkBodyCodec.Container block = section.block;
            if (block.bits != 0 && block.palette != null && block.palette.length >= 2) cells += ChunkBodyCodec.CELLS;
        }
        return cells;
    }

    /** Block cells in all sections of {@code body}. */
    public static int cells(byte[] body) { return ChunkBodyCodec.parse(body).sections.size() * ChunkBodyCodec.CELLS; }
}
