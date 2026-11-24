package net.solecraft.networkcompression.chunkcodec;

import java.util.Arrays;

/** Carry-propagating range coder (LZMA style) over arbitrary cumulative frequency totals up to 2^16. */
final class RangeEncoder {
    private long low;
    private long range = 0xFFFFFFFFL;
    private int cache;
    private long cacheSize = 1;
    private boolean first = true;
    private byte[] buffer = new byte[2048];
    private int length;

    void encode(int cumulative, int frequency, int total) {
        long step = range / total;
        low += step * cumulative;
        range = step * frequency;
        while (range < (1L << 24)) {
            range = (range << 8) & 0xFFFFFFFFL;
            shiftLow();
        }
    }

    private void shiftLow() {
        if (low < 0xFF000000L || low > 0xFFFFFFFFL) {
            int carry = (int) (low >>> 32);
            int pending = cache;
            do {
                put(pending + carry);
                pending = 0xFF;
            } while (--cacheSize != 0);
            cache = (int) ((low >>> 24) & 0xFF);
        }
        cacheSize++;
        low = (low & 0x00FFFFFFL) << 8;
    }

    private void put(int value) {
        // The first byte of this coder family is always zero and is never transmitted.
        if (first) { first = false; return; }
        if (length == buffer.length) buffer = Arrays.copyOf(buffer, length * 2);
        buffer[length++] = (byte) value;
    }

    /** Finishes the stream; trailing zero bytes are dropped because the decoder reads zeros past the end. */
    byte[] finish() {
        for (int i = 0; i < 5; i++) shiftLow();
        int end = length;
        while (end > 0 && buffer[end - 1] == 0) end--;
        return Arrays.copyOf(buffer, end);
    }
}
