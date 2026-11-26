package net.solecraft.networkcompression.chunkcodec;

import java.util.Arrays;

/**
 * A light update coded as the cells that differ from the light the receiver already holds. A server resends
 * whole 2 KB light arrays when few or none of their 4096 values changed; both ends keep the last arrays, so
 * only the differences travel and the receiver rebuilds the complete update. Needs no shared tables: the
 * probabilities start fixed and adapt within one update. Server and client carry the same copy of this class.
 */
public final class LightFrame {
    public static final int ARRAY_BYTES = 2048;
    private static final int NIBBLES = 4096;
    private static final byte[] DARK = new byte[ARRAY_BYTES];

    /**
     * One light update: the sky, block, empty-sky and empty-block section masks, and the arrays of the first
     * two masks (sky first), each in rising bit order.
     */
    public record Update(long[] masks, byte[][] arrays) {}

    /** The array last received for a light kind (0 sky, 1 block) and mask bit, or null. */
    public interface Held { byte[] get(int kind, int bit); }

    private LightFrame() {}

    // ---- the vanilla layout -----------------------------------------------------------------

    /** Reads the light data of a vanilla packet: four masks, then the counted sky and block arrays. */
    public static Update readVanilla(byte[] data) {
        ChunkBodyCodec.Reader r = new ChunkBodyCodec.Reader(data, 0, data.length);
        long[] masks = new long[4];
        for (int m = 0; m < 4; m++) {
            int longs = r.varint();
            if (longs < 0 || longs > 1) throw new IllegalArgumentException("light masks");
            if (longs == 1) masks[m] = r.int64(r.skip(8));
        }
        byte[][] arrays = new byte[Long.bitCount(masks[0]) + Long.bitCount(masks[1])][];
        int index = 0;
        for (int kind = 0; kind < 2; kind++) {
            if (r.varint() != Long.bitCount(masks[kind])) throw new IllegalArgumentException("light arrays");
            for (int n = Long.bitCount(masks[kind]); n > 0; n--) {
                if (r.varint() != ARRAY_BYTES) throw new IllegalArgumentException("light array length");
                int from = r.skip(ARRAY_BYTES);
                arrays[index++] = Arrays.copyOfRange(data, from, from + ARRAY_BYTES);
            }
        }
        if (r.p != r.end) throw new IllegalArgumentException("trailing light data");
        return new Update(masks, arrays);
    }

    public static byte[] writeVanilla(Update update) {
        ChunkBodyCodec.Out out = new ChunkBodyCodec.Out();
        for (long mask : update.masks()) {
            if (mask == 0) out.varint(0);
            else { out.varint(1); out.int64(mask); }
        }
        int index = 0;
        for (int kind = 0; kind < 2; kind++) {
            int count = Long.bitCount(update.masks()[kind]);
            out.varint(count);
            for (int n = 0; n < count; n++) {
                out.varint(ARRAY_BYTES);
                out.bytes(update.arrays()[index++], 0, ARRAY_BYTES);
            }
        }
        return out.toArray();
    }

    // ---- coding -----------------------------------------------------------------------------

    /** Two check bytes over the resulting arrays, then the coded masks and differences. */
    public static byte[] encode(Update update, Held held) {
        Model model = new Model();
        RangeEncoder coder = new RangeEncoder();
        for (int m = 0; m < 4; m++) model.writeMask(coder, m, update.masks()[m]);
        int index = 0;
        for (int kind = 0; kind < 2; kind++) {
            for (long rest = update.masks()[kind]; rest != 0; rest &= rest - 1) {
                byte[] base = held.get(kind, Long.numberOfTrailingZeros(rest));
                model.against.write(coder, base != null);
                model.writeArray(coder, kind, update.arrays()[index++], base != null ? base : DARK);
            }
        }
        byte[] coded = coder.finish();
        int check = check(update.arrays());
        byte[] out = new byte[coded.length + 2];
        out[0] = (byte) (check >>> 8);
        out[1] = (byte) check;
        System.arraycopy(coded, 0, out, 2, coded.length);
        return out;
    }

