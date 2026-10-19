package dev.happydreamforever.bandwidthcounter;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;

import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.Collectors;

/**
 * Measures what the server actually spends its bandwidth on, per player:
 * total wire bytes/s plus a breakdown by outbound packet class. Answers
 * "why is a client pulling 4 MB/s" in one session: chunk-dominated traffic
 * means chunk (re)sends; entity/metadata-dominated traffic means a plugin
 * or a farm. See ops/network-tuning/README.md.
 *
 * NMS is accessed reflectively so the plugin compiles against plain
 * paper-api (no paperweight-userdev); Paper 1.20.5+ runs Mojang-mapped,
 * so the field names below are the Mojang names at runtime.
 */
public final class ByteCounterPlugin extends JavaPlugin implements Listener, TabExecutor {

    private static final String PKT_HANDLER = "byte-counter-packets";
    private static final String WIRE_HANDLER = "byte-counter-wire";
    private static final String NMS_PACKET_PREFIX = "net.minecraft.network.protocol.";
    // Handler names differ between vanilla eras; try known anchors, fall back gracefully.
    private static final List<String> ENCODER_NAMES = List.of("packet_encoder", "packet-encoder", "encoder");
    private static final List<String> BYTE_ANCHOR_NAMES = List.of("prepender", "packet-prepender", "compress", "COMPRESS");
    private static final String[] BYTE_ANCHOR_DESC = {
        "post-framing (true wire bytes)", "post-framing (true wire bytes)",
        "post-encode (uncompressed)", "post-encode (uncompressed)",
    };

    private static final class Counters {
        final Map<String, LongAdder> packets = new ConcurrentHashMap<>();
        final LongAdder wireBytes = new LongAdder();
        volatile long stamp = System.nanoTime();
    }

    private final Map<UUID, Counters> counters = new ConcurrentHashMap<>();
    private final Map<UUID, BukkitTask> reporters = new ConcurrentHashMap<>();
    private volatile boolean nmsWarned;
    private volatile boolean anchorWarned;

