package net.solecraft.logging;

import com.google.gson.JsonObject;
import io.papermc.paper.configuration.GlobalConfiguration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.*;
import org.bukkit.inventory.ItemStack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Observes synchronous events after all plugin listeners; never changes their outcome. */
public final class PlayerActionLogger {
    private static final Logger LOGGER = LoggerFactory.getLogger("net.solecraft.player-actions");
    private static final PlayerActionLogConfig DEFAULTS = new PlayerActionLogConfig();
    private static final AtomicLong LAST_FAILURE = new AtomicLong();
    private static final PlayerActionLogger INSTANCE = new PlayerActionLogger(PlayerActionLogger::settings,
        record -> LOGGER.info("[player-action] {}", record), System::nanoTime);
    private final Supplier<PlayerActionLogConfig> config;
    private final Consumer<JsonObject> sink;
    private final LongSupplier clock;
    // Only synchronous player events touch this map. Quit always removes state, even when disabled.
    private final Map<UUID, Session> sessions = new LinkedHashMap<>();

    private static final class Session {
        final String id = UUID.randomUUID().toString();
        final long joined;
        long window, lastMove, suppressed, totalSuppressed, sampledMoves;
        int events;
        Location lastLocation;
        Session(long now, Location location) { joined = window = lastMove = now; lastLocation = location.clone(); }
    }

    PlayerActionLogger(Supplier<PlayerActionLogConfig> config, Consumer<JsonObject> sink, LongSupplier clock) {
        this.config = config; this.sink = sink; this.clock = clock;
    }

    public static PlayerActionLogConfig settings() {
        var global = GlobalConfiguration.get();
        return global == null || global.logging == null || global.logging.playerActions == null
            ? DEFAULTS : global.logging.playerActions;
    }

    public static void observe(Event event) {
        if (event.isAsynchronous()) return; // Do not call Bukkit player/location APIs on async chat/login threads.
        try { INSTANCE.accept(event); }
        catch (RuntimeException failure) { reportFailure(failure); }
    }

    /** Called on the connection event loop using immutable identity/packet data, without Bukkit API reads. */
    public static void network(String action, String player, UUID uuid, String connection, Consumer<JsonObject> details) {
        if (!settings().enabled || !settings().network) return;
        try {
            JsonObject record = new JsonObject();
            record.addProperty("action", action); record.addProperty("player", text(player));
            record.addProperty("uuid", uuid == null ? null : uuid.toString()); record.addProperty("connection", connection);
            details.accept(record);
            LOGGER.info("[player-network] {}", record);
        } catch (RuntimeException failure) { reportFailure(failure); }
    }

    private static void reportFailure(RuntimeException failure) {
        long now = System.nanoTime(), previous = LAST_FAILURE.get();
        if ((previous == 0 || now - previous >= 60_000_000_000L) && LAST_FAILURE.compareAndSet(previous, now))
            LOGGER.warn("Player action logging skipped a record", failure);
    }

    void accept(Event event) {
        if (event.isAsynchronous()) return;
        if (event instanceof PlayerQuitEvent quit) {
            try {
                if (config.get().enabled && config.get().sessions)
                    emit("quit", quit.getPlayer(), event, true, out -> out.addProperty("reason", quit.getReason().name()));
            } finally { sessions.remove(quit.getPlayer().getUniqueId()); }
            return;
        }
        PlayerActionLogConfig cfg = config.get();
        if (!cfg.enabled) { sessions.clear(); return; }
        if (event instanceof Cancellable cancel && cancel.isCancelled() && !cfg.cancelledActions) return;
        if (event instanceof PlayerJoinEvent join) {
            sessions.remove(join.getPlayer().getUniqueId());
            if (cfg.sessions) emit("join", join.getPlayer(), event, true, out -> {
                out.addProperty("game_mode", join.getPlayer().getGameMode().name());
                out.addProperty("view_distance", join.getPlayer().getClientViewDistance());
            });
        } else if (event instanceof PlayerKickEvent kick) {
            if (cfg.sessions) emit("kick", kick.getPlayer(), event, true, out -> {
                out.addProperty("cause", kick.getCause().name());
                out.addProperty("reason", text(net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(kick.reason())));
            });
        } else if (event instanceof PlayerTeleportEvent teleport) {
            if (cfg.movement) emit("teleport", teleport.getPlayer(), event, false, out -> {
                out.addProperty("cause", teleport.getCause().name());
                out.add("from", location(teleport.getFrom())); out.add("to", location(teleport.getTo()));
            });
            if (!teleport.isCancelled()) resetMovement(teleport.getPlayer(), teleport.getTo());
        } else if (event instanceof PlayerMoveEvent move) {
            if (cfg.movement) movement(move, cfg);
        } else if (event instanceof PlayerChangedWorldEvent change) {
            if (cfg.sessions) emit("world_change", change.getPlayer(), event, true,
                out -> out.addProperty("from_world", text(change.getFrom().getName())));
        } else if (event instanceof PlayerRespawnEvent respawn) {
            if (cfg.sessions) emit("respawn", respawn.getPlayer(), event, true, out -> {
                out.addProperty("reason", respawn.getRespawnReason().name()); out.add("destination", location(respawn.getRespawnLocation()));
            });
            resetMovement(respawn.getPlayer(), respawn.getRespawnLocation());
        } else if (event instanceof PlayerDeathEvent death) {
            if (cfg.sessions) emit("death", death.getEntity(), event, true, out -> {
                out.addProperty("keep_inventory", death.getKeepInventory()); out.addProperty("dropped_experience", death.getDroppedExp());
            });
        } else if (event instanceof PlayerCommandPreprocessEvent command) {
            if (cfg.commands) emit("command", command.getPlayer(), event, false, out -> command(out, command.getMessage(), cfg.commandArguments));
        } else if (cfg.gameplay) {
            gameplay(event);
        }
    }

