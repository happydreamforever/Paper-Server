package net.solecraft.networkcompression.chunkcodec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

class BlockBatchTest {
    private static Map<String, Integer> read(byte[] frame) {
        Map<String, Integer> changes = new HashMap<>();
        BlockBatch.read(frame, (x, y, z, place, state) -> assertNull(changes.put(x + "," + y + "," + z + ":" + place, state)));
        return changes;
    }

    @Test void changesComeOutAsTheyWentInAndOnlyTheLastStateOfABlock() {
        BlockBatch batch = new BlockBatch();
        Map<String, Integer> expected = new HashMap<>();
        Random random = new Random(3);
        for (int i = 0; i < 1500; i++) {
            int x = random.nextInt(5) - 2 + (i % 400 == 0 ? 1_875_000 : 0), y = random.nextInt(24) - 4, z = random.nextInt(5) - 1_875_000;
            int place = random.nextInt(4096), state = random.nextInt(3) * 9000;
            batch.put(BlockBatch.section(x, y, z), place, state);
            expected.put(x + "," + y + "," + z + ":" + place, state);
        }
        assertEquals(expected.size(), batch.size());
        assertEquals(expected, read(batch.take()));
        assertTrue(batch.isEmpty());
        assertNull(batch.take());
    }

    @Test void aRunOfOneStateCostsAboutTwoBytesABlock() {
        BlockBatch batch = new BlockBatch();
        for (int place = 100; place < 200; place++) batch.put(BlockBatch.section(10, 3, -7), place, 86);
        byte[] frame = batch.take();
        assertTrue(frame.length <= 12 + 100, "a run took " + frame.length + " bytes");
        assertEquals(100, read(frame).size());
    }

    @Test void waitingChangesCanBeForgotten() {
        BlockBatch batch = new BlockBatch();
        long here = BlockBatch.section(-3, 4, 8), above = BlockBatch.section(-3, 5, 8), beside = BlockBatch.section(-2, 4, 8);
        batch.put(here, 1, 5);
        batch.put(here, 2, 5);
        batch.put(above, 3, 5);
        batch.put(beside, 4, 5);
        batch.remove(here, 1);
        batch.remove(here, 1);
        batch.remove(beside, 99);
        assertEquals(3, batch.size());
        batch.removeChunk(-3, 8);
        assertEquals(Map.of("-2,4,8:4", 5), read(batch.take()));
    }

    @Test void damagedFramesAreRefusedWhole() {
        BlockBatch batch = new BlockBatch();
        batch.put(BlockBatch.section(1, 2, 3), 4095, 7);
        batch.put(BlockBatch.section(1, 2, 3), 0, 8);
        byte[] frame = batch.take();
        for (int length = 0; length < frame.length; length++) {
            byte[] cut = java.util.Arrays.copyOf(frame, length);
            assertThrows(IllegalArgumentException.class, () -> read(cut));
        }
        assertThrows(IllegalArgumentException.class, () -> read(java.util.Arrays.copyOf(frame, frame.length + 1)));
        // A place beyond the section.
        assertThrows(IllegalArgumentException.class, () -> read(new byte[] {1, 7, 1, 0, 0, 0, 1, (byte) 0x80, 0x20}));
        assertThrows(IllegalArgumentException.class, () -> read(new byte[] {0}));
    }
}
