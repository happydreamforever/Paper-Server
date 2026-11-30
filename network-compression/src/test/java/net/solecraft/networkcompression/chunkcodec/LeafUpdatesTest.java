package net.solecraft.networkcompression.chunkcodec;

import static org.junit.jupiter.api.Assertions.*;

import java.io.InputStream;
import org.junit.jupiter.api.Test;

class LeafUpdatesTest {
    /** States 100-106 are one leaf at seven distances, 110-116 another; everything else is no leaf. */
    private static final LeafUpdates.Leaves LEAVES = state -> state >= 100 && state <= 106 ? 1 : state >= 110 && state <= 116 ? 2 : 0;
    private static final long SECTION = BlockBatch.section(3, 4, -2);

    @Test void aLeafAtAnotherDistanceIsUnseenAndEverythingElseIsNot() {
        LeafUpdates leaves = new LeafUpdates(LEAVES);
        assertFalse(leaves.unseen(SECTION, 5, 106), "a new leaf");
        assertTrue(leaves.unseen(SECTION, 5, 103), "the same leaf, nearer to a log");
        assertTrue(leaves.unseen(SECTION, 5, 106));
        assertFalse(leaves.unseen(SECTION, 5, 113), "another kind of leaf");
        assertTrue(leaves.unseen(SECTION, 5, 110));
        assertFalse(leaves.unseen(SECTION, 5, 0), "the leaf is gone");
        assertFalse(leaves.unseen(SECTION, 5, 103), "and grows again");
        assertFalse(leaves.unseen(SECTION, 6, 103), "another place");
        assertFalse(leaves.unseen(BlockBatch.section(3, 5, -2), 5, 103), "another section");
        assertFalse(leaves.unseen(SECTION, 7, 9), "no leaf at all");
        assertFalse(leaves.unseen(SECTION, 7, 9));
    }

    @Test void whatIsNotKnownAnyMoreIsSentAgain() {
        LeafUpdates leaves = new LeafUpdates(LEAVES, 2);
        assertFalse(leaves.unseen(SECTION, 5, 106));
        leaves.forgetSection(SECTION);
        assertFalse(leaves.unseen(SECTION, 5, 103), "a change went by unseen: the section starts anew");
        leaves.forget(3, -2);
        assertFalse(leaves.unseen(SECTION, 5, 103), "the client dropped the chunk");
        leaves.clear();
        assertFalse(leaves.unseen(SECTION, 5, 103));
        // More sections than are kept: the oldest is forgotten, and its leaves are sent again.
        assertFalse(leaves.unseen(BlockBatch.section(9, 0, 9), 1, 100));
        assertFalse(leaves.unseen(BlockBatch.section(9, 1, 9), 1, 100));
        assertEquals(2, leaves.sections());
        assertFalse(leaves.unseen(SECTION, 5, 104));
        assertTrue(leaves.unseen(BlockBatch.section(9, 1, 9), 1, 101));
    }

    @Test void leavesAtAnotherDistanceDoNotCountAgainstPredictedTerrain() throws Exception {
        byte[] body;
        try (InputStream in = LeafUpdatesTest.class.getResourceAsStream("/net/solecraft/networkcompression/chunkcodec/chunk-1.bin")) { body = in.readAllBytes(); }
        // Change the state of 50 cells into another one.
        byte[] other = TestTerrain.withBlocksChanged(body, 50);
        double exact = ChunkCodecSupport.identicalBlockShare(body, other);
        assertTrue(exact < 1 && exact > 0.99, "share " + exact);
        // Every state is the same leaf at some distance: nothing differs any more.
        assertEquals(1.0, ChunkCodecSupport.identicalBlockShare(body, other, state -> 1));
        // No state is a leaf: as without.
        assertEquals(exact, ChunkCodecSupport.identicalBlockShare(body, other, state -> 0));
    }

    @Test void theLeavesOfASentChunkAreKnown() throws Exception {
        byte[] body;
        try (InputStream in = LeafUpdatesTest.class.getResourceAsStream("/net/solecraft/networkcompression/chunkcodec/chunk-1.bin")) { body = in.readAllBytes(); }
        var sections = ChunkBodyCodec.parse(body).sections;
        // Take a state of the fixture to be the leaf: one that shares its section with others.
        int index = -1, cell = -1;
        for (int i = 0; i < sections.size() && index < 0; i++) {
            int[] cells = sections.get(i).cells;
            if (cells == null) continue;
            for (int c = 1; c < cells.length; c++) if (cells[c] != cells[0] && cells[c] != 0) { index = i; cell = c; break; }
        }
        assertTrue(index >= 0, "a section with more than one block state");
        int leaf = sections.get(index).cells[cell], other = sections.get(index).cells[0];
        LeafUpdates leaves = new LeafUpdates(state -> state == leaf || state == 30000 ? 1 : 0);
        leaves.chunk(7, -3, -4, body);
        long section = BlockBatch.section(7, -4 + index, -3);
        int place = (cell & 15) << 8 | (cell >> 4 & 15) << 4 | cell >> 8; // cells are ordered y, z, x
        assertTrue(leaves.unseen(section, place, 30000), "the leaf of the chunk, at another distance");
        assertFalse(leaves.unseen(section, 0, 30000), "no leaf was there: cell 0 holds " + other);
        assertFalse(leaves.unseen(BlockBatch.section(8, -4 + index, -3), place, 30000), "another chunk");
        // The client drops the chunk: nothing is remembered of it, only of the other chunk's new leaf.
        leaves.forget(7, -3);
        assertEquals(1, leaves.sections());
        assertFalse(leaves.unseen(section, place, 30000));
    }
}
