package net.minecraft.server.network;

import com.mojang.logging.LogUtils;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.io.*;
import java.util.*;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.DiscardedPayload;
import net.minecraft.network.protocol.game.*;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.solecraft.chunkcache.protocol.CacheProtocol;
import net.solecraft.chunkcache.protocol.CacheProtocol.*;
import net.solecraft.chunkcache.protocol.CacheSession;
import org.slf4j.Logger;

/** Paper-side persistent terrain cache. Vanilla and incompatible clients keep vanilla packets. */
public final class SolecraftChunkCache {
    private static final Logger LOGGER = LogUtils.getLogger();
    public static final Identifier CHANNEL = Identifier.parse(CacheProtocol.CHANNEL);
    private static final boolean ENABLED = !Boolean.getBoolean("solecraft.chunk-cache.disabled");
    private static final String EPOCH = System.getProperty("solecraft.chunk-cache.epoch", "1");
    private final ServerCommonPacketListenerImpl listener;
    private CacheSession state = new CacheSession();
    private ServerLevel world;
    private Context context;
    private long session;
    private long full, references, fullBodyBytes, avoidedBodyBytes, misses;
    private boolean bypass;
    private boolean failed;

    public SolecraftChunkCache(ServerCommonPacketListenerImpl listener) { this.listener = listener; }

