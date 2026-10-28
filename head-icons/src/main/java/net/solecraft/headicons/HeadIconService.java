package net.solecraft.headicons;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import net.kyori.adventure.text.Component;
import org.bukkit.Color;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Display;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/** Owns temporary displays. All methods must be called on the server thread. */
public final class HeadIconService {
    private final Plugin plugin;
    private final HeadIconSettings settings;
    private final Function<Player, String> selectedIcon;
    private final NamespacedKey ownerKey;
    private final Map<UUID, Entry> displays = new HashMap<>();

    public HeadIconService(Plugin plugin, HeadIconSettings settings, Function<Player, String> selectedIcon) {
        this.plugin = plugin;
        this.settings = settings;
        this.selectedIcon = selectedIcon;
        this.ownerKey = new NamespacedKey(plugin, "head_icon_owner");
    }

    /** Called by the plugin's bounded scheduler, rather than on every movement event. */
    public void tick(Collection<? extends Player> players) {
        if (!settings.enabled()) {
            clear();
            return;
        }
        Map<UUID, Player> online = new HashMap<>();
        for (Player player : players) {
            if (player.isOnline()) online.put(player.getUniqueId(), player);
        }
        for (UUID owner : Set.copyOf(displays.keySet())) {
            if (!online.containsKey(owner)) remove(owner);
        }

        for (Player player : online.values()) {
            UUID owner = player.getUniqueId();
            String id = selectedIcon.apply(player);
            if (id == null) id = settings.defaultIcon();
            HeadIconSettings.Icon icon = settings.icons().get(id);
            if (!eligible(player) || "off".equals(id) || icon == null) {
                remove(owner);
                continue;
            }

            Location target = displayLocation(player);
            Entry entry = displays.get(owner);
            if (entry != null && (entry.owner != player || !entry.display.isValid()
                || !entry.location.getWorld().equals(target.getWorld()))) {
                remove(owner);
                entry = null;
            }
            if (entry == null) {
                TextDisplay display = target.getWorld().spawn(target, TextDisplay.class,
                    entity -> configure(entity, owner, icon.text()));
                if (!display.isValid()) {
                    display.remove();
                    continue;
                }
                entry = new Entry(player, display, target, icon.text());
                displays.put(owner, entry);
            } else {
                if (!entry.text.equals(icon.text())) {
                    entry.display.text(icon.text());
                    entry.text = icon.text();
                }
                double moved = entry.location.distanceSquared(target);
                if (moved > 0 && moved >= settings.movementThreshold() * settings.movementThreshold()) {
                    if (!entry.display.teleport(target)) {
                        remove(owner);
                        continue;
                    }
                    entry.location = target;
                }
            }
            updateVisibility(entry, online);
        }
    }

    public void remove(UUID owner) {
        Entry entry = displays.remove(owner);
        if (entry != null) entry.display.remove();
    }

    public void clear() {
        for (Entry entry : displays.values()) entry.display.remove();
        displays.clear();
    }

    /** Re-check a joining viewer immediately; subsequent ticks also detect visibility changes. */
    public void refreshVisibility(Player viewer) {
        for (Entry entry : displays.values()) updateViewer(entry, viewer);
    }

    private boolean eligible(Player player) {
        return player.isOnline() && !player.isDead()
            && !(settings.hideWhenSneaking() && player.isSneaking())
            && !(settings.hideWhenInvisible() && player.isInvisible())
            && !(settings.hideInSpectator() && player.getGameMode() == GameMode.SPECTATOR);
    }

    private Location displayLocation(Player player) {
        Location location = player.getLocation();
        return new Location(location.getWorld(), location.getX(),
            location.getY() + player.getHeight() + settings.heightAboveHead(), location.getZ());
    }

    private void configure(TextDisplay display, UUID owner, Component text) {
        display.setPersistent(false);
        display.setGravity(false);
        display.setInvulnerable(true);
        display.setSilent(true);
        display.setVisibleByDefault(false);
        display.getPersistentDataContainer().set(ownerKey, PersistentDataType.STRING, owner.toString());
        display.text(text);
        display.setBillboard(Display.Billboard.CENTER);
        display.setAlignment(TextDisplay.TextAlignment.CENTER);
        display.setDefaultBackground(false);
        display.setBackgroundColor(Color.fromARGB(0, 0, 0, 0));
        display.setShadowed(settings.shadow());
        display.setSeeThrough(settings.seeThrough());
        display.setShadowRadius(0);
        display.setShadowStrength(0);
        display.setViewRange((float) (settings.viewDistance() / 64.0));
        display.setTeleportDuration(Math.min(59, Math.max(0, settings.updateIntervalTicks())));
        display.setTransformation(new Transformation(new Vector3f(), new Quaternionf(),
            new Vector3f(settings.scale()), new Quaternionf()));
    }

    private void updateVisibility(Entry entry, Map<UUID, Player> online) {
        // Offline viewers need no hide packet. Forget them so a rejoin receives a fresh show.
        entry.viewers.keySet().retainAll(online.keySet());
        for (Player viewer : online.values()) updateViewer(entry, viewer);
    }

    private void updateViewer(Entry entry, Player viewer) {
        UUID viewerId = viewer.getUniqueId();
        // A quick reconnect can happen entirely between scheduled ticks. The new
        // Player connection has no visibility state even though its UUID is unchanged.
        Player previous = entry.viewers.get(viewerId);
        if (previous != null && previous != viewer) entry.viewers.remove(viewerId);
        boolean visible = viewer.isOnline() && eligible(entry.owner)
            && entry.display.isValid()
            && viewer.getWorld().equals(entry.owner.getWorld())
            && entry.location.getWorld().equals(entry.owner.getWorld())
            && (settings.showToSelf() || !viewerId.equals(entry.owner.getUniqueId()))
            && viewer.canSee(entry.owner)
            && viewer.getLocation().distanceSquared(entry.owner.getLocation()) <= settings.viewDistance() * settings.viewDistance();
        if (visible && !entry.viewers.containsKey(viewerId)) {
            entry.viewers.put(viewerId, viewer);
            viewer.showEntity(plugin, entry.display);
        } else if (!visible && entry.viewers.remove(viewerId) != null) {
            viewer.hideEntity(plugin, entry.display);
        }
    }

    private static final class Entry {
        private final Player owner;
        private final TextDisplay display;
        private final Map<UUID, Player> viewers = new HashMap<>();
        private Location location;
        private Component text;

        private Entry(Player owner, TextDisplay display, Location location, Component text) {
            this.owner = owner;
            this.display = display;
            this.location = location;
            this.text = text;
        }
    }
}
