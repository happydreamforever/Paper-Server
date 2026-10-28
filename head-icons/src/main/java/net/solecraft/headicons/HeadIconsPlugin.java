package net.solecraft.headicons;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.NamespacedKey;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerHideEntityEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerShowEntityEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

public final class HeadIconsPlugin extends JavaPlugin implements Listener {
    private HeadIconSettings settings;
    private IconPreferenceStore preferences;
    private HeadIconService service;
    private BukkitTask task;

    @Override public void onEnable() {
        saveDefaultConfig();
        try {
            YamlConfiguration config = new YamlConfiguration();
            config.load(getDataFolder().toPath().resolve("config.yml").toFile());
            settings = HeadIconSettings.load(config);
            preferences = new IconPreferenceStore(getDataFolder().toPath().resolve("players.yml"));
            preferences.load();
        } catch (IllegalArgumentException | IOException | InvalidConfigurationException invalid) {
            getLogger().severe("Head icons could not start: " + invalid.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        // Loaded entities only: do not load or generate chunks for cosmetic cleanup.
        NamespacedKey marker = new NamespacedKey(this, "head_icon_owner");
        getServer().getWorlds().forEach(world -> world.getEntitiesByClass(TextDisplay.class).stream()
            .filter(display -> display.getPersistentDataContainer().has(marker, PersistentDataType.STRING))
            .forEach(TextDisplay::remove));
        getServer().getPluginManager().registerEvents(this, this);
        Objects.requireNonNull(getCommand("headicon")).setExecutor(this);
        Objects.requireNonNull(getCommand("headicon")).setTabCompleter(this);
        startService();
        getLogger().info("Head icons enabled: " + settings.icons().size() + " choices; default=" + settings.defaultIcon()
            + ", movement interval=" + settings.updateIntervalTicks() + " ticks, range=" + settings.viewDistance() + " blocks");
    }

    @Override public void onDisable() {
        if (task != null) task.cancel();
        if (service != null) service.clear();
    }

    private void startService() {
        service = new HeadIconService(this, settings, this::selectedIcon);
        task = getServer().getScheduler().runTaskTimer(this,
            () -> service.tick(getServer().getOnlinePlayers()), 1, settings.updateIntervalTicks());
    }

    private String selectedIcon(Player player) {
        String selection = preferences.get(player.getUniqueId());
        if (selection == null) return settings.defaultIcon();
        if (selection.equals("off")) return "off";
        HeadIconSettings.Icon icon = settings.icons().get(selection);
        if (icon == null) return settings.defaultIcon();
        return selection;
    }

    private static boolean permitted(CommandSender sender, HeadIconSettings.Icon icon) {
        return icon.permission().isEmpty() || sender.hasPermission("headicons.admin") || sender.hasPermission(icon.permission());
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("headicons.use") && !sender.hasPermission("headicons.admin")) {
            error(sender, "You do not have permission to choose head icons."); return true;
        }
        String action = args.length == 0 ? "list" : HeadIconSettings.normalize(args[0]);
        if (action.equals("list") && args.length <= 1) {
            sender.sendMessage(Component.text("Head icons: ", NamedTextColor.GOLD));
            settings.icons().forEach((id, icon) -> {
                if (permitted(sender, icon)) sender.sendMessage(Component.text(id + "  ", NamedTextColor.YELLOW).append(icon.text()));
            });
            sender.sendMessage(Component.text("/headicon <id|off|reset> · /headicon status", NamedTextColor.GRAY));
            if (sender.hasPermission("headicons.admin")) sender.sendMessage(Component.text("Admin: /headicon set <online-player> <id|off|reset> · /headicon reload", NamedTextColor.GRAY));
            return true;
        }
        if (action.equals("reload") && args.length == 1) {
            if (!admin(sender)) return true;
            try {
                YamlConfiguration candidate = new YamlConfiguration();
                candidate.load(getDataFolder().toPath().resolve("config.yml").toFile());
                HeadIconSettings next = HeadIconSettings.load(candidate);
                if (task != null) task.cancel();
                service.clear(); settings = next; startService();
                sender.sendMessage(Component.text("Head icon configuration reloaded.", NamedTextColor.GREEN));
            } catch (IllegalArgumentException | IOException | InvalidConfigurationException invalid) {
                error(sender, "Configuration rejected; previous settings remain active: " + invalid.getMessage());
            }
            return true;
        }
        if (action.equals("status") && args.length <= 2) {
            if (args.length == 2 && !admin(sender)) return true;
            Player target = args.length == 2 ? getServer().getPlayerExact(args[1]) : sender instanceof Player p ? p : null;
            if (target == null) { error(sender, "Choose an online player: /headicon status <player>"); return true; }
            sender.sendMessage(Component.text(target.getName() + ": " + selectedIcon(target)
                + (settings.enabled() ? "" : " (head icons globally disabled)"), NamedTextColor.YELLOW));
            return true;
        }
        if (action.equals("set") && args.length == 3) {
            if (!admin(sender)) return true;
            Player target = getServer().getPlayerExact(args[1]);
            if (target == null) { error(sender, "That player must be online."); return true; }
            choose(sender, target, HeadIconSettings.normalize(args[2]), true);
            return true;
        }
        if (args.length == 1 && sender instanceof Player player) {
            choose(sender, player, action, false); return true;
        }
        error(sender, "Use /headicon list. Console: /headicon set <online-player> <id|off|reset>");
        return true;
    }

    private void choose(CommandSender sender, Player target, String id, boolean admin) {
        boolean reset = id.equals("reset"), off = id.equals("off");
        HeadIconSettings.Icon icon = settings.icons().get(id);
        if (!reset && !off && icon == null) { error(sender, "Unknown icon. Use /headicon list."); return; }
        if (!admin && icon != null && !permitted(sender, icon)) { error(sender, "You do not have permission to select that icon."); return; }
        try { preferences.set(target.getUniqueId(), reset ? null : id); }
        catch (IOException failure) {
            getLogger().warning("Could not save head icon for " + target.getUniqueId() + ": " + failure.getMessage());
            error(sender, "Could not save this choice; your previous icon is unchanged."); return;
        }
        sender.sendMessage(Component.text(target.getName() + " head icon: " + selectedIcon(target), NamedTextColor.GREEN));
        if (sender != target) target.sendMessage(Component.text("Your head icon is now " + selectedIcon(target) + ".", NamedTextColor.GREEN));
    }

    private static boolean admin(CommandSender sender) {
        if (sender.hasPermission("headicons.admin")) return true;
        error(sender, "This command requires headicons.admin."); return false;
    }

    private static void error(CommandSender sender, String message) {
        sender.sendMessage(Component.text(message, NamedTextColor.RED));
    }

    @Override public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission("headicons.use") && !sender.hasPermission("headicons.admin")) return List.of();
        List<String> options = new ArrayList<>();
        if (args.length == 1) {
            options.addAll(List.of("list", "off", "reset", "status"));
            settings.icons().forEach((id, icon) -> { if (permitted(sender, icon)) options.add(id); });
            if (sender.hasPermission("headicons.admin")) options.addAll(List.of("set", "reload"));
        } else if (sender.hasPermission("headicons.admin") && args.length == 2
            && (args[0].equalsIgnoreCase("set") || args[0].equalsIgnoreCase("status"))) {
            getServer().getOnlinePlayers().forEach(player -> options.add(player.getName()));
        } else if (sender.hasPermission("headicons.admin") && args.length == 3 && args[0].equalsIgnoreCase("set")) {
            options.addAll(settings.icons().keySet()); options.addAll(List.of("off", "reset"));
        }
        String prefix = args.length == 0 ? "" : args[args.length - 1].toLowerCase(Locale.ROOT);
        return options.stream().filter(option -> option.toLowerCase(Locale.ROOT).startsWith(prefix)).toList();
    }

    @EventHandler(priority = EventPriority.MONITOR) public void onQuit(PlayerQuitEvent event) { service.remove(event.getPlayer().getUniqueId()); }
    @EventHandler(priority = EventPriority.MONITOR) public void onDeath(PlayerDeathEvent event) { service.remove(event.getEntity().getUniqueId()); }
    @EventHandler(priority = EventPriority.MONITOR) public void onWorldChange(PlayerChangedWorldEvent event) { service.remove(event.getPlayer().getUniqueId()); }
    @EventHandler(priority = EventPriority.MONITOR) public void onHidden(PlayerHideEntityEvent event) {
        if (event.getEntity() instanceof Player) service.refreshVisibility(event.getPlayer());
    }
    @EventHandler(priority = EventPriority.MONITOR) public void onShown(PlayerShowEntityEvent event) {
        if (event.getEntity() instanceof Player) service.refreshVisibility(event.getPlayer());
    }
}