    /** Called after vanilla login/respawn has been queued, so the offer precedes that world's chunks. */
    public synchronized void afterSend(Packet<?> packet) {
        if (!ENABLED || failed || !(listener instanceof ServerGamePacketListenerImpl game)) return;
        if (packet instanceof ClientboundLoginPacket login) {
            offer(game.player, login.commonPlayerSpawnInfo().dimension());
        } else if (packet instanceof ClientboundRespawnPacket respawn) {
            offer(game.player, respawn.commonPlayerSpawnInfo().dimension());
        } else if (packet instanceof ClientboundSetChunkCacheCenterPacket center && context != null
            && (Math.abs((long) center.getX() - context.centerX()) >= 16 || Math.abs((long) center.getZ() - context.centerZ()) >= 16)) {
            // Refresh nearby inventory without replacing the session: old in-flight misses remain valid.
            context = new Context(context.namespace(), context.dimension(), center.getX(), center.getZ(), context.radius());
            send(CacheProtocol.CONTEXT, out -> CacheProtocol.writeContext(out, context));
        }
    }
    private void offer(ServerPlayer player, net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> dimension) {
        world = player.level().getServer().getLevel(dimension);
        state = new CacheSession(); context = null; session = 0;
        if (world == null || world.paperConfig().anticheat.antiXray.enabled) return;
        session = java.util.concurrent.ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
        String dim = dimension.identifier().toString();
        String namespace = "mc-1.21.11/cache-2/" + CacheProtocol.hash(
            (world.getWorld().getUID() + "/" + EPOCH + "/" + dim).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        context = new Context(namespace, dim, player.chunkPosition().x, player.chunkPosition().z, 32);
        send(CacheProtocol.CONTEXT, out -> CacheProtocol.writeContext(out, context));
    }
    public synchronized void receive(byte[] bytes) {
        if (!(listener instanceof ServerGamePacketListenerImpl game) || context == null || failed) return;
        try {
            Frame frame = CacheProtocol.decode(bytes);
            if (frame.session() != session || game.player.level() != world) return;
            DataInputStream input = CacheProtocol.input(frame);
            switch (frame.type()) {
                case CacheProtocol.INVENTORY -> state.inventory(CacheProtocol.readEntries(input));
                case CacheProtocol.READY -> {
                    CacheProtocol.end(input); state.readyForReferences();
                    LOGGER.info("[solecraft-cache] {} ready: {} cached chunks, {}", listener.playerProfile().name(), state.knownCount(), context.dimension());
                }
                case CacheProtocol.ACK -> state.acknowledge(CacheProtocol.readEntries(input));
                case CacheProtocol.MISS -> {
                    for (Entry entry : state.recover(CacheProtocol.readEntries(input))) { misses++; resend(game.player, entry); }
                }
                case CacheProtocol.DISABLE -> { CacheProtocol.end(input); fallback(game.player); }
                default -> throw new IOException("Unexpected client cache message");
            }
        } catch (IOException | RuntimeException e) {
            LOGGER.warn("[solecraft-cache] {}: using vanilla chunks ({})", listener.playerProfile().name(), e.toString());
            failed = true; fallback(game.player);
        }
    }
    public synchronized Packet<?> transform(ClientboundLevelChunkWithLightPacket packet) {
        if (listener.nebConnection != null && listener.nebConnection.isEnabled()) return packet;
        if (bypass || failed || !ENABLED || !state.ready() || !(listener instanceof ServerGamePacketListenerImpl game)
            || context == null || game.player.level() != world || world.paperConfig().anticheat.antiXray.enabled
            || !packet.isReady() || !packet.getExtraPackets().isEmpty()) return packet;
        ByteBuf heap = Unpooled.buffer();
        try {
            ClientboundLevelChunkWithLightPacket.STREAM_CODEC.encode(new RegistryFriendlyByteBuf(heap, game.player.registryAccess()), packet);
            if (heap.readableBytes() > CacheProtocol.MAX_BODY) return packet;
            byte[] body = new byte[heap.readableBytes()]; heap.readBytes(body);
            Entry entry = new Entry(packet.getX(), packet.getZ(), CacheProtocol.hash(body));
            boolean reference = state.references(entry);
            state.offered(entry, reference);
            byte[] bytes = CacheProtocol.frame(reference ? CacheProtocol.REFERENCE : CacheProtocol.FULL, session,
                out -> { if (reference) CacheProtocol.writeEntry(out, entry); else CacheProtocol.writeBody(out, entry, body); });
            if (reference) { references++; avoidedBodyBytes += body.length; }
            else { full++; fullBodyBytes += body.length; }
            if ((full + references) == 1 || (full + references) % 100 == 0) {
                LOGGER.info("[solecraft-cache] {} full={} refs={} misses={} full-body-bytes={} avoided-body-bytes={}",
                    listener.playerProfile().name(), full, references, misses, fullBodyBytes, avoidedBodyBytes);
            }
            return new ClientboundCustomPayloadPacket(new DiscardedPayload(CHANNEL, bytes));
        } catch (RuntimeException e) {
            LOGGER.warn("[solecraft-cache] Could not cache chunk {},{}: {}", packet.getX(), packet.getZ(), e.toString());
            return packet;
        } finally { heap.release(); }
    }
    private void send(int type, CacheProtocol.Writer writer) {
        listener.send(new ClientboundCustomPayloadPacket(new DiscardedPayload(CHANNEL, CacheProtocol.frame(type, session, writer))));
    }
    private void fallback(ServerPlayer player) {
        List<Entry> pending = state.disable();
        send(CacheProtocol.DISABLE, out -> {});
        for (Entry entry : pending) resend(player, entry);
    }
    /** Never loads/generates a chunk from client coordinates, and never resends outside the sent view. */
    private void resend(ServerPlayer player, Entry entry) {
        if (player.level() != world || !io.papermc.paper.FeatureHooks.isChunkSent(player, entry.position())) return;
        LevelChunk chunk = world.getChunkIfLoaded(entry.x(), entry.z());
        if (chunk == null) return;
        bypass = true;
        try { listener.send(new ClientboundLevelChunkWithLightPacket(chunk, world.getLightEngine(), null, null, true)); }
        finally { bypass = false; }
    }
    public synchronized void close() {
        state.disable(); context = null; world = null;
        if (full + references > 0) LOGGER.info("[solecraft-cache] {} disconnected: full={} refs={} misses={}",
            listener.playerProfile().name(), full, references, misses);
    }
}
