package net.minecraft.server.network;

import com.mojang.logging.LogUtils;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.DiscardedPayload;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import org.slf4j.Logger;

/**
 * Solecraft - chunk cache over the wire (final_errors/try_29/bandwidth-20kb-to-2kb.md C1).
 *
 * A caching client (Amethyst client mod) saves every chunk packet it receives to
 * disk, keyed by server + dimension + chunk pos and validated by a 64-bit hash of
 * the packet body. On later logins it announces those hashes through the
 * "solecraft:chunk_announce" plugin channel before the server starts streaming
 * chunks. Whenever the server is about to send a chunk whose fresh serialization
 * hashes to the announced value, the ~25 KB {@link ClientboundLevelChunkWithLightPacket}
 * is replaced by a ~7 byte "solecraft:chunk_ref" reference packet and the client
 * replays its cached copy instead.
 *
 * The hash doubles as validation: any content change (block edit, light change,
 * heightmap regen) produces a different serialization, misses the cache and falls
 * back to a normal full send. Vanilla clients never announce, so the intercept is
 * a no-op for them.
 *
 * Constraint: this only works because anti-xray is disabled on this server - the
 * async antixray pipeline would rewrite block states after send() is called, so
 * the hashed bytes and the wire bytes would diverge.
 */
public final class SolecraftChunkCache {
    private static final Logger LOGGER = LogUtils.getLogger();

    public static final Identifier ANNOUNCE_CHANNEL = Identifier.parse("solecraft:chunk_announce");
    public static final Identifier REFERENCE_CHANNEL = Identifier.parse("solecraft:chunk_ref");
    public static final Identifier MISS_CHANNEL = Identifier.parse("solecraft:chunk_miss");
    /** Hard cap on entries accepted from one announce packet (flood guard). */
    private static final int MAX_ANNOUNCE_ENTRIES = 4096;
    /** FNV-1a 64-bit offset basis / prime - same constants on the client mod. */
    private static final long FNV_OFFSET = 0xcbf29ce484222325L;
    private static final long FNV_PRIME = 0x100000001b3L;

    private SolecraftChunkCache() {
    }

    /**
     * Parse a client announce: UTF dimension id, then (int x, int z, long hash)
     * entries merged into the per-connection state.
     */
    public static void parseAnnounce(ServerCommonPacketListenerImpl listener, byte[] data) {
        try {
            FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.wrappedBuffer(data));
            String dimension = buf.readUtf(256);
            int count = Math.min(buf.readVarInt(), MAX_ANNOUNCE_ENTRIES);
            Long2LongMap announced = listener.solecraftChunkCache.computeIfAbsent(dimension, k -> new Long2LongOpenHashMap());
            for (int i = 0; i < count; i++) {
                int x = buf.readInt();
                int z = buf.readInt();
                long hash = buf.readLong();
                announced.put(ChunkPos.asLong(x, z), hash);
            }
            LOGGER.info("[solecraft] {} announced {} cached chunks for {}", listener.playerProfile().name(), count, dimension);
        } catch (Exception e) {
            LOGGER.warn("[solecraft] malformed chunk announce from {}, ignoring", listener.playerProfile().name(), e);
        }
    }

    /**
     * Parse a client miss report (cache file lost/corrupt between announce and
     * use) and re-send those chunks in full. The announced entry is dropped
     * first so the resend cannot be reference-swapped again by our own send
     * intercept.
     */
    public static void parseMiss(ServerCommonPacketListenerImpl listener, byte[] data) {
        if (!(listener instanceof ServerGamePacketListenerImpl gameListener)) {
            return;
        }
        try {
            FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.wrappedBuffer(data));
            int count = Math.min(buf.readVarInt(), 512);
            ServerPlayer player = gameListener.player;
            net.minecraft.server.level.ServerLevel level = player.level();
            String dimension = level.dimension().identifier().toString();
            Long2LongMap announced = listener.solecraftChunkCache.get(dimension);
            for (int i = 0; i < count; i++) {
                int x = buf.readInt();
                int z = buf.readInt();
                if (announced != null) {
                    announced.remove(ChunkPos.asLong(x, z));
                }
                net.minecraft.world.level.chunk.LevelChunk chunk = level.getChunk(x, z);
                player.connection.send(new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), null, null, true));
            }
            if (count > 0) {
                LOGGER.info("[solecraft] {} reported {} chunk cache misses, resent in full", listener.playerProfile().name(), count);
            }
        } catch (Exception e) {
            LOGGER.warn("[solecraft] malformed chunk miss from {}, ignoring", listener.playerProfile().name(), e);
        }
    }

    /**
     * Called from {@link ServerCommonPacketListenerImpl#send} for every outbound
     * chunk packet. Returns the packet to actually send: a tiny reference packet
     * when the client already holds byte-identical content, otherwise the
     * original packet untouched.
     */
    public static Packet<?> maybeReference(ServerCommonPacketListenerImpl listener, ClientboundLevelChunkWithLightPacket packet) {
        if (!(listener instanceof ServerGamePacketListenerImpl gameListener)) {
            return packet;
        }
        // Chunks with oversized block-entity extras are followed by extra packets
        // the client would lose if we swapped the main packet - never cache those.
        if (!packet.getExtraPackets().isEmpty()) {
            return packet;
        }
        ServerPlayer player = gameListener.player;
        String dimension = player.level().dimension().identifier().toString();
        Long2LongMap announced = listener.solecraftChunkCache.get(dimension);
        if (announced == null || announced.isEmpty()) {
            return packet; // vanilla client or nothing cached for this dimension
        }
        long chunkKey = ChunkPos.asLong(packet.getX(), packet.getZ());
        if (!announced.containsKey(chunkKey)) {
            return packet;
        }
        if (hashOf(packet, player) != announced.get(chunkKey)) {
            return packet; // content changed since the client cached it
        }

        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        buf.writeVarInt(1);
        buf.writeInt(packet.getX());
        buf.writeInt(packet.getZ());
        byte[] data = new byte[buf.readableBytes()];
        buf.readBytes(data);
        buf.release();
        return new ClientboundCustomPayloadPacket(new DiscardedPayload(REFERENCE_CHANNEL, data));
    }

    /** Serialize the packet body exactly as it would go on the wire and FNV-1a hash it. */
    private static long hashOf(ClientboundLevelChunkWithLightPacket packet, ServerPlayer player) {
        io.netty.buffer.ByteBuf heap = Unpooled.buffer();
        try {
            // FriendlyByteBuf delegates release to its source, so one release of heap covers both.
            RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(heap, player.registryAccess());
            ClientboundLevelChunkWithLightPacket.STREAM_CODEC.encode(buf, packet);
            long hash = FNV_OFFSET;
            int length = heap.readableBytes();
            for (int i = 0; i < length; i++) {
                hash ^= heap.getUnsignedByte(i);
                hash *= FNV_PRIME;
            }
            return hash;
        } finally {
            heap.release();
        }
    }
}