    private void gameplay(Event event) {
        if (event instanceof BlockBreakEvent e) emit("block_break", e.getPlayer(), e, false, out -> {
            out.add("block", block(e.getBlock())); out.addProperty("drop_items", e.isDropItems());
        });
        else if (event instanceof BlockPlaceEvent e) emit("block_place", e.getPlayer(), e, false, out -> {
            out.add("block", block(e.getBlockPlaced()));
            out.addProperty("replaced_type", e.getBlockReplacedState().getType().name());
            out.add("item", item(e.getItemInHand())); out.addProperty("can_build", e.canBuild());
            out.addProperty("block_count", e instanceof BlockMultiPlaceEvent multi ? multi.getReplacedBlockStates().size() : 1);
        });
        else if (event instanceof PlayerInteractEvent e) emit("interact", e.getPlayer(), e, false, out -> {
            out.addProperty("interaction", e.getAction().name()); out.addProperty("hand", String.valueOf(e.getHand()));
            out.addProperty("block_use", e.useInteractedBlock().name()); out.addProperty("item_use", e.useItemInHand().name());
            out.add("block", block(e.getClickedBlock())); out.add("item", item(e.getItem()));
        });
        else if (event instanceof PlayerInteractEntityEvent e) emit("interact_entity", e.getPlayer(), e, false, out -> {
            out.add("target", entity(e.getRightClicked())); out.addProperty("hand", e.getHand().name());
        });
        else if (event instanceof InventoryClickEvent e && e.getWhoClicked() instanceof Player player)
            emit("inventory_click", player, e, false, out -> {
                out.addProperty("inventory", e.getView().getTopInventory().getType().name());
                out.addProperty("slot", e.getRawSlot()); out.addProperty("click", e.getClick().name());
                out.addProperty("inventory_action", e.getAction().name()); out.add("item", item(e.getCurrentItem())); out.add("cursor", item(e.getCursor()));
            });
        else if (event instanceof InventoryDragEvent e && e.getWhoClicked() instanceof Player player)
            emit("inventory_drag", player, e, false, out -> {
                out.addProperty("inventory", e.getView().getTopInventory().getType().name());
                out.addProperty("slot_count", e.getRawSlots().size()); out.add("item", item(e.getOldCursor()));
            });
        else if (event instanceof InventoryOpenEvent e && e.getPlayer() instanceof Player player)
            emit("inventory_open", player, e, false, out -> out.addProperty("inventory", e.getInventory().getType().name()));
        else if (event instanceof InventoryCloseEvent e && e.getPlayer() instanceof Player player)
            emit("inventory_close", player, e, false, out -> {
                out.addProperty("inventory", e.getInventory().getType().name()); out.addProperty("reason", e.getReason().name());
            });
        else if (event instanceof PlayerDropItemEvent e) emit("item_drop", e.getPlayer(), e, false, out -> out.add("item", item(e.getItemDrop().getItemStack())));
        else if (event instanceof EntityPickupItemEvent e && e.getEntity() instanceof Player player)
            emit("item_pickup", player, e, false, out -> out.add("item", item(e.getItem().getItemStack())));
        else if (event instanceof PlayerItemConsumeEvent e) emit("item_consume", e.getPlayer(), e, false, out -> out.add("item", item(e.getItem())));
        else if (event instanceof PlayerGameModeChangeEvent e) emit("game_mode_change", e.getPlayer(), e, false, out -> {
            out.addProperty("from", e.getPlayer().getGameMode().name()); out.addProperty("to", e.getNewGameMode().name());
        });
        else if (event instanceof EntityDamageEvent e) {
            if (e.getEntity() instanceof Player victim) emit("damage", victim, e, false, out -> damage(out, e));
            if (e instanceof EntityDamageByEntityEvent byEntity) {
                Entity attacker = byEntity.getDamager();
                if (attacker instanceof Projectile projectile && projectile.getShooter() instanceof Player shooter) attacker = shooter;
                if (attacker instanceof Player player) emit("attack", player, e, false, out -> {
                    damage(out, e); out.add("target", entity(e.getEntity()));
                });
            }
        }
    }

