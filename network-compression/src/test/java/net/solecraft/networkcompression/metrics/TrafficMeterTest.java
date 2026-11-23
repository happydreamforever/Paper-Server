package net.solecraft.networkcompression.metrics;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class TrafficMeterTest {
    private static final long S = 1_000_000_000L;

    @Test void peaksTrackTheBusiestWindowsNotTheSessionAverage() {
        TrafficMeter meter = new TrafficMeter(0);
        // 5 idle seconds, a 3-second 30 KB/s burst, then a long idle tail.
        for (int second = 0; second < 5; second++) meter.read(100, second * S + 1);
        for (int second = 5; second < 8; second++) { meter.write(28_000, second * S + 1); meter.read(2_000, second * S + 2); }
        TrafficMeter.Snapshot snapshot = meter.snapshot(600 * S);
        assertEquals(30_000, snapshot.peak(1).combinedBytesPerSecond(), 0.001);
        assertEquals(28_000, snapshot.peak(1).txBytesPerSecond(), 0.001);
        assertEquals(9_050, snapshot.peak(10).combinedBytesPerSecond(), 0.001, "5 quiet + 3 busy seconds within one 10 s window");
        assertEquals(8, snapshot.peak(10).endSecond());
        assertEquals(6, snapshot.peak(1).endSecond(), "the first busy second (index 5) ends at session second 6");
        assertTrue(snapshot.averageBytesPerSecond() < 200, "the 10-minute average hides the burst");
        assertEquals(90_500, snapshot.totalBytes());
    }

    @Test void sixtySecondWindowSlidesAcrossTheRingWithoutDoubleCounting() {
        TrafficMeter meter = new TrafficMeter(0);
        for (int second = 0; second < 200; second++) meter.write(1_000, second * S);
        TrafficMeter.Snapshot snapshot = meter.snapshot(200 * S);
        assertEquals(1_000, snapshot.peak(60).combinedBytesPerSecond(), 0.001);
        assertEquals(1_000, snapshot.peak(10).combinedBytesPerSecond(), 0.001);
        assertEquals(1_000, snapshot.lastSecondTx());
        assertEquals(1_000, snapshot.recentTxBytesPerSecond(), 0.001);
    }

    @Test void longIdleGapsResetWindowsButKeepPeaksAndTotals() {
        TrafficMeter meter = new TrafficMeter(0);
        meter.write(50_000, 0);
        meter.write(10, 10_000 * S);
        TrafficMeter.Snapshot snapshot = meter.snapshot(10_001 * S + 1);
        assertEquals(50_000, snapshot.peak(1).combinedBytesPerSecond(), 0.001);
        assertEquals(10, snapshot.lastSecondTx());
        assertEquals(1.0, snapshot.recentTxBytesPerSecond(), 0.001);
        assertEquals(50_010, snapshot.txBytes());
    }

    @Test void segmentsAreEstimatedPerFlushAndPerRead() {
        TrafficMeter meter = new TrafficMeter(0);
        meter.write(1_000, 1); meter.write(1_000, 2); meter.flush(3); // 2,000 bytes -> 2 segments
        meter.flush(4); // nothing pending
        meter.read(10, 5); meter.read(3_000, 6); // 1 + 3 segments
        TrafficMeter.Snapshot snapshot = meter.snapshot(7);
        assertEquals(2, snapshot.txSegments());
        assertEquals(4, snapshot.rxSegments());
        assertEquals(2, snapshot.txFrames());
        assertEquals(2, snapshot.rxReads());
        assertEquals(6 * TrafficMeter.TCP_IP_HEADER_BYTES, snapshot.estimatedHeaderBytes());
    }

    @Test void shortSessionsReportLowerBoundsForLongWindows() {
        TrafficMeter meter = new TrafficMeter(0);
        meter.write(20_000, 0);
        TrafficMeter.Snapshot snapshot = meter.snapshot(S + 1);
        assertEquals(20_000, snapshot.peak(1).combinedBytesPerSecond(), 0.001);
        assertEquals(2_000, snapshot.peak(10).combinedBytesPerSecond(), 0.001);
        assertEquals(0, TrafficMeter.Snapshot.EMPTY.totalBytes());
        assertThrows(IllegalArgumentException.class, () -> snapshot.peak(5));
    }
}
