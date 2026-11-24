package net.solecraft.networkcompression.chunkcodec;

/** Decoder for {@link RangeEncoder}. */
final class RangeDecoder {
    private final byte[] data;
    private int position;
    private final int end;
    private long range = 0xFFFFFFFFL;
    private long code;
    private long step;

    RangeDecoder(byte[] data, int offset, int end) {
        this.data = data; this.position = offset; this.end = end;
        for (int i = 0; i < 4; i++) code = (code << 8) | next();
    }

    private int next() { return position < end ? data[position++] & 0xFF : 0; }

    /** Value in [0, total) locating the next symbol; follow with {@link #update}. */
    int target(int total) {
        step = range / total;
        long value = code / step;
        return (int) Math.min(value, total - 1);
    }

    void update(int cumulative, int frequency) {
        code -= step * cumulative;
        range = step * frequency;
        while (range < (1L << 24)) {
            code = ((code << 8) | next()) & 0xFFFFFFFFL;
            range = (range << 8) & 0xFFFFFFFFL;
        }
    }
}
