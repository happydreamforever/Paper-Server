package net.solecraft.networkcompression;

import com.destroystokyo.paper.event.player.PlayerPostRespawnEvent;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import net.solecraft.networkcompression.logging.ConsoleReporter;
import net.solecraft.networkcompression.logging.DebugLog;
import net.solecraft.networkcompression.logging.NetworkLoggingService;
import net.solecraft.networkcompression.logging.TrafficFormat;
import net.solecraft.networkcompression.metrics.ConnectionMetrics;
import net.solecraft.networkcompression.recording.PacketRecording;
import net.solecraft.networkcompression.transport.NebPaperConnection;
import net.solecraft.networkcompression.transport.wire.NebCompression;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.plugin.java.JavaPlugin;

/** One deployable plugin owns the optional transport, traffic metering and its reports. */
public final class NetworkCompressionPlugin extends JavaPlugin implements Listener {
    private final Map<UUID, NebPaperConnection> connections = new ConcurrentHashMap<>();
    private PluginSettings settings;
    private DebugLog debugLog = DebugLog.DISABLED;
    private NetworkLoggingService traffic;
    private ConsoleReporter reporter;
    private NebPaperConnection.Options options;
    private boolean transportEnabled;

    @Override public void onEnable() {
        migrateConfig();
        saveDefaultConfig();
        reloadConfig();
        settings = PluginSettings.read(getConfig());
        if (settings.debugFileLogging()) {
            debugLog = DebugLog.files(getDataFolder().toPath().resolve("debug"), settings.debugMaxFileBytes());
        }
        Consumer<String> console = settings.consoleEnabled() ? getLogger()::info : line -> { };
        options = new NebPaperConnection.Options(settings.debugFileLogging(), settings.debugChunkDetails(),
            settings.debugSummarySeconds(), settings.batchWaitMillis(), settings.initialTerrainWaitMillis(),
            debugLog, console, new PacketRecording.Settings(settings.packetRecording(),
                getDataFolder().toPath().resolve("debug").resolve("packet-recordings"), settings.packetRecordingLimitBytes(),
                getLogger()));
        transportEnabled = settings.transportEnabled() && !Boolean.getBoolean("solecraft.neb.disabled");
        if (!getServer().getMinecraftVersion().equals("1.21.11")) {
            getLogger().severe("NEB transport requires Paper 1.21.11; transport is disabled.");
            transportEnabled = false;
        }
        if (transportEnabled) {
            try (NebCompression sender = new NebCompression(); NebCompression receiver = new NebCompression()) {
                byte[] probe = "solecraft-neb-native-self-test".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                if (!Arrays.equals(probe, receiver.decompress(sender.compress(probe), probe.length))) {
                    throw new IllegalStateException("Zstd native round trip failed");
                }
                NebPaperConnection.verifyCompatibility();
            } catch (RuntimeException | LinkageError failure) {
                transportEnabled = false;
                getLogger().severe("NEB transport disabled: " + failure + "; ordinary Minecraft traffic remains available.");
            }
        }
        if (NetworkLoggingService.retireLegacyLogger(getServer().getPluginManager())) {
            getLogger().warning("Disabled the superseded SolecraftNetworkLogging plugin; this plugin meters traffic itself. Remove its JAR before the next restart.");
        }
        traffic = new NetworkLoggingService(this, debugLog, settings.debugSummarySeconds(), console);
        traffic.start();
        reporter = new ConsoleReporter(this, traffic, settings.consoleIntervalSeconds(), settings.consoleQuietBelowBytesPerSecond());
        reporter.start(settings.consoleEnabled());
        getServer().getPluginManager().registerEvents(this, this);
        if (getServer().getPluginManager().isPluginEnabled("ByteCounter")) {
            getLogger().info("ByteCounter is also installed; it supplies separate diagnostic measurements.");
        }
        if (transportEnabled && settings.chunkCodec() && getConfig().getBoolean("transport.baseline", true)) {
            if (settings.nearTerrainFirst()) terrainHold = new net.solecraft.networkcompression.baseline.TerrainHold(message -> getLogger().info(message));
            startBaseline();
        }
        limitTerrainRate(getConfig().getDouble("transport.terrain-chunks-per-second", 0));
        if (transportEnabled) getServer().getOnlinePlayers().forEach(this::attach);
        getLogger().info("NEB transport=" + transportEnabled + " (Zstd 1.5.7-6 bundled, protocols 1/2/3; vanilla clients use normal packets)"
            + "; batch=" + settings.batchWaitMillis() + "ms; inline-frames=" + (settings.inlineFrames() ? "on" : "off")
            + "; console=" + (settings.consoleEnabled() ? "every " + settings.consoleIntervalSeconds() + "s" : "off")
            + "; debug-log=" + (settings.debugFileLogging() ? "plugins/" + getName() + "/debug" : "off")
            + "; packet-recording=" + (settings.packetRecording() ? "ON" : "off"));
        if (Boolean.getBoolean(PluginSettings.LEGACY_RECORDING_PROPERTY)) {
            getLogger().warning("-D" + PluginSettings.LEGACY_RECORDING_PROPERTY + " is deprecated; use debug.packet-recording in config.yml.");
        }
    }

