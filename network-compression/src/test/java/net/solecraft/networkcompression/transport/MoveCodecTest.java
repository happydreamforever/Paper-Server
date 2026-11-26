package net.solecraft.networkcompression.transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.util.Random;
import net.solecraft.networkcompression.transport.wire.MoveCodec;
import org.junit.jupiter.api.Test;

class MoveCodecTest {
    private static byte[] vanilla(double[] xyz, float[] rotation, int flags) {
        ByteBuffer body = ByteBuffer.allocate((xyz == null ? 0 : 24) + (rotation == null ? 0 : 8) + 1);
        if (xyz != null) for (double v : xyz) body.putDouble(v);
        if (rotation != null) for (float v : rotation) body.putFloat(v);
        return body.put((byte) flags).array();
    }

    private static int roundTrip(MoveCodec writer, MoveCodec reader, double[] xyz, float[] rotation, int flags) {
        byte[] frame = writer.encode(xyz != null, rotation != null, vanilla(xyz, rotation, flags));
        MoveCodec.Move move = reader.decode(frame);
        assertEquals(xyz != null, move.position());
        assertEquals(rotation != null, move.rotation());
        ByteBuffer body = ByteBuffer.wrap(move.body());
        if (xyz != null) for (double v : xyz) assertEquals(v, body.getDouble(), 5e-7);
        if (rotation != null) for (float v : rotation) assertEquals(v, body.getFloat(), 1.0 / 128 + 1e-4);
        assertEquals(flags, body.get());
        return frame.length;
    }

    @Test void walkingJumpingTeleportingAndTurningRoundTrip() {
        MoveCodec writer = new MoveCodec(), reader = new MoveCodec();
        Random random = new Random(1);
        double x = 700.5, y = 64, z = -1_234_567.25, vy = 0;
        float yaw = -90, pitch = 12;
        for (int tick = 0; tick < 2000; tick++) {
            x += 0.2158;
            z += Math.sin(tick / 40.0) * 0.05;
            if (tick % 60 == 0) vy = 0.42;
            y = Math.max(64, y + vy);
            vy = (vy - 0.08) * 0.98;
            if (tick == 900) { x = -30_000_000.0 + 12.3; y = -64; z = 29_999_000.7; }
            yaw += (random.nextFloat() - 0.5f) * 20;
            pitch = Math.max(-90, Math.min(90, pitch + (random.nextFloat() - 0.5f) * 5));
            double[] position = tick % 7 == 3 ? null : new double[] {x, y, z};
            float[] rotation = tick % 3 == 0 ? new float[] {yaw, pitch} : null;
            roundTrip(writer, reader, position, rotation, tick % 4);
        }
    }

    @Test void steadyMotionTakesAFewBytes() {
        MoveCodec writer = new MoveCodec(), reader = new MoveCodec();
        int total = 0;
        for (int tick = 0; tick < 200; tick++) {
            int bytes = roundTrip(writer, reader, new double[] {700.5 + tick * 0.2158203125, 110, 700.5}, null, 0);
            if (tick >= 2) total += bytes;
        }
        assertTrue(total <= 198 * 4, "steady frames averaged " + total / 198.0 + " bytes");
    }

    @Test void unusualPacketsAreLeftToVanilla() {
        MoveCodec writer = new MoveCodec(), reader = new MoveCodec();
        assertNull(writer.encode(true, false, vanilla(new double[] {Double.NaN, 0, 0}, null, 0)));
        assertNull(writer.encode(true, false, vanilla(new double[] {5e7, 0, 0}, null, 0)));
        assertNull(writer.encode(false, true, vanilla(null, new float[] {Float.POSITIVE_INFINITY, 0}, 0)));
        assertNull(writer.encode(false, false, vanilla(null, null, 4)));
        assertNull(writer.encode(true, false, new byte[3]));
        // A refused packet leaves both ends in step.
        roundTrip(writer, reader, new double[] {1, 2, 3}, new float[] {4, 5}, 3);
    }

    @Test void malformedFramesAreRejected() {
        MoveCodec reader = new MoveCodec();
        assertThrows(IllegalArgumentException.class, () -> reader.decode(new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> reader.decode(new byte[] {16}));
        assertThrows(IllegalArgumentException.class, () -> reader.decode(new byte[] {1, 0}));
        assertThrows(IllegalArgumentException.class, () -> reader.decode(new byte[] {0, 0}));
        byte[] huge = {1, -1, -1, -1, -1, -1, -1, -1, -1, 0x7F, 0, 0};
        assertThrows(IllegalArgumentException.class, () -> reader.decode(huge));
    }
}