    private int reportInterval;
    private int topN;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        reportInterval = Math.max(0, getConfig().getInt("auto-report-interval-seconds", 10));
        topN = Math.max(1, getConfig().getInt("top-n", 5));
        getServer().getPluginManager().registerEvents(this, this);
        Objects.requireNonNull(getCommand("bytecounter")).setExecutor(this);
    }

    @Override
    public void onDisable() {
        for (UUID id : List.copyOf(reporters.keySet())) {
            Player p = getServer().getPlayer(id);
            if (p != null) detach(p);
        }
    }

    // ---- attach / detach ---------------------------------------------------

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        attach(event.getPlayer());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        detach(event.getPlayer());
    }

    private void attach(Player player) {
        Channel channel = channelOf(player);
        if (channel == null) {
            return; // channelOf already logged why
        }
        final Counters c = counters.computeIfAbsent(player.getUniqueId(), id -> new Counters());

        final ChannelPipeline pipe = channel.pipeline();
        if (pipe.get(PKT_HANDLER) == null) {
            String encoder = firstPresent(pipe, ENCODER_NAMES);
            ChannelOutboundHandlerAdapter packetCounter = new ChannelOutboundHandlerAdapter() {
                @Override
                public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                    if (msg.getClass().getName().startsWith(NMS_PACKET_PREFIX)) {
                        c.packets.computeIfAbsent(msg.getClass().getSimpleName(), k -> new LongAdder()).increment();
                    }
                    super.write(ctx, msg, promise);
                }
            };
            if (encoder != null) {
                pipe.addAfter(encoder, PKT_HANDLER, packetCounter);
            } else {
                pipe.addLast(PKT_HANDLER, packetCounter); // tail-ward of the encoder: still sees Packet objects
            }
        }
        if (pipe.get(WIRE_HANDLER) == null) {
            ChannelOutboundHandlerAdapter wireCounter = new ChannelOutboundHandlerAdapter() {
                @Override
                public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                    if (msg instanceof ByteBuf buf) {
                        c.wireBytes.add(buf.readableBytes());
                    }
                    super.write(ctx, msg, promise);
                }
            };
            int anchor = firstPresentIndex(pipe, BYTE_ANCHOR_NAMES);
            if (anchor >= 0) {
                pipe.addBefore(BYTE_ANCHOR_NAMES.get(anchor), WIRE_HANDLER, wireCounter);
                getLogger().info(player.getName() + ": counting bytes at " + BYTE_ANCHOR_DESC[anchor] + ".");
            } else {
                pipe.addLast(WIRE_HANDLER, wireCounter);
                if (!anchorWarned) {
                    anchorWarned = true;
                    getLogger().warning("No known framing handler found; byte counts may exclude compression/framing.");
                }
            }
        }

        if (reportInterval > 0 && !reporters.containsKey(player.getUniqueId())) {
            reporters.put(player.getUniqueId(), getServer().getScheduler().runTaskTimer(this, () -> {
                long bytes = rateAndReset(c);
                if (bytes > 0) {
                    // integer B/s: sub-KB/s tuning progress is invisible at %.2f MB/s
                    getLogger().info(String.format(Locale.ROOT, "[auto] %s: %d B/s | %s",
                        player.getName(), bytes / reportInterval, topClasses(c, topN, reportInterval)));
                }
            }, 20L * reportInterval, 20L * reportInterval));
        }
    }

    private void detach(Player player) {
        UUID id = player.getUniqueId();
        BukkitTask task = reporters.remove(id);
        if (task != null) {
            task.cancel();
        }
        counters.remove(id);
        try {
            Channel channel = channelOf(player);
            if (channel != null) {
                if (channel.pipeline().get(PKT_HANDLER) != null) {
                    channel.pipeline().remove(PKT_HANDLER);
                }
                if (channel.pipeline().get(WIRE_HANDLER) != null) {
                    channel.pipeline().remove(WIRE_HANDLER);
                }
            }
        } catch (Exception ignored) {
            // channel already closed during disconnect
        }
    }

    // ---- reporting ---------------------------------------------------------

    /** Wire bytes over the last interval, resetting the window. */
    private long rateAndReset(Counters c) {
        c.stamp = System.nanoTime();
        return c.wireBytes.sumThenReset();
    }

    /** Top packet classes by per-second rate, resetting each class counter as it is read. */
    private String topClasses(Counters c, int n, int intervalSeconds) {
        List<Map.Entry<String, Long>> entries = new ArrayList<>();
        for (Map.Entry<String, LongAdder> e : c.packets.entrySet()) {
            long v = e.getValue().sumThenReset();
            if (v > 0) {
                entries.add(Map.entry(e.getKey(), v));
            }
        }
        entries.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
        double sec = intervalSeconds;
        return entries.stream()
            .limit(n)
            .map(e -> String.format(Locale.ROOT, "%s %.1f/s", e.getKey(), e.getValue() / sec))
            .collect(Collectors.joining(", "));
    }

    // ---- command -----------------------------------------------------------

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        Player target;
        if (args.length > 0) {
            target = getServer().getPlayerExact(args[0]);
            if (target == null) {
                sender.sendMessage("Player not online: " + args[0]);
                return true;
            }
        } else if (sender instanceof Player p) {
            target = p;
        } else {
            return false;
        }
        Counters c = counters.get(target.getUniqueId());
        if (c == null) {
            sender.sendMessage(target.getName() + " has no counter attached (joined before the plugin?).");
            return true;
        }
        double sec = (System.nanoTime() - c.stamp) / 1e9;
        long avg = sec <= 0 ? 0L : (long) (c.wireBytes.sum() / sec);
        sender.sendMessage(String.format(Locale.ROOT, "%s: %d B/s avg since attach (%.0fs), lifetime packets:",
            target.getName(), avg, sec));
        List<Map.Entry<String, Long>> entries = new ArrayList<>();
        for (Map.Entry<String, LongAdder> e : c.packets.entrySet()) {
            long v = e.getValue().sum();
            if (v > 0) {
                entries.add(Map.entry(e.getKey(), v));
            }
        }
        entries.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
        entries.stream().limit(15).forEach(e ->
            sender.sendMessage(String.format(Locale.ROOT, "  %8d  %s", e.getValue(), e.getKey())));
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            return getServer().getOnlinePlayers().stream()
                .map(Player::getName)
                .filter(n -> n.toLowerCase(Locale.ROOT).startsWith(prefix))
                .collect(Collectors.toList());
        }
        return List.of();
    }

    // ---- NMS plumbing (reflective, Mojang-mapped runtime) -------------------

    private Channel channelOf(Player player) {
        try {
            Object handle = player.getClass().getMethod("getHandle").invoke(player);
            Object gameListener = field(handle.getClass(), "connection").get(handle);
            Object connection = field(gameListener.getClass(), "connection").get(gameListener);
            return (Channel) field(connection.getClass(), "channel").get(connection);
        } catch (Throwable t) {
            if (!nmsWarned) {
                nmsWarned = true;
                getLogger().warning("Cannot reach the netty channel (NMS shape changed?): " + t);
            }
            return null;
        }
    }

    private static Field field(Class<?> start, String name) throws NoSuchFieldException {
        for (Class<?> k = start; k != null; k = k.getSuperclass()) {
            try {
                Field f = k.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                // walk up
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static String firstPresent(ChannelPipeline pipe, List<String> names) {
        for (String n : names) {
            if (pipe.get(n) != null) {
                return n;
            }
        }
        return null;
    }

    private static int firstPresentIndex(ChannelPipeline pipe, List<String> names) {
        for (int i = 0; i < names.size(); i++) {
            if (pipe.get(names.get(i)) != null) {
                return i;
            }
        }
        return -1;
    }
}