    /**
     * Rewrites an older config.yml in the current layout (new keys, current comments) while keeping
     * every value the user set; the old file stays next to it as {@code config.v<N>.yml.bak}.
     */
    private void migrateConfig() {
        File file = new File(getDataFolder(), "config.yml");
        if (!file.isFile()) return;
        YamlConfiguration stored = YamlConfiguration.loadConfiguration(file);
        int version = PluginSettings.storedVersion(stored);
        if (version >= PluginSettings.CONFIG_VERSION) return;
        File backup = new File(getDataFolder(), "config.v" + version + ".yml.bak");
        try {
            Files.copy(file.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException failure) {
            getLogger().severe("Could not back up config.yml for migration; keeping it unchanged: " + failure);
            return;
        }
        saveResource("config.yml", true);
        reloadConfig();
        List<String> notes = PluginSettings.migrate(stored, getConfig());
        saveConfig();
        getLogger().warning("Updated config.yml from version " + version + " to " + PluginSettings.CONFIG_VERSION
            + "; your settings were kept (old file: " + backup.getName() + ").");
        notes.forEach(note -> getLogger().warning("  " + note));
    }

    /** Sends far terrain later after joins and teleports; null when switched off or without prediction. */
    private net.solecraft.networkcompression.baseline.TerrainHold terrainHold;

    /** Paper's own per-player chunk send limit before this plugin changed it, or null when it was left alone. */
    private Double previousChunkSendRate;

    /**
     * Caps how fast terrain is sent to each player, which bounds the traffic of joining, teleporting and
     * exploring at the price of terrain appearing later. This is Paper's chunk send limit, so it applies to
     * every player, with or without the client mod; Paper does not allow less than one chunk per second.
     */
    private void limitTerrainRate(double chunksPerSecond) {
        if (chunksPerSecond <= 0) return;
        try {
            var loading = io.papermc.paper.configuration.GlobalConfiguration.get().chunkLoadingBasic;
            previousChunkSendRate = loading.playerMaxChunkSendRate;
            loading.playerMaxChunkSendRate = Math.max(1, chunksPerSecond);
            getLogger().info("Terrain is limited to " + loading.playerMaxChunkSendRate + " chunks per second per player (all players).");
        } catch (RuntimeException | LinkageError unavailable) {
            getLogger().warning("Could not limit the chunk send rate: " + unavailable);
        }
    }

    /** Creates the baseline world on the first tick (worlds are not yet loaded during onEnable) and generates what clients ask for. */
    private void startBaseline() {
        getServer().getScheduler().runTask(this, () -> {
            try {
                var overworld = ((CraftWorld) getServer().getWorlds().get(0)).getHandle();
                if (overworld.paperConfig().anticheat.antiXray.enabled) {
                    getLogger().warning("Baseline terrain prediction is off: anti-xray is enabled and the baseline reveals the world seed.");
                    return;
                }
                boolean structures = overworld.getServer().getWorldData().worldGenOptions().generateStructures();
                net.solecraft.networkcompression.baseline.BaselineWorld.create(this, overworld.getSeed(), structures);
            } catch (RuntimeException | LinkageError failure) {
                getLogger().severe("Baseline world unavailable; terrain coding continues without it: " + failure);
                return;
            }
            getLogger().info("Baseline terrain prediction on (seed is sent to capable clients).");
            getServer().getScheduler().runTaskTimer(this, this::baselineTick, 20L, 10L);
        });
    }

    /** Generates the regions the clients are generating themselves, and widens any held send distance. */
    private void baselineTick() {
        var baseline = net.solecraft.networkcompression.baseline.BaselineWorld.get();
        if (baseline == null) return;
        var asked = new java.util.ArrayList<long[]>();
        for (Player player : getServer().getOnlinePlayers()) {
            var connection = connections.get(player.getUniqueId());
            if (connection == null || !connection.baselineOffered() || player.getWorld().getEnvironment() != org.bukkit.World.Environment.NORMAL) continue;
            asked.add(net.solecraft.networkcompression.baseline.BaselineWorld.nearby(connection.wantedRegions(),
                player.getLocation().getBlockX() >> 4, player.getLocation().getBlockZ() >> 4, player.getViewDistance()));
        }
        // Each client lists its regions most urgent first: take one from every client in turn.
        var wanted = new java.util.LinkedHashSet<Long>();
        for (int turn = 0, left = asked.size(); left > 0; turn++) {
            left = 0;
            for (long[] regions : asked) if (turn < regions.length) { wanted.add(regions[turn]); left++; }
        }
        baseline.players(asked.size());
        if (!asked.isEmpty()) baseline.want(wanted.stream().map(key -> new long[] {(int) (long) key, (int) (key >> 32)}).toList());
        if (terrainHold != null) terrainHold.tick(getServer()::getPlayer);
    }

    private void attach(Player player) {
        if (!transportEnabled || !player.isOnline()) return;
        var listener = ((CraftPlayer) player).getHandle().connection;
        if (listener.connection.channel.pipeline().get(NebPaperConnection.NAME) != null) {
            getLogger().warning("NEB adapter already owns the connection for " + player.getUniqueId() + "; duplicate installation skipped.");
            return;
        }
        NebPaperConnection previous = connections.remove(player.getUniqueId());
        if (previous != null) previous.close();
        boolean earlyCapable = settings.earlyTerrainGate()
            && player.getListeningPluginChannels().contains(NebPaperConnection.EARLY_CAPABILITY);
        boolean compactCapable = settings.compactHeaders()
            && player.getListeningPluginChannels().contains(NebPaperConnection.COMPACT_CAPABILITY);
        boolean fieldCapable = compactCapable && settings.fieldCodec()
            && player.getListeningPluginChannels().contains(NebPaperConnection.FIELD_CAPABILITY);
        boolean inlineCapable = settings.inlineFrames()
            && player.getListeningPluginChannels().contains(NebPaperConnection.INLINE_CAPABILITY);
        var codecSupport = settings.chunkCodec() && inlineCapable ? net.solecraft.networkcompression.chunkcodec.ChunkCodecSupport.get() : null;
        boolean chunkCodecCapable = codecSupport != null && player.getListeningPluginChannels().contains(codecSupport.capability());
        boolean baselineCapable = chunkCodecCapable && net.solecraft.networkcompression.baseline.BaselineWorld.get() != null
            && player.getListeningPluginChannels().contains(codecSupport.baselineCapability());
        var extras = new NebPaperConnection.Extras(
            settings.compactMovement() && player.getListeningPluginChannels().contains(NebPaperConnection.MOVE_CAPABILITY),
            player.getListeningPluginChannels().contains(NebPaperConnection.IMPLICIT_CACHE_CAPABILITY));
        NebPaperConnection installed = NebPaperConnection.install(listener, options, earlyCapable, compactCapable,
            fieldCapable, inlineCapable, chunkCodecCapable, baselineCapable,
            inlineCapable && player.getListeningPluginChannels().contains(NebPaperConnection.LIGHT_DELTA_CAPABILITY), extras);
        if (installed != null) connections.put(player.getUniqueId(), installed);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void join(PlayerJoinEvent event) { attach(event.getPlayer()); }

    @EventHandler(priority = EventPriority.MONITOR)
    public void joined(PlayerJoinEvent event) { holdFarTerrain(event.getPlayer(), event.getPlayer().getWorld()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void teleported(PlayerTeleportEvent event) {
        var from = event.getFrom();
        var to = event.getTo();
        if (to.getWorld() == null) return;
        // Short hops stay inside terrain both sides already hold.
        if (from.getWorld() == to.getWorld() && Math.abs(from.getX() - to.getX()) < 96 && Math.abs(from.getZ() - to.getZ()) < 96) return;
        holdFarTerrain(event.getPlayer(), to.getWorld());
    }

    private void holdFarTerrain(Player player, org.bukkit.World world) {
        var connection = connections.get(player.getUniqueId());
        if (terrainHold != null && connection != null && world.getEnvironment() == org.bukkit.World.Environment.NORMAL) {
            terrainHold.start(player, connection);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void quit(PlayerQuitEvent event) {
        if (terrainHold != null) terrainHold.forget(event.getPlayer().getUniqueId());
        NebPaperConnection connection = connections.remove(event.getPlayer().getUniqueId());
        if (connection != null) connection.close();
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void respawning(PlayerRespawnEvent event) {
        NebPaperConnection connection = connections.get(event.getPlayer().getUniqueId());
        if (connection != null) connection.beginWorldChange();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void respawned(PlayerPostRespawnEvent event) {
        worldChanged(event.getPlayer());
        holdFarTerrain(event.getPlayer(), event.getPlayer().getWorld());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void worldChanged(PlayerChangedWorldEvent event) { worldChanged(event.getPlayer()); }

    private void worldChanged(Player player) {
        NebPaperConnection connection = connections.get(player.getUniqueId());
        if (connection != null) connection.changeWorld(((CraftPlayer) player).getHandle().level());
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("solecraft.networkcompression.admin")) return true;
        String action = args.length == 0 ? "status" : args[0].toLowerCase(Locale.ROOT);
        switch (action) {
            case "status" -> {
                if (args.length > 1) return false;
                long active = connections.values().stream().filter(NebPaperConnection::isEnabled).count();
                sender.sendMessage("NEB transport available=" + transportEnabled + "; active=" + active
                    + "; ordinary/pending=" + connections.values().stream().filter(c -> !c.isClosed() && !c.isEnabled()).count()
                    + "; metered players=" + traffic.activeMetrics().size());
                sender.sendMessage("console=" + (settings.consoleEnabled() ? "every " + settings.consoleIntervalSeconds() + "s" : "off")
                    + "; debug-log=" + (settings.debugFileLogging() ? "on" : "off")
                    + "; packet-recording=" + (settings.packetRecording() ? "on" : "off")
                    + "; plugin " + getPluginMeta().getVersion());
            }
            case "stats" -> {
                if (args.length > 2) return false;
                Collection<ConnectionMetrics> selected = new ArrayList<>();
                if (args.length == 2) {
                    Player player = getServer().getPlayerExact(args[1]);
                    ConnectionMetrics metrics = player == null ? null : traffic.metrics(player.getUniqueId());
                    if (metrics == null) { sender.sendMessage("No metered connection for " + args[1]); return true; }
                    selected.add(metrics);
                } else selected.addAll(traffic.activeMetrics());
                if (selected.isEmpty()) sender.sendMessage("No metered players online.");
                for (ConnectionMetrics metrics : selected) TrafficFormat.statsLines(metrics, metrics.snapshot()).forEach(sender::sendMessage);
            }
            case "baseline" -> {
                var baseline = net.solecraft.networkcompression.baseline.BaselineWorld.get();
                sender.sendMessage(baseline == null ? "Baseline terrain prediction is off." : baseline.status());
            }
            case "watch" -> {
                if (args.length > 1) return false;
                sender.sendMessage(reporter.toggleWatch(sender)
                    ? "Live traffic every second: on (run again to stop)." : "Live traffic every second: off.");
            }
            default -> { return false; }
        }
        return true;
    }

    @Override public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission("solecraft.networkcompression.admin")) return List.of();
        if (args.length == 1) return List.of("status", "stats", "watch", "baseline").stream().filter(s -> s.startsWith(args[0].toLowerCase(Locale.ROOT))).toList();
        if (args.length == 2 && args[0].equalsIgnoreCase("stats")) {
            return getServer().getOnlinePlayers().stream().map(Player::getName)
                .filter(name -> name.toLowerCase(Locale.ROOT).startsWith(args[1].toLowerCase(Locale.ROOT))).toList();
        }
        return List.of();
    }

    @Override public void onDisable() {
        if (terrainHold != null) terrainHold.releaseAll(getServer()::getPlayer);
        terrainHold = null;
        connections.values().forEach(NebPaperConnection::close);
        connections.clear();
        net.solecraft.networkcompression.baseline.BaselineWorld.shutdown();
        if (previousChunkSendRate != null) {
            io.papermc.paper.configuration.GlobalConfiguration.get().chunkLoadingBasic.playerMaxChunkSendRate = previousChunkSendRate;
            previousChunkSendRate = null;
        }
        if (reporter != null) reporter.close();
        if (traffic != null) traffic.close();
        debugLog.close();
    }
}
