package net.solecraft.networkcompression.logging;

import static org.junit.jupiter.api.Assertions.*;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.UUID;
import net.solecraft.networkcompression.metrics.ConnectionMetrics;
import net.solecraft.networkcompression.metrics.ConnectionMetrics.TransportView;
import net.solecraft.networkcompression.metrics.TrafficMeter;
import org.junit.jupiter.api.Test;

class TrafficFormatTest {
    @Test void decimalUnitsWithReadablePrecision() {
        assertEquals("850 B/s", TrafficFormat.rate(850));
        assertEquals("1.23 KB/s", TrafficFormat.rate(1234));
        assertEquals("12.3 KB/s", TrafficFormat.rate(12_345));
        assertEquals("123 KB/s", TrafficFormat.rate(123_456));
        assertEquals("2.04 MB", TrafficFormat.bytes(2_040_000));
        assertEquals("45s", TrafficFormat.duration(45.2));
        assertEquals("9m12s", TrafficFormat.duration(552));
        assertEquals("9h18m", TrafficFormat.duration(33_500));
    }

    @Test void linesNameThePlayerPeaksAndTransport() {
        EmbeddedChannel channel = new EmbeddedChannel();
        ConnectionMetrics metrics = ConnectionMetrics.attach(channel, new UUID(1, 2), "Player111");
        assertSame(metrics, ConnectionMetrics.attach(channel, new UUID(3, 4), "Other"), "one metrics object per channel");
        metrics.meter().write(5_000, System.nanoTime());
        metrics.transport(new TransportView(TransportView.State.ACTIVE, 3, true, true, true, 120, 8, 0, 4_000_000));
        var snapshot = metrics.tick(System.nanoTime());
        String end = TrafficFormat.sessionEndLine(metrics, snapshot, "player_quit");
        assertTrue(end.startsWith("Player111 left after"), end);
        assertTrue(end.contains("peak 1s") && end.contains("NEB p3 refs 120 full 8 miss 0"), end);
        assertTrue(TrafficFormat.periodicLine(metrics, snapshot, TrafficMeter.Snapshot.EMPTY).contains("| now "));
        assertTrue(TrafficFormat.statsLines(metrics, snapshot).stream().anyMatch(line -> line.contains("avoided 4.00 MB")));
        assertTrue(TrafficFormat.statsLines(metrics, snapshot).getFirst().contains("inline frames true"));
        metrics.transport(new TransportView(TransportView.State.UNCOMPRESSED, 1, false, false, false, 0, 0, 0, 0));
        assertTrue(TrafficFormat.watchLine(metrics, snapshot).startsWith("Player111 "));
        assertEquals("uncompressed (no NEB)", TrafficFormat.transport(metrics.transport()));
        channel.finishAndReleaseAll();
    }

}
