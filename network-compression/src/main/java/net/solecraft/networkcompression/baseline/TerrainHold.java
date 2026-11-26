package net.solecraft.networkcompression.baseline;

import ca.spottedleaf.moonrise.patches.chunk_system.player.ChunkSystemServerPlayer;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.server.level.ServerPlayer;
import net.solecraft.networkcompression.transport.NebPaperConnection;
import org.bukkit.World;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;

/**
 * Right after a join or a long teleport neither side has the terrain to compare with yet, and a chunk
 * sent then costs about ten times as much. So only the near terrain is sent at first, and the send
 * distance grows as far as the client's own terrain (and the server's) covers, until it is back to
 * normal. It gives up when the coverage stops growing, and in any case after a fixed time. Main thread only.
 */
public final class TerrainHold {
    /** Chunks sent without waiting: the player's surroundings. */
    static final int NEAR = 2;
    private static final int CACHED_ENOUGH = 12;
    /**
     * Longest wait for the first chunk to be covered (a joining client starts its hidden world first), longest
     * pause between two steps of progress after that, and longest hold in all.
     */
    private static final long FIRST_NANOS = 25_000_000_000L, STALL_NANOS = 12_000_000_000L, LIMIT_NANOS = 45_000_000_000L;

    private static final class Held {
        final NebPaperConnection connection;
        /** The send distance set for this player before the hold; -1 for none. */
        final int previous;
        long started, progressed;
        int distance = NEAR, covered;
        long cached, fresh;

        Held(NebPaperConnection connection, int previous) { this.connection = connection; this.previous = previous; }
    }

    private final Map<UUID, Held> held = new HashMap<>();
    private final Consumer<String> log;

    public TerrainHold(Consumer<String> log) { this.log = log; }

    /** Starts (or restarts, for another teleport) holding far terrain back from this player. */
    public void start(Player player, NebPaperConnection connection) {
        if (!connection.baselineOffered() || BaselineWorld.get() == null) return;
        Held current = held.get(player.getUniqueId());
        if (current == null || current.connection != connection) {
            int previous = ((ChunkSystemServerPlayer) handle(player)).moonrise$getViewDistanceHolder().getViewDistances().sendViewDistance();
            if (previous >= 0 && previous <= NEAR) return;
            current = new Held(connection, previous);
            held.put(player.getUniqueId(), current);
        }
        current.started = current.progressed = System.nanoTime();
        current.distance = NEAR;
        current.covered = 0;
        current.cached = connection.cachedChunks();
        current.fresh = connection.freshChunks();
        player.setSendViewDistance(NEAR);
    }

    /** Widens every held player's send distance as far as the terrain allows. */
    public void tick(java.util.function.Function<UUID, Player> online) {
        BaselineWorld baseline = BaselineWorld.get();
        for (var entries = held.entrySet().iterator(); entries.hasNext(); ) {
            var entry = entries.next();
            Player player = online.apply(entry.getKey());
            Held state = entry.getValue();
            if (player == null || state.connection.isClosed()) { entries.remove(); continue; }
            long now = System.nanoTime();
            int target = target(player, state.previous);
            String reason = null;
            if (baseline == null || player.getWorld().getEnvironment() != World.Environment.NORMAL) reason = "no terrain to wait for";
            else if (target <= NEAR) reason = "short view distance";
            // Mostly references to chunks the client already stores: there is nothing worth waiting for.
            else if (state.connection.cachedChunks() - state.cached >= CACHED_ENOUGH
                && state.connection.cachedChunks() - state.cached > 2 * (state.connection.freshChunks() - state.fresh)) reason = "terrain already stored by the client";
            else {
                ServerPlayer server = handle(player);
                int cx = server.chunkPosition().x, cz = server.chunkPosition().z;
                // The nearest chunk that is not covered limits the distance; all covered ones show progress.
                int covered = 0, limit = target;
                for (int x = cx - target - 1; x <= cx + target + 1; x++) {
                    for (int z = cz - target - 1; z <= cz + target + 1; z++) {
                        if (!ChunkTrackingView.isWithinDistance(cx, cz, target, x, z, true)) continue;
                        if (state.connection.hasClientTerrain(x, z) && baseline.isReady(BaselineWorld.regionOf(x), BaselineWorld.regionOf(z))) covered++;
                        else {
                            // A chunk k away along one axis is first sent at distance k - 1.
                            int needed = Math.max(Math.abs(x - cx), Math.abs(z - cz)) - 1;
                            limit = Math.min(limit, needed - 1);
                        }
                    }
                }
                if (covered > state.covered) { state.covered = covered; state.progressed = now; }
                if (limit >= target) reason = "terrain ready";
                else if (now - state.progressed > (state.covered == 0 ? FIRST_NANOS : STALL_NANOS)) reason = "the client's terrain stopped growing";
                else if (now - state.started > LIMIT_NANOS) reason = "time limit";
                else if (limit > state.distance) {
                    state.distance = limit;
                    player.setSendViewDistance(limit);
                }
            }
            if (reason != null) {
                player.setSendViewDistance(state.previous);
                entries.remove();
                log.accept(String.format(java.util.Locale.ROOT, "%s: far terrain released after %.1f s (%s)",
                    player.getName(), (now - state.started) / 1e9, reason));
            }
        }
    }

    public void forget(UUID player) { held.remove(player); }

    /** Restores everything, for plugin shutdown. */
    public void releaseAll(java.util.function.Function<UUID, Player> online) {
        held.forEach((id, state) -> {
            Player player = online.apply(id);
            if (player != null) player.setSendViewDistance(state.previous);
        });
        held.clear();
    }

    /** The send distance this player has without a hold. */
    private static int target(Player player, int previous) {
        World world = player.getWorld();
        int usual = previous >= 0 ? previous : Math.min(world.getSendViewDistance(), player.getClientViewDistance() + 1);
        return Math.min(world.getViewDistance(), usual);
    }

    private static ServerPlayer handle(Player player) { return ((CraftPlayer) player).getHandle(); }
}
