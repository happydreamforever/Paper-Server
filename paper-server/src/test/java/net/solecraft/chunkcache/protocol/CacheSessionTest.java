package net.solecraft.chunkcache.protocol;

import org.junit.jupiter.api.Test;
import java.util.*;
import net.solecraft.chunkcache.protocol.CacheProtocol.Entry;
import static org.junit.jupiter.api.Assertions.*;

class CacheSessionTest {
    private static Entry entry(int x, String data) { return new Entry(x, 0, CacheProtocol.hash(data.getBytes(java.nio.charset.StandardCharsets.UTF_8))); }
    @Test void referencesRequireCompletedNegotiationAndExactCurrentHash() {
        CacheSession session = new CacheSession(); Entry cached = entry(1, "old terrain");
        session.inventory(List.of(cached)); assertFalse(session.references(cached));
        session.readyForReferences(); assertTrue(session.references(cached));
        assertFalse(session.references(entry(1, "edited terrain")));
    }
    @Test void acknowledgmentMakesNewChunkReusableInSameConnection() {
        CacheSession session = new CacheSession(); session.readyForReferences(); Entry fresh = entry(1, "fresh");
        session.offered(fresh, false); assertFalse(session.references(fresh));
        session.acknowledge(List.of(fresh)); assertTrue(session.references(fresh));
    }
    @Test void staleOrUnsolicitedAcknowledgmentsDoNotReplaceKnownContent() {
        CacheSession session = new CacheSession(); session.readyForReferences();
        Entry old = entry(1, "old"), fresh = entry(1, "new");
        session.acknowledge(List.of(old)); assertFalse(session.references(old));
        session.offered(old, false); session.offered(fresh, false);
        session.acknowledge(List.of(old)); assertFalse(session.references(old));
        session.acknowledge(List.of(fresh)); assertTrue(session.references(fresh));
    }
    @Test void forgedAndRepeatedMissesCannotTriggerResends() {
        CacheSession session = new CacheSession(); session.readyForReferences(); Entry sent = entry(1, "terrain");
        session.offered(sent, true);
        assertTrue(session.recover(List.of(entry(10000, "terrain"))).isEmpty());
        assertTrue(session.recover(List.of(entry(1, "wrong hash"))).isEmpty());
        assertEquals(List.of(sent), session.recover(List.of(sent)));
        assertTrue(session.recover(List.of(sent)).isEmpty());
    }
    @Test void missInvalidatesKnownHashUntilFullDownloadIsAcknowledged() {
        CacheSession session = new CacheSession(); Entry sent = entry(1, "terrain");
        session.inventory(List.of(sent)); session.readyForReferences(); session.offered(sent, true);
        session.recover(List.of(sent)); assertFalse(session.references(sent));
        session.offered(sent, false); session.acknowledge(List.of(sent)); assertTrue(session.references(sent));
    }
    @Test void newerFullSendImmediatelyInvalidatesOldReferenceKnowledge() {
        CacheSession session = new CacheSession(); Entry old = entry(1, "old"), fresh = entry(1, "new");
        session.inventory(List.of(old)); session.readyForReferences(); session.offered(fresh, false);
        assertFalse(session.references(old)); assertFalse(session.references(fresh));
    }
    @Test void disableRecoversOnlyOutstandingReferencesAndStaysDisabled() {
        CacheSession session = new CacheSession(); session.readyForReferences();
        Entry ref = entry(1, "ref"), full = entry(2, "full");
        session.offered(ref, true); session.offered(full, false);
        assertEquals(List.of(ref), session.disable()); session.readyForReferences(); assertFalse(session.ready());
        assertEquals(0, session.pendingCount()); assertEquals(0, session.knownCount());
    }
    @Test void pendingMetadataIsBoundedOverLongWalkingSession() {
        CacheSession session = new CacheSession();
        for (int i = 0; i < 10000; i++) session.offered(entry(i, "terrain"), true);
        assertEquals(CacheProtocol.MAX_ENTRIES, session.pendingCount());
    }
    @Test void newInventoryWindowKeepsOutstandingMissRecoveryValid() {
        CacheSession session = new CacheSession(); Entry old = entry(1, "old area"), nearby = entry(1000, "new area");
        session.inventory(List.of(old)); session.readyForReferences(); session.offered(old, true);
        session.inventory(List.of(nearby));
        assertTrue(session.references(nearby)); assertEquals(List.of(old), session.recover(List.of(old)));
    }
    @Test void oversizedInventoryAndMissStormFailClosed() {
        CacheSession session = new CacheSession();
        List<Entry> batch = Collections.nCopies(128, entry(1, "terrain"));
        for (int i = 0; i < 32; i++) session.inventory(batch);
        assertThrows(IllegalArgumentException.class, () -> session.inventory(batch));
        CacheSession misses = new CacheSession(); misses.recover(batch); misses.recover(batch);
        assertThrows(IllegalArgumentException.class, () -> misses.recover(batch));
    }
}
