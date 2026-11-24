package net.solecraft.networkcompression.chunkcodec;

/**
 * Block-state facts both ends derive from the same vanilla 1.21.11 registry. Kept as an interface
 * so the codec itself has no Minecraft dependency and can be tested on captured chunk bytes.
 */
public interface BlockInfo {
    /** Whether the state counts as air for a section's non-empty block count. */
    boolean isAir(int stateId);

    /** Vanilla heightmap predicate for a client-synchronised heightmap type id (1, 4 or 5). */
    boolean heightmapTest(int typeId, int stateId);

    /** Number of block states in the registry, used to reject out-of-range ids early. */
    int stateCount();

    /** Digest of every state's air flag and heightmap flags, so two ends can confirm they agree. */
    default long fingerprint() {
        long hash = 1125899906842597L;
        for (int id = 0; id < stateCount(); id++) {
            int bits = isAir(id) ? 1 : 0;
            for (int type = 0; type < 6; type++) bits = (bits << 1) | (heightmapTest(type, id) ? 1 : 0);
            hash = 31 * hash + bits;
        }
        return 31 * hash + stateCount();
    }
}
