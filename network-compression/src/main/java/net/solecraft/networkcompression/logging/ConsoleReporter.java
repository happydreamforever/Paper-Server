package net.solecraft.networkcompression.logging;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import net.kyori.adventure.text.Component;
import net.solecraft.networkcompression.metrics.ConnectionMetrics;
import net.solecraft.networkcompression.metrics.TrafficMeter;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

/**
 * Live traffic on the server console: one line per player every {@code console.interval-seconds},
 * plus the one-second {@code /networkcompression watch} feed (console log or a player's action bar).
 * Periodic lines run on their own wall-clock timer: Bukkit timers count server ticks, so a lagging
 * server would stretch a 10 s interval to 20 s or more.
 */
public final class ConsoleReporter implements AutoCloseable {
    private final Plugin plugin;
    private final NetworkLoggingService traffic;
    private final int intervalSeconds;
    private final long quietBelowBytesPerSecond;
    private final Map<ConnectionMetrics, TrafficMeter.Snapshot> previous = new ConcurrentHashMap<>();
    private final Set<UUID> playerWatchers = ConcurrentHashMap.newKeySet();
    private volatile boolean consoleWatching;
    private ScheduledExecutorService periodicTimer;
    private BukkitTask watchTask;

    public ConsoleReporter(Plugin plugin, NetworkLoggingService traffic, int intervalSeconds, long quietBelowBytesPerSecond) {
        this.plugin = plugin;
        this.traffic = traffic;
        this.intervalSeconds = intervalSeconds;
        this.quietBelowBytesPerSecond = quietBelowBytesPerSecond;
    }

    /** {@code periodic} false keeps only the on-demand watch feed. */
    public void start(boolean periodic) {
        if (periodic && intervalSeconds > 0) {
            periodicTimer = Executors.newSingleThreadScheduledExecutor(task -> {
                Thread thread = new Thread(task, "solecraft-network-console");
                thread.setDaemon(true);
                return thread;
            });
            periodicTimer.scheduleAtFixedRate(this::reportSafely, intervalSeconds, intervalSeconds, TimeUnit.SECONDS);
        }
        watchTask = plugin.getServer().getScheduler().runTaskTimer(plugin, this::watchTick, 20L, 20L);
    }

    /** A failed report must not cancel the fixed-rate schedule. */
    private void reportSafely() {
        try { report(); }
        catch (RuntimeException failure) { plugin.getLogger().log(Level.WARNING, "Traffic report failed", failure); }
    }

    void report() {
        Collection<ConnectionMetrics> active = traffic.activeMetrics();
        previous.keySet().retainAll(active);
        double totalRate = 0;
        for (ConnectionMetrics metrics : active) {
            TrafficMeter.Snapshot now = metrics.snapshot();
            TrafficMeter.Snapshot before = previous.put(metrics, now);
            if (before == null) before = TrafficMeter.Snapshot.EMPTY;
            double seconds = now.sessionSeconds() - before.sessionSeconds();
            if (seconds <= 0) continue;
            double rate = (now.totalBytes() - before.totalBytes()) / seconds;
            totalRate += rate;
            if (rate < quietBelowBytesPerSecond) continue;
            plugin.getLogger().info(TrafficFormat.periodicLine(metrics, now, before));
        }
        if (active.size() > 1 && totalRate >= quietBelowBytesPerSecond) {
            plugin.getLogger().info("all " + active.size() + " players | now " + TrafficFormat.rate(totalRate));
        }
    }

    /** Toggles the one-second feed for this sender; returns true when it is now on. */
    public boolean toggleWatch(CommandSender sender) {
        if (sender instanceof Player player) {
            if (playerWatchers.remove(player.getUniqueId())) return false;
            playerWatchers.add(player.getUniqueId());
            return true;
        }
        consoleWatching = !consoleWatching;
        return consoleWatching;
    }

    private void watchTick() {
        if (!consoleWatching && playerWatchers.isEmpty()) return;
        List<String> lines = new ArrayList<>();
        for (ConnectionMetrics metrics : traffic.activeMetrics()) lines.add(TrafficFormat.watchLine(metrics, metrics.snapshot()));
        if (lines.isEmpty()) lines.add("no metered players online");
        if (consoleWatching) lines.forEach(line -> plugin.getLogger().info("[watch] " + line));
        for (UUID id : playerWatchers) {
            Player player = plugin.getServer().getPlayer(id);
            if (player == null) { playerWatchers.remove(id); continue; }
            String bar = lines.size() == 1 ? lines.getFirst() : lines.size() + " players | " + lines.getFirst();
            player.sendActionBar(Component.text(bar));
        }
    }

    @Override public void close() {
        if (periodicTimer != null) periodicTimer.shutdownNow();
        if (watchTask != null) watchTask.cancel();
        playerWatchers.clear();
        consoleWatching = false;
    }
}
