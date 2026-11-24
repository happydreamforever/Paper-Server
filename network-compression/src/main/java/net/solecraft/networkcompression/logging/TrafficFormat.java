package net.solecraft.networkcompression.logging;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import net.solecraft.networkcompression.metrics.ConnectionMetrics;
import net.solecraft.networkcompression.metrics.ConnectionMetrics.TransportView;
import net.solecraft.networkcompression.metrics.TrafficMeter;

/**
 * Human-readable traffic text for the console and commands. Decimal units (1 KB = 1,000 bytes);
 * "down" = server to player, "up" = player to server. Byte figures are framed game bytes; packet
 * and header figures are TCP estimates (see {@link TrafficMeter}).
 */
public final class TrafficFormat {
    private TrafficFormat() {}

    public static String rate(double bytesPerSecond) {
        return amount(bytesPerSecond) + "/s";
    }

    public static String bytes(double bytes) {
        return amount(bytes);
    }

    private static String amount(double value) {
        if (value < 1000) return String.format(Locale.ROOT, "%.0f B", value);
        String[] units = {"KB", "MB", "GB", "TB"};
        int unit = -1;
        do { value /= 1000; unit++; } while (value >= 1000 && unit < units.length - 1);
        String pattern = value < 10 ? "%.2f %s" : value < 100 ? "%.1f %s" : "%.0f %s";
        return String.format(Locale.ROOT, pattern, value, units[unit]);
    }

    public static String duration(double seconds) {
        long total = Math.max(0, Math.round(seconds));
        if (total < 60) return total + "s";
        if (total < 3600) return String.format(Locale.ROOT, "%dm%02ds", total / 60, total % 60);
        return String.format(Locale.ROOT, "%dh%02dm", total / 3600, (total % 3600) / 60);
    }

