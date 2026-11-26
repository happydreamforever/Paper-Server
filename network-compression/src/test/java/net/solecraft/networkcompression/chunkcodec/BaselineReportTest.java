package net.solecraft.networkcompression.chunkcodec;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class BaselineReportTest {
    private static byte[] print(Random random, int mask) {
        byte[] out = new byte[ChunkCodecSupport.FINGERPRINT_HEAD + Integer.bitCount(mask)];
        random.nextBytes(out);
        out[2] = (byte) (mask >>> 16);
        out[3] = (byte) (mask >>> 8);
        out[4] = (byte) mask;
        return out;
    }

    private static long key(int x, int z) { return ((long) z << 32) | (x & 0xffffffffL); }

    private static void roundTrip(BaselineReport report) {
        BaselineReport read = BaselineReport.read(report.write());
        assertArrayEquals(report.wanted(), read.wanted());
        assertArrayEquals(report.held(), read.held());
        assertEquals(report.chunks().size(), read.chunks().size());
        for (int i = 0; i < report.chunks().size(); i++) {
            var a = report.chunks().get(i);
            var b = read.chunks().get(i);
            assertEquals(a.x(), b.x());
            assertEquals(a.z(), b.z());
            assertArrayEquals(a.fingerprint(), b.fingerprint());
        }
    }

    @Test void listsAndChunksRoundTrip() {
        Random random = new Random(7);
        List<BaselineReport.Chunk> chunks = new ArrayList<>();
        for (int i = 0; i < 600; i++) {
            // Mostly neighbours, with jumps, negative coordinates and the far world border.
            int x = i % 97 == 0 ? random.nextInt(3_750_000) - 1_875_000 : (i == 0 ? 0 : chunks.get(i - 1).x() + random.nextInt(17) - 8);
            int z = i % 97 == 0 ? random.nextInt(3_750_000) - 1_875_000 : (i == 0 ? 0 : chunks.get(i - 1).z() + random.nextInt(17) - 8);
            int mask = switch (i % 4) { case 0 -> (1 << random.nextInt(25)) - 1; case 1 -> random.nextInt(1 << 24); case 2 -> 0; default -> 0xFFFFFF; };
            chunks.add(new BaselineReport.Chunk(x, z, print(random, mask)));
        }
        roundTrip(new BaselineReport(new long[] {key(-5, 3), key(0, 0), key(200000, -200000)}, new long[] {key(0, 0)}, chunks));
        roundTrip(new BaselineReport(new long[0], new long[0], List.of()));
        roundTrip(new BaselineReport(null, null, chunks.subList(0, 3)));
        assertNull(BaselineReport.read(new BaselineReport(null, null, List.of()).write()).wanted());
    }

    @Test void aNeighbouringChunkCostsFiveBytesBeyondItsMixedSections() {
        Random random = new Random(8);
        List<BaselineReport.Chunk> column = new ArrayList<>();
        for (int z = 0; z < 13; z++) column.add(new BaselineReport.Chunk(40, 37 + z, print(random, 0xFF)));
        int bytes = new BaselineReport(null, null, column).write().length;
        assertTrue(bytes <= 2 + 3 + 13 * (1 + 2 + 1 + 1 + 8), "a column took " + bytes + " bytes");
    }

    @Test void malformedReportsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> BaselineReport.read(new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> BaselineReport.read(new byte[] {2, 0}));
        assertThrows(IllegalArgumentException.class, () -> BaselineReport.read(new byte[] {1, 65}));
        assertThrows(IllegalArgumentException.class, () -> BaselineReport.read(new byte[] {0, 1, 0x77, 0, 0, 0}));
        assertThrows(IllegalArgumentException.class, () -> BaselineReport.read(new byte[] {0, 1, -1, 0, 0, 0, 0, 26}));
        assertThrows(IllegalArgumentException.class, () -> BaselineReport.read(new byte[] {0, 1, -1, 0, 0, 0, 0, 24}));
        assertThrows(IllegalArgumentException.class, () -> BaselineReport.read(new byte[] {0, 0, 5}));
    }
}
