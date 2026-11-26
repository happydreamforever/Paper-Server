package net.solecraft.networkcompression.chunkcodec;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Light updates of several chunks coded together, each as the cells that differ from the light the receiver
 * already holds. A server resends whole 2 KB light arrays when few or none of their 4096 values changed; both
 * ends keep the last arrays, so only the differences travel and the receiver rebuilds the complete updates.
 * Needs no shared tables: the probabilities start fixed and adapt from batch to batch along one connection,
 * which delivers them in order. Server and client carry the same copy of this class.
 */
public final class LightFrame {
    public static final int ARRAY_BYTES = 2048;
    public static final int MAX_ENTRIES = 1024;
    private static final int NIBBLES = 4096;
    /** First byte of a batch: the probabilities start afresh with it. */
    private static final int FRESH = 1;
    private static final byte[] DARK = new byte[ARRAY_BYTES];

    /**
     * One light update: the sky, block, empty-sky and empty-block section masks, and the arrays of the first
     * two masks (sky first), each in rising bit order.
     */
    public record Update(long[] masks, byte[][] arrays) {}

    /** One chunk's update within a batch. */
    public record Entry(int x, int z, Update update) {}

    /** The array last received for a light kind (0 sky, 1 block) and mask bit, or null. */
    public interface Held { byte[] get(int kind, int bit); }

    /** What is held of each chunk. */
    public interface Source { Held of(int x, int z); }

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

    /** The sending end of one connection. Not thread-safe. */
    public static final class Sender {
        /** Null: the next batch starts afresh. */
        private Model model;

        /** The receiver could not follow: the next batch must not depend on any earlier one. */
        public void restart() { model = null; }

        /**
         * One batch: a flag byte, two check bytes over everything it stands for, then the coded positions,
         * masks and differences. No chunk may appear twice.
         */
        public byte[] write(List<Entry> entries, Source held) {
            if (entries.isEmpty() || entries.size() > MAX_ENTRIES) throw new IllegalArgumentException("light batch size");
            boolean fresh = model == null;
            Model next = fresh ? new Model() : model;
            // A failure half way would leave probabilities the receiver cannot have.
            model = null;
            RangeEncoder coder = new RangeEncoder();
            Numbers numbers = new Numbers();
            numbers.write(coder, entries.size());
            Numbers across = new Numbers(), along = new Numbers();
            int x = 0, z = 0;
            for (Entry entry : entries) {
                across.write(coder, entry.x() - x);
                along.write(coder, entry.z() - z);
                x = entry.x();
                z = entry.z();
            }
            for (Entry entry : entries) {
                Update update = entry.update();
                Held known = held.of(entry.x(), entry.z());
                for (int m = 0; m < 4; m++) next.writeMask(coder, m, update.masks()[m]);
                int index = 0;
                for (int kind = 0; kind < 2; kind++) {
                    for (long rest = update.masks()[kind]; rest != 0; rest &= rest - 1) {
                        byte[] base = known.get(kind, Long.numberOfTrailingZeros(rest));
                        next.against.write(coder, base != null);
                        next.writeArray(coder, kind, update.arrays()[index++], base != null ? base : DARK);
                    }
                }
            }
            byte[] coded = coder.finish();
            int check = check(entries);
            byte[] out = new byte[coded.length + 3];
            out[0] = (byte) (fresh ? FRESH : 0);
            out[1] = (byte) (check >>> 8);
            out[2] = (byte) check;
            System.arraycopy(coded, 0, out, 3, coded.length);
            model = next;
            return out;
        }
    }

    /** The receiving end of one connection. Not thread-safe. */
    public static final class Receiver {
        /** Null until a fresh batch arrives, and again after one that could not be followed. */
        private Model model;

