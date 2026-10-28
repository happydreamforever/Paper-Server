package net.solecraft.headicons;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import net.kyori.adventure.text.Component;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;

class HeadIconServiceTest {
    private final Plugin plugin = mock(Plugin.class);
    private final HeadIconSettings settings = mock(HeadIconSettings.class);
    private final Map<UUID, String> selections = new HashMap<>();
    private final Map<UUID, Location> locations = new HashMap<>();
    private final List<Spawn> spawns = new ArrayList<>();
    private World world;
    private Player owner;
    private Player viewer;
    private HeadIconService service;

    @BeforeEach
    void setUp() {
        when(plugin.namespace()).thenReturn("headicons");
        when(settings.enabled()).thenReturn(true);
        when(settings.defaultIcon()).thenReturn("star");
        when(settings.icons()).thenReturn(Map.of("star", icon("★"), "heart", icon("♥")));
        when(settings.heightAboveHead()).thenReturn(0.4);
        when(settings.scale()).thenReturn(0.75F);
        when(settings.updateIntervalTicks()).thenReturn(5);
        when(settings.movementThreshold()).thenReturn(0.05);
        when(settings.viewDistance()).thenReturn(32.0);
        when(settings.hideWhenSneaking()).thenReturn(true);
        when(settings.hideWhenInvisible()).thenReturn(true);
        when(settings.hideInSpectator()).thenReturn(true);
        world = world();
        owner = player(world, 0);
        viewer = player(world, 5);
        selections.put(owner.getUniqueId(), "star");
        service = new HeadIconService(plugin, settings,
            player -> selections.getOrDefault(player.getUniqueId(), "off"));
    }

    @Test
    void idleTicksSendNoTeleportsMetadataOrRepeatedVisibilityAndNeverMount() {
        tick();
        TextDisplay display = display();
        clearInvocations(display, viewer, owner);
        for (int i = 0; i < 20; i++) tick();

        assertEquals(1, spawns.size());
        verify(display, never()).teleport(any(Location.class));
        verify(display, never()).text(any(Component.class));
        verify(viewer, never()).showEntity(plugin, display);
        verify(viewer, never()).hideEntity(plugin, display);
        verify(owner, never()).addPassenger(any(Entity.class));
        verify(owner, never()).removePassenger(any(Entity.class));
        verify(owner, never()).eject();
    }

    @Test
    void configuresPrivateTemporaryDisplayAtHeadBeforeSpawn() {
        tick();
        TextDisplay display = display();
        Location location = spawns.getFirst().location;
        assertEquals(66.2, location.getY(), 0.00001);
        verify(display).setPersistent(false);
        verify(display).setVisibleByDefault(false);
        verify(display).setViewRange(0.5F);
        verify(display).setTeleportDuration(5);
        verify(display.getPersistentDataContainer()).set(new NamespacedKey(plugin, "head_icon_owner"),
            PersistentDataType.STRING, owner.getUniqueId().toString());
        verify(viewer).showEntity(plugin, display);
        verify(owner, never()).showEntity(plugin, display);
    }

    @Test
    void accumulatesSmallMotionUntilThresholdThenDoesNotRepeatTeleport() {
        tick();
        TextDisplay display = display();
        move(owner, world, 0.02);
        tick();
        move(owner, world, 0.04);
        tick();
        verify(display, never()).teleport(any(Location.class));
        move(owner, world, 0.06);
        tick();
        tick();
        verify(display, times(1)).teleport(any(Location.class));
    }

    @Test
    void zeroThresholdStillDoesNotTeleportStationaryPlayer() {
        when(settings.movementThreshold()).thenReturn(0.0);
        tick();
        tick();
        verify(display(), never()).teleport(any(Location.class));
    }

    @Test
    void selectionChangeUpdatesOnlyTextOnce() {
        tick();
        TextDisplay display = display();
        clearInvocations(display);
        selections.put(owner.getUniqueId(), "heart");
        tick();
        tick();
        verify(display, times(1)).text(Component.text("♥"));
        verify(display, never()).teleport(any(Location.class));
        assertEquals(1, spawns.size());
    }

    @Test
    void worldChangeRemovesOldDisplayAndCreatesInNewWorld() {
        tick();
        TextDisplay first = display();
        World second = world();
        move(owner, second, 0);
        tick();
        verify(first).remove();
        verify(first, never()).teleport(any(Location.class));
        assertEquals(2, spawns.size());
        assertEquals(second, spawns.getLast().location.getWorld());
        verify(viewer, never()).showEntity(plugin, spawns.getLast().display);
    }

    @Test
    void visibilityChangesRespectVanishWithoutRepeatedShowHidePackets() {
        tick();
        TextDisplay display = display();
        when(viewer.canSee(owner)).thenReturn(false);
        tick();
        tick();
        verify(viewer, times(1)).hideEntity(plugin, display);
        when(viewer.canSee(owner)).thenReturn(true);
        tick();
        tick();
        verify(viewer, times(2)).showEntity(plugin, display);
    }

    @Test
    void viewersMustBeInRangeAndSameWorld() {
        tick();
        TextDisplay display = display();
        move(viewer, world, 33);
        tick();
        tick();
        verify(viewer, times(1)).hideEntity(plugin, display);
        move(viewer, world(), 1);
        tick();
        verify(viewer, times(1)).showEntity(plugin, display);
        move(viewer, world, 32);
        tick();
        verify(viewer, times(2)).showEntity(plugin, display);
    }

