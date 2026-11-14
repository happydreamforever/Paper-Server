package net.solecraft.networkcompression;

import com.destroystokyo.paper.event.player.PlayerPostRespawnEvent;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.solecraft.networkcompression.transport.NebPaperConnection;
import net.solecraft.networkcompression.transport.wire.NebCompression;
import net.solecraft.networkcompression.logging.NetworkLoggingService;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.plugin.java.JavaPlugin;

/** One deployable plugin owns both the optional transport and traffic diagnostics. */
public final class NetworkCompressionPlugin extends JavaPlugin implements Listener {
    private final Map<UUID, NebPaperConnection> connections = new ConcurrentHashMap<>();
    private NetworkLoggingService logging;
    private NebPaperConnection.Options options;
    private boolean transportEnabled;

    @Override public void onEnable() {
        saveDefaultConfig();
        options = new NebPaperConnection.Options(getConfig().getBoolean("diagnostics.enabled", true),
            getConfig().getBoolean("diagnostics.chunk-details", false),
            getConfig().getInt("diagnostics.summary-interval-seconds", 10),
            getConfig().getInt("transport.batch-wait-ms", 20),
            getConfig().getInt("transport.initial-terrain-wait-ms", 15000));
        transportEnabled = getConfig().getBoolean("transport.enabled", true)
            && !Boolean.getBoolean("solecraft.neb.disabled");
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
        if (getConfig().getBoolean("logging.enabled", true)) {
            if (NetworkLoggingService.retireLegacyLogger(getServer().getPluginManager())) {
                getLogger().warning("Disabled the superseded SolecraftNetworkLogging plugin; consolidated logging now owns traffic measurement. Remove its redundant JAR before the next restart.");
            }
            logging = new NetworkLoggingService(this);
            logging.start();
        }
        getServer().getPluginManager().registerEvents(this, this);
        if (getServer().getPluginManager().isPluginEnabled("ByteCounter")) {
            getLogger().info("ByteCounter is also installed; it supplies separate diagnostic measurements.");
        }
        if (transportEnabled) getServer().getOnlinePlayers().forEach(this::attach);
        getLogger().info("NEB transport=" + transportEnabled + ", native=Zstd 1.5.7-6, protocols=1/2/3; vanilla clients use normal packets.");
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
        boolean earlyCapable = getConfig().getBoolean("transport.early-terrain-gate", true)
            && player.getListeningPluginChannels().contains(NebPaperConnection.EARLY_CAPABILITY);
        boolean compactCapable = getConfig().getBoolean("transport.compact-headers", true)
            && player.getListeningPluginChannels().contains(NebPaperConnection.COMPACT_CAPABILITY);
        boolean fieldCapable = compactCapable && getConfig().getBoolean("transport.field-codec", true)
            && player.getListeningPluginChannels().contains(NebPaperConnection.FIELD_CAPABILITY);
        NebPaperConnection installed = NebPaperConnection.install(listener, options, earlyCapable, compactCapable, fieldCapable);
        if (installed != null) connections.put(player.getUniqueId(), installed);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void join(PlayerJoinEvent event) { attach(event.getPlayer()); }

    @EventHandler(priority = EventPriority.MONITOR)
    public void quit(PlayerQuitEvent event) {
        NebPaperConnection connection = connections.remove(event.getPlayer().getUniqueId());
        if (connection != null) connection.close();
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void respawning(PlayerRespawnEvent event) {
        NebPaperConnection connection = connections.get(event.getPlayer().getUniqueId());
        if (connection != null) connection.beginWorldChange();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void respawned(PlayerPostRespawnEvent event) { worldChanged(event.getPlayer()); }

    @EventHandler(priority = EventPriority.MONITOR)
    public void worldChanged(PlayerChangedWorldEvent event) { worldChanged(event.getPlayer()); }

    private void worldChanged(Player player) {
        NebPaperConnection connection = connections.get(player.getUniqueId());
        if (connection != null) connection.changeWorld(((CraftPlayer) player).getHandle().level());
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("solecraft.networkcompression.admin")) return true;
        if (args.length > 1 || args.length == 1 && !args[0].equalsIgnoreCase("status")) return false;
        long active = connections.values().stream().filter(NebPaperConnection::isEnabled).count();
        sender.sendMessage("NEB transport available=" + transportEnabled + "; active=" + active
            + "; ordinary/pending=" + connections.values().stream().filter(c -> !c.isClosed() && !c.isEnabled()).count()
            + "; bundled wire logging=" + (logging != null));
        return true;
    }

    @Override public void onDisable() {
        connections.values().forEach(NebPaperConnection::close);
        connections.clear();
        if (logging != null) logging.close();
    }
}
