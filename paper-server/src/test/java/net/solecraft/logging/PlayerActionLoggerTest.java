package net.solecraft.logging;

import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.*;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.support.environment.AllFeatures;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@AllFeatures
public class PlayerActionLoggerTest {
    private PlayerActionLogConfig config;
    private PlayerActionLogger logger;
    private final AtomicLong time = new AtomicLong();
    private final List<JsonObject> records = new ArrayList<>();
    private Player player;
    private World world;
    private Location origin;

    @BeforeEach void setup() {
        config = new PlayerActionLogConfig(); logger = new PlayerActionLogger(() -> config, records::add, time::get);
        world = mock(World.class); when(world.getName()).thenReturn("world");
        origin = new Location(world, 10, 64, -9);
        player = mock(Player.class); when(player.getUniqueId()).thenReturn(new UUID(1, 2)); when(player.getName()).thenReturn("Player111");
        when(player.getLocation()).thenAnswer(invocation -> origin.clone()); when(player.getGameMode()).thenReturn(GameMode.SURVIVAL);
        when(player.getClientViewDistance()).thenReturn(4);
    }
    private void join() { logger.accept(new PlayerJoinEvent(player, (net.kyori.adventure.text.Component) null)); }
    private void command(String text) { logger.accept(new PlayerCommandPreprocessEvent(player, text, java.util.Set.of())); }
    private JsonObject last() { return records.getLast(); }

