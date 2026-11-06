package net.solecraft.networkcompression.logging;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class NetworkLogIntervalTest {
    @Test void calculatesSessionTotalsDeltasAndRates() {
        NetworkLogInterval value = NetworkLogInterval.between(
                500_000_000L, 1_000_000_000L, 3_000_000_000L, 5_000_000_000L, 2_000_000_000L,
                100, 40, 500, 140);
        assertEquals(4.0, value.sessionSeconds()); assertEquals(2.0, value.intervalSeconds());
        assertEquals(500.0, value.attachDelayMillis()); assertEquals(0.0, value.timerLagMillis());
        assertEquals(500, value.txBytes()); assertEquals(140, value.rxBytes());
        assertEquals(400, value.intervalTxBytes()); assertEquals(100, value.intervalRxBytes());
        assertEquals(200.0, value.txBytesPerSecond()); assertEquals(50.0, value.rxBytesPerSecond());
        assertEquals(250.0, value.combinedBytesPerSecond());
    }

    @Test void clampsRegressionsInsteadOfLoggingNegativeRates() {
        NetworkLogInterval value = NetworkLogInterval.between(21, 20, 20, 19, 10, 100, 80, 90, 70);
        assertEquals(0.0, value.sessionSeconds()); assertEquals(0.000001, value.intervalSeconds());
        assertEquals(0.0, value.attachDelayMillis()); assertEquals(0.0, value.timerLagMillis());
        assertEquals(0, value.intervalTxBytes()); assertEquals(0, value.intervalRxBytes());
        assertEquals(0.0, value.combinedBytesPerSecond());
    }

    @Test void separatesDelayedAttachmentAndTimerLagFromMeasuredSessionTime() {
        NetworkLogInterval value = NetworkLogInterval.between(
                1_000_000_000L, 3_000_000_000L, 3_000_000_000L, 13_750_000_000L, 10_000_000_000L,
                0, 0, 1_075, 0);
        assertEquals(10.75, value.sessionSeconds());
        assertEquals(10.75, value.intervalSeconds());
        assertEquals(2_000.0, value.attachDelayMillis());
        assertEquals(750.0, value.timerLagMillis());
        assertEquals(100.0, value.txBytesPerSecond());
    }

    @Test void boundsConfiguredSummaryInterval() {
        assertEquals(1, NetworkLogInterval.boundedSummaryIntervalSeconds(-5));
        assertEquals(10, NetworkLogInterval.boundedSummaryIntervalSeconds(10));
        assertEquals(60, NetworkLogInterval.boundedSummaryIntervalSeconds(500));
    }
}
