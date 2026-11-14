package net.solecraft.networkcompression.transport.wire;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.LinkedHashMap;

/**
 * Connection-local, byte-exact prediction for 1.21.11 entity-position-sync bodies.
 * The ordinary body is a nonnegative canonical VarInt entity ID followed by 57
 * bytes. A delta contains the ID, a VarLong changed-byte mask, then replacement
 * bytes in ascending bit order. No floating-point interpretation is performed.
 * Instances are owned by one connection/direction and are not thread-safe.
 */
public final class EntitySyncDeltaCodec {
    public static final int FIELD_BYTES = 57;
    public static final int MAX_ENTITIES = 4096;
    private static final long VALID_MASK = (1L << FIELD_BYTES) - 1;
    // Insertion order is part of the format: updates do not refresh eviction order.
    private final LinkedHashMap<Integer, byte[]> previous = new LinkedHashMap<>();

    /**
     * Returns a strictly smaller delta, or null to send the ordinary body.
     * Every supported ordinary body advances history, including null results.
     * Unsupported bodies leave history unchanged and must use the ordinary path.
     */
    public byte[] encode(byte[] fullBody) {
        return encode(fullBody, false);
    }

    /**
     * Production repeat-only mode. Sparse deltas remain available through
     * {@link #encode(byte[])} for experiments, but changed frames use ordinary
     * encoding to preserve the deployed Zstd stream's ability to match them.
     * Valid ordinary bodies always advance history, including changed frames.
     */
    public byte[] encodeRepeat(byte[] fullBody) {
        return encode(fullBody, true);
    }

    private byte[] encode(byte[] fullBody, boolean repeatOnly) {
        Header header = supported(fullBody);
        if (header == null) return null;
        byte[] fields = Arrays.copyOfRange(fullBody, header.end(), fullBody.length);
        byte[] baseline = previous.get(header.id());
        rememberFields(header.id(), fields);
        if (baseline == null) return null;
        long mask = 0;
        for (int i = 0; i < FIELD_BYTES; i++) {
            if (fields[i] != baseline[i]) mask |= 1L << i;
        }
        if (repeatOnly && mask != 0) return null;
        ByteArrayOutputStream out = new ByteArrayOutputStream(fullBody.length);
        out.write(fullBody, 0, header.end());
        writeMask(out, mask);
        for (int i = 0; i < FIELD_BYTES; i++) {
            if ((mask & (1L << i)) != 0) out.write(fields[i]);
        }
        return out.size() < fullBody.length ? out.toByteArray() : null;
    }

    /** Seeds history for an ordinary sync frame; unsupported bodies are ignored. */
    public void remember(byte[] fullBody) {
        Header header = supported(fullBody);
        if (header != null) {
            rememberFields(header.id(), Arrays.copyOfRange(fullBody, header.end(), fullBody.length));
        }
    }

    /** Reconstructs an ordinary body, rejecting malformed deltas before advancing history. */
    public byte[] decode(byte[] deltaBody) {
        if (deltaBody == null) throw invalid("null delta");
        Header header = readId(deltaBody);
        int cursor = header.end();
        long mask = 0;
        boolean complete = false;
        for (int group = 0; group < 9; group++) {
            if (cursor >= deltaBody.length) throw invalid("truncated changed-byte mask");
            int value = deltaBody[cursor++] & 0xff;
            if (group == 8 && (value & 0xfe) != 0) throw invalid("changed-byte mask overflow");
            mask |= (long) (value & 0x7f) << (group * 7);
            if ((value & 0x80) == 0) {
                if (group != 0 && value == 0) throw invalid("noncanonical changed-byte mask");
                complete = true;
                break;
            }
        }
        if (!complete || (mask & ~VALID_MASK) != 0) throw invalid("invalid changed-byte mask");
        if (deltaBody.length - cursor != Long.bitCount(mask)) throw invalid("changed-byte count mismatch");
        byte[] baseline = previous.get(header.id());
        if (baseline == null) throw invalid("missing entity baseline");
        byte[] fields = baseline.clone();
        for (int i = 0; i < FIELD_BYTES; i++) {
            if ((mask & (1L << i)) != 0) fields[i] = deltaBody[cursor++];
        }
        byte[] fullBody = new byte[header.end() + FIELD_BYTES];
        System.arraycopy(deltaBody, 0, fullBody, 0, header.end());
        System.arraycopy(fields, 0, fullBody, header.end(), FIELD_BYTES);
        rememberFields(header.id(), fields);
        return fullBody;
    }

    public void clear() { previous.clear(); }

    private void rememberFields(int entity, byte[] fields) {
        previous.put(entity, fields);
        if (previous.size() > MAX_ENTITIES) previous.remove(previous.keySet().iterator().next());
    }

    private static Header supported(byte[] body) {
        if (body == null || body.length < FIELD_BYTES + 1 || body.length > FIELD_BYTES + 5) return null;
        try {
            Header header = readId(body);
            return body.length - header.end() == FIELD_BYTES ? header : null;
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    private static Header readId(byte[] body) {
        int id = 0;
        for (int group = 0; group < 5; group++) {
            if (group >= body.length) throw invalid("truncated entity ID");
            int value = body[group] & 0xff;
            if (group == 4 && (value & 0xf8) != 0) throw invalid("entity ID overflow/negative");
            id |= (value & 0x7f) << (group * 7);
            if ((value & 0x80) == 0) {
                if (group != 0 && value == 0) throw invalid("noncanonical entity ID");
                return new Header(id, group + 1);
            }
        }
        throw invalid("entity ID overflow");
    }

    private static void writeMask(ByteArrayOutputStream out, long mask) {
        do {
            int value = (int) (mask & 0x7f);
            mask >>>= 7;
            out.write(mask == 0 ? value : value | 0x80);
        } while (mask != 0);
    }

    private static IllegalArgumentException invalid(String reason) {
        return new IllegalArgumentException("Invalid entity-sync delta: " + reason);
    }

    private record Header(int id, int end) {}
}
