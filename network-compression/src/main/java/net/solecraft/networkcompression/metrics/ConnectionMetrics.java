package net.solecraft.networkcompression.metrics;

import io.netty.channel.Channel;
import io.netty.util.AttributeKey;
import java.util.UUID;

/**
 * Per-connection traffic and transport state, stored on the Netty channel so the wire counter,
 * the NEB adapter, console reports and commands all read one object. The meter is written only on
 * the channel event loop; {@link #tick} publishes immutable snapshots for other threads.
 */
public final class ConnectionMetrics {
    private static final AttributeKey<ConnectionMetrics> KEY = AttributeKey.valueOf("solecraft.network-metrics.v1");
    private final UUID playerId;
    private final String playerName;
    private final long startedMillis = System.currentTimeMillis();
    private final TrafficMeter meter = new TrafficMeter(System.nanoTime());
    private volatile TrafficMeter.Snapshot snapshot = TrafficMeter.Snapshot.EMPTY;
    private volatile TransportView transport = TransportView.NOT_INSTALLED;

    private ConnectionMetrics(UUID playerId, String playerName) {
        this.playerId = playerId;
        this.playerName = playerName;
    }

    /** Returns the channel's metrics, creating them on first use. Safe from any thread. */
    public static ConnectionMetrics attach(Channel channel, UUID playerId, String playerName) {
        ConnectionMetrics created = new ConnectionMetrics(playerId, playerName);
        ConnectionMetrics existing = channel.attr(KEY).setIfAbsent(created);
        return existing == null ? created : existing;
    }

    public static ConnectionMetrics get(Channel channel) {
        return channel.attr(KEY).get();
    }

    public UUID playerId() { return playerId; }
    public String playerName() { return playerName; }
    public long startedMillis() { return startedMillis; }
    /** Event loop only. */
    public TrafficMeter meter() { return meter; }

    /** Event loop only: closes finished seconds and publishes a fresh snapshot. */
    public TrafficMeter.Snapshot tick(long nowNanos) {
        TrafficMeter.Snapshot fresh = meter.snapshot(nowNanos);
        snapshot = fresh;
        return fresh;
    }

    /** Latest published snapshot, at most about one second old. */
    public TrafficMeter.Snapshot snapshot() { return snapshot; }
    public TransportView transport() { return transport; }
    public void transport(TransportView view) { transport = view; }

    /** Wall-clock time at which a session second ended, for peak timestamps. */
    public long wallClockMillis(long sessionSecond) {
        return startedMillis + sessionSecond * 1000L;
    }

    /** Compressed-transport state as last published by the NEB adapter. */
    public record TransportView(State state, int protocol, boolean compactHeaders, boolean fieldCodec, boolean inlineFrames,
                                long cacheReferences, long fullChunks, long cacheMisses, long avoidedChunkBytes,
                                long codecChunks, long codecOriginalBytes, long codecEncodedBytes) {
        public static final TransportView NOT_INSTALLED = new TransportView(State.NOT_INSTALLED, 0, false, false, false, 0, 0, 0, 0);

        public TransportView(State state, int protocol, boolean compactHeaders, boolean fieldCodec, boolean inlineFrames,
                             long cacheReferences, long fullChunks, long cacheMisses, long avoidedChunkBytes) {
            this(state, protocol, compactHeaders, fieldCodec, inlineFrames, cacheReferences, fullChunks, cacheMisses,
                avoidedChunkBytes, 0, 0, 0);
        }

        public enum State {
            /** Transport disabled in config or unavailable on this server. */
            NOT_INSTALLED,
            /** Offer sent; waiting for a capable client to finish the handshake. */
            NEGOTIATING,
            /** Compressed transport active. */
            ACTIVE,
            /** No handshake after the waiting period: vanilla or incompatible client. */
            UNCOMPRESSED,
            /** Adapter closed. */
            CLOSED
        }
    }
}