    private void movement(PlayerMoveEvent event, PlayerActionLogConfig cfg) {
        Location from = event.getFrom(), to = event.getTo();
        if (to == null || (from.getWorld() == to.getWorld() && from.distanceSquared(to) < .000001)) return;
        Session session = session(event.getPlayer()); long now = clock.getAsLong();
        if (now - session.lastMove < Math.max(1, cfg.movementIntervalSeconds) * 1_000_000_000L) { session.sampledMoves++; return; }
        Location previous = session.lastLocation;
        if (emit("move", event.getPlayer(), event, false, out -> {
            out.add("from", location(previous)); out.add("to", location(to)); out.addProperty("sampled_movement_events", session.sampledMoves);
        })) {
            session.lastMove = now; session.sampledMoves = 0;
            if (!event.isCancelled()) session.lastLocation = to.clone();
        }
    }

    private void resetMovement(Player player, Location next) {
        if (next == null) return;
        Session session = sessions.get(player.getUniqueId());
        if (session != null) { session.lastLocation = next.clone(); session.lastMove = clock.getAsLong(); }
    }

    private Session session(Player player) {
        UUID id = player.getUniqueId(); Session state = sessions.get(id);
        if (state == null) {
            if (sessions.size() >= 16384) sessions.remove(sessions.keySet().iterator().next());
            state = new Session(clock.getAsLong(), player.getLocation()); sessions.put(id, state);
        }
        return state;
    }

    private boolean emit(String action, Player player, Event event, boolean lifecycle, Consumer<JsonObject> details) {
        Session state = session(player); long now = clock.getAsLong();
        if (now - state.window >= 1_000_000_000L) { state.window = now; state.events = 0; }
        if (!lifecycle && ++state.events > Math.max(1, config.get().maxEventsPerPlayerPerSecond)) {
            state.suppressed++; state.totalSuppressed++; return false;
        }
        JsonObject out = new JsonObject(); out.addProperty("action", action); out.addProperty("player", text(player.getName()));
        out.addProperty("uuid", player.getUniqueId().toString()); out.addProperty("session", state.id);
        out.addProperty("event", event.getEventName()); out.add("position", location(player.getLocation()));
        out.addProperty("cancelled", event instanceof Cancellable cancel && cancel.isCancelled());
        out.addProperty("session_seconds", Math.max(0, now - state.joined) / 1_000_000_000L);
        if (state.suppressed > 0) out.addProperty("rate_limited_since_previous", state.suppressed);
        if (action.equals("quit")) out.addProperty("rate_limited_session_total", state.totalSuppressed);
        details.accept(out); sink.accept(out); state.suppressed = 0; return true;
    }

    private static void command(JsonObject out, String message, boolean arguments) {
        String trimmed = message.strip(); int end = 0, count = 0;
        while (end < trimmed.length() && !Character.isWhitespace(trimmed.charAt(end))) end++;
        out.addProperty("command", text(trimmed.substring(0, end)));
        boolean inArgument = false;
        for (int i = end; i < trimmed.length(); i++) {
            if (Character.isWhitespace(trimmed.charAt(i))) inArgument = false;
            else if (!inArgument) { count++; inArgument = true; }
        }
        out.addProperty("argument_count", count);
        if (arguments) out.addProperty("command_line", text(message));
    }

    private static JsonObject location(Location location) {
        JsonObject out = new JsonObject(); if (location == null) return out;
        out.addProperty("world", location.getWorld() == null ? null : text(location.getWorld().getName()));
        out.addProperty("x", coordinate(location.getX())); out.addProperty("y", coordinate(location.getY())); out.addProperty("z", coordinate(location.getZ()));
        out.addProperty("chunk_x", location.getBlockX() >> 4); out.addProperty("chunk_z", location.getBlockZ() >> 4);
        return out;
    }
    private static double coordinate(double value) { return Double.isFinite(value) ? Math.round(value * 1000) / 1000.0 : 0; }
    private static JsonObject block(Block block) {
        JsonObject out = new JsonObject(); if (block == null) return out;
        out.addProperty("type", block.getType().name()); out.add("position", location(block.getLocation())); return out;
    }
    private static JsonObject item(ItemStack item) {
        JsonObject out = new JsonObject(); if (item == null || item.isEmpty()) return out;
        out.addProperty("type", item.getType().name()); out.addProperty("count", item.getAmount()); return out;
    }
    private static JsonObject entity(Entity entity) {
        JsonObject out = new JsonObject(); out.addProperty("type", entity.getType().name());
        out.addProperty("uuid", entity.getUniqueId().toString());
        if (entity instanceof Player player) out.addProperty("player", text(player.getName()));
        return out;
    }
    private static void damage(JsonObject out, EntityDamageEvent event) {
        out.addProperty("cause", event.getCause().name()); out.addProperty("damage", coordinate(event.getFinalDamage()));
        if (event instanceof EntityDamageByEntityEvent byEntity) out.add("source", entity(byEntity.getDamager()));
    }
    private static String text(String value) { return value == null ? "" : value.substring(0, Math.min(256, value.length())); }
}
