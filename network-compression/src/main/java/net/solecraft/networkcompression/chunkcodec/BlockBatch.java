package net.solecraft.networkcompression.chunkcodec;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Block changes gathered from several update packets and written together (neb:block_batch, server to
 * client): settling water and lava alone change dozens of blocks a second, one small packet after another.
 * Only the last state of each block is kept.
 * <p>
 * Frame: the number of different block states and the states; the number of sections; per section, ordered by
 * x, z and height, its position as differences from the previous one, the number of changed blocks, their
 * places as gaps in ascending order and then, when there is more than one state, which state each has.
 * A section is named as vanilla packs it (x in the high 22 bits, z, then y in the low 20 bits) and a place in
 * it as x, z, y of four bits each.
 */
public final class BlockBatch {
    /** More changes than this are sent at once by the sender, and refused in a frame. */
    public static final int MAX_CHANGES = 4096;
    private static final int PLACES = 4096;

    /** One changed block: its section, packed place in it and new state. */
    public interface Change { void accept(int sectionX, int sectionY, int sectionZ, int place, int state); }

    private final Map<Long, Map<Integer, Integer>> sections = new LinkedHashMap<>();
    private int size;

    public static long section(int x, int y, int z) {
        return ((long) x & 0x3FFFFF) << 42 | ((long) z & 0x3FFFFF) << 20 | ((long) y & 0xFFFFF);
    }

    public static int sectionX(long section) { return (int) (section >> 42); }
    public static int sectionY(long section) { return (int) (section << 44 >> 44); }
    public static int sectionZ(long section) { return (int) (section << 22 >> 42); }

    public boolean isEmpty() { return size == 0; }
    public int size() { return size; }

    public void put(long section, int place, int state) {
        if (place < 0 || place >= PLACES || state < 0) throw new IllegalArgumentException("block change");
        if (sections.computeIfAbsent(section, ignored -> new HashMap<>()).put(place, state) == null) size++;
    }

    /** Forgets a waiting change, because a newer state of the block is sent otherwise. */
    public void remove(long section, int place) {
        Map<Integer, Integer> changes = sections.get(section);
        if (changes == null || changes.remove(place) == null) return;
        size--;
        if (changes.isEmpty()) sections.remove(section);
    }

    /** Forgets the waiting changes of a chunk that is sent whole, or no longer held by the client. */
    public void removeChunk(int chunkX, int chunkZ) {
        for (Iterator<Map.Entry<Long, Map<Integer, Integer>>> it = sections.entrySet().iterator(); it.hasNext(); ) {
            var entry = it.next();
            if (sectionX(entry.getKey()) == chunkX && sectionZ(entry.getKey()) == chunkZ) {
                size -= entry.getValue().size();
                it.remove();
            }
        }
    }

    public void clear() { sections.clear(); size = 0; }

    /** The frame of everything waiting, which is then forgotten; null when nothing waits. */
    public byte[] take() {
        if (size == 0) return null;
        Map<Integer, Integer> states = new LinkedHashMap<>();
        List<Long> order = new ArrayList<>(sections.keySet());
        order.sort((a, b) -> sectionX(a) != sectionX(b) ? Integer.compare(sectionX(a), sectionX(b))
            : sectionZ(a) != sectionZ(b) ? Integer.compare(sectionZ(a), sectionZ(b)) : Integer.compare(sectionY(a), sectionY(b)));
        List<TreeMap<Integer, Integer>> sorted = new ArrayList<>(order.size());
        for (long section : order) {
            TreeMap<Integer, Integer> changes = new TreeMap<>(sections.get(section));
            sorted.add(changes);
            for (int state : changes.values()) states.putIfAbsent(state, states.size());
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        varint(out, states.size());
        for (int state : states.keySet()) varint(out, state);
        varint(out, order.size());
        int x = 0, y = 0, z = 0;
        for (int i = 0; i < order.size(); i++) {
            long section = order.get(i);
            signed(out, sectionX(section) - x); signed(out, sectionZ(section) - z); signed(out, sectionY(section) - y);
            x = sectionX(section); z = sectionZ(section); y = sectionY(section);
            TreeMap<Integer, Integer> changes = sorted.get(i);
            varint(out, changes.size());
            int previous = -1;
            for (int place : changes.keySet()) {
                varint(out, place - previous - 1);
                previous = place;
            }
            if (states.size() > 1) for (int state : changes.values()) varint(out, states.get(state));
        }
        clear();
        return out.toByteArray();
    }

    /**
     * Hands every change of a frame to {@code change}, after checking the whole frame.
     *
     * @throws IllegalArgumentException on malformed data
     */
    public static void read(byte[] frame, Change change) {
        int[] at = {0};
        int stateCount = varint(frame, at);
        if (stateCount < 1 || stateCount > MAX_CHANGES) throw new IllegalArgumentException("state count");
        int[] states = new int[stateCount];
        for (int i = 0; i < stateCount; i++) {
            states[i] = varint(frame, at);
            if (states[i] < 0) throw new IllegalArgumentException("block state");
        }
        int sectionCount = varint(frame, at);
        if (sectionCount < 1 || sectionCount > MAX_CHANGES) throw new IllegalArgumentException("section count");
        List<int[]> changes = new ArrayList<>();
        int x = 0, y = 0, z = 0;
        for (int s = 0; s < sectionCount; s++) {
            x += signed(frame, at); z += signed(frame, at); y += signed(frame, at);
            int count = varint(frame, at);
            if (count < 1 || count > PLACES || count > MAX_CHANGES - changes.size()) throw new IllegalArgumentException("change count");
            int first = changes.size(), place = -1;
            for (int i = 0; i < count; i++) {
                int gap = varint(frame, at);
                if (gap < 0 || gap >= PLACES - place - 1) throw new IllegalArgumentException("place");
                place += gap + 1;
                changes.add(new int[] {x, y, z, place, states[0]});
            }
            if (stateCount > 1) for (int i = 0; i < count; i++) {
                int index = varint(frame, at);
                if (index < 0 || index >= stateCount) throw new IllegalArgumentException("state index");
                changes.get(first + i)[4] = states[index];
            }
        }
        if (at[0] != frame.length) throw new IllegalArgumentException("trailing block batch bytes");
        for (int[] c : Collections.unmodifiableList(changes)) change.accept(c[0], c[1], c[2], c[3], c[4]);
    }

    private static void varint(ByteArrayOutputStream out, int value) {
        while ((value & ~0x7F) != 0) { out.write(value & 0x7F | 0x80); value >>>= 7; }
        out.write(value);
    }

    private static void signed(ByteArrayOutputStream out, int value) { varint(out, (value << 1) ^ (value >> 31)); }

    private static int varint(byte[] data, int[] at) {
        int value = 0;
        for (int shift = 0; shift < 35; shift += 7) {
            if (at[0] >= data.length) throw new IllegalArgumentException("truncated block batch");
            int b = data[at[0]++] & 0xFF;
            value |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return value;
        }
        throw new IllegalArgumentException("number too long");
    }

    private static int signed(byte[] data, int[] at) {
        int value = varint(data, at);
        return (value >>> 1) ^ -(value & 1);
    }
}
