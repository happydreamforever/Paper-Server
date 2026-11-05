package net.solecraft.networkcompression.transport;

import com.google.common.hash.*;
import io.netty.buffer.Unpooled;
import net.minecraft.network.FriendlyByteBuf;
import net.solecraft.networkcompression.transport.wire.*;
import org.junit.jupiter.api.Test;
import java.io.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class NebWireTest {
    @Test void statefulZstdRoundTripAcrossTwoHundredFrames() {
        try (var server = new NebCompression(); var client = new NebCompression()) {
            Random random = new Random(42);
            for (int i = 1; i <= 200; i++) {
                byte[] bytes = new byte[i * 127]; random.nextBytes(bytes);
                assertArrayEquals(bytes, client.decompress(server.compress(bytes), bytes.length));
                assertArrayEquals(bytes, server.decompress(client.compress(bytes), bytes.length));
            }
        }
    }
    @Test void streamHistoryCompressesRepeatedMovementSamples() {
        byte[] bytes = new byte[4096]; new Random(1).nextBytes(bytes);
        try (var sender = new NebCompression(); var receiver = new NebCompression()) {
            byte[] first = sender.compress(bytes); assertArrayEquals(bytes, receiver.decompress(first, bytes.length));
            byte[] second = sender.compress(bytes); assertArrayEquals(bytes, receiver.decompress(second, bytes.length));
            assertTrue(second.length < first.length / 10);
        }
    }
    @Test void excessiveDeclaredSizeCannotAllocateMemory() {
        try (var codec = new NebCompression()) {
            assertThrows(IllegalArgumentException.class, () -> codec.decompress(new byte[]{1}, Integer.MAX_VALUE));
            assertThrows(IllegalArgumentException.class, () -> codec.compress(new byte[NebCompression.MAX_RAW + 1]));
        }
    }
    @Test void corruptFrameAndWrongSizeFailClosed() {
        byte[] bytes = new byte[200]; Arrays.fill(bytes, (byte) 10);
        try (var sender = new NebCompression(); var receiver = new NebCompression()) {
            byte[] encoded = sender.compress(bytes);
            assertThrows(RuntimeException.class, () -> receiver.decompress(encoded, bytes.length + 1));
        }
    }
    @Test void indexesMatchPinnedUpstreamTableAndFallbackRoundTrips() {
        NebIndex index = new NebIndex(); FriendlyByteBuf bytes = new FriendlyByteBuf(Unpooled.buffer());
        try {
            assertEquals(174, NebIndex.VANILLA_PATHS.size());
            index.write(bytes, "minecraft:add_entity"); assertEquals(1, bytes.readVarInt()); assertEquals(2, bytes.readVarInt());
            for (String type : List.of("minecraft:client_tick_end", "neb:chunk_cache_update", "plugin:unknown")) index.write(bytes, type);
            assertEquals("minecraft:client_tick_end", index.read(bytes));
            assertEquals("neb:chunk_cache_update", index.read(bytes)); assertEquals("plugin:unknown", index.read(bytes));
            bytes.writeVarInt(9999); bytes.writeVarInt(0); assertThrows(RuntimeException.class, () -> index.read(bytes));
        } finally { bytes.release(); }
    }
    @Test void bloomFilterInteroperatesAndRejectsMaliciousAllocationHeader() throws Exception {
        BloomFilter<Long> bloom = BloomFilter.create(Funnels.longFunnel(), 16384, .01); bloom.put(123L);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(); bloom.writeTo(bytes);
        assertTrue(bytes.size() < 24576); assertTrue(NebPaperConnection.readBloom(bytes.toByteArray()).mightContain(123L));
        assertThrows(IOException.class, () -> NebPaperConnection.readBloom(new byte[]{1,7,127,-1,-1,-1}));
    }
    @Test void completeSnapshotHashChangesWithLightData() {
        byte[] body = {1,2,3,4}; byte[] changedLighting = body.clone(); changedLighting[3]++;
        assertNotEquals(NebPaperConnection.snapshotHash(body), NebPaperConnection.snapshotHash(changedLighting));
        assertEquals(-6961255196836397293L, NebPaperConnection.snapshotHash(body));
    }
}