    @Test void sessionIdentityAndDurationConnectJoinActionsAndQuit() {
        join(); String session = last().get("session").getAsString();
        assertEquals(player.getUniqueId().toString(), last().get("uuid").getAsString());
        assertEquals(-1, last().getAsJsonObject("position").get("chunk_z").getAsInt());
        time.set(12_000_000_000L); command("/spawn");
        assertEquals(session, last().get("session").getAsString());
        logger.accept(new PlayerQuitEvent(player, (net.kyori.adventure.text.Component) null, PlayerQuitEvent.QuitReason.TIMED_OUT));
        assertEquals("quit", last().get("action").getAsString()); assertEquals("TIMED_OUT", last().get("reason").getAsString());
        assertEquals(12, last().get("session_seconds").getAsInt());
        join(); assertNotEquals(session, last().get("session").getAsString());
    }
    @Test void movementSamplesTheWholeIntervalAndIgnoresRotation() {
        join();
        logger.accept(new PlayerMoveEvent(player, origin, new Location(world, 10, 64, -9, 90, 0)));
        logger.accept(new PlayerMoveEvent(player, origin, new Location(world, 11, 64, -9)));
        assertEquals(1, records.size());
        time.set(5_000_000_000L);
        logger.accept(new PlayerMoveEvent(player, new Location(world, 29, 64, -9), new Location(world, 30, 64, -9)));
        assertEquals("move", last().get("action").getAsString());
        assertEquals(10, last().getAsJsonObject("from").get("x").getAsInt());
        assertEquals(30, last().getAsJsonObject("to").get("x").getAsInt());
        assertEquals(1, last().get("sampled_movement_events").getAsInt());
    }
    @Test void teleportLogsImmediatelyAndResetsMovementBaseline() {
        join(); Location destination = new Location(world, 100, 80, 200);
        logger.accept(new PlayerTeleportEvent(player, origin, destination, PlayerTeleportEvent.TeleportCause.COMMAND));
        assertEquals("COMMAND", last().get("cause").getAsString());
        time.set(5_000_000_000L);
        logger.accept(new PlayerMoveEvent(player, destination, new Location(world, 102, 80, 200)));
        assertEquals(100, last().getAsJsonObject("from").get("x").getAsInt());
    }
    @Test void cancelledBlockBreakRecordsFinalDecisionAndExactBlock() {
        Block block = mock(Block.class); when(block.getType()).thenReturn(Material.STONE);
        when(block.getLocation()).thenReturn(new Location(world, 32, 65, -17));
        BlockBreakEvent event = new BlockBreakEvent(block, player); event.setCancelled(true); logger.accept(event);
        assertTrue(last().get("cancelled").getAsBoolean()); assertTrue(event.isCancelled());
        assertEquals("STONE", last().getAsJsonObject("block").get("type").getAsString());
        assertEquals(-2, last().getAsJsonObject("block").getAsJsonObject("position").get("chunk_z").getAsInt());
        config.cancelledActions = false; logger.accept(event); assertEquals(1, records.size());
    }
    @Test void commandArgumentsAreRedactedUnlessExplicitlyEnabled() {
        command("/login  secret-password\t second-secret");
        assertEquals("/login", last().get("command").getAsString()); assertEquals(2, last().get("argument_count").getAsInt());
        assertFalse(last().toString().contains("secret"));
        config.commandArguments = true; command("/say hello"); assertEquals("/say hello", last().get("command_line").getAsString());
    }
    @Test void rateLimitReportsDroppedActionsAndNeverDropsQuit() {
        config.maxEventsPerPlayerPerSecond = 2; join();
        for (int i = 0; i < 5; i++) command("/spawn");
        assertEquals(3, records.size()); time.set(1_000_000_000L); command("/spawn");
        assertEquals(3, last().get("rate_limited_since_previous").getAsInt());
        command("/spawn"); command("/spawn");
        logger.accept(new PlayerQuitEvent(player, (net.kyori.adventure.text.Component) null, PlayerQuitEvent.QuitReason.DISCONNECTED));
        assertEquals("quit", last().get("action").getAsString()); assertEquals(4, last().get("rate_limited_session_total").getAsInt());
    }
    @Test void quitCleansStateWhenLoggingWasDisabledMidSession() {
        join(); String first = last().get("session").getAsString(); config.enabled = false;
        logger.accept(new PlayerQuitEvent(player, (net.kyori.adventure.text.Component) null, PlayerQuitEvent.QuitReason.DISCONNECTED));
        assertEquals(1, records.size()); config.enabled = true; command("/spawn");
        assertNotEquals(first, last().get("session").getAsString());
    }
    @Test void jsonEscapesControlCharactersAndBoundsTextFields() {
        when(player.getName()).thenReturn("test\nforged\u001b[31m"); when(world.getName()).thenReturn("a".repeat(1000)); join();
        assertFalse(last().toString().contains("\n")); assertFalse(last().toString().contains("\u001b"));
        assertEquals(256, last().getAsJsonObject("position").get("world").getAsString().length());
    }
    @Test void asyncEventsAreSkippedWithoutReadingPlayerState() {
        Event event = mock(Event.class); when(event.isAsynchronous()).thenReturn(true); logger.accept(event);
        assertTrue(records.isEmpty()); verifyNoInteractions(player);
    }
    @Test void interactionKeepsSeparateBlockAndItemDecisions() {
        PlayerInteractEvent event = new PlayerInteractEvent(player, Action.RIGHT_CLICK_AIR, null, null, BlockFace.UP);
        event.setUseInteractedBlock(Event.Result.DENY); event.setUseItemInHand(Event.Result.ALLOW); logger.accept(event);
        assertEquals("DENY", last().get("block_use").getAsString()); assertEquals("ALLOW", last().get("item_use").getAsString());
        assertFalse(last().has("success"));
    }
    @Test void inventoryRecordIncludesClickSlotAndItemWithoutNbt() {
        InventoryView view = mock(InventoryView.class); Inventory inventory = mock(Inventory.class);
        when(inventory.getType()).thenReturn(InventoryType.CHEST); when(view.getTopInventory()).thenReturn(inventory);
        InventoryClickEvent event = mock(InventoryClickEvent.class);
        when(event.getWhoClicked()).thenReturn(player); when(event.getView()).thenReturn(view); when(event.getRawSlot()).thenReturn(7);
        when(event.getClick()).thenReturn(ClickType.SHIFT_LEFT); when(event.getAction()).thenReturn(InventoryAction.MOVE_TO_OTHER_INVENTORY);
        when(event.getCurrentItem()).thenReturn(new ItemStack(Material.STONE, 12));
        logger.accept(event); assertEquals(7, last().get("slot").getAsInt()); assertEquals(12, last().getAsJsonObject("item").get("count").getAsInt());
        assertFalse(last().getAsJsonObject("item").has("nbt"));
    }
    @Test void loggingFailureCannotChangeGameplayOrEscapeTheDispatcher() {
        PlayerJoinEvent event = mock(PlayerJoinEvent.class); when(event.getPlayer()).thenThrow(new IllegalStateException("bad synthetic event"));
        assertDoesNotThrow(() -> PlayerActionLogger.observe(event));
        assertNotNull(PlayerActionLogger.settings());
        assertNotNull(io.papermc.paper.configuration.GlobalConfiguration.get().logging.playerActions);
    }
}
