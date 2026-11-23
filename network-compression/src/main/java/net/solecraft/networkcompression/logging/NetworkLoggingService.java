package net.solecraft.networkcompression.logging;

import com.google.gson.JsonObject;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import net.solecraft.networkcompression.metrics.ConnectionMetrics;
import net.solecraft.networkcompression.metrics.TrafficMeter;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;

/**
 * Attaches the framed-traffic counter to every joining player and owns their {@link ConnectionMetrics}.
 * Production output is the human-readable console summary at disconnect (live lines come from
 * {@link ConsoleReporter}); detailed JSON intervals go only to the optional {@link DebugLog}.
 * Scope: framed game bytes after join; excludes TCP/IP headers, HTTP and login/configuration.
 */
public final class NetworkLoggingService implements Listener, AutoCloseable {
    static final String HANDLER_NAME = "solecraft-network-log";
    static final int DEBUG_SCHEMA = 2;
    private final Plugin plugin;
    private final DebugLog debugLog;
    private final long debugIntervalSeconds;
    private final Consumer<String> console;
    private final Map<UUID, Session> sessions = new ConcurrentHashMap<>();
    private volatile boolean started;
    private String serverVersion = "unknown";

    /** Metering only: no console lines and no debug file. */
    public NetworkLoggingService(Plugin plugin) {
        this(plugin, DebugLog.DISABLED, 10, line -> { });
    }

