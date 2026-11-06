package net.solecraft.networklog;

import com.google.gson.JsonObject;
import io.netty.channel.Channel;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

/** Version-scoped reflective access avoids compiling a modified server to measure ordinary traffic. */
public final class NetworkLogPlugin extends JavaPlugin implements Listener {
    private static final String HANDLER = "solecraft-network-log";
    private static final long SUMMARY_INTERVAL_SECONDS = 10L;
    private final Map<UUID, Session> sessions = new ConcurrentHashMap<>();

    @Override public void onEnable() {
        getServer().getPluginManager().registerEvents(this, this);
        getLogger().info("[network-log] schema=1; measurement=framed_game_bytes; excludes TCP/IP, HTTP and pre-join traffic; summaries every 10 seconds");
        getServer().getOnlinePlayers().forEach(this::attach);
    }
    @EventHandler public void join(PlayerJoinEvent event) { attach(event.getPlayer()); }
    @EventHandler public void quit(PlayerQuitEvent event) {
        Session session = sessions.remove(event.getPlayer().getUniqueId());
        if (session != null) session.channel.eventLoop().execute(() -> session.close("player_quit"));
    }
    @Override public void onDisable() {
        sessions.values().forEach(session -> session.channel.eventLoop().execute(() -> session.close("plugin_disable")));
        sessions.clear();
    }
    private void attach(Player player) {
        try {
            Object handle = player.getClass().getMethod("getHandle").invoke(player);
            Channel channel = (Channel) field(field(field(handle, "connection"), "connection"), "channel");
            Session session = new Session(player.getUniqueId(), player.getName(), channel);
            channel.eventLoop().execute(() -> {
                if (!isEnabled() || !channel.isActive()) return;
                if (channel.pipeline().context("splitter") == null || channel.pipeline().context("prepender") == null) {
                    session.emit("attach_failed", "unsupported_pipeline"); return;
                }
                if (channel.pipeline().context(HANDLER) != null) {
                    session.emit("attach_failed", "handler_already_present"); return;
                }
                Session old = sessions.put(player.getUniqueId(), session);
                if (old != null) old.channel.eventLoop().execute(() -> old.close("replaced_connection"));
                channel.pipeline().addBefore("splitter", HANDLER, session.counter);
                session.beginMeasurement(System.nanoTime());
                session.emit("session_start", "game_phase_only");
                session.timer = channel.eventLoop().scheduleWithFixedDelay(session::emitPeriodicSummary,
                        SUMMARY_INTERVAL_SECONDS, SUMMARY_INTERVAL_SECONDS, TimeUnit.SECONDS);
                channel.closeFuture().addListener(future -> session.close("channel_closed"));
            });
        } catch (ReflectiveOperationException | RuntimeException failure) {
            getLogger().warning("[network-log] attach_failed player_uuid=" + player.getUniqueId() + " error=" + failure.getClass().getSimpleName());
        }
    }
    private static Object field(Object object, String name) throws ReflectiveOperationException {
        for (Class<?> type = object.getClass(); type != null; type = type.getSuperclass()) {
            try { Field field = type.getDeclaredField(name); field.setAccessible(true); return field.get(object); }
            catch (NoSuchFieldException ignored) { }
        }
        throw new NoSuchFieldException(name);
    }
    private final class Session {
        final UUID player, id = UUID.randomUUID();
        final String name;
        final Channel channel;
        final TrafficCounter counter = new TrafficCounter();
        final long attachRequestedNanos = System.nanoTime();
        long measurementStartNanos, previousNanos, lastTx, lastRx;
        ScheduledFuture<?> timer;
        boolean measurementStarted;
        boolean closed;
        Session(UUID player, String name, Channel channel) { this.player = player; this.name = name; this.channel = channel; }
        void beginMeasurement(long attachedNanos) {
            measurementStartNanos = attachedNanos;
            previousNanos = attachedNanos;
            measurementStarted = true;
        }
        void emit(String action, String reason) {
            emit(action, reason, 0L);
        }
        void emitPeriodicSummary() {
            emit("summary", "periodic", TimeUnit.SECONDS.toNanos(SUMMARY_INTERVAL_SECONDS));
        }
        void emit(String action, String reason, long expectedIntervalNanos) {
            long now = System.nanoTime();
            if (!measurementStarted) beginMeasurement(now);
            NetworkLogInterval interval = NetworkLogInterval.between(attachRequestedNanos, measurementStartNanos,
                    previousNanos, now, expectedIntervalNanos, lastTx, lastRx, counter.tx, counter.rx);
            JsonObject out = new JsonObject();
            out.addProperty("schema", 1); out.addProperty("time_utc", Instant.now().toString());
            out.addProperty("action", action); out.addProperty("reason", reason);
            out.addProperty("session", id.toString()); out.addProperty("channel_id", channel.id().asLongText());
            out.addProperty("player_uuid", player.toString()); out.addProperty("player", name);
            out.addProperty("measurement", "framed_game_bytes_after_join");
            out.addProperty("server_version", getServer().getVersion());
            out.addProperty("plugin_version", getPluginMeta().getVersion());
            out.addProperty("session_seconds", interval.sessionSeconds()); out.addProperty("interval_seconds", interval.intervalSeconds());
            out.addProperty("attach_delay_ms", interval.attachDelayMillis()); out.addProperty("timer_lag_ms", interval.timerLagMillis());
            out.addProperty("tx_bytes", interval.txBytes()); out.addProperty("rx_bytes", interval.rxBytes());
            out.addProperty("interval_tx_bytes", interval.intervalTxBytes()); out.addProperty("interval_rx_bytes", interval.intervalRxBytes());
            out.addProperty("tx_Bps", interval.txBytesPerSecond()); out.addProperty("rx_Bps", interval.rxBytesPerSecond());
            out.addProperty("combined_Bps", interval.combinedBytesPerSecond());
            out.addProperty("neb_handler_present", channel.pipeline().context("solecraft-neb") != null);
            getLogger().info("[network-log] " + out);
            previousNanos=now; lastTx=interval.txBytes(); lastRx=interval.rxBytes();
        }
        void close(String reason) {
            if (closed) return;
            closed=true; if (timer != null) timer.cancel(false);
            emit("session_end", reason);
            if (channel.pipeline().context(HANDLER) != null) channel.pipeline().remove(HANDLER);
            sessions.remove(player, this);
        }
    }
}
