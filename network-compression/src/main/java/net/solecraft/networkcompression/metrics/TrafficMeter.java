package net.solecraft.networkcompression.metrics;

import java.util.Arrays;
import java.util.List;

/**
 * One connection's framed game traffic in one-second buckets, with session peaks over sliding
 * 1/10/60-second windows. A long session average hides the busy moments players actually feel,
 * so peaks are the numbers to optimize. Single writer (the channel event loop); other threads read
 * the immutable {@link Snapshot} that the owner publishes.
 */
public final class TrafficMeter {
    /** Sliding window lengths in seconds; peaks are reported for each. */
    public static final int[] WINDOWS = {1, 10, 60};
    /** Typical TCP maximum segment size on Ethernet/Wi-Fi paths. */
    public static final int SEGMENT_BYTES = 1460;
    /** IPv4 + TCP headers without options; ACK-only packets are not counted. */
    public static final int TCP_IP_HEADER_BYTES = 40;
    private static final int RING = 60;
    private static final long SECOND = 1_000_000_000L;

    private final long startNanos;
    private long openSecond, closedSeconds;
    private long openTx, openRx, openSegments;
    private final long[] ringTx = new long[RING], ringRx = new long[RING], ringSegments = new long[RING];
    private final long[] windowTx = new long[WINDOWS.length], windowRx = new long[WINDOWS.length];
    private final long[] peakTx = new long[WINDOWS.length], peakRx = new long[WINDOWS.length];
    private final long[] peakEndSecond = new long[WINDOWS.length];
    private long txBytes, rxBytes, txFrames, rxReads, txSegments, rxSegments, pendingFlushBytes;

    public TrafficMeter(long startNanos) {
        this.startNanos = startNanos;
    }

    /** A framed packet handed to the socket. */
    public void write(int bytes, long nowNanos) {
        advance(nowNanos);
        txBytes += bytes; txFrames++; openTx += bytes; pendingFlushBytes += bytes;
    }

    /** A socket flush: written bytes leave as ceil(bytes / MSS) TCP segments (estimate). */
    public void flush(long nowNanos) {
        if (pendingFlushBytes == 0) return;
        advance(nowNanos);
        long segments = segments(pendingFlushBytes);
        txSegments += segments; openSegments += segments; pendingFlushBytes = 0;
    }

    /** Bytes read from the socket in one read; at least one TCP segment arrived. */
    public void read(int bytes, long nowNanos) {
        advance(nowNanos);
        long segments = Math.max(1, segments(bytes));
        rxBytes += bytes; rxReads++; rxSegments += segments; openRx += bytes; openSegments += segments;
    }

    /** Closes every second that ended before {@code nowNanos}, including idle ones. */
    public void advance(long nowNanos) {
        long target = Math.max(0, nowNanos - startNanos) / SECOND;
        if (target <= openSecond) return;
        closeSecond(openTx, openRx, openSegments);
        openTx = openRx = openSegments = 0;
        long idle = target - openSecond - 1;
        if (idle >= RING) {
            // Every window is empty again; peaks are already recorded.
            Arrays.fill(ringTx, 0); Arrays.fill(ringRx, 0); Arrays.fill(ringSegments, 0);
            Arrays.fill(windowTx, 0); Arrays.fill(windowRx, 0);
            closedSeconds += idle;
        } else {
            for (long i = 0; i < idle; i++) closeSecond(0, 0, 0);
        }
        openSecond = target;
    }

    private void closeSecond(long tx, long rx, long segments) {
        int slot = (int) (closedSeconds % RING);
        for (int w = 0; w < WINDOWS.length; w++) {
            if (closedSeconds >= WINDOWS[w]) {
                // Remove the second leaving this window before its ring slot is reused.
                int leaving = (int) ((closedSeconds - WINDOWS[w]) % RING);
                windowTx[w] -= ringTx[leaving]; windowRx[w] -= ringRx[leaving];
            }
            windowTx[w] += tx; windowRx[w] += rx;
        }
        ringTx[slot] = tx; ringRx[slot] = rx; ringSegments[slot] = segments;
        closedSeconds++;
        for (int w = 0; w < WINDOWS.length; w++) {
            if (windowTx[w] + windowRx[w] > peakTx[w] + peakRx[w]) {
                peakTx[w] = windowTx[w]; peakRx[w] = windowRx[w]; peakEndSecond[w] = closedSeconds;
            }
        }
    }

    private static long segments(long bytes) {
        return (bytes + SEGMENT_BYTES - 1) / SEGMENT_BYTES;
    }

    public long txBytes() { return txBytes; }
    public long rxBytes() { return rxBytes; }

    public Snapshot snapshot(long nowNanos) {
        advance(nowNanos);
        Peak[] peaks = new Peak[WINDOWS.length];
        for (int w = 0; w < WINDOWS.length; w++) {
            peaks[w] = new Peak(WINDOWS[w], peakTx[w] / (double) WINDOWS[w], peakRx[w] / (double) WINDOWS[w], peakEndSecond[w]);
        }
        int last = (int) ((closedSeconds + RING - 1) % RING);
        long recentSegments = 0;
        for (int i = 0; i < Math.min(10, closedSeconds); i++) recentSegments += ringSegments[(int) ((closedSeconds - 1 - i) % RING)];
        return new Snapshot(Math.max(0, nowNanos - startNanos) / (double) SECOND, txBytes, rxBytes, txFrames, rxReads,
            txSegments, rxSegments,
            closedSeconds == 0 ? 0 : ringTx[last], closedSeconds == 0 ? 0 : ringRx[last],
            windowTx[1] / 10.0, windowRx[1] / 10.0, recentSegments / 10.0, List.of(peaks));
    }

    /**
     * Highest average rate over any window of {@code seconds}, split by direction. Windows that
     * reach before the session start count those seconds as zero, so sessions shorter than the
     * window report a lower bound. {@code endSecond} is the session second the window ended.
     */
    public record Peak(int seconds, double txBytesPerSecond, double rxBytesPerSecond, long endSecond) {
        public double combinedBytesPerSecond() { return txBytesPerSecond + rxBytesPerSecond; }
    }

    /**
     * Immutable reading. tx = server to client (player download), rx = client to server (upload).
     * Byte counts are framed game bytes; segment counts are estimates (see {@link #flush}).
     */
    public record Snapshot(double sessionSeconds, long txBytes, long rxBytes, long txFrames, long rxReads,
                           long txSegments, long rxSegments, long lastSecondTx, long lastSecondRx,
                           double recentTxBytesPerSecond, double recentRxBytesPerSecond,
                           double recentSegmentsPerSecond, List<Peak> peaks) {
        public static final Snapshot EMPTY = new TrafficMeter(0).snapshot(0);

        public long totalBytes() { return txBytes + rxBytes; }
        public long segments() { return txSegments + rxSegments; }
        public long estimatedHeaderBytes() { return segments() * TCP_IP_HEADER_BYTES; }
        public double averageBytesPerSecond() { return sessionSeconds <= 0 ? 0 : totalBytes() / sessionSeconds; }
        public Peak peak(int seconds) {
            for (Peak peak : peaks) if (peak.seconds() == seconds) return peak;
            throw new IllegalArgumentException("No " + seconds + "-second window");
        }
    }
}
