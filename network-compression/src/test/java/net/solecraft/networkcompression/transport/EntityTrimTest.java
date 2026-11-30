package net.solecraft.networkcompression.transport;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;

class EntityTrimTest {
    private final EntityTrim trim = new EntityTrim();

    private static byte[] sync(int id, double x, double y, double z, float yaw, float pitch) {
        return ByteBuffer.allocate(58).put((byte) id).putDouble(x).putDouble(y).putDouble(z)
            .putDouble(0.0784).putDouble(-0.31).putDouble(1e-9).putFloat(yaw).putFloat(pitch).put((byte) 1).array();
    }

    private static byte[] move(int id, int dx, int dy, int dz) {
        return ByteBuffer.allocate(8).put((byte) id).putShort((short) dx).putShort((short) dy).putShort((short) dz).put((byte) 1).array();
    }

    private static byte[] moveAndTurn(int id, int dx, int dy, int dz) {
        return ByteBuffer.allocate(10).put((byte) id).putShort((short) dx).putShort((short) dy).putShort((short) dz)
            .put((byte) 40).put((byte) 3).put((byte) 1).array();
    }

    private static int[] steps(byte[] body) {
        ByteBuffer in = ByteBuffer.wrap(body, 1, 6);
        return new int[] {in.getShort(), in.getShort(), in.getShort()};
    }

    @Test void aPositionSyncKeepsWhatTheClientReadsAndLosesTheRest() {
        double x = 123.456789, y = 64.0, z = -987.654321;
        byte[] sent = trim.apply("minecraft:entity_position_sync", sync(7, x, y, z, 37.3f, -100.2f));
        ByteBuffer in = ByteBuffer.wrap(sent);
        assertEquals(7, in.get());
        double sx = in.getDouble(), sy = in.getDouble(), sz = in.getDouble();
        // The same place on the grid every later relative move is counted from, so the client ends up where it would have.
        assertEquals(Math.round(x * 4096), Math.round(sx * 4096));
        assertEquals(Math.round(z * 4096), Math.round(sz * 4096));
        assertEquals(sx, Math.round(x * 4096) / 4096.0);
        assertEquals(64.0, sy);
        assertTrue(Math.abs(sx - x) <= 0.5 / 4096 && Math.abs(sz - z) <= 0.5 / 4096);
        assertEquals(0.0, in.getDouble()); assertEquals(0.0, in.getDouble()); assertEquals(0.0, in.getDouble());
        // The rotation a move packet would have carried: 1/256 turn.
        float yaw = in.getFloat(), pitch = in.getFloat();
        assertEquals((byte) Math.floor(37.3f * 256 / 360) * 360 / 256f, yaw);
        assertTrue(Math.abs(yaw - 37.3f) < 360 / 256f && Math.abs(pitch + 100.2f) < 360 / 256f);
        assertEquals(1, in.get());
        // What is sent twice is the same twice, whatever the velocity was.
        assertArrayEquals(sent, trim.apply("minecraft:entity_position_sync", sent));
    }

    @Test void anUnusualSyncGoesAsItIs() {
        byte[] nan = sync(7, Double.NaN, 1, 2, 0, 0), odd = new byte[] {7, 1, 2, 3};
        assertSame(nan, trim.apply("minecraft:entity_position_sync", nan));
        assertSame(odd, trim.apply("minecraft:entity_position_sync", odd));
        assertSame(odd, trim.apply("minecraft:move_entity_pos", odd));
        byte[] other = {1, 2, 3};
        assertSame(other, trim.apply("minecraft:set_entity_data", other));
    }

    @Test void movesAreRoundedAndTheRemainderIsCarriedSoNothingDrifts() {
        int sentX = 0, sentZ = 0, realX = 0, realZ = 0, leftOut = 0;
        java.util.Random random = new java.util.Random(5);
        for (int i = 0; i < 2000; i++) {
            int dx = random.nextInt(41) - 20, dz = random.nextInt(900) - 300;
            realX += dx; realZ += dz;
            byte[] sent = trim.apply("minecraft:move_entity_pos", move(9, dx, 0, dz));
            if (sent == null) { leftOut++; continue; }
            int[] steps = steps(sent);
            assertEquals(0, steps[0] % EntityTrim.STEP);
            assertEquals(0, steps[2] % EntityTrim.STEP);
            assertEquals(0, steps[1]);
            sentX += steps[0]; sentZ += steps[2];
            assertTrue(Math.abs(realX - sentX) <= EntityTrim.STEP / 2 && Math.abs(realZ - sentZ) <= EntityTrim.STEP / 2,
                "never more than half a step from the real place");
        }
        assertEquals(leftOut, trim.movesLeftOut);
        assertEquals(2000, trim.moves);
    }

    @Test void aMoveTooSmallToShowIsNotSentUntilItAddsUp() {
        assertNull(trim.apply("minecraft:move_entity_pos", move(9, 5, 0, -6)));
        assertNull(trim.apply("minecraft:move_entity_pos", move(9, 5, 0, -6)));
        assertNull(trim.apply("minecraft:move_entity_pos", move(9, 5, 0, -3)));
        assertArrayEquals(new int[] {32, 0, 0}, steps(trim.apply("minecraft:move_entity_pos", move(9, 5, 0, 0)))); // 20 in all
        assertArrayEquals(new int[] {0, 0, -32}, steps(trim.apply("minecraft:move_entity_pos", move(9, 0, 0, -2)))); // -17 in all
        // A move with a turn is always sent, for the turn.
        byte[] turned = trim.apply("minecraft:move_entity_pos_rot", moveAndTurn(9, 1, 0, -1));
        assertArrayEquals(new int[] {0, 0, 0}, steps(turned));
        assertEquals(40, turned[7]);
        // Another entity has a remainder of its own.
        assertNull(trim.apply("minecraft:move_entity_pos", move(10, 15, 0, 0)));
    }

    @Test void aSyncOrAnAbsoluteTeleportStartsAfreshAndTheLargestStepsStillFit() {
        assertNull(trim.apply("minecraft:move_entity_pos", move(9, 15, 0, 15)));
        trim.apply("minecraft:entity_position_sync", sync(9, 1, 2, 3, 0, 0));
        assertNull(trim.apply("minecraft:move_entity_pos", move(9, 15, 0, 15)), "15 again, not 30");
        // A teleport that is relative in x only keeps what x was rounded by.
        byte[] teleport = ByteBuffer.allocate(62).put((byte) 9).put(new byte[56]).putInt(1).put((byte) 0).array();
        assertSame(teleport, trim.apply("minecraft:teleport_entity", teleport));
        assertArrayEquals(new int[] {32, 0, 0}, steps(trim.apply("minecraft:move_entity_pos", move(9, 5, 0, 5)))); // x 20, z 5
        assertArrayEquals(new int[] {32736, 0, -32768}, steps(trim.apply("minecraft:move_entity_pos", move(11, 32767, 0, -32768))));
        trim.apply("minecraft:remove_entities", new byte[] {1, 11});
        assertNull(trim.apply("minecraft:move_entity_pos", move(11, 15, 0, 0)), "the removed entity's remainder is gone");
    }
}
