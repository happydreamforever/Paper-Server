package net.solecraft.networkcompression.logging;

/** Immutable timing and byte arithmetic kept separate from Bukkit and Netty for deterministic tests. */
record NetworkLogInterval(double sessionSeconds, double intervalSeconds, double attachDelayMillis,
                          double timerLagMillis, long txBytes, long rxBytes,
                          long intervalTxBytes, long intervalRxBytes) {
    static long boundedSummaryIntervalSeconds(long configured) {
        return Math.max(1L, Math.min(60L, configured));
    }

    static NetworkLogInterval between(long attachRequestedNanos, long measurementStartNanos,
                                      long previousNanos, long nowNanos, long expectedIntervalNanos,
                                      long previousTxBytes, long previousRxBytes, long txBytes, long rxBytes) {
        long elapsedNanos = Math.max(0L, nowNanos - previousNanos);
        double session = Math.max(0L, nowNanos - measurementStartNanos) / 1_000_000_000.0;
        double interval = Math.max(0.000001, Math.max(0L, nowNanos - previousNanos) / 1_000_000_000.0);
        double attachDelay = Math.max(0L, measurementStartNanos - attachRequestedNanos) / 1_000_000.0;
        double timerLag = expectedIntervalNanos <= 0L
                ? 0.0
                : Math.max(0L, elapsedNanos - expectedIntervalNanos) / 1_000_000.0;
        return new NetworkLogInterval(session, interval, attachDelay, timerLag, txBytes, rxBytes,
                Math.max(0L, txBytes - previousTxBytes), Math.max(0L, rxBytes - previousRxBytes));
    }

    double txBytesPerSecond() { return intervalTxBytes / intervalSeconds; }
    double rxBytesPerSecond() { return intervalRxBytes / intervalSeconds; }
    double combinedBytesPerSecond() { return (intervalTxBytes + intervalRxBytes) / intervalSeconds; }
}
