package net.solecraft.networkcompression.chunkcodec;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Finds the block changes a client cannot show: a leaf block whose distance to the nearest log changed. All
 * distances look alike, and after new terrain is generated the server corrects that number in thousands of leaves
 * (in a forest, six of ten block changes).
 * <p>
 * To tell such a change from a leaf that is new, this remembers where the client holds which leaves: from every
 * chunk sent, and from every block change after it. Sections without leaves cost nothing; one with leaves costs
 * 4 KB. Not thread-safe: the connection's event loop owns it.
 */
public final class LeafUpdates {
    /** Which block states are leaves whose distance can change unseen. */
    public interface Leaves {
        /**
         * The same small number (1-255) for all states of a leaf block that differ only in the distance, and 0 for
         * every other state (also for leaves a player placed, which never change by themselves).
         */
        int kind(int state);
    }

    /** Most sections remembered for one client; the chunks sent longest ago are forgotten first. */
    static final int MAX_SECTIONS = 1024;
    private static final int PLACES = 4096;

    private final Leaves leaves;
    private final int maxSections;
    /** By section ({@link BlockBatch#section}), in the order sent: the kind of leaf at each place ({@code x << 8 | z << 4 | y}). */
    private final Map<Long, byte[]> sections = new LinkedHashMap<>();

    public LeafUpdates(Leaves leaves) { this(leaves, MAX_SECTIONS); }

    LeafUpdates(Leaves leaves, int maxSections) { this.leaves = leaves; this.maxSections = maxSections; }

    /** A chunk is sent: the client holds these leaves from now on. {@code body} is the packet's chunk data after x and z. */
    public void chunk(int chunkX, int chunkZ, int minSectionY, byte[] body) {
        forget(chunkX, chunkZ);
        java.util.List<ChunkBodyCodec.Sec> parsed;
        try { parsed = ChunkBodyCodec.parse(body).sections; }
        catch (RuntimeException unreadable) { return; }
        for (int index = 0; index < parsed.size(); index++) {
            ChunkBodyCodec.Sec section = parsed.get(index);
            if (section.cells == null || !mayHoldLeaves(section)) continue;
            byte[] kinds = null;
            for (int cell = 0; cell < PLACES; cell++) {
                int kind = leaves.kind(section.cells[cell]);
                if (kind == 0) continue;
                if (kinds == null) kinds = new byte[PLACES];
                // Cells are ordered y, z, x; places x, z, y.
                kinds[(cell & 15) << 8 | (cell >> 4 & 15) << 4 | cell >> 8] = (byte) kind;
            }
            if (kinds != null) remember(BlockBatch.section(chunkX, minSectionY + index, chunkZ), kinds);
        }
    }

    private boolean mayHoldLeaves(ChunkBodyCodec.Sec section) {
        int[] palette = section.block.palette;
        if (palette == null) return true;
        for (int state : palette) if (leaves.kind(state) != 0) return true;
        return false;
    }

    /**
     * A block changes to {@code state}. True when the client cannot see the difference (the same leaf at another
     * distance) and the change need not be sent; otherwise the change is remembered as sent.
     */
    public boolean unseen(long section, int place, int state) {
        int kind = leaves.kind(state);
        byte[] kinds = sections.get(section);
        if (kinds == null) {
            if (kind != 0) remember(section, kinds = new byte[PLACES]);
            else return false;
        }
        if (kind != 0 && (kinds[place] & 0xFF) == kind) return true;
        kinds[place] = (byte) kind;
        return false;
    }

    /** A block change of this section reaches the client without being shown to {@link #unseen}. */
    public void forgetSection(long section) { sections.remove(section); }

    /** The client drops a chunk, or gets it anew. */
    public void forget(int chunkX, int chunkZ) {
        for (Iterator<Long> it = sections.keySet().iterator(); it.hasNext(); ) {
            long section = it.next();
            if (BlockBatch.sectionX(section) == chunkX && BlockBatch.sectionZ(section) == chunkZ) it.remove();
        }
    }

    public void clear() { sections.clear(); }

    public int sections() { return sections.size(); }

    private void remember(long section, byte[] kinds) {
        sections.put(section, kinds);
        while (sections.size() > maxSections) {
            Iterator<Long> oldest = sections.keySet().iterator();
            oldest.next();
            oldest.remove();
        }
    }
}
