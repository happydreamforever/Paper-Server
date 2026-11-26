package net.solecraft.networkcompression.chunkcodec;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.Test;

class LightFrameTest {
    /** What the client mod keeps: the arrays last received, by kind * 64 + bit. */
    private static final class Client {
        final Map<Integer, byte[]> held = new HashMap<>();
        LightFrame.Held view() { return (kind, bit) -> held.get(kind * 64 + bit); }
        void apply(LightFrame.Update update) {
            int array = 0;
            for (int kind = 0; kind < 2; kind++) for (int bit = 0; bit < 64; bit++) {
                if ((update.masks()[2 + kind] >>> bit & 1) != 0) held.remove(kind * 64 + bit);
                if ((update.masks()[kind] >>> bit & 1) != 0) held.put(kind * 64 + bit, update.arrays()[array++]);
            }
        }
    }

    private static byte[] filled(int value) { byte[] a = new byte[LightFrame.ARRAY_BYTES]; Arrays.fill(a, (byte) value); return a; }

    private static void set(byte[] array, int x, int y, int z, int value) {
        int at = (y << 8) | (z << 4) | x, shift = (at & 1) * 4;
        array[at >> 1] = (byte) ((array[at >> 1] & ~(15 << shift)) | (value << shift));
    }

    /** A torch-like blob of light spreading from one cell. */
    private static byte[] withTorch(byte[] base, int cx, int cy, int cz, int strength) {
        byte[] out = base.clone();
        for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
            int level = strength - Math.abs(x - cx) - Math.abs(y - cy) - Math.abs(z - cz);
            if (level > 0) set(out, x, y, z, level);
        }
        return out;
    }

    private static byte[] chunkBody(Map<Integer, byte[]> light) {
        ChunkBodyCodec.Out out = new ChunkBodyCodec.Out();
        out.varint(0);            // heightmaps
        out.varint(0);            // sections
        out.varint(0);            // block entities
        long[] masks = new long[4];
        List<byte[]> arrays = new ArrayList<>();
        new TreeMap<>(light).forEach((key, array) -> { masks[key / 64] |= 1L << (key % 64); arrays.add(array); });
        byte[] data = LightFrame.writeVanilla(new LightFrame.Update(masks, arrays.toArray(new byte[0][])));
        out.bytes(data, 0, data.length);
        return out.toArray();
    }

    private static LightFrame.Update update(long sky, long block, long emptySky, long emptyBlock, byte[]... arrays) {
        return new LightFrame.Update(new long[] {sky, block, emptySky, emptyBlock}, arrays);
    }

    @Test void aClientRebuildsEveryUpdateExactly() {
        Random random = new Random(7);
        Map<Integer, byte[]> light = new HashMap<>();
        for (int bit = 3; bit < 9; bit++) light.put(bit, filled(bit < 5 ? 0 : 0xFF));
        light.put(64 + 4, withTorch(filled(0), 8, 8, 8, 12));
        LightState server = new LightState();
        Client client = new Client();
        server.chunk(1, chunkBody(light));
        light.forEach((k, v) -> client.held.put(k, v.clone()));
        long vanilla = 0, coded = 0;
        for (int round = 0; round < 300; round++) {
            long[] masks = new long[4];
            List<byte[]> arrays = new ArrayList<>();
            for (int kind = 0; kind < 2; kind++) for (int bit = 0; bit < 12; bit++) {
                if (random.nextInt(8) != 0) continue;
                int choice = random.nextInt(10), key = kind * 64 + bit;
                if (choice == 0) { masks[2 + kind] |= 1L << bit; light.remove(key); continue; }
                byte[] array = light.getOrDefault(key, filled(0)).clone();
                if (choice == 1) random.nextBytes(array);
                else if (choice == 2) array = filled(random.nextInt(256));
                else if (choice < 7) array = withTorch(array, random.nextInt(16), random.nextInt(16), random.nextInt(16), 1 + random.nextInt(14));
                else if (choice == 7) for (int i = 0; i < 40; i++) set(array, random.nextInt(16), random.nextInt(16), random.nextInt(16), random.nextInt(16));
                masks[kind] |= 1L << bit;
                light.put(key, array);
                arrays.add(array);
            }
            byte[] data = LightFrame.writeVanilla(new LightFrame.Update(masks, arrays.toArray(new byte[0][])));
            byte[] frame = server.update(1, data);
            assertNotNull(frame);
            LightFrame.Update rebuilt = LightFrame.decode(frame, client.view());
            assertArrayEquals(data, LightFrame.writeVanilla(rebuilt), "round " + round);
            client.apply(rebuilt);
            vanilla += data.length; coded += frame.length;
        }
        assertTrue(coded < vanilla / 2, coded + " of " + vanilla);
    }

    @Test void unchangedAndSlightlyChangedArraysAreSmall() {
        byte[] sky = withTorch(filled(0), 5, 5, 5, 14), changed = withTorch(sky, 10, 9, 8, 7);
        Client client = new Client();
        client.held.put(4, sky);
        byte[] same = LightFrame.encode(update(1 << 4, 0, 0, 0, sky), client.view());
        assertTrue(same.length <= 8, "unchanged: " + same.length);
        byte[] delta = LightFrame.encode(update(1 << 4, 0, 0, 0, changed), client.view());
        // A few hundred changed cells take about a tenth of the array.
        assertTrue(delta.length < 200, "a small light source: " + delta.length);
        assertArrayEquals(changed, LightFrame.decode(delta, client.view()).arrays()[0]);
        assertTrue(LightFrame.encode(update(0, 0, 0, 0), client.view()).length <= 4);
    }

    @Test void aMissingOrDifferentBaseIsReportedNotGuessed() {
        byte[] base = withTorch(filled(0), 5, 5, 5, 14), next = withTorch(base, 12, 12, 12, 6);
        Client sender = new Client(), receiver = new Client();
        sender.held.put(64 + 2, base);
        byte[] frame = LightFrame.encode(update(0, 1 << 2, 0, 0, next), sender.view());
        assertThrows(IllegalArgumentException.class, () -> LightFrame.decode(frame, receiver.view()));
        receiver.held.put(64 + 2, withTorch(base, 1, 1, 1, 3));
        assertThrows(IllegalArgumentException.class, () -> LightFrame.decode(frame, receiver.view()));
        assertThrows(IllegalArgumentException.class, () -> LightFrame.decode(new byte[1], receiver.view()));
    }

    @Test void unknownChunksAreLeftAloneAndPackingKeepsEveryByte() {
        LightState server = new LightState();
        byte[] data = LightFrame.writeVanilla(update(1 << 1, 0, 0, 0, filled(3)));
        assertNull(server.update(9, data));
        server.chunk(9, chunkBody(Map.of(1, filled(3))));
        assertNotNull(server.update(9, data));
        server.forget(9);
        assertNull(server.update(9, data));
        Random random = new Random(3);
        byte[] noise = new byte[LightFrame.ARRAY_BYTES];
        random.nextBytes(noise);
        byte[] runs = filled(0);
        Arrays.fill(runs, 100, 900, (byte) -1);
        for (byte[] array : new byte[][] {filled(0), filled(255), runs, noise, withTorch(filled(0), 8, 8, 8, 15)}) {
            assertArrayEquals(array, LightState.unpack(LightState.pack(array)));
        }
        assertEquals(1, LightState.pack(filled(7)).length);
    }
}
