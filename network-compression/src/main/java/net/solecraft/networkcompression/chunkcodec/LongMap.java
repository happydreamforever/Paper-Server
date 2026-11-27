package net.solecraft.networkcompression.chunkcodec;

/**
 * A small map from {@code long} keys for the codec's hot paths: no boxed numbers, and keys that differ in a few
 * bits spread well, which {@link Long#hashCode} does not do for the codec's context keys. Values are never null;
 * nothing is removed. Not for concurrent changes.
 */
final class LongMap<V> {
    private long[] keys;
    private Object[] values;
    private int shift, size;

    LongMap(int expected) {
        int capacity = Integer.highestOneBit(Math.max(8, expected) - 1) << 2;
        keys = new long[capacity];
        values = new Object[capacity];
        shift = 64 - Integer.numberOfTrailingZeros(capacity);
    }

    private int slot(long key) {
        int mask = keys.length - 1;
        int at = (int) ((key * 0x9E3779B97F4A7C15L) >>> shift);
        while (values[at] != null && keys[at] != key) at = (at + 1) & mask;
        return at;
    }

    @SuppressWarnings("unchecked")
    V get(long key) { return (V) values[slot(key)]; }

    /** Adds a key that is not there yet. */
    void add(long key, V value) {
        int at = slot(key);
        keys[at] = key;
        values[at] = value;
        if (++size > keys.length >> 1) grow();
    }

    @SuppressWarnings("unchecked")
    private void grow() {
        long[] oldKeys = keys;
        Object[] oldValues = values;
        keys = new long[oldKeys.length << 1];
        values = new Object[keys.length];
        shift--;
        for (int i = 0; i < oldKeys.length; i++) {
            if (oldValues[i] == null) continue;
            int at = slot(oldKeys[i]);
            keys[at] = oldKeys[i];
            values[at] = oldValues[i];
        }
    }
}
