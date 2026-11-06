package net.solecraft.networkcompression.transport;

import io.netty.buffer.ByteBuf;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Objects;

/** Canonicalizes only the encoded heightmap-entry order of a chunk-with-light packet. */
public final class CanonicalChunkPacket {
    private static final int COORDINATE_BYTES = Integer.BYTES * 2;
    private static final int HEIGHTMAP_TYPE_COUNT = 6;

    private CanonicalChunkPacket() {
    }

    /**
     * Returns {@code packet} when its heightmaps are already ordered by type ID. Otherwise returns a
     * new buffer containing the same readable packet with only the encoded heightmap entries reordered.
     * Neither path changes or releases {@code packet}.
     *
     * @param packet complete readable packet, including its packet ID
     * @param chunkBodyOffset absolute index of the chunk X coordinate, immediately after the packet ID
     * @throws IllegalArgumentException if the heightmap header is malformed or truncated
     */
    public static ByteBuf normalize(ByteBuf packet, int chunkBodyOffset) {
        Objects.requireNonNull(packet, "packet");
        int readableStart = packet.readerIndex();
        int readableEnd = packet.writerIndex();
        if (chunkBodyOffset < readableStart || chunkBodyOffset > readableEnd - COORDINATE_BYTES) {
            throw invalid("chunk body offset is outside the readable packet");
        }

        int cursor = chunkBodyOffset + COORDINATE_BYTES;
        DecodedVarInt count = readVarInt(packet, cursor, readableEnd, "heightmap count");
        cursor = count.nextIndex();
        if (count.value() < 0 || count.value() > HEIGHTMAP_TYPE_COUNT) {
            throw invalid("heightmap count must be between 0 and " + HEIGHTMAP_TYPE_COUNT);
        }

        int entriesStart = cursor;
        Entry[] entries = new Entry[count.value()];
        boolean[] seenTypes = new boolean[HEIGHTMAP_TYPE_COUNT];
        boolean ordered = true;
        int previousType = -1;
        for (int i = 0; i < entries.length; i++) {
            int entryStart = cursor;
            DecodedVarInt type = readVarInt(packet, cursor, readableEnd, "heightmap type");
            cursor = type.nextIndex();
            if (type.value() < 0 || type.value() >= HEIGHTMAP_TYPE_COUNT) {
                throw invalid("heightmap type ID must be between 0 and " + (HEIGHTMAP_TYPE_COUNT - 1));
            }
            if (seenTypes[type.value()]) throw invalid("duplicate heightmap type ID " + type.value());
            seenTypes[type.value()] = true;

            DecodedVarInt length = readVarInt(packet, cursor, readableEnd, "heightmap long-array length");
            cursor = length.nextIndex();
            if (length.value() < 0) throw invalid("negative heightmap long-array length");
            long entryEnd = cursor + (long) length.value() * Long.BYTES;
            if (entryEnd > readableEnd) throw invalid("truncated heightmap long array");
            cursor = (int) entryEnd;

            entries[i] = new Entry(type.value(), entryStart, cursor);
            if (type.value() < previousType) ordered = false;
            previousType = type.value();
        }
        if (ordered) return packet;

        Arrays.sort(entries, Comparator.comparingInt(Entry::type));
        int readableBytes = readableEnd - readableStart;
        ByteBuf normalized = packet.alloc().buffer(readableBytes, readableBytes);
        try {
            normalized.writeBytes(packet, readableStart, entriesStart - readableStart);
            for (Entry entry : entries) {
                normalized.writeBytes(packet, entry.startIndex(), entry.endIndex() - entry.startIndex());
            }
            normalized.writeBytes(packet, cursor, readableEnd - cursor);
            return normalized;
        } catch (RuntimeException | Error failure) {
            normalized.release();
            throw failure;
        }
    }

    private static DecodedVarInt readVarInt(ByteBuf packet, int index, int limit, String field) {
        int value = 0;
        for (int byteIndex = 0; byteIndex < 5; byteIndex++) {
            if (index >= limit) throw invalid("truncated " + field);
            int current = packet.getUnsignedByte(index++);
            if (byteIndex == 4 && (current & 0xF0) != 0) throw invalid(field + " VarInt is too large");
            value |= (current & 0x7F) << (byteIndex * 7);
            if ((current & 0x80) == 0) return new DecodedVarInt(value, index);
        }
        throw invalid(field + " VarInt is too large");
    }

    private static IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException("Invalid chunk packet: " + message);
    }

    private record DecodedVarInt(int value, int nextIndex) {
    }

    private record Entry(int type, int startIndex, int endIndex) {
    }
}
