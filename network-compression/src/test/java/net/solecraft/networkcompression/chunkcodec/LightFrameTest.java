package net.solecraft.networkcompression.chunkcodec;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.Test;

class LightFrameTest {
    private static long key(int x, int z) { return ((long) z << 32) | (x & 0xffffffffL); }

    private static void apply(Map<Integer, byte[]> held, LightFrame.Update update) {
        int array = 0;
        for (int kind = 0; kind < 2; kind++) for (int bit = 0; bit < 64; bit++) {
            if ((update.masks()[2 + kind] >>> bit & 1) != 0) held.remove(kind * 64 + bit);
            if ((update.masks()[kind] >>> bit & 1) != 0) held.put(kind * 64 + bit, update.arrays()[array++]);
        }
    }

    /** What the client mod keeps: per chunk the arrays last received, by kind * 64 + bit. */
    private static final class Client {
        final Map<Long, Map<Integer, byte[]>> held = new HashMap<>();
        final LightFrame.Receiver receiver = new LightFrame.Receiver();
        int read(byte[] frame) {
            List<LightFrame.Entry> entries = receiver.read(frame, (x, z) -> (kind, bit) -> held.getOrDefault(key(x, z), Map.of()).get(kind * 64 + bit));
            for (var entry : entries) apply(held.computeIfAbsent(key(entry.x(), entry.z()), k -> new HashMap<>()), entry.update());
            return entries.size();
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

    /** A chunk both ends know, as after its chunk packet. */
    private static void send(LightState server, Client client, int x, int z, Map<Integer, byte[]> light) {
        server.chunk(key(x, z), chunkBody(light));
        Map<Integer, byte[]> copy = new HashMap<>();
        light.forEach((k, v) -> copy.put(k, v.clone()));
        client.held.put(key(x, z), copy);
    }

    private static byte[] data(Map<Integer, byte[]> changes, long emptySky, long emptyBlock) {
        long[] masks = {0, 0, emptySky, emptyBlock};
        List<byte[]> arrays = new ArrayList<>();
        new TreeMap<>(changes).forEach((k, array) -> { masks[k / 64] |= 1L << (k % 64); arrays.add(array); });
        return LightFrame.writeVanilla(new LightFrame.Update(masks, arrays.toArray(new byte[0][])));
    }

    private static void assertSameLight(Map<Integer, byte[]> expected, Map<Integer, byte[]> actual, String where) {
        assertEquals(expected.keySet(), actual.keySet(), where);
        expected.forEach((k, v) -> assertArrayEquals(v, actual.get(k), where + " " + k));
    }

    @Test void aClientRebuildsEveryBatchExactly() {
        Random random = new Random(7);
        LightState server = new LightState();
        Client client = new Client();
        int[][] chunks = {{0, 0}, {1, 0}, {-3, 7}, {1875000, -1875000}, {-1, -1}};
        List<Map<Integer, byte[]>> truth = new ArrayList<>();
        for (int[] chunk : chunks) {
            Map<Integer, byte[]> light = new HashMap<>();
            for (int bit = 3; bit < 9; bit++) light.put(bit, filled(bit < 5 ? 0 : 0xFF));
            light.put(64 + 4, withTorch(filled(0), 8, 8, 8, 12));
            truth.add(light);
            send(server, client, chunk[0], chunk[1], light);
        }
        long vanilla = 0, coded = 0;
        for (int round = 0; round < 150; round++) {
            for (int update = 0, updates = 1 + random.nextInt(5); update < updates; update++) {
                int which = random.nextInt(chunks.length);
                Map<Integer, byte[]> light = truth.get(which), changes = new HashMap<>();
                long[] empty = new long[2];
                for (int kind = 0; kind < 2; kind++) for (int bit = 0; bit < 12; bit++) {
                    if (random.nextInt(8) != 0) continue;
                    int choice = random.nextInt(10), k = kind * 64 + bit;
                    if (choice == 0) { empty[kind] |= 1L << bit; light.remove(k); continue; }
                    byte[] array = light.getOrDefault(k, filled(0)).clone();
                    if (choice == 1) random.nextBytes(array);
                    else if (choice == 2) array = filled(random.nextInt(256));
                    else if (choice < 7) array = withTorch(array, random.nextInt(16), random.nextInt(16), random.nextInt(16), 1 + random.nextInt(14));
                    else if (choice == 7) for (int i = 0; i < 40; i++) set(array, random.nextInt(16), random.nextInt(16), random.nextInt(16), random.nextInt(16));
                    changes.put(k, array);
                    light.put(k, array);
                }
                byte[] data = data(changes, empty[0], empty[1]);
                assertTrue(server.add(key(chunks[which][0], chunks[which][1]), data));
                vanilla += data.length;
            }
            byte[] frame = server.take();
            client.read(frame);
            coded += frame.length;
            for (int i = 0; i < chunks.length; i++) assertSameLight(truth.get(i), client.held.get(key(chunks[i][0], chunks[i][1])), "round " + round);
        }
        assertNull(server.take());
        assertTrue(coded < vanilla / 2, coded + " of " + vanilla);
    }

    @Test void unchangedAndSlightlyChangedArraysAreSmall() {
        byte[] sky = withTorch(filled(0), 5, 5, 5, 14), changed = withTorch(sky, 10, 9, 8, 7);
        LightState server = new LightState();
        Client client = new Client();
        send(server, client, 40, -12, Map.of(4, sky));
        byte[] data = data(Map.of(4, sky), 0, 0);
        assertTrue(server.add(key(40, -12), data));
        client.read(server.take());
        byte[] same = null;
        for (int i = 0; i < 8; i++) {
            server.add(key(40, -12), data);
            same = server.take();
            client.read(same);
        }
        assertTrue(same.length <= 12, "unchanged, once the probabilities have adapted: " + same.length);
        server.add(key(40, -12), data(Map.of(4, changed), 0, 0));
        byte[] delta = server.take();
        // A few hundred changed cells take about a tenth of the array.
        assertTrue(delta.length < 200, "a small light source: " + delta.length);
        client.read(delta);
        assertArrayEquals(changed, client.held.get(key(40, -12)).get(4));
    }

    @Test void updatesOfOneChunkMergeAndANewerChunkPacketReplacesThem() {
        byte[] first = withTorch(filled(0), 3, 3, 3, 9), second = withTorch(filled(0), 9, 9, 9, 9);
        LightState server = new LightState();
        Client client = new Client();
        send(server, client, 2, 3, Map.of(4, filled(0), 5, filled(0)));
        server.add(key(2, 3), data(Map.of(4, first), 1 << 5, 0));
        server.add(key(2, 3), data(Map.of(5, second), 1 << 4, 0));
        assertEquals(1, client.read(server.take()));
        assertSameLight(Map.of(5, second), client.held.get(key(2, 3)), "merged");
        server.add(key(2, 3), data(Map.of(5, first), 0, 0));
        send(server, client, 2, 3, Map.of(4, second));
        assertNull(server.take(), "the chunk packet carries newer light");
        server.add(key(2, 3), data(Map.of(4, first), 0, 0));
        server.forget(key(2, 3));
        assertFalse(server.isWaiting());
    }

    @Test void farChunksWaitLongerSoThatLightChangingAgainGoesOnce() {
        byte[] first = withTorch(filled(0), 3, 3, 3, 9), second = withTorch(filled(0), 9, 9, 9, 9), third = withTorch(filled(0), 5, 5, 5, 12);
        LightState server = new LightState();
        Client client = new Client();
        send(server, client, 0, 0, Map.of(4, filled(0)));
        send(server, client, 9, 0, Map.of(4, filled(0)));
        long second1 = 1_000_000_000L;
        // Chunk 0,0 is near (no wait), chunk 9,0 far (4 s).
        java.util.function.LongUnaryOperator wait = position -> (int) position == 0 ? 0 : 4 * second1;
        server.add(key(0, 0), data(Map.of(4, first), 0, 0), 0);
        server.add(key(9, 0), data(Map.of(4, first), 0, 0), 0);
        assertEquals(1, client.read(server.takeDue(second1 / 2, wait)), "only the near chunk");
        assertNull(server.takeDue(second1 / 2, wait));
        assertTrue(server.isWaiting());
        server.add(key(9, 0), data(Map.of(4, second), 0, 0), second1);
        server.add(key(9, 0), data(Map.of(4, third), 0, 0), 2 * second1);
        assertNull(server.takeDue(3 * second1, wait));
        assertEquals(1, client.read(server.takeDue(4 * second1, wait)), "three updates of the far chunk, sent as one");
        assertSameLight(Map.of(4, third), client.held.get(key(9, 0)), "the last light");
        assertSameLight(Map.of(4, first), client.held.get(key(0, 0)), "near");
        assertFalse(server.isWaiting());
        // An update that goes to the client as it is replaces what still waits for that section.
        server.add(key(9, 0), data(Map.of(4, first), 0, 0), 5 * second1);
        server.sentAsIs(key(9, 0), data(Map.of(4, second), 0, 0));
        assertFalse(server.isWaiting());
        server.add(key(9, 0), data(Map.of(4, second), 0, 0), 6 * second1);
        byte[] same = server.takeDue(20 * second1, wait);
        assertTrue(same.length < 40, "the client already holds that light: " + same.length);
    }

    @Test void aLostBaseIsReportedAndLaterBatchesWaitForAFreshOne() {
        byte[] base = withTorch(filled(0), 5, 5, 5, 14), next = withTorch(base, 12, 12, 12, 6);
        LightState server = new LightState();
        Client client = new Client();
        send(server, client, 1, 1, Map.of(64 + 2, base));
        send(server, client, 8, 1, Map.of(64 + 2, base));
        server.add(key(1, 1), data(Map.of(64 + 2, base), 0, 0));
        client.read(server.take());
        client.held.get(key(1, 1)).put(64 + 2, withTorch(base, 1, 1, 1, 3));
        server.add(key(1, 1), data(Map.of(64 + 2, next), 0, 0));
        byte[] broken = server.take();
        assertThrows(IllegalArgumentException.class, () -> client.read(broken));
        assertArrayEquals(new int[] {1, 1}, LightFrame.positions(broken)[0]);
        // What follows builds on the lost batch: refused, but its chunks can still be named.
        server.add(key(8, 1), data(Map.of(64 + 2, next), 0, 0));
        byte[] after = server.take();
        assertThrows(IllegalArgumentException.class, () -> client.read(after));
        assertArrayEquals(new int[] {8, 1}, LightFrame.positions(after)[0]);
        // The server starts afresh and sends both chunks again.
        server.restart();
        send(server, client, 1, 1, Map.of(64 + 2, next));
        send(server, client, 8, 1, Map.of(64 + 2, next));
        server.add(key(8, 1), data(Map.of(64 + 2, base), 0, 0));
        client.read(server.take());
        assertArrayEquals(base, client.held.get(key(8, 1)).get(64 + 2));
        assertThrows(IllegalArgumentException.class, () -> new LightFrame.Receiver().read(new byte[2], (x, z) -> (k, b) -> null));
    }

    @Test void unknownChunksAreLeftAloneAndAFullBatchIsDueAtOnce() {
        LightState server = new LightState();
        byte[] data = LightFrame.writeVanilla(update(1 << 1, 0, 0, 0, filled(3)));
        assertFalse(server.add(9, data));
        server.chunk(9, chunkBody(Map.of(1, filled(3))));
        assertTrue(server.add(9, data));
        assertFalse(server.isFull());
        for (int i = 10; i < 80; i++) {
            server.chunk(i, chunkBody(Map.of(1, filled(3))));
            server.add(i, data);
        }
        assertTrue(server.isFull());
        assertNotNull(server.take());
        assertFalse(server.isFull());
        server.forget(9);
        assertFalse(server.add(9, data));
    }

    @Test void packingKeepsEveryByte() {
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
