package net.solecraft.chunkcache.protocol;

import java.util.*;
import net.solecraft.chunkcache.protocol.CacheProtocol.Entry;

/** Bounded per-connection knowledge. A miss can only recover a chunk actually offered here. */
public final class CacheSession {
    private record Pending(Entry entry, boolean reference) {}
    private final LinkedHashMap<Long, String> known = new LinkedHashMap<>(256, .75f, true);
    private final LinkedHashMap<Long, Pending> pending = new LinkedHashMap<>();
    private boolean ready, disabled;
    private int inventoryCount;
    private long windowStart = System.nanoTime();
    private int receivedEntries, misses;
    public synchronized boolean ready() { return ready && !disabled; }
    public synchronized int knownCount() { return known.size(); }
    public synchronized int pendingCount() { return pending.size(); }
    public synchronized void readyForReferences() { if (!disabled) ready = true; }
    public synchronized boolean references(Entry entry) { return ready() && entry.hash().equals(known.get(entry.position())); }
    private void budget(int entries, boolean miss) {
        long now = System.nanoTime();
        if (now - windowStart >= 1_000_000_000L) { windowStart = now; receivedEntries = 0; misses = 0; }
        receivedEntries += entries;
        if (miss) misses += entries;
        if (receivedEntries > CacheProtocol.MAX_ENTRIES + 512 || misses > 256) throw new IllegalArgumentException("Cache request budget exceeded");
    }
    public synchronized void inventory(List<Entry> entries) {
        budget(entries.size(), false);
        if (disabled) return;
        if (!ready) {
            inventoryCount += entries.size();
            if (inventoryCount > CacheProtocol.MAX_ENTRIES) throw new IllegalArgumentException("Cache inventory too large");
        }
        for (Entry entry : entries) remember(entry);
    }
    public synchronized void offered(Entry entry, boolean reference) {
        if (!reference) known.remove(entry.position());
        pending.put(entry.position(), new Pending(entry, reference));
        while (pending.size() > CacheProtocol.MAX_ENTRIES) pending.remove(pending.keySet().iterator().next());
    }
    public synchronized void acknowledge(List<Entry> entries) {
        budget(entries.size(), false);
        if (!ready()) return;
        for (Entry entry : entries) {
            Pending sent = pending.get(entry.position());
            if (sent != null && sent.entry().equals(entry)) { pending.remove(entry.position()); remember(entry); }
        }
    }
    private void remember(Entry entry) {
        known.put(entry.position(), entry.hash());
        while (known.size() > CacheProtocol.MAX_ENTRIES) known.remove(known.keySet().iterator().next());
    }
    public synchronized List<Entry> recover(List<Entry> requests) {
        budget(requests.size(), true);
        List<Entry> result = new ArrayList<>();
        for (Entry entry : requests) {
            Pending sent = pending.get(entry.position());
            if (sent != null && sent.entry().equals(entry)) {
                pending.remove(entry.position()); known.remove(entry.position()); result.add(entry);
            }
        }
        return result;
    }
    public synchronized List<Entry> disable() {
        disabled = true; ready = false; known.clear();
        List<Entry> recovery = pending.values().stream().filter(Pending::reference).map(Pending::entry).toList();
        pending.clear(); return recovery;
    }
}
