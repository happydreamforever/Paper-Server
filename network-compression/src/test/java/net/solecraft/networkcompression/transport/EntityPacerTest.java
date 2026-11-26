package net.solecraft.networkcompression.transport;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class EntityPacerTest {
    private final EntityPacer pacer = new EntityPacer();
    private final List<EntityPacer.Packet> first = new ArrayList<>();

    private static byte[] add(int id, double x, double z) {
        return ByteBuffer.allocate(1 + 16 + 1 + 24 + 4).put((byte) id).put(new byte[16]).put((byte) 3)
            .putDouble(x).putDouble(70).putDouble(z).put(new byte[4]).array();
    }

    private static byte[] move(int id, int dx, int dy, int dz) {
        return ByteBuffer.allocate(8).put((byte) id).putShort((short) dx).putShort((short) dy).putShort((short) dz).put((byte) 1).array();
    }

    private static byte[] turn(int id, int yaw) { return new byte[] {(byte) id, (byte) yaw, 5, 0}; }

    private boolean offer(String type, byte[] body, long now) { return pacer.take("minecraft:" + type, body, 0, 0, now, true, first); }

    @Test void nearEntitiesAreUntouched() {
        offer("add_entity", add(7, 10, -20), 0);
        assertFalse(offer("move_entity_pos", move(7, 100, 0, 0), 0));
        assertTrue(first.isEmpty());
        assertFalse(offer("move_entity_pos", move(9, 100, 0, 0), 0)); // never seen
    }

    @Test void farMovesAreAddedUpAndSentTogether() {
        offer("add_entity", add(7, 40, 0), 0);
        assertTrue(offer("move_entity_pos", move(7, 100, -5, 3), 0));
        assertTrue(offer("move_entity_rot", turn(7, 30), 1));
        assertTrue(offer("rotate_head", new byte[] {7, 11}, 2));
        assertTrue(offer("rotate_head", new byte[] {7, 12}, 3));
        assertTrue(offer("move_entity_pos", move(7, 200, 6, -4), 4));
        assertTrue(first.isEmpty());
        assertTrue(pacer.due(EntityPacer.INTERVAL_NANOS - 1).isEmpty());
        var due = pacer.due(EntityPacer.INTERVAL_NANOS);
        assertEquals(List.of("minecraft:move_entity_pos_rot", "minecraft:rotate_head"), due.stream().map(EntityPacer.Packet::type).toList());
        assertArrayEquals(new byte[] {7, 1, 44, 0, 1, -1, -1, 30, 5, 1}, due.get(0).body()); // on ground as the last move said
        assertArrayEquals(new byte[] {7, 12}, due.get(1).body());
        assertFalse(pacer.isWaiting());
    }

    @Test void anotherPacketAboutTheEntitySendsItsMovementFirst() {
        offer("add_entity", add(7, 40, 0), 0);
        offer("add_entity", add(8, -90, 0), 0);
        offer("move_entity_pos", move(7, 1, 0, 0), 0);
        offer("move_entity_pos", move(8, 2, 0, 0), 0);
        assertFalse(offer("set_entity_data", new byte[] {7, -1}, 1));
        assertEquals(1, first.size());
        assertEquals(7, first.get(0).body()[0]);
        first.clear();
        assertFalse(offer("set_passengers", new byte[] {1, 1, 2}, 1));
        assertEquals(8, first.get(0).body()[0]);
    }

    @Test void anEntityThatComesNearCatchesUpAtOnceAndARemovedOneIsDropped() {
        offer("add_entity", add(7, 25, 0), 0);
        assertTrue(offer("move_entity_pos", move(7, 100, 0, 0), 0));
        assertFalse(offer("move_entity_pos", move(7, -8192, 0, 0), 1)); // two blocks closer
        assertEquals(1, first.size());
        first.clear();
        offer("add_entity", add(8, 90, 0), 0);
        offer("move_entity_pos", move(8, 5, 0, 0), 0);
        offer("remove_entities", new byte[] {1, 8}, 1);
        assertTrue(first.isEmpty());
        assertFalse(pacer.isWaiting());
    }

    @Test void inABundleNothingIsGathered() {
        offer("add_entity", add(7, 40, 0), 0);
        offer("move_entity_pos", move(7, 100, 0, 0), 0);
        assertFalse(pacer.take("minecraft:move_entity_pos", move(7, 100, 0, 0), 0, 0, 1, false, first));
        assertEquals(1, first.size(), "what was gathered goes before the bundled move");
        assertFalse(pacer.isWaiting());
    }

    @Test void movesTooLargeForOnePacketAreSplit() {
        offer("add_entity", add(7, 400, 0), 0);
        offer("move_entity_pos", move(7, 30000, 0, 0), 0);
        assertTrue(offer("move_entity_pos", move(7, 30000, 0, 0), 1));
        assertEquals(1, first.size());
        assertEquals(1, pacer.due(Long.MAX_VALUE).size());
    }
}
