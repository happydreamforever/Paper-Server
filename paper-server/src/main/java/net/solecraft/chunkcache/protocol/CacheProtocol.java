package net.solecraft.chunkcache.protocol;

import java.io.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** Shared client/server wire contract. No Minecraft or Netty dependencies. */
public final class CacheProtocol {
    public static final String CHANNEL = "solecraft:chunk_cache_v2";
    public static final int VERSION = 2;
    public static final int CONTEXT = 1, INVENTORY = 2, READY = 3, FULL = 4,
        REFERENCE = 5, ACK = 6, MISS = 7, DISABLE = 8;
    public static final int DIGEST_BYTES = 32;
    public static final int MAX_BATCH = 128;
    public static final int MAX_ENTRIES = 4096;
    public static final int MAX_BODY = 900 * 1024;
    public static final int MAX_CONTROL = 8192;
    public static final int HEADER = 10;
    private static final int MAGIC = 0x53434332;

    public record Entry(int x, int z, String hash) {
        public Entry {
            if (hash == null || !hash.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("Invalid SHA-256 digest");
            }
        }
        public long position() { return positionOf(x, z); }
    }
    public record Context(String namespace, String dimension, int centerX, int centerZ, int radius) {
        public Context {
            if (namespace == null || namespace.length() > 256 || dimension == null || dimension.length() > 256
                || radius < 0 || radius > 32) throw new IllegalArgumentException("Invalid cache context");
        }
    }
    public record Frame(int type, long session, byte[] data) {}
    @FunctionalInterface public interface Writer { void write(DataOutputStream out) throws IOException; }

    private CacheProtocol() {}
    public static long positionOf(int x, int z) { return ((long) z << 32) | (x & 0xffffffffL); }
    public static String hash(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
    public static byte[] frame(int type, long session, Writer writer) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeByte(VERSION); out.writeByte(type); out.writeLong(session); writer.write(out);
            byte[] result = bytes.toByteArray();
            if (result.length > (type == FULL ? MAX_BODY + 128 : MAX_CONTROL)) {
                throw new IllegalArgumentException("Cache frame too large");
            }
            return result;
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }
    public static Frame decode(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length < HEADER || bytes.length > MAX_BODY + 128) throw new IOException("Bad frame size");
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
        if (in.readUnsignedByte() != VERSION) throw new IOException("Unsupported cache protocol");
        int type = in.readUnsignedByte(); long session = in.readLong();
        if (type < CONTEXT || type > DISABLE || (type != FULL && bytes.length > MAX_CONTROL)) throw new IOException("Bad frame type/size");
        return new Frame(type, session, in.readAllBytes());
    }
    public static DataInputStream input(Frame frame) { return new DataInputStream(new ByteArrayInputStream(frame.data())); }
    public static void end(DataInputStream in) throws IOException { if (in.available() != 0) throw new IOException("Trailing cache bytes"); }
    public static void writeContext(DataOutputStream out, Context context) throws IOException {
        out.writeInt(MAGIC); out.writeUTF(context.namespace()); out.writeUTF(context.dimension());
        out.writeInt(context.centerX()); out.writeInt(context.centerZ()); out.writeByte(context.radius());
    }
    public static Context readContext(DataInputStream in) throws IOException {
        if (in.readInt() != MAGIC) throw new IOException("Bad context magic");
        try {
            Context context = new Context(in.readUTF(), in.readUTF(), in.readInt(), in.readInt(), in.readUnsignedByte());
            end(in); return context;
        } catch (IllegalArgumentException e) { throw new IOException(e); }
    }
    public static void writeEntry(DataOutputStream out, Entry entry) throws IOException {
        out.writeInt(entry.x()); out.writeInt(entry.z()); out.write(HexFormat.of().parseHex(entry.hash()));
    }
    public static Entry readEntry(DataInputStream in) throws IOException {
        int x = in.readInt(), z = in.readInt(); byte[] hash = in.readNBytes(DIGEST_BYTES);
        if (hash.length != DIGEST_BYTES) throw new EOFException();
        return new Entry(x, z, HexFormat.of().formatHex(hash));
    }
    public static void writeEntries(DataOutputStream out, List<Entry> entries) throws IOException {
        if (entries.size() > MAX_BATCH) throw new IllegalArgumentException("Too many cache entries");
        out.writeShort(entries.size());
        for (Entry entry : entries) writeEntry(out, entry);
    }
    public static List<Entry> readEntries(DataInputStream in) throws IOException {
        int count = in.readUnsignedShort();
        if (count > MAX_BATCH || in.available() != count * 40) throw new IOException("Invalid entry batch");
        List<Entry> entries = new ArrayList<>(count);
        for (int i = 0; i < count; i++) entries.add(readEntry(in));
        return entries;
    }
    public static void writeBody(DataOutputStream out, Entry entry, byte[] body) throws IOException {
        if (body.length > MAX_BODY) throw new IllegalArgumentException("Chunk too large");
        writeEntry(out, entry); out.writeInt(body.length); out.write(body);
    }
    public static byte[] readBody(DataInputStream in, Entry entry) throws IOException {
        int size = in.readInt();
        if (size <= 0 || size > MAX_BODY || size != in.available()) throw new IOException("Invalid chunk size");
        byte[] body = in.readNBytes(size);
        if (!hash(body).equals(entry.hash())) throw new IOException("Chunk digest mismatch");
        return body;
    }
}