        /**
         * The updates a batch stands for.
         *
         * @throws IllegalArgumentException when the batch refers to an array the receiver does not hold, the
         *         result is not what the sender had, or an earlier batch failed: the receiver then needs the
         *         chunks of {@link #positions} again, and the sender has to start afresh
         */
        public List<Entry> read(byte[] frame, Source held) {
            int[][] positions = positions(frame);
            boolean fresh = (frame[0] & FRESH) != 0;
            Model current = fresh ? new Model() : model;
            model = null;
            if (current == null) throw new IllegalArgumentException("light batch after a lost one");
            RangeDecoder coder = new RangeDecoder(frame, 3, frame.length);
            readPositions(coder);
            List<Entry> entries = new ArrayList<>(positions.length);
            for (int[] position : positions) {
                Held known = held.of(position[0], position[1]);
                long[] masks = new long[4];
                for (int m = 0; m < 4; m++) masks[m] = current.readMask(coder, m);
                byte[][] arrays = new byte[Long.bitCount(masks[0]) + Long.bitCount(masks[1])][];
                int index = 0;
                for (int kind = 0; kind < 2; kind++) {
                    for (long rest = masks[kind]; rest != 0; rest &= rest - 1) {
                        byte[] base = current.against.read(coder) ? known.get(kind, Long.numberOfTrailingZeros(rest)) : DARK;
                        if (base == null || base.length != ARRAY_BYTES) throw new IllegalArgumentException("light not held");
                        arrays[index++] = current.readArray(coder, kind, base);
                    }
                }
                entries.add(new Entry(position[0], position[1], new Update(masks, arrays)));
            }
            if (check(entries) != (((frame[1] & 0xFF) << 8) | (frame[2] & 0xFF))) throw new IllegalArgumentException("light check mismatch");
            model = current;
            return entries;
        }
    }

    /** The chunks of a batch as x, z pairs; readable whatever came before it. */
    public static int[][] positions(byte[] frame) {
        if (frame.length < 3) throw new IllegalArgumentException("short light batch");
        return readPositions(new RangeDecoder(frame, 3, frame.length));
    }

    private static int[][] readPositions(RangeDecoder coder) {
        int count = new Numbers().read(coder);
        if (count < 1 || count > MAX_ENTRIES) throw new IllegalArgumentException("light batch size");
        Numbers across = new Numbers(), along = new Numbers();
        int[][] positions = new int[count][];
        int x = 0, z = 0;
        for (int i = 0; i < count; i++) {
            x += across.read(coder);
            z += along.read(coder);
            positions[i] = new int[] {x, z};
        }
        return positions;
    }

    private static int check(List<Entry> entries) {
        int hash = 0x811c9dc5;
        for (Entry entry : entries) {
            hash = (hash ^ entry.x()) * 0x01000193;
            hash = (hash ^ entry.z()) * 0x01000193;
            for (long mask : entry.update().masks()) hash = (hash ^ Long.hashCode(mask)) * 0x01000193;
            for (byte[] array : entry.update().arrays()) for (byte b : array) hash = (hash ^ (b & 0xff)) * 0x01000193;
        }
        return (hash ^ (hash >>> 16)) & 0xffff;
    }

    /** Integers as a zero flag, a sign, the number of bits and the bits, each with its own probability. */
    private static final class Numbers {
        private final Chance zero = new Chance(16000, 3), sign = new Chance(32768, 4);
        private final Chance[] longer = new Chance[32], bit = new Chance[32];

        Numbers() {
            for (int i = 0; i < 32; i++) {
                longer[i] = new Chance(32768, 3);
                bit[i] = new Chance(32768, 4);
            }
        }

        void write(RangeEncoder coder, int value) {
            zero.write(coder, value == 0);
            if (value == 0) return;
            sign.write(coder, value < 0);
            int magnitude = Math.abs(value), top = 31 - Integer.numberOfLeadingZeros(magnitude);
            for (int i = 0; i < top; i++) longer[i].write(coder, true);
            longer[top].write(coder, false);
            for (int i = top - 1; i >= 0; i--) bit[i].write(coder, (magnitude >>> i & 1) != 0);
        }

        int read(RangeDecoder coder) {
            if (zero.read(coder)) return 0;
            boolean negative = sign.read(coder);
            int top = 0;
            while (longer[top].read(coder)) if (++top > 30) throw new IllegalArgumentException("light number");
            int magnitude = 1;
            for (int i = top - 1; i >= 0; i--) magnitude = magnitude << 1 | (bit[i].read(coder) ? 1 : 0);
            return negative ? -magnitude : magnitude;
        }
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

    /** All probabilities of the light cells; encoder and decoder build the same ones and update them alike. */
    static final class Model {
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