    public static String clock(long epochMillis) {
        return new SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new Date(epochMillis));
    }

    public static String transport(TransportView view) {
        return switch (view.state()) {
            case ACTIVE, CLOSED -> "NEB p" + view.protocol() + " refs " + view.cacheReferences()
                + " full " + view.fullChunks() + " miss " + view.cacheMisses()
                + (view.codecChunks() > 0 ? " codec " + view.codecChunks() + " (" + view.codecEncodedBytes() * 100 / Math.max(1, view.codecOriginalBytes()) + "% of raw)" : "");
            case NEGOTIATING -> "NEB negotiating";
            case UNCOMPRESSED -> "uncompressed (no NEB)";
            case NOT_INSTALLED -> "NEB off";
        };
    }

    private static String split(double tx, double rx, double segmentsPerSecond) {
        return "(down " + rate(tx) + ", up " + rate(rx) + ", " + Math.round(segmentsPerSecond) + " pkt/s)";
    }

    /** Peaks of windows longer than the session so far are lower bounds and are marked ">=". */
    private static String peak(ConnectionMetrics metrics, TrafficMeter.Snapshot snapshot, int seconds, boolean withTime) {
        TrafficMeter.Peak peak = snapshot.peak(seconds);
        String text = (snapshot.sessionSeconds() < seconds ? ">=" : "") + rate(peak.combinedBytesPerSecond());
        return withTime && peak.endSecond() > 0 ? text + " at " + clock(metrics.wallClockMillis(peak.endSecond())) : text;
    }

    /** One periodic console line; "now" is the average since {@code previous}. */
    public static String periodicLine(ConnectionMetrics metrics, TrafficMeter.Snapshot now, TrafficMeter.Snapshot previous) {
        double seconds = Math.max(0.001, now.sessionSeconds() - previous.sessionSeconds());
        double tx = (now.txBytes() - previous.txBytes()) / seconds;
        double rx = (now.rxBytes() - previous.rxBytes()) / seconds;
        double segments = (now.segments() - previous.segments()) / seconds;
        return metrics.playerName() + " | now " + rate(tx + rx) + " " + split(tx, rx, segments)
            + " | peak10s " + peak(metrics, now, 10, false) + " | peak60s " + peak(metrics, now, 60, false)
            + " | " + duration(now.sessionSeconds()) + " " + bytes(now.totalBytes())
            + " | " + transport(metrics.transport());
    }

    /** Compact one-second line for /networkcompression watch. */
    public static String watchLine(ConnectionMetrics metrics, TrafficMeter.Snapshot now) {
        return metrics.playerName() + " " + rate(now.lastSecondTx() + now.lastSecondRx()) + " "
            + split(now.lastSecondTx(), now.lastSecondRx(), now.recentSegmentsPerSecond())
            + " | peak10s " + peak(metrics, now, 10, false);
    }

    /** Disconnect summary: totals plus the peaks worth optimizing. */
    public static String sessionEndLine(ConnectionMetrics metrics, TrafficMeter.Snapshot last, String reason) {
        return metrics.playerName() + " left after " + duration(last.sessionSeconds()) + " (" + reason + "): down "
            + bytes(last.txBytes()) + ", up " + bytes(last.rxBytes()) + ", avg " + rate(last.averageBytesPerSecond())
            + " | peak 1s " + peak(metrics, last, 1, false) + ", 10s " + peak(metrics, last, 10, true)
            + ", 60s " + peak(metrics, last, 60, true)
            + " | ~" + last.segments() + " TCP packets (+" + bytes(last.estimatedHeaderBytes()) + " headers est.)"
            + " | " + transport(metrics.transport());
    }

    /** Multi-line detail for /networkcompression stats. */
    public static List<String> statsLines(ConnectionMetrics metrics, TrafficMeter.Snapshot now) {
        List<String> lines = new ArrayList<>();
        TransportView transport = metrics.transport();
        lines.add(metrics.playerName() + " - " + transport(transport)
            + (transport.state() == TransportView.State.ACTIVE
                ? " (compact headers " + transport.compactHeaders() + ", field codec " + transport.fieldCodec()
                    + ", inline frames " + transport.inlineFrames() + ")" : ""));
        lines.add("  session  " + duration(now.sessionSeconds()) + " since " + clock(metrics.startedMillis()));
        lines.add("  now      1s " + rate(now.lastSecondTx() + now.lastSecondRx()) + " | 10s "
            + rate(now.recentTxBytesPerSecond() + now.recentRxBytesPerSecond()) + " "
            + split(now.recentTxBytesPerSecond(), now.recentRxBytesPerSecond(), now.recentSegmentsPerSecond()));
        TrafficMeter.Peak ten = now.peak(10);
        lines.add("  peaks    1s " + peak(metrics, now, 1, true) + " | 10s " + peak(metrics, now, 10, true)
            + " (down " + rate(ten.txBytesPerSecond()) + ", up " + rate(ten.rxBytesPerSecond()) + ") | 60s "
            + peak(metrics, now, 60, true));
        lines.add("  totals   down " + bytes(now.txBytes()) + ", up " + bytes(now.rxBytes()) + ", avg "
            + rate(now.averageBytesPerSecond()) + " (session average; use peaks for targets)");
        lines.add("  packets  ~" + now.segments() + " TCP data packets, +" + bytes(now.estimatedHeaderBytes())
            + " TCP/IP headers est. (ACK-only packets excluded)");
        if (transport.state() == TransportView.State.ACTIVE || transport.state() == TransportView.State.CLOSED) {
            lines.add("  cache    refs " + transport.cacheReferences() + ", full " + transport.fullChunks() + ", misses "
                + transport.cacheMisses() + ", avoided " + bytes(transport.avoidedChunkBytes()) + " of chunk data");
            if (transport.codecChunks() > 0) {
                lines.add("  codec    " + transport.codecChunks() + " chunks as " + bytes(transport.codecEncodedBytes()) + " before stream compression ("
                    + bytes(transport.codecOriginalBytes()) + " raw)");
            }
        }
        return lines;
    }
}
