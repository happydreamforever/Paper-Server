package net.solecraft.networkcompression.logging;

import com.google.gson.JsonObject;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;

/** Embeddable post-framing game traffic logger owned by the consolidated plugin. */
public final class NetworkLoggingService implements Listener, AutoCloseable {
    static final String HANDLER_NAME = "solecraft-network-log";
    private final Plugin plugin;
    private final Map<UUID, Session> sessions = new ConcurrentHashMap<>();
    private volatile boolean started;
    private String serverVersion = "unknown";
    private long summaryIntervalSeconds = 10;

    public NetworkLoggingService(Plugin plugin) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
    }

    /** Retire the superseded logger only when consolidated logging was requested. */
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
        summaryIntervalSeconds = NetworkLogInterval.boundedSummaryIntervalSeconds(
                plugin.getConfig().getLong("diagnostics.summary-interval-seconds", 10));
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        plugin.getLogger().info("[network-log] schema=1; measurement=framed_game_bytes; excludes TCP/IP, HTTP "
                + "and pre-join traffic; summary_interval_seconds=" + summaryIntervalSeconds);
        plugin.getServer().getOnlinePlayers().forEach(this::attach);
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
            plugin.getLogger().warning("[network-log] attach_failed player_uuid=" + player.getUniqueId()
                    + " error=" + failure.getClass().getSimpleName());
        }
    }

    private void attachOnEventLoop(Session session) {
        Channel channel = session.channel;
        if (!started || !plugin.isEnabled() || !channel.isActive()) return;
        if (channel.pipeline().context("splitter") == null || channel.pipeline().context("prepender") == null) {
            session.emit("attach_failed", "unsupported_pipeline");
            return;
        }
        if (channel.pipeline().context(HANDLER_NAME) != null) {
            session.emit("attach_failed", "handler_already_present");
            return;
        }
        Session previous = sessions.put(session.playerId, session);
        if (previous != null) closeOnEventLoop(previous, "replaced_connection");
        channel.pipeline().addBefore("splitter", HANDLER_NAME, session.counter);
        session.beginMeasurement(System.nanoTime());
        session.emit("session_start", "game_phase_only");
        session.timer = channel.eventLoop().scheduleWithFixedDelay(session::emitPeriodicSummary,
                summaryIntervalSeconds, summaryIntervalSeconds, TimeUnit.SECONDS);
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
            plugin.getLogger().warning("[network-log] cleanup_skipped player_uuid=" + session.playerId
                    + " reason=event_loop_stopped");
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
        final TrafficCounter counter = new TrafficCounter();
        final long attachRequestedNanos = System.nanoTime();
        long measurementStartNanos;
        long previousNanos;
        long previousTxBytes;
        long previousRxBytes;
        ScheduledFuture<?> timer;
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

        void emit(String action, String reason) {
            emit(action, reason, 0L);
        }

        void emitPeriodicSummary() {
            emit("summary", "periodic", TimeUnit.SECONDS.toNanos(summaryIntervalSeconds));
        }

        void emit(String action, String reason, long expectedIntervalNanos) {
            long now = System.nanoTime();
            if (!measurementStarted) beginMeasurement(now);
            NetworkLogInterval interval = NetworkLogInterval.between(attachRequestedNanos, measurementStartNanos,
                    previousNanos, now, expectedIntervalNanos, previousTxBytes, previousRxBytes,
                    counter.txBytes(), counter.rxBytes());
            JsonObject output = new JsonObject();
            output.addProperty("schema", 1);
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
            output.addProperty("neb_handler_present", channel.pipeline().context("solecraft-neb") != null);
            plugin.getLogger().info("[network-log] " + output);
            previousNanos = now;
            previousTxBytes = interval.txBytes();
            previousRxBytes = interval.rxBytes();
        }

        void close(String reason) {
            if (closed) return;
            closed = true;
            if (timer != null) timer.cancel(false);
            emit("session_end", reason);
            ChannelHandlerContext installed = channel.pipeline().context(HANDLER_NAME);
            if (installed != null && installed.handler() == counter) channel.pipeline().remove(counter);
            sessions.remove(playerId, this);
        }
    }
}
