package net.solecraft.networkcompression.transport;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Sends the movement of far entities less often. Beyond {@link #FAR} blocks from the player, the packets that
 * move or turn an entity are gathered for up to {@link #INTERVAL_NANOS} and sent as one of each kind: relative
 * moves added up, everything else the latest. Any other packet about that entity sends what was gathered first,
 * so nothing overtakes a movement. Packet bodies are those of 1.21.11 without the packet id. Not thread-safe:
 * the connection's event loop owns it.
 */
final class EntityPacer {
    static final double FAR = 24;
    static final long INTERVAL_NANOS = 400_000_000L;
    private static final int MAX_ENTITIES = 4096;

    record Packet(String type, byte[] body) {}

    private static final class Entity {
        double x, z;
        long since;
        boolean waiting, moved, turned, onGround;
        int dx, dy, dz;
        byte yaw, pitch;
        byte[] head, motion;
    }

    /** The packet types worth showing to {@link #take}. */
    private static final java.util.Set<String> CONCERNS = java.util.Set.of("minecraft:add_entity", "minecraft:entity_position_sync",
        "minecraft:teleport_entity", "minecraft:move_entity_pos", "minecraft:move_entity_pos_rot", "minecraft:move_entity_rot",
        "minecraft:rotate_head", "minecraft:set_entity_motion", "minecraft:remove_entities", "minecraft:animate", "minecraft:set_entity_data",
        "minecraft:set_equipment", "minecraft:update_attributes", "minecraft:update_mob_effect", "minecraft:remove_mob_effect",
        "minecraft:hurt_animation", "minecraft:set_passengers", "minecraft:entity_event", "minecraft:damage_event", "minecraft:set_entity_link",
        "minecraft:take_item_entity", "minecraft:move_minecart_along_track", "minecraft:projectile_power", "minecraft:set_camera",
        "minecraft:respawn", "minecraft:login", "minecraft:start_configuration");

    static boolean concerns(String type) { return CONCERNS.contains(type); }

    private final Map<Integer, Entity> entities = new HashMap<>();
    private final List<Integer> waiting = new ArrayList<>();

    /**
     * Looks at one outbound packet. True when it was taken into the entity's gathered movement and must not be
     * sent (never when {@code mayGather} is false, as inside a bundle); {@code first} receives gathered packets
     * that have to be sent before this one goes.
     */
    boolean take(String type, byte[] body, double playerX, double playerZ, long now, boolean mayGather, List<Packet> first) {
        switch (type) {
            case "minecraft:add_entity" -> {
                int[] at = {0};
                int id = varint(body, at);
                send(id, first);
                at[0] += 16; // the entity's UUID
                varint(body, at); // its type
                if (body.length >= at[0] + 24 && (entities.size() < MAX_ENTITIES || entities.containsKey(id))) {
                    Entity entity = new Entity();
                    ByteBuffer in = ByteBuffer.wrap(body, at[0], 24);
                    entity.x = in.getDouble();
                    in.getDouble();
                    entity.z = in.getDouble();
                    entities.put(id, entity);
                }
            }
            case "minecraft:entity_position_sync", "minecraft:teleport_entity" -> {
                int[] at = {0};
                int id = varint(body, at);
                send(id, first);
                Entity entity = entities.get(id);
                if (entity != null && body.length >= at[0] + 24) {
                    ByteBuffer in = ByteBuffer.wrap(body, at[0], 24);
                    double x = in.getDouble();
                    in.getDouble();
                    double z = in.getDouble();
                    // A relative teleport (flags follow) would give wrong numbers; those entities are rare and merely paced wrongly.
                    entity.x = x;
                    entity.z = z;
                }
            }
            case "minecraft:move_entity_pos", "minecraft:move_entity_pos_rot", "minecraft:move_entity_rot",
                 "minecraft:rotate_head", "minecraft:set_entity_motion" -> {
                int[] at = {0};
                int id = varint(body, at);
                Entity entity = entities.get(id);
                if (entity == null) return false;
                boolean moves = type.startsWith("minecraft:move_entity_pos"), turns = type.endsWith("_rot");
                int dx = 0, dy = 0, dz = 0;
                if (moves) {
                    if (body.length != at[0] + (turns ? 9 : 7)) return false;
                    ByteBuffer in = ByteBuffer.wrap(body, at[0], 6);
                    dx = in.getShort();
                    dy = in.getShort();
                    dz = in.getShort();
                    at[0] += 6;
                    entity.x += dx / 4096.0;
                    entity.z += dz / 4096.0;
                } else if (turns && body.length != at[0] + 3) return false;
                if (!mayGather || Math.max(Math.abs(entity.x - playerX), Math.abs(entity.z - playerZ)) <= FAR) {
                    send(id, first);
                    return false;
                }
                // The sum of the moves must still fit one packet.
                if (moves && entity.moved && (!fits(entity.dx + dx) || !fits(entity.dy + dy) || !fits(entity.dz + dz))) send(id, first);
                if (!entity.waiting) {
                    entity.waiting = true;
                    entity.since = now;
                    waiting.add(id);
                }
                if (moves) {
                    entity.dx += dx;
                    entity.dy += dy;
                    entity.dz += dz;
                    entity.moved = true;
                }
                if (turns) {
                    entity.yaw = body[at[0]];
                    entity.pitch = body[at[0] + 1];
                    entity.turned = true;
                }
                if (moves || turns) entity.onGround = body[body.length - 1] != 0;
                if (type.equals("minecraft:rotate_head")) entity.head = body;
                if (type.equals("minecraft:set_entity_motion")) entity.motion = body;
                return true;
            }
            case "minecraft:remove_entities" -> {
                int[] at = {0};
                for (int n = varint(body, at); n > 0 && at[0] < body.length; n--) {
                    int id = varint(body, at);
                    entities.remove(id);
                    waiting.remove(Integer.valueOf(id));
                }
            }
            case "minecraft:animate", "minecraft:set_entity_data", "minecraft:set_equipment", "minecraft:update_attributes",
                 "minecraft:update_mob_effect", "minecraft:remove_mob_effect", "minecraft:hurt_animation" -> send(varint(body, new int[] {0}), first);
            // These name entities in other ways; they are rare enough to send everything first.
            case "minecraft:set_passengers", "minecraft:entity_event", "minecraft:damage_event", "minecraft:set_entity_link",
                 "minecraft:take_item_entity", "minecraft:move_minecart_along_track", "minecraft:projectile_power", "minecraft:set_camera" -> sendAll(first);
            case "minecraft:respawn", "minecraft:login", "minecraft:start_configuration" -> clear();
            default -> { }
        }
        return false;
    }

    /** Gathered packets whose time is up. */
    List<Packet> due(long now) {
        List<Packet> out = new ArrayList<>();
        while (!waiting.isEmpty()) {
            int id = waiting.get(0);
            if (now - entities.get(id).since < INTERVAL_NANOS) break;
            send(id, out);
        }
        return out;
    }

    boolean isWaiting() { return !waiting.isEmpty(); }

    void sendAll(List<Packet> out) {
        while (!waiting.isEmpty()) send(waiting.get(0), out);
    }

    void clear() {
        entities.clear();
        waiting.clear();
    }

    private void send(int id, List<Packet> out) {
        Entity entity = entities.get(id);
        if (entity == null || !entity.waiting) return;
        if (entity.moved || entity.turned) {
            byte[] key = encode(id);
            ByteBuffer body = ByteBuffer.allocate(key.length + (entity.moved ? 6 : 0) + (entity.turned ? 2 : 0) + 1);
            body.put(key);
            if (entity.moved) body.putShort((short) entity.dx).putShort((short) entity.dy).putShort((short) entity.dz);
            if (entity.turned) body.put(entity.yaw).put(entity.pitch);
            body.put((byte) (entity.onGround ? 1 : 0));
            String type = entity.moved ? entity.turned ? "minecraft:move_entity_pos_rot" : "minecraft:move_entity_pos" : "minecraft:move_entity_rot";
            out.add(new Packet(type, body.array()));
        }
        if (entity.head != null) out.add(new Packet("minecraft:rotate_head", entity.head));
        if (entity.motion != null) out.add(new Packet("minecraft:set_entity_motion", entity.motion));
        entity.waiting = entity.moved = entity.turned = false;
        entity.dx = entity.dy = entity.dz = 0;
        entity.head = entity.motion = null;
        waiting.remove(Integer.valueOf(id));
    }

    private static boolean fits(int delta) { return delta >= Short.MIN_VALUE && delta <= Short.MAX_VALUE; }

    private static int varint(byte[] body, int[] at) {
        int value = 0;
        for (int shift = 0; shift < 35 && at[0] < body.length; shift += 7) {
            byte b = body[at[0]++];
            value |= (b & 0x7F) << shift;
            if (b >= 0) return value;
        }
        throw new IllegalArgumentException("truncated entity packet");
    }

    private static byte[] encode(int value) {
        byte[] out = new byte[5];
        int n = 0;
        while ((value & ~0x7F) != 0) {
            out[n++] = (byte) (value & 0x7F | 0x80);
            value >>>= 7;
        }
        out[n++] = (byte) value;
        return java.util.Arrays.copyOf(out, n);
    }
}
