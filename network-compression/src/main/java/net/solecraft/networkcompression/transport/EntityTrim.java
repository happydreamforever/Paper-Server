package net.solecraft.networkcompression.transport;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;

/**
 * Leaves out of entity movement what a client cannot show, so that the stream compresses better. Server only: the
 * packets stay ordinary 1.21.11 packets (bodies without the packet id).
 * <ul>
 * <li>{@code entity_position_sync}: the client reads the position, the rotation and the on-ground flag, never the
 * velocity (24 of 57 bytes, different every time). The velocity is zeroed, the position is put on the 1/4096 block
 * grid every later move is counted on anyway, and the rotation gets the 1/256 turn every other rotation packet
 * has.</li>
 * <li>{@code move_entity_pos} and {@code move_entity_pos_rot}: steps are rounded to {@link #STEP}/4096 block and the
 * remainder is carried into the next step, so an entity is never shown more than half a step (4 mm) from where it
 * is. A move that rounds to nothing is not sent; more than a third of all moves are that small.</li>
 * </ul>
 * Not thread-safe: the connection's event loop owns it.
 */
final class EntityTrim {
    /** Moves are sent in multiples of this many 1/4096 blocks (1/128 block). */
    static final int STEP = 32;
    private static final int SYNC_FIELDS = 57, TELEPORT_FIELDS = 61, MAX_ENTITIES = 4096;

    /** By entity: what its moves so far were rounded by, per axis, in 1/4096 blocks. */
    private final Map<Integer, int[]> carry = new HashMap<>();
    long syncs, moves, movesLeftOut;

    /** The body to send in place of {@code body}; null when the packet need not be sent at all. */
    byte[] apply(String type, byte[] body) {
        try {
            return switch (type) {
                case "minecraft:entity_position_sync" -> sync(body);
                case "minecraft:move_entity_pos" -> move(body, 7);
                case "minecraft:move_entity_pos_rot" -> move(body, 9);
                case "minecraft:teleport_entity" -> { teleported(body); yield body; }
                case "minecraft:remove_entities" -> { removed(body); yield body; }
                default -> body;
            };
        } catch (RuntimeException unusual) {
            return body; // an unforeseen form of a packet goes as it is
        }
    }

    void clear() { carry.clear(); }

    private byte[] sync(byte[] body) {
        int[] at = {0};
        int id = varint(body, at);
        if (body.length - at[0] != SYNC_FIELDS) return body;
        ByteBuffer in = ByteBuffer.wrap(body, at[0], SYNC_FIELDS);
        double x = in.getDouble(), y = in.getDouble(), z = in.getDouble();
        in.position(in.position() + 24); // the velocity
        float yaw = in.getFloat(), pitch = in.getFloat();
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z) || !Float.isFinite(yaw) || !Float.isFinite(pitch)) return body;
        // The client now stands where the server counts from: nothing is left to carry.
        carry.remove(id);
        byte[] out = body.clone();
        ByteBuffer.wrap(out, at[0], SYNC_FIELDS).putDouble(grid(x)).putDouble(grid(y)).putDouble(grid(z))
            .putDouble(0).putDouble(0).putDouble(0).putFloat(turn(yaw)).putFloat(turn(pitch));
        syncs++;
        return out;
    }

    /** The position as every relative move counts it (vanilla's VecDeltaCodec). */
    static double grid(double value) { return Math.round(value * 4096.0) / 4096.0; }

    /** The rotation as a move packet would carry it (vanilla's packDegrees and unpackDegrees). */
    static float turn(float degrees) { return (byte) Math.floor(degrees * 256.0F / 360.0F) * 360 / 256.0F; }

    private byte[] move(byte[] body, int fields) {
        int[] at = {0};
        int id = varint(body, at);
        if (body.length - at[0] != fields) return body;
        if (carry.size() >= MAX_ENTITIES && !carry.containsKey(id)) carry.clear(); // at most half a step each is lost
        int[] rest = carry.computeIfAbsent(id, ignored -> new int[3]);
        ByteBuffer in = ByteBuffer.wrap(body, at[0], 6);
        byte[] out = body.clone();
        ByteBuffer steps = ByteBuffer.wrap(out, at[0], 6);
        boolean any = false;
        for (int axis = 0; axis < 3; axis++) {
            int wanted = in.getShort() + rest[axis];
            int sent = Math.floorDiv(wanted + STEP / 2, STEP) * STEP;
            if (sent > Short.MAX_VALUE) sent -= STEP;
            if (sent < Short.MIN_VALUE) sent += STEP;
            rest[axis] = wanted - sent;
            steps.putShort((short) sent);
            any |= sent != 0;
        }
        moves++;
        // A move without a turn says nothing else: the on-ground flag changes with a position sync.
        if (!any && fields == 7) { movesLeftOut++; return null; }
        return out;
    }

    /** An absolute teleport puts the client where the server counts from; a relative one keeps what was carried. */
    private void teleported(byte[] body) {
        int[] at = {0};
        int id = varint(body, at);
        int[] rest = carry.get(id);
        if (rest == null) return;
        if (body.length - at[0] != TELEPORT_FIELDS) { carry.remove(id); return; }
        int relative = ByteBuffer.wrap(body, at[0] + 56, 4).getInt();
        for (int axis = 0; axis < 3; axis++) if ((relative & 1 << axis) == 0) rest[axis] = 0;
    }

    private void removed(byte[] body) {
        int[] at = {0};
        for (int n = varint(body, at); n > 0 && at[0] < body.length; n--) carry.remove(varint(body, at));
    }

    private static int varint(byte[] body, int[] at) {
        int value = 0;
        for (int shift = 0; shift < 35 && at[0] < body.length; shift += 7) {
            byte b = body[at[0]++];
            value |= (b & 0x7F) << shift;
            if (b >= 0) return value;
        }
        throw new IllegalArgumentException("truncated entity packet");
    }
}