    /**
     * The update a frame stands for.
     *
     * @throws IllegalArgumentException when the frame refers to an array the receiver does not hold, or the
     *         result is not what the sender had: the receiver then needs the chunk again
     */
    public static Update decode(byte[] frame, Held held) {
        if (frame.length < 2) throw new IllegalArgumentException("short light frame");
        Model model = new Model();
        RangeDecoder coder = new RangeDecoder(frame, 2, frame.length);
        long[] masks = new long[4];
        for (int m = 0; m < 4; m++) masks[m] = model.readMask(coder, m);
        byte[][] arrays = new byte[Long.bitCount(masks[0]) + Long.bitCount(masks[1])][];
        int index = 0;
        for (int kind = 0; kind < 2; kind++) {
            for (long rest = masks[kind]; rest != 0; rest &= rest - 1) {
                byte[] base = model.against.read(coder) ? held.get(kind, Long.numberOfTrailingZeros(rest)) : DARK;
                if (base == null || base.length != ARRAY_BYTES) throw new IllegalArgumentException("light not held");
                arrays[index++] = model.readArray(coder, kind, base);
            }
        }
        if (check(arrays) != (((frame[0] & 0xFF) << 8) | (frame[1] & 0xFF))) throw new IllegalArgumentException("light check mismatch");
        return new Update(masks, arrays);
    }

    private static int check(byte[][] arrays) {
        int hash = 0x811c9dc5;
        for (byte[] array : arrays) for (byte b : array) hash = (hash ^ (b & 0xff)) * 0x01000193;
        return (hash ^ (hash >>> 16)) & 0xffff;
    }

    /** An adaptive binary probability that starts from a fixed guess. */
    private static final class Chance {
        private int one, rate;
        Chance(int one, int rate) { this.one = one; this.rate = rate; }
        void write(RangeEncoder coder, boolean value) {
            if (value) coder.encode(65536 - one, one, 65536); else coder.encode(0, 65536 - one, 65536);
            update(value);
        }
        boolean read(RangeDecoder coder) {
            boolean value = coder.target(65536) >= 65536 - one;
            if (value) coder.update(65536 - one, one); else coder.update(0, 65536 - one);
            update(value);
            return value;
        }
        private void update(boolean value) {
            one += ((value ? 65536 : 0) - one) >> rate;
            one = Math.max(32, Math.min(65504, one));
            if (rate < 6) rate++;
        }
    }

    /** Adaptive frequencies of a new value's offset from its estimate; the old value's offset is excluded. */
    private static final class Offsets {
        private final int[] frequency = new int[16];
        private int total;
        Offsets() {
            Arrays.fill(frequency, 2);
            frequency[0] = 40; frequency[15] = 12; frequency[1] = 6;
            for (int f : frequency) total += f;
        }
        void write(RangeEncoder coder, int symbol, int excluded) {
            int cumulative = 0;
            for (int i = 0; i < symbol; i++) if (i != excluded) cumulative += frequency[i];
            coder.encode(cumulative, frequency[symbol], total - frequency[excluded]);
            add(symbol);
        }
        int read(RangeDecoder coder, int excluded) {
            int target = coder.target(total - frequency[excluded]), cumulative = 0, symbol = excluded == 0 ? 1 : 0;
            while (cumulative + frequency[symbol] <= target) {
                cumulative += frequency[symbol++];
                if (symbol == excluded) symbol++;
                if (symbol > 15) throw new IllegalArgumentException("light value");
            }
            coder.update(cumulative, frequency[symbol]);
            add(symbol);
            return symbol;
        }
        private void add(int symbol) {
            frequency[symbol] += 24;
            total += 24;
            if (total > 8000) {
                total = 0;
                for (int i = 0; i < 16; i++) { frequency[i] = (frequency[i] + 1) >> 1; total += frequency[i]; }
            }
        }
    }

    /** All probabilities of one frame; encoder and decoder build the same one and update it alike. */
    private static final class Model {
        private final Chance[] maskUsed = {new Chance(40000, 3), new Chance(30000, 3), new Chance(16000, 3), new Chance(16000, 3)};
        /** A mask bit is set, after a clear and after a set bit. */
        private final Chance[] maskBit = {new Chance(5000, 5), new Chance(40000, 5)};
        private final Chance maskLast = new Chance(32768, 4);
        final Chance against = new Chance(62000, 4);
        private final Chance[] changed = {new Chance(30000, 3), new Chance(30000, 3)};
        /** A 16x16 layer has a change, by kind and whether the layer above had one. */
        private final Chance[] layer = {new Chance(8000, 3), new Chance(40000, 3), new Chance(8000, 3), new Chance(40000, 3)};
        /** A cell differs, by kind and which of six earlier neighbours differ. */
        private final Chance[] cell = new Chance[128];
        private final Offsets[] offsets = new Offsets[8];

        private Chance cell(int kind, int context) {
            Chance chance = cell[kind * 64 + context];
            if (chance == null) cell[kind * 64 + context] = chance = context == 0 ? new Chance(400, 4) : new Chance(24000, 3);
            return chance;
        }

        private Offsets offsets(int kind, int old, int estimate) {
            int context = kind * 4 + (old == 0 ? 0 : old > estimate ? 1 : old == estimate ? 2 : 3);
            if (offsets[context] == null) offsets[context] = new Offsets();
            return offsets[context];
        }