    @Test
    void refreshVisibilityAppliesVanishImmediatelyAndIsIdempotent() {
        tick();
        TextDisplay display = display();
        when(viewer.canSee(owner)).thenReturn(false);
        service.refreshVisibility(viewer);
        service.refreshVisibility(viewer);
        verify(viewer, times(1)).hideEntity(plugin, display);
    }

    @Test
    void quickViewerReconnectWithSameUuidReceivesFreshVisibility() {
        tick();
        TextDisplay display = display();
        Player oldConnection = viewer;
        viewer = player(world, 5, oldConnection.getUniqueId());
        service.refreshVisibility(viewer);
        tick();
        verify(viewer, times(1)).showEntity(plugin, display);
        verify(oldConnection, never()).hideEntity(plugin, display);
    }

    @Test
    void quickOwnerReconnectReplacesDisplayBoundToOldPlayerObject() {
        tick();
        TextDisplay first = display();
        owner = player(world, 0, owner.getUniqueId());
        tick();
        verify(first).remove();
        assertEquals(2, spawns.size());
        verify(viewer).showEntity(plugin, spawns.getLast().display);
    }

    @Test
    void hiddenOwnerStatesRemoveDisplayAndRecoveryCreatesNewOne() {
        tick();
        TextDisplay first = display();
        when(owner.isSneaking()).thenReturn(true);
        tick();
        verify(first).remove();
        when(owner.isSneaking()).thenReturn(false);
        tick();
        TextDisplay second = spawns.getLast().display;
        when(owner.isInvisible()).thenReturn(true);
        tick();
        verify(second).remove();
        when(owner.isInvisible()).thenReturn(false);
        tick();
        TextDisplay third = spawns.getLast().display;
        when(owner.getGameMode()).thenReturn(GameMode.SPECTATOR);
        tick();
        verify(third).remove();
        assertEquals(3, spawns.size());
    }

    @Test
    void offSelectionAndMissingOwnerRemoveDisplays() {
        tick();
        TextDisplay first = display();
        selections.put(owner.getUniqueId(), "off");
        tick();
        verify(first).remove();
        selections.put(owner.getUniqueId(), "star");
        tick();
        TextDisplay second = spawns.getLast().display;
        service.tick(List.of(viewer));
        verify(second).remove();
    }

    @Test
    void deadAndInvalidDisplaysAreRemovedWithoutAccumulatingEntities() {
        tick();
        TextDisplay first = display();
        when(first.isValid()).thenReturn(false);
        tick();
        verify(first).remove();
        assertEquals(2, spawns.size());
        TextDisplay second = spawns.getLast().display;
        when(owner.isDead()).thenReturn(true);
        tick();
        tick();
        verify(second, times(1)).remove();
    }

    @Test
    void failedTeleportRemovesDisplayAndRetriesBySpawningOnNextTick() {
        tick();
        TextDisplay first = display();
        when(first.teleport(any(Location.class))).thenReturn(false);
        move(owner, world, 1);
        tick();
        verify(first).remove();
        assertEquals(1, spawns.size());
        tick();
        assertEquals(2, spawns.size());
    }

    @Test
    void clearAndDisableRemoveEveryDisplayOnlyOnce() {
        selections.put(viewer.getUniqueId(), "heart");
        tick();
        assertEquals(2, spawns.size());
        when(settings.enabled()).thenReturn(false);
        tick();
        service.clear();
        for (Spawn spawn : spawns) verify(spawn.display, times(1)).remove();
    }

    private HeadIconSettings.Icon icon(String text) {
        return new HeadIconSettings.Icon(Component.text(text), "");
    }

    private World world() {
        World result = mock(World.class);
        when(result.spawn(any(Location.class), eq(TextDisplay.class),
            ArgumentMatchers.<Consumer<? super TextDisplay>>any())).thenAnswer(invocation -> {
                TextDisplay display = mock(TextDisplay.class);
                when(display.isValid()).thenReturn(true);
                when(display.getWorld()).thenReturn(result);
                when(display.getPersistentDataContainer()).thenReturn(mock(PersistentDataContainer.class));
                when(display.teleport(any(Location.class))).thenReturn(true);
                Consumer<TextDisplay> configure = invocation.getArgument(2);
                configure.accept(display);
                spawns.add(new Spawn(invocation.getArgument(0), display));
                return display;
            });
        return result;
    }

    private Player player(World world, double x) {
        return player(world, x, UUID.randomUUID());
    }

    private Player player(World world, double x, UUID id) {
        Player player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(id);
        when(player.isOnline()).thenReturn(true);
        when(player.getHeight()).thenReturn(1.8);
        when(player.getGameMode()).thenReturn(GameMode.SURVIVAL);
        when(player.canSee(any(Player.class))).thenReturn(true);
        when(player.getWorld()).thenAnswer(invocation -> locations.get(id).getWorld());
        when(player.getLocation()).thenAnswer(invocation -> locations.get(id).clone());
        locations.put(id, new Location(world, x, 64, 0));
        return player;
    }

    private void move(Player player, World destination, double x) {
        locations.put(player.getUniqueId(), new Location(destination, x, 64, 0));
    }

    private TextDisplay display() {
        return spawns.getFirst().display;
    }

    private void tick() {
        service.tick(List.of(owner, viewer));
    }

    private record Spawn(Location location, TextDisplay display) {}
}