    public NetworkLoggingService(Plugin plugin, DebugLog debugLog, long debugIntervalSeconds, Consumer<String> console) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.debugLog = Objects.requireNonNull(debugLog, "debugLog");
        this.debugIntervalSeconds = NetworkLogInterval.boundedSummaryIntervalSeconds(debugIntervalSeconds);
        this.console = Objects.requireNonNull(console, "console");
    }

    /** Retires the superseded standalone logger, which would install a second counter. */
    public static boolean retireLegacyLogger(PluginManager manager) {
        Plugin legacy = manager.getPlugin("SolecraftNetworkLogging");
        if (legacy == null || !legacy.isEnabled()) return false;
        manager.disablePlugin(legacy);
        return true;
    }

    public record WireSnapshot(long txBytes, long rxBytes) {}

    /** Same measurement boundary as the periodic wire records; caller must own the event loop. */
    public static WireSnapshot wireSnapshot(Channel channel) {
        if (!channel.eventLoop().inEventLoop()) throw new IllegalStateException("Wire snapshot requires the event loop");
        TrafficCounter counter = channel.pipeline().get(TrafficCounter.class);
        return counter == null ? null : new WireSnapshot(counter.txBytes(), counter.rxBytes());
    }

    /** Registers listeners and attaches to players already online. Safe to call more than once. */
    public void start() {
        if (started) return;
        started = true;
        serverVersion = plugin.getServer().getVersion();
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        plugin.getServer().getOnlinePlayers().forEach(this::attach);
    }

    /** Metrics of every metered connection; safe from any thread. */
    public Collection<ConnectionMetrics> activeMetrics() {
        List<ConnectionMetrics> active = new ArrayList<>();
        for (Session session : sessions.values()) if (session.attached) active.add(session.metrics);
        return active;
    }

    public ConnectionMetrics metrics(UUID playerId) {
        Session session = sessions.get(playerId);
        return session == null || !session.attached ? null : session.metrics;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        if (started) attach(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        Session session = sessions.remove(event.getPlayer().getUniqueId());
        if (session != null) closeOnEventLoop(session, "player_quit");
    }

    /** Unregisters events and schedules final records plus handler removal. Safe to call more than once. */
    @Override public void close() {
        if (!started) return;
        started = false;
        HandlerList.unregisterAll(this);
        for (Session session : new ArrayList<>(sessions.values())) closeOnEventLoop(session, "plugin_disable");
        sessions.clear();
    }

    private void attach(Player player) {
        try {
            Object handle = player.getClass().getMethod("getHandle").invoke(player);
            Channel channel = (Channel) field(field(field(handle, "connection"), "connection"), "channel");
            Session session = new Session(player.getUniqueId(), player.getName(), channel);
            channel.eventLoop().execute(() -> attachOnEventLoop(session));
        } catch (ReflectiveOperationException | RuntimeException failure) {
            plugin.getLogger().warning("Traffic metering unavailable for " + player.getName() + ": " + failure.getClass().getSimpleName());
        }
    }

    private void attachOnEventLoop(Session session) {
        Channel channel = session.channel;
        if (!started || !plugin.isEnabled() || !channel.isActive()) return;
        if (channel.pipeline().context("splitter") == null || channel.pipeline().context("prepender") == null) {
            session.emitDebug("attach_failed", "unsupported_pipeline");
            return;
        }
        if (channel.pipeline().context(HANDLER_NAME) != null) {
            session.emitDebug("attach_failed", "handler_already_present");
            return;
        }
        Session previous = sessions.put(session.playerId, session);
        if (previous != null) closeOnEventLoop(previous, "replaced_connection");
        session.metrics = ConnectionMetrics.attach(channel, session.playerId, session.playerName);
        session.counter = new TrafficCounter(session.metrics.meter());
        channel.pipeline().addBefore("splitter", HANDLER_NAME, session.counter);
        session.beginMeasurement(System.nanoTime());
        session.attached = true;
        session.emitDebug("session_start", "game_phase_only");
        session.tickTask = channel.eventLoop().scheduleAtFixedRate(() -> session.metrics.tick(System.nanoTime()),
                1, 1, TimeUnit.SECONDS);
        if (debugLog.enabled()) {
            session.debugTask = channel.eventLoop().scheduleWithFixedDelay(session::emitPeriodicSummary,
                    debugIntervalSeconds, debugIntervalSeconds, TimeUnit.SECONDS);
        }
        channel.closeFuture().addListener(ignored -> session.close("channel_closed"));
    }

    private void closeOnEventLoop(Session session, String reason) {
        if (session.channel.eventLoop().inEventLoop()) {
            session.close(reason);
            return;
        }
        try {
            session.channel.eventLoop().execute(() -> session.close(reason));
        } catch (RejectedExecutionException shuttingDown) {
            plugin.getLogger().warning("Traffic metering cleanup skipped for " + session.playerName + ": event loop stopped");
        }
    }

    private static Object field(Object object, String name) throws ReflectiveOperationException {
        for (Class<?> type = object.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(object);
            } catch (NoSuchFieldException ignored) {
                // Continue through version-scoped Paper internals.
            }
        }
        throw new NoSuchFieldException(name);
    }

    private final class Session {
        final UUID playerId;
        final UUID sessionId = UUID.randomUUID();
        final String playerName;
        final Channel channel;
        final long attachRequestedNanos = System.nanoTime();
        volatile ConnectionMetrics metrics;
        volatile boolean attached;
        TrafficCounter counter;
        long measurementStartNanos;
        long previousNanos;
        long previousTxBytes;
        long previousRxBytes;
        ScheduledFuture<?> tickTask;
        ScheduledFuture<?> debugTask;
        boolean measurementStarted;
        boolean closed;

        Session(UUID playerId, String playerName, Channel channel) {
            this.playerId = playerId;
            this.playerName = playerName;
            this.channel = channel;
        }

        void beginMeasurement(long attachedNanos) {
            measurementStartNanos = attachedNanos;
            previousNanos = attachedNanos;
            measurementStarted = true;
        }

        void emitDebug(String action, String reason) {
            emitDebug(action, reason, 0L);
        }

        void emitPeriodicSummary() {
            emitDebug("summary", "periodic", TimeUnit.SECONDS.toNanos(debugIntervalSeconds));
        }

        void emitDebug(String action, String reason, long expectedIntervalNanos) {
            if (!debugLog.enabled()) return;
            long now = System.nanoTime();
            if (!measurementStarted) beginMeasurement(now);
            long tx = counter == null ? 0 : counter.txBytes();
            long rx = counter == null ? 0 : counter.rxBytes();
            NetworkLogInterval interval = NetworkLogInterval.between(attachRequestedNanos, measurementStartNanos,
                    previousNanos, now, expectedIntervalNanos, previousTxBytes, previousRxBytes, tx, rx);
            JsonObject output = new JsonObject();
            output.addProperty("schema", DEBUG_SCHEMA);
            output.addProperty("time_utc", Instant.now().toString());
            output.addProperty("action", action);
            output.addProperty("reason", reason);
            output.addProperty("session", sessionId.toString());
            output.addProperty("channel_id", channel.id().asLongText());
            output.addProperty("player_uuid", playerId.toString());
            output.addProperty("player", playerName);
            output.addProperty("measurement", "framed_game_bytes_after_join");
            output.addProperty("server_version", serverVersion);
            output.addProperty("plugin_version", plugin.getPluginMeta().getVersion());
            output.addProperty("session_seconds", interval.sessionSeconds());
            output.addProperty("interval_seconds", interval.intervalSeconds());
            output.addProperty("attach_delay_ms", interval.attachDelayMillis());
            output.addProperty("timer_lag_ms", interval.timerLagMillis());
            output.addProperty("tx_bytes", interval.txBytes());
            output.addProperty("rx_bytes", interval.rxBytes());
            output.addProperty("interval_tx_bytes", interval.intervalTxBytes());
            output.addProperty("interval_rx_bytes", interval.intervalRxBytes());
            output.addProperty("tx_Bps", interval.txBytesPerSecond());
            output.addProperty("rx_Bps", interval.rxBytesPerSecond());
            output.addProperty("combined_Bps", interval.combinedBytesPerSecond());
            if (metrics != null) addMeterFields(output, metrics.meter().snapshot(now));
            output.addProperty("neb_handler_present", channel.pipeline().context("solecraft-neb") != null);
            debugLog.write("network-log", output);
            previousNanos = now;
            previousTxBytes = interval.txBytes();
            previousRxBytes = interval.rxBytes();
        }

        void close(String reason) {
            if (closed) return;
            closed = true;
            if (tickTask != null) tickTask.cancel(false);
            if (debugTask != null) debugTask.cancel(false);
            emitDebug("session_end", reason);
            if (attached) {
                TrafficMeter.Snapshot last = metrics.tick(System.nanoTime());
                console.accept(TrafficFormat.sessionEndLine(metrics, last, reason));
            }
            ChannelHandlerContext installed = channel.pipeline().context(HANDLER_NAME);
            if (installed != null && installed.handler() == counter) channel.pipeline().remove(counter);
            sessions.remove(playerId, this);
        }
    }

    /** Peak and packet-rate fields added to every debug interval record (schema 2). */
    static void addMeterFields(JsonObject output, TrafficMeter.Snapshot snapshot) {
        for (TrafficMeter.Peak peak : snapshot.peaks()) {
            String prefix = "peak_" + peak.seconds() + "s_";
            output.addProperty(prefix + "Bps", peak.combinedBytesPerSecond());
            output.addProperty(prefix + "tx_Bps", peak.txBytesPerSecond());
            output.addProperty(prefix + "rx_Bps", peak.rxBytesPerSecond());
            output.addProperty(prefix + "end_session_second", peak.endSecond());
        }
        output.addProperty("tx_frames", snapshot.txFrames());
        output.addProperty("rx_reads", snapshot.rxReads());
        output.addProperty("tx_segments_estimate", snapshot.txSegments());
        output.addProperty("rx_segments_estimate", snapshot.rxSegments());
        output.addProperty("tcp_ip_header_bytes_estimate", snapshot.estimatedHeaderBytes());
    }
}
