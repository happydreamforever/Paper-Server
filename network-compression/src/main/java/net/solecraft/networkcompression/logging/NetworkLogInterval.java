package net.solecraft.networkcompression.logging;

/** Immutable interval arithmetic kept separate from Bukkit and Netty for deterministic tests. */
record NetworkLogInterval(double sessionSeconds, double intervalSeconds, long txBytes, long rxBytes,
                          long intervalTxBytes, long intervalRxBytes) {
    static long boundedSummaryIntervalSeconds(long configured) {
        return Math.max(1L, Math.min(60L, configured));
    }

    static NetworkLogInterval between(long startNanos, long previousNanos, long nowNanos,
                                      long previousTxBytes, long previousRxBytes, long txBytes, long rxBytes) {
        double session = Math.max(0L, nowNanos - startNanos) / 1_000_000_000.0;
        double interval = Math.max(0.000001, Math.max(0L, nowNanos - previousNanos) / 1_000_000_000.0);
        return new NetworkLogInterval(session, interval, txBytes, rxBytes,
                Math.max(0L, txBytes - previousTxBytes), Math.max(0L, rxBytes - previousRxBytes));
    }

    double txBytesPerSecond() { return intervalTxBytes / intervalSeconds; }
    double rxBytesPerSecond() { return intervalRxBytes / intervalSeconds; }
    double combinedBytesPerSecond() { return (intervalTxBytes + intervalRxBytes) / intervalSeconds; }
}
