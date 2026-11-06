package net.solecraft.networkcompression.transport;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import java.io.IOException;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.VarInt;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class CanonicalChunkPacketTest {
    private static final int PACKET_ID = 300;
    private static final int CHUNK_X = 0x12345678;
    private static final int CHUNK_Z = 0x89ABCDEF;
    private static final byte[] TAIL = {(byte) 0xFF, 0, 7, (byte) 0x80, 1, 2, 3, 4};

    @BeforeAll static void bootstrapMinecraftProtocol() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Bootstrap.validate();
    }

    @Test void differingValidOrdersNormalizeToIdenticalBytes() {
        EncodedPacket first = packet(0, 4, 1, 5);
        EncodedPacket second = packet(0, 5, 4, 1);
        ByteBuf normalizedFirst = null;
        ByteBuf normalizedSecond = null;
        try {
            normalizedFirst = CanonicalChunkPacket.normalize(first.buffer(), first.bodyOffset());
            normalizedSecond = CanonicalChunkPacket.normalize(second.buffer(), second.bodyOffset());
            assertNotSame(first.buffer(), normalizedFirst);
            assertNotSame(second.buffer(), normalizedSecond);
            assertArrayEquals(ByteBufUtil.getBytes(normalizedFirst), ByteBufUtil.getBytes(normalizedSecond));
        } finally {
            if (normalizedFirst != null && normalizedFirst != first.buffer()) normalizedFirst.release();
            if (normalizedSecond != null && normalizedSecond != second.buffer()) normalizedSecond.release();
            first.buffer().release();
            second.buffer().release();
        }
    }

    @Test void alreadyCanonicalPacketKeepsIdentityAndIndices() {
        EncodedPacket encoded = packet(3, 1, 4, 5);
        int readerIndex = encoded.buffer().readerIndex();
        int writerIndex = encoded.buffer().writerIndex();
        try {
            assertSame(encoded.buffer(), CanonicalChunkPacket.normalize(encoded.buffer(), encoded.bodyOffset()));
            assertEquals(readerIndex, encoded.buffer().readerIndex());
            assertEquals(writerIndex, encoded.buffer().writerIndex());
        } finally {
            encoded.buffer().release();
        }
    }

    @Test void changedPacketPreservesIdCoordinatesTailAndSourceIndices() {
        EncodedPacket encoded = packet(2, 4, 1);
        int sourceReaderIndex = encoded.buffer().readerIndex();
        int sourceWriterIndex = encoded.buffer().writerIndex();
        byte[] prefix = ByteBufUtil.getBytes(encoded.buffer(), sourceReaderIndex,
                encoded.bodyOffset() + Integer.BYTES * 2 - sourceReaderIndex);
        ByteBuf normalized = null;
        try {
            normalized = CanonicalChunkPacket.normalize(encoded.buffer(), encoded.bodyOffset());
            assertEquals(sourceReaderIndex, encoded.buffer().readerIndex());
            assertEquals(sourceWriterIndex, encoded.buffer().writerIndex());
            assertEquals(0, normalized.readerIndex());
            assertArrayEquals(prefix, ByteBufUtil.getBytes(normalized, 0, prefix.length));
            assertArrayEquals(TAIL, ByteBufUtil.getBytes(normalized,
                    normalized.writerIndex() - TAIL.length, TAIL.length));

            assertEquals(PACKET_ID, VarInt.read(normalized));
            assertEquals(CHUNK_X, normalized.readInt());
            assertEquals(CHUNK_Z, normalized.readInt());
        } finally {
            if (normalized != null && normalized != encoded.buffer()) normalized.release();
            encoded.buffer().release();
        }
    }

    @Test void rejectsOutOfBoundsTruncatedDuplicateAndInvalidEntriesWithoutMovingIndices() {
        EncodedPacket duplicate = packet(0, 1, 1);
        try {
            assertThrows(IllegalArgumentException.class,
                    () -> CanonicalChunkPacket.normalize(duplicate.buffer(), duplicate.bodyOffset()));
            assertEquals(0, duplicate.buffer().readerIndex());
        } finally {
            duplicate.buffer().release();
        }

        EncodedPacket invalidType = packet(0, 6);
        try {
            assertThrows(IllegalArgumentException.class,
                    () -> CanonicalChunkPacket.normalize(invalidType.buffer(), invalidType.bodyOffset()));
        } finally {
            invalidType.buffer().release();
        }

        ByteBuf excessiveCount = header();
        try {
            VarInt.write(excessiveCount, 7);
            assertThrows(IllegalArgumentException.class,
                    () -> CanonicalChunkPacket.normalize(excessiveCount, packetBodyOffset()));
        } finally {
            excessiveCount.release();
        }

        ByteBuf truncated = header();
        try {
            VarInt.write(truncated, 1);
            VarInt.write(truncated, 4);
            VarInt.write(truncated, 2);
            truncated.writeLong(1L);
            int readerIndex = truncated.readerIndex();
            int writerIndex = truncated.writerIndex();
            assertThrows(IllegalArgumentException.class,
                    () -> CanonicalChunkPacket.normalize(truncated, packetBodyOffset()));
            assertEquals(readerIndex, truncated.readerIndex());
            assertEquals(writerIndex, truncated.writerIndex());
        } finally {
            truncated.release();
        }

        ByteBuf truncatedCount = header();
        try {
            truncatedCount.writeByte(0x80);
            assertThrows(IllegalArgumentException.class,
                    () -> CanonicalChunkPacket.normalize(truncatedCount, packetBodyOffset()));
            assertThrows(IllegalArgumentException.class,
                    () -> CanonicalChunkPacket.normalize(truncatedCount, Integer.MAX_VALUE));
        } finally {
            truncatedCount.release();
        }

        ByteBuf negativeLength = header();
        try {
            VarInt.write(negativeLength, 1);
            VarInt.write(negativeLength, 1);
            VarInt.write(negativeLength, -1);
            assertThrows(IllegalArgumentException.class,
                    () -> CanonicalChunkPacket.normalize(negativeLength, packetBodyOffset()));
        } finally {
            negativeLength.release();
        }
    }

    @Test void normalizedActualFixtureRoundTripsThroughMinecraftCodec() throws IOException {
        byte[] fixture;
        try (var input = getClass().getResourceAsStream("/neb-light-bearing-chunk.fixture")) {
            fixture = input.readAllBytes();
        }
        ByteBuf source = Unpooled.buffer(fixture.length + 16);
        VarInt.write(source, PACKET_ID);
        int bodyOffset = source.writerIndex();
        source.writeBytes(fixture, 0, 8);
        VarInt.write(source, 2);
        VarInt.write(source, 4);
        VarInt.write(source, 0);
        VarInt.write(source, 1);
        VarInt.write(source, 0);
        source.writeBytes(fixture, 9, fixture.length - 9); // Replace the fixture's empty heightmap map.

        ByteBuf normalized = null;
        RegistryFriendlyByteBuf encoded = new RegistryFriendlyByteBuf(Unpooled.buffer(), RegistryAccess.EMPTY);
        try {
            normalized = CanonicalChunkPacket.normalize(source, bodyOffset);
            byte[] normalizedBody = ByteBufUtil.getBytes(normalized, bodyOffset,
                    normalized.writerIndex() - bodyOffset);
            RegistryFriendlyByteBuf input = new RegistryFriendlyByteBuf(
                    Unpooled.wrappedBuffer(normalizedBody), RegistryAccess.EMPTY);
            try {
                ClientboundLevelChunkWithLightPacket packet = ClientboundLevelChunkWithLightPacket.STREAM_CODEC.decode(input);
                assertEquals(0, input.readableBytes());
                ClientboundLevelChunkWithLightPacket.STREAM_CODEC.encode(encoded, packet);
                assertArrayEquals(normalizedBody, ByteBufUtil.getBytes(encoded));
            } finally {
                input.release();
            }
        } finally {
            encoded.release();
            if (normalized != null && normalized != source) normalized.release();
            source.release();
        }
    }

    private static EncodedPacket packet(int leadingBytes, int... types) {
        ByteBuf buffer = Unpooled.buffer();
        for (int i = 0; i < leadingBytes; i++) buffer.writeByte(0xA0 + i);
        buffer.readerIndex(leadingBytes);
        VarInt.write(buffer, PACKET_ID);
        int bodyOffset = buffer.writerIndex();
        buffer.writeInt(CHUNK_X);
        buffer.writeInt(CHUNK_Z);
        VarInt.write(buffer, types.length);
        for (int type : types) {
            VarInt.write(buffer, type);
            VarInt.write(buffer, 1);
            buffer.writeLong(0x0102030405060708L + type);
        }
        buffer.writeBytes(TAIL);
        return new EncodedPacket(buffer, bodyOffset);
    }

    private static ByteBuf header() {
        ByteBuf buffer = Unpooled.buffer();
        VarInt.write(buffer, PACKET_ID);
        buffer.writeInt(CHUNK_X);
        buffer.writeInt(CHUNK_Z);
        return buffer;
    }

    private static int packetBodyOffset() {
        return VarInt.getByteSize(PACKET_ID);
    }

    private record EncodedPacket(ByteBuf buffer, int bodyOffset) {
    }
}
