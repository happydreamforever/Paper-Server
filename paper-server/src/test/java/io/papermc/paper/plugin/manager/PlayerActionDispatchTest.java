package io.papermc.paper.plugin.manager;

import net.solecraft.logging.ActionLogCapture;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredListener;
import org.bukkit.support.environment.AllFeatures;
import org.junit.jupiter.api.Test;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@AllFeatures
public class PlayerActionDispatchTest {
    @Test void realDispatcherLogsAfterPluginCancellationAndCommandRewrite() {
        Server server = mock(Server.class); when(server.isPrimaryThread()).thenReturn(true);
        Plugin plugin = mock(Plugin.class); when(plugin.isEnabled()).thenReturn(true);
        Player player = mock(Player.class); World world = mock(World.class); when(world.getName()).thenReturn("world");
        when(player.getUniqueId()).thenReturn(new UUID(3, 4)); when(player.getName()).thenReturn("DispatchTest");
        when(player.getLocation()).thenReturn(new Location(world, 0, 64, 0)); when(player.getGameMode()).thenReturn(GameMode.SURVIVAL);
        Listener marker = new Listener() {};
        RegisteredListener registration = new RegisteredListener(marker, (listener, event) -> {
            var command = (PlayerCommandPreprocessEvent) event; command.setMessage("/rewritten password"); command.setCancelled(true);
        }, EventPriority.HIGH, plugin, false);
        PlayerCommandPreprocessEvent.getHandlerList().register(registration);
        try (ActionLogCapture capture = new ActionLogCapture()) {
            PlayerCommandPreprocessEvent event = new PlayerCommandPreprocessEvent(player, "/original", java.util.Set.of());
            new PaperEventManager(server).callEvent(event);
            assertTrue(event.isCancelled()); assertEquals(1, capture.actions.size());
            var log = capture.actions.getFirst(); assertTrue(log.get("cancelled").getAsBoolean());
            assertEquals("/rewritten", log.get("command").getAsString()); assertFalse(log.toString().contains("password"));
        } finally { PlayerCommandPreprocessEvent.getHandlerList().unregister(registration); }
    }
}
