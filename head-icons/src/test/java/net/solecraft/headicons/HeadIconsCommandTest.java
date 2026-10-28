package net.solecraft.headicons;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.Server;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HeadIconsCommandTest {
    @TempDir Path directory;
    private HeadIconsPlugin plugin;
    private IconPreferenceStore preferences;
    private HeadIconService service;
    private Server server;
    private Player alice;
    private Player bob;
    private Command command;

    @BeforeEach void setUp() throws Exception {
        plugin = mock(HeadIconsPlugin.class, CALLS_REAL_METHODS);
        server = mock(Server.class); doReturn(server).when(plugin).getServer();
        doReturn(directory.toFile()).when(plugin).getDataFolder();
        alice = player("Alice"); bob = player("Bob");
        when(alice.hasPermission("headicons.use")).thenReturn(true);
        when(server.getPlayerExact("Bob")).thenReturn(bob);
        doReturn(List.of(alice, bob)).when(server).getOnlinePlayers();
        command = mock(Command.class);
        preferences = new IconPreferenceStore(directory.resolve("players.yml"));
        service = mock(HeadIconService.class);
        inject("settings", HeadIconSettings.load(HeadIconSettingsTest.defaults()));
        inject("preferences", preferences); inject("service", service);
    }

    @Test void selfChoiceOffAndResetPersistWithoutReplacingDisplayEveryCommand() throws Exception {
        execute(alice, "heart");
        assertEquals("heart", preferences.get(alice.getUniqueId()));
        IconPreferenceStore restarted = new IconPreferenceStore(directory.resolve("players.yml")); restarted.load();
        assertEquals("heart", restarted.get(alice.getUniqueId()));
        execute(alice, "off"); assertEquals("off", preferences.get(alice.getUniqueId()));
        execute(alice, "reset"); assertNull(preferences.get(alice.getUniqueId()));
        verifyNoInteractions(service);
    }

    @Test void playersCannotSetOthersReloadOrPickRestrictedIcons() {
        execute(alice, "set", "Bob", "heart");
        execute(alice, "reload");
        execute(alice, "vip");
        assertNull(preferences.get(alice.getUniqueId()));
        assertNull(preferences.get(bob.getUniqueId()));
        verifyNoInteractions(service);
        assertFalse(Files.exists(directory.resolve("players.yml")));
    }

    @Test void administratorsCanAssignRestrictedIconsAndResetAnotherPlayer() {
        CommandSender console = mock(CommandSender.class);
        when(console.hasPermission("headicons.admin")).thenReturn(true);
        execute(console, "set", "Bob", "vip");
        assertEquals("vip", preferences.get(bob.getUniqueId()));
        execute(console, "set", "Bob", "reset");
        assertNull(preferences.get(bob.getUniqueId()));
    }

    @Test void unknownIconAndOfflineTargetDoNotOverwritePreferences() throws Exception {
        preferences.set(alice.getUniqueId(), "heart");
        execute(alice, "missing");
        assertEquals("heart", preferences.get(alice.getUniqueId()));
        when(alice.hasPermission("headicons.admin")).thenReturn(true);
        execute(alice, "set", "NotOnline", "star");
        assertEquals("heart", preferences.get(alice.getUniqueId()));
    }

    @Test void malformedYamlAndInvalidReloadLeaveLiveServiceRunning() throws Exception {
        when(alice.hasPermission("headicons.admin")).thenReturn(true);
        Files.writeString(directory.resolve("config.yml"), "icons: [broken\n");
        execute(alice, "reload");
        verifyNoInteractions(service);
        var config = HeadIconSettingsTest.defaults(); config.set("display.update-interval-ticks", 0);
        config.save(directory.resolve("config.yml").toFile());
        execute(alice, "reload");
        verifyNoInteractions(service);
    }

    @Test void completionDoesNotExposeRestrictedIconsOrAdminCommands() {
        List<String> regular = plugin.onTabComplete(alice, command, "headicon", new String[] {""});
        assertTrue(regular.contains("heart"));
        assertFalse(regular.contains("vip")); assertFalse(regular.contains("reload"));
        when(alice.hasPermission("headicons.icon.vip")).thenReturn(true);
        assertTrue(plugin.onTabComplete(alice, command, "headicon", new String[] {"v"}).contains("vip"));
        when(alice.hasPermission("headicons.admin")).thenReturn(true);
        assertEquals(List.of("Bob"), plugin.onTabComplete(alice, command, "headicon", new String[] {"set", "B"}));
    }

    @Test void noBasePermissionPreventsSelection() {
        when(alice.hasPermission("headicons.use")).thenReturn(false);
        execute(alice, "heart"); assertNull(preferences.get(alice.getUniqueId()));
        assertTrue(plugin.onTabComplete(alice, command, "headicon", new String[] {""}).isEmpty());
    }

    @Test void corruptStartupConfigDisablesPluginAndPreservesFile() throws Exception {
        doNothing().when(plugin).saveDefaultConfig();
        doReturn(Logger.getAnonymousLogger()).when(plugin).getLogger();
        PluginManager manager = mock(PluginManager.class); when(server.getPluginManager()).thenReturn(manager);
        Path config = directory.resolve("config.yml"); String broken = "icons: [broken\n";
        Files.writeString(config, broken);
        plugin.onEnable();
        verify(manager).disablePlugin(plugin);
        assertEquals(broken, Files.readString(config));
        verifyNoInteractions(service);
    }

    private void execute(CommandSender sender, String... args) { assertTrue(plugin.onCommand(sender, command, "headicon", args)); }
    private Player player(String name) {
        Player player = mock(Player.class);
        when(player.getName()).thenReturn(name); when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        return player;
    }
    private void inject(String name, Object value) throws Exception {
        Field field = HeadIconsPlugin.class.getDeclaredField(name); field.setAccessible(true); field.set(plugin, value);
    }
}
