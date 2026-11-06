package net.solecraft.networklog;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class NetworkLogIntervalTest {
    @Test void startsMeasuredSessionAtAttachmentAndReportsQueueDelaySeparately() {
        NetworkLogInterval value = NetworkLogInterval.between(
                1_000_000_000L, 3_000_000_000L, 3_000_000_000L, 3_000_001_000L, 0L,
                0, 0, 0, 0);
        assertEquals(0.000001, value.sessionSeconds());
        assertEquals(0.000001, value.intervalSeconds());
        assertEquals(2_000.0, value.attachDelayMillis());
        assertEquals(0.0, value.timerLagMillis());
    }

    @Test void reportsLateTimerButUsesActualDurationForRates() {
        NetworkLogInterval value = NetworkLogInterval.between(
                1_000_000_000L, 3_000_000_000L, 3_000_000_000L, 13_750_000_000L, 10_000_000_000L,
                100, 50, 1_175, 50);
        assertEquals(10.75, value.sessionSeconds());
        assertEquals(10.75, value.intervalSeconds());
        assertEquals(750.0, value.timerLagMillis());
        assertEquals(100.0, value.txBytesPerSecond());
        assertEquals(100.0, value.combinedBytesPerSecond());
    }
}
