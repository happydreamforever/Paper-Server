package net.solecraft.networkcompression.transport.wire;

import java.nio.ByteBuffer;

/**
 * Compact form of the client's movement packets. Positions are rounded to 1/2^20 block (half a millionth
 * of a block off at most, well inside the 1e-5 slack of the server's collision check) and rotations to
 * 1/64 degree, then written as the difference from where steady motion would have led. The same class is
 * used by the client to write and by the server to read; each side keeps its own state, which stays equal
 * because the frames arrive in order.
 * <p>
 * Frame: one byte (bit 0 position, bit 1 rotation, bit 2 on ground, bit 3 horizontal collision), then
 * zigzag variable-length differences for the present values.
 */
public final class MoveCodec {
    /** The frame kind inside an aggregate's field namespace. */
    public static final int FIELD_KIND = 3;
    private static final double POSITION_SCALE = 1 << 20;
    private static final double ROTATION_SCALE = 64;
    private static final double POSITION_LIMIT = 4.0e7, ROTATION_LIMIT = 1.0e7;
    /** Above this speed per packet (blocks) the position jumped: the old step predicts nothing. */
    private static final long JUMP = 32L << 20;
    private static final int POSITION = 1, ROTATION = 2;

    private final long[] last = new long[3], previous = new long[3];
    private long lastYaw, lastPitch;

    /** A movement packet in its vanilla form: whether it holds a position and a rotation, and its body. */
    public record Move(boolean position, boolean rotation, byte[] body) {}

    /** Body length of the vanilla packet: doubles x, y, z; floats yaw, pitch; one flags byte. */
    private static int length(boolean position, boolean rotation) { return (position ? 24 : 0) + (rotation ? 8 : 0) + 1; }

    /** The compact frame, or null (state unchanged) when the packet cannot be written this way. */
    public byte[] encode(boolean position, boolean rotation, byte[] body) {
        if (body.length != length(position, rotation)) return null;
        ByteBuffer in = ByteBuffer.wrap(body);
        double[] xyz = new double[3];
        float yaw = 0, pitch = 0;
        if (position) for (int axis = 0; axis < 3; axis++) {
            xyz[axis] = in.getDouble();
            if (!(Math.abs(xyz[axis]) <= POSITION_LIMIT)) return null;
        }
        if (rotation) {
            yaw = in.getFloat();
            pitch = in.getFloat();
            if (!(Math.abs(yaw) <= ROTATION_LIMIT) || !(Math.abs(pitch) <= ROTATION_LIMIT)) return null;
        }
        int flags = in.get() & 0xFF;
        if (flags > 3) return null;
        byte[] out = new byte[1 + 3 * 10 + 2 * 10];
        out[0] = (byte) ((position ? POSITION : 0) | (rotation ? ROTATION : 0) | flags << 2);
        int at = 1;
        if (position) for (int axis = 0; axis < 3; axis++) {
            long value = Math.round(xyz[axis] * POSITION_SCALE);
            at = write(out, at, value - predict(axis));
            previous[axis] = last[axis];
            last[axis] = value;
        }
        if (rotation) {
            long y = Math.round(yaw * ROTATION_SCALE), p = Math.round(pitch * ROTATION_SCALE);
            at = write(out, at, y - lastYaw);
            at = write(out, at, p - lastPitch);
            lastYaw = y;
            lastPitch = p;
        }
        return java.util.Arrays.copyOf(out, at);
    }

    /** The vanilla packet for a compact frame; throws IllegalArgumentException on malformed input. */
    public Move decode(byte[] frame) {
        if (frame.length < 1) throw new IllegalArgumentException("empty movement frame");
        int head = frame[0] & 0xFF;
        if (head > 15) throw new IllegalArgumentException("movement frame flags");
        boolean position = (head & POSITION) != 0, rotation = (head & ROTATION) != 0;
        ByteBuffer out = ByteBuffer.allocate(length(position, rotation));
        int[] at = {1};
        long[] values = new long[3];
        if (position) for (int axis = 0; axis < 3; axis++) {
            values[axis] = predict(axis) + read(frame, at);
            if (Math.abs(values[axis]) > (long) (POSITION_LIMIT * POSITION_SCALE)) throw new IllegalArgumentException("position out of range");
        }
        long yaw = lastYaw, pitch = lastPitch;
        if (rotation) {
            yaw += read(frame, at);
            pitch += read(frame, at);
            long limit = (long) (ROTATION_LIMIT * ROTATION_SCALE);
            if (Math.abs(yaw) > limit || Math.abs(pitch) > limit) throw new IllegalArgumentException("rotation out of range");
        }
        if (at[0] != frame.length) throw new IllegalArgumentException("trailing movement bytes");
        if (position) for (int axis = 0; axis < 3; axis++) {
            out.putDouble(values[axis] / POSITION_SCALE);
            previous[axis] = last[axis];
            last[axis] = values[axis];
        }
        if (rotation) {
            out.putFloat((float) (yaw / ROTATION_SCALE));
            out.putFloat((float) (pitch / ROTATION_SCALE));
            lastYaw = yaw;
            lastPitch = pitch;
        }
        out.put((byte) (head >> 2));
        return new Move(position, rotation, out.array());
    }

    private long predict(int axis) {
        long step = last[axis] - previous[axis];
        return Math.abs(step) < JUMP ? last[axis] + step : last[axis];
    }

    private static int write(byte[] out, int at, long value) {
        long zigzag = (value << 1) ^ (value >> 63);
        while ((zigzag & ~0x7FL) != 0) {
            out[at++] = (byte) (zigzag & 0x7F | 0x80);
            zigzag >>>= 7;
        }
        out[at++] = (byte) zigzag;
        return at;
    }

    private static long read(byte[] frame, int[] at) {
        long zigzag = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            if (at[0] >= frame.length) throw new IllegalArgumentException("truncated movement frame");
            int b = frame[at[0]++];
            zigzag |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return (zigzag >>> 1) ^ -(zigzag & 1);
        }
        throw new IllegalArgumentException("movement value too long");
    }
}