        void writeMask(RangeEncoder coder, int m, long mask) {
            maskUsed[m].write(coder, mask != 0);
            int previous = 0;
            for (int bit = 0; mask != 0; bit++) {
                boolean set = (mask >>> bit & 1) != 0;
                maskBit[previous].write(coder, set);
                previous = set ? 1 : 0;
                if (set) {
                    mask &= ~(1L << bit);
                    maskLast.write(coder, mask == 0);
                }
            }
        }

        long readMask(RangeDecoder coder, int m) {
            if (!maskUsed[m].read(coder)) return 0;
            long mask = 0;
            int previous = 0;
            for (int bit = 0; bit < 64; bit++) {
                boolean set = maskBit[previous].read(coder);
                previous = set ? 1 : 0;
                if (set) {
                    mask |= 1L << bit;
                    if (maskLast.read(coder)) return mask;
                }
            }
            throw new IllegalArgumentException("light mask");
        }

        void writeArray(RangeEncoder coder, int kind, byte[] array, byte[] base) {
            boolean any = !Arrays.equals(array, base);
            changed[kind].write(coder, any);
            if (!any) return;
            int[] now = nibbles(array), old = nibbles(base);
            boolean[] differs = new boolean[NIBBLES];
            int above = 0;
            for (int y = 15; y >= 0; y--) {
                int from = y << 8;
                boolean here = !Arrays.equals(now, from, from + 256, old, from, from + 256);
                layer[kind * 2 + above].write(coder, here);
                above = here ? 1 : 0;
                if (!here) continue;
                for (int at = from; at < from + 256; at++) {
                    boolean differ = now[at] != old[at];
                    cell(kind, context(differs, at)).write(coder, differ);
                    differs[at] = differ;
                    if (differ) {
                        int estimate = estimate(now, old, at);
                        offsets(kind, old[at], estimate).write(coder, (now[at] - estimate) & 15, (old[at] - estimate) & 15);
                    }
                }
            }
        }

        byte[] readArray(RangeDecoder coder, int kind, byte[] base) {
            if (!changed[kind].read(coder)) return base.clone();
            int[] old = nibbles(base), now = old.clone();
            boolean[] differs = new boolean[NIBBLES];
            int above = 0;
            for (int y = 15; y >= 0; y--) {
                int from = y << 8;
                boolean here = layer[kind * 2 + above].read(coder);
                above = here ? 1 : 0;
                if (!here) continue;
                for (int at = from; at < from + 256; at++) {
                    boolean differ = cell(kind, context(differs, at)).read(coder);
                    differs[at] = differ;
                    if (differ) {
                        int estimate = estimate(now, old, at);
                        now[at] = (estimate + offsets(kind, old[at], estimate).read(coder, (old[at] - estimate) & 15)) & 15;
                    }
                }
            }
            byte[] out = new byte[ARRAY_BYTES];
            for (int i = 0; i < ARRAY_BYTES; i++) out[i] = (byte) (now[2 * i] | (now[2 * i + 1] << 4));
            return out;
        }

        /** Which cells already coded around this one differ; the layer above comes first. */
        private static int context(boolean[] differs, int at) {
            int x = at & 15, z = (at >> 4) & 15, y = at >> 8, context = 0;
            if (y < 15 && differs[at + 256]) context = 1;
            if (x > 0 && differs[at - 1]) context |= 2;
            if (z > 0 && differs[at - 16]) context |= 4;
            if (x > 1 && differs[at - 2]) context |= 8;
            if (z > 0 && x < 15 && differs[at - 15]) context |= 16;
            if (y < 15 && x < 15 && differs[at + 257]) context |= 32;
            return context;
        }

        /** Light spreads by losing one per block: one less than the brightest neighbour, new where already coded. */
        private static int estimate(int[] now, int[] old, int at) {
            int x = at & 15, z = (at >> 4) & 15, y = at >> 8, brightest = 0;
            if (y < 15) brightest = Math.max(brightest, now[at + 256]);
            if (x > 0) brightest = Math.max(brightest, now[at - 1]);
            if (z > 0) brightest = Math.max(brightest, now[at - 16]);
            if (y > 0) brightest = Math.max(brightest, old[at - 256]);
            if (x < 15) brightest = Math.max(brightest, old[at + 1]);
            if (z < 15) brightest = Math.max(brightest, old[at + 16]);
            return Math.max(0, brightest - 1);
        }

        private static int[] nibbles(byte[] array) {
            int[] out = new int[NIBBLES];
            for (int i = 0; i < ARRAY_BYTES; i++) {
                int v = array[i] & 0xFF;
                out[2 * i] = v & 15;
                out[2 * i + 1] = v >> 4;
            }
            return out;
        }
    }
}
