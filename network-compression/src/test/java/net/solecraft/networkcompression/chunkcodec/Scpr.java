package net.solecraft.networkcompression.chunkcodec;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Reads chunk bodies out of SCPR packet recordings (offline benchmark data). */
final class Scpr {
    private Scpr() {}

    /** Unique chunks (by position) of every file; each body excludes packet id and X/Z. */
    static Map<Long, byte[]> chunkBodies(List<Path> files) throws IOException {
        Map<Long, byte[]> unique = new LinkedHashMap<>();
        for (Path file : files) {
            try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file), 1 << 16))) {
                byte[] magic = in.readNBytes(4);
                if (!Arrays.equals(magic, "SCPR".getBytes()) || in.readInt() != 1) continue;
                while (true) {
                    int length;
                    try { length = in.readInt(); } catch (EOFException end) { break; }
                    byte[] record = in.readNBytes(length);
                    if (record.length != length) break;
                    DataInputStream r = new DataInputStream(new ByteArrayInputStream(record));
                    r.readLong();
                    String view = r.readUTF(), direction = r.readUTF(), kind = r.readUTF();
                    int size = r.readInt();
                    if (!view.equals("original_packet_with_id") || !direction.equals("s2c") || !kind.equals("minecraft:level_chunk_with_light")) continue;
                    byte[] packet = r.readNBytes(size);
                    int p = 0;
                    while ((packet[p++] & 0x80) != 0) { /* packet id */ }
                    int x = ((packet[p] & 0xFF) << 24) | ((packet[p + 1] & 0xFF) << 16) | ((packet[p + 2] & 0xFF) << 8) | (packet[p + 3] & 0xFF);
                    int z = ((packet[p + 4] & 0xFF) << 24) | ((packet[p + 5] & 0xFF) << 16) | ((packet[p + 6] & 0xFF) << 8) | (packet[p + 7] & 0xFF);
                    unique.putIfAbsent(((long) z << 32) | (x & 0xffffffffL), Arrays.copyOfRange(packet, p + 8, packet.length));
                }
            }
        }
        return unique;
    }
}
