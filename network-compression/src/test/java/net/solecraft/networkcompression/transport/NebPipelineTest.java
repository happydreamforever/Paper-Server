package net.solecraft.networkcompression.transport;

import io.netty.buffer.*;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.TimeUnit;
import io.papermc.paper.configuration.NetworkCompressionTestConfiguration;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.*;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.*;
import net.minecraft.network.protocol.common.custom.DiscardedPayload;
import net.minecraft.network.protocol.game.*;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.*;
import net.minecraft.server.network.*;
import net.solecraft.networkcompression.transport.wire.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class NebPipelineTest {
    private EmbeddedChannel channel;
    private ServerGamePacketListenerImpl listener;
    private ServerLevel world;
    private NebPaperConnection handler;
    private int customId;
    @BeforeAll static void bootstrapMinecraftProtocol() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Bootstrap.validate();
        NetworkCompressionTestConfiguration.install(RegistryAccess.EMPTY);
    }
    @BeforeEach void setup() throws Exception {
        listener = mock(ServerGamePacketListenerImpl.class);
        listener.player = mock(ServerPlayer.class);
        world = mock(ServerLevel.class, RETURNS_DEEP_STUBS);
        when(listener.player.level()).thenReturn(world);
        when(listener.player.getScoreboardName()).thenReturn("NebTest");
        when(listener.player.getUUID()).thenReturn(new UUID(1, 3));
        when(world.getServer().overworld().getWorld().getUID()).thenReturn(new UUID(1, 2));
        Connection connection = new Connection(PacketFlow.SERVERBOUND);
        Field field = ServerCommonPacketListenerImpl.class.getDeclaredField("connection"); field.setAccessible(true); field.set(listener, connection);
        var outbound = GameProtocols.CLIENTBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(RegistryAccess.EMPTY));
        var inbound = GameProtocols.SERVERBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(RegistryAccess.EMPTY), () -> false);
        channel = new EmbeddedChannel(); channel.pipeline().addLast("decoder", new PacketDecoder<>(inbound));
        channel.pipeline().addLast("encoder", new PacketEncoder<>(outbound)); connection.channel = channel;
        GameProtocols.CLIENTBOUND_TEMPLATE.details().listPackets((type, id) -> { if (type.id().toString().equals("minecraft:custom_payload")) customId = id; });
        handler = NebPaperConnection.install(listener, new NebPaperConnection.Options(true, false, 10, 20)); channel.runPendingTasks();
        assertNotNull(readOutbound()); // minecraft:register
    }
    @AfterEach void close() { if (channel != null) channel.finishAndReleaseAll(); }
    private record Payload(String type, byte[] data) {}
    private Payload readOutbound() {
        ByteBuf output = channel.readOutbound(); if (output == null) return null;
        FriendlyByteBuf bytes = new FriendlyByteBuf(output);
        try {
            int id = bytes.readVarInt(); assertEquals(customId, id);
            String type = bytes.readIdentifier().toString(); byte[] body = new byte[bytes.readableBytes()]; bytes.readBytes(body);
            return new Payload(type, body);
        } finally { bytes.release(); }
    }
    private void receive(String type, java.util.function.Consumer<FriendlyByteBuf> writer) {
        FriendlyByteBuf bytes = new FriendlyByteBuf(Unpooled.buffer());
        try {
            writer.accept(bytes); byte[] body = new byte[bytes.readableBytes()]; bytes.readBytes(body);
            channel.writeInbound(new ServerboundCustomPayloadPacket(new DiscardedPayload(Identifier.parse(type), body)));
        } finally { bytes.release(); }
    }
    private void enable() {
        Payload hello = readOutbound(); assertEquals(NebPaperConnection.HELLO, hello.type());
        FriendlyByteBuf bytes = new FriendlyByteBuf(Unpooled.wrappedBuffer(hello.data()));
        long nonce;
        try { assertEquals(1, bytes.readVarInt()); nonce = bytes.readLong(); assertFalse(bytes.readBoolean()); }
        finally { bytes.release(); }
        receive(NebPaperConnection.HELLO, out -> { out.writeVarInt(1); out.writeLong(nonce); out.writeBoolean(true); });
        assertEquals("neb:dictionary_sync", readOutbound().type()); assertEquals("neb:index_sync", readOutbound().type());
        receive("neb:ack", out -> {}); assertTrue(handler.isEnabled());
    }
    @Test void ordinaryClientGetsUnchangedPacketsWithoutAcknowledgment() {
        readOutbound();
        channel.writeOutbound(new ClientboundSetTimePacket(10, 20, false));
        ByteBuf packet = channel.readOutbound(); assertNotNull(packet);
        try { assertNotEquals(customId, VarInt.read(packet)); } finally { packet.release(); }
        assertFalse(handler.isEnabled());
    }
    @Test void invalidHandshakeCannotActivateCompression() {
        readOutbound(); receive(NebPaperConnection.HELLO, out -> { out.writeVarInt(2); out.writeLong(0); out.writeBoolean(true); });
        receive("neb:ack", out -> {}); assertFalse(handler.isEnabled()); assertNull(channel.readOutbound());
    }
    @Test void aggregateFlushPreservesPacketBodiesAndBarriers() {
        enable(); channel.writeOutbound(new ClientboundSetTimePacket(123, 456, false));
        assertNull(channel.readOutbound());
        channel.writeOutbound(new ClientboundKeepAlivePacket(987));
        Payload aggregate = readOutbound(); assertEquals(NebPaperConnection.AGGREGATE, aggregate.type());
        FriendlyByteBuf data = new FriendlyByteBuf(Unpooled.wrappedBuffer(aggregate.data()));
        try {
            boolean compressed = data.readBoolean(); int length = compressed ? data.readVarInt() : data.readableBytes();
            byte[] body = new byte[data.readableBytes()]; data.readBytes(body);
            try (var client = new NebCompression()) {
                if (compressed) body = client.decompress(body, length);
                FriendlyByteBuf raw = new FriendlyByteBuf(Unpooled.wrappedBuffer(body));
                try { assertEquals("minecraft:set_time", new NebIndex().read(raw)); raw.readVarInt(); assertEquals(123, raw.readLong()); }
                finally { raw.release(); }
            }
        } finally { data.release(); }
        ByteBuf barrier = channel.readOutbound(); assertNotNull(barrier); barrier.release();
    }
    @Test void idleBatchFlushesWithinTwentyMilliseconds() {
        enable(); channel.writeOutbound(new ClientboundSetTimePacket(1, 2, false)); assertNull(channel.readOutbound());
        channel.advanceTimeBy(21, TimeUnit.MILLISECONDS); channel.runScheduledPendingTasks();
        assertEquals(NebPaperConnection.AGGREGATE, readOutbound().type());
    }
    @Test void vanillaBundleAndItsMembersRemainByteIdenticalBetweenAggregates() {
        enable();
        var protocol = GameProtocols.CLIENTBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(RegistryAccess.EMPTY));
        channel.pipeline().addAfter("encoder", "unbundler", new PacketBundleUnpacker(protocol.bundlerInfo()));
        var bundle = new ClientboundBundlePacket(List.of(new ClientboundSetTimePacket(30, 40, false),
            new ClientboundKeepAlivePacket(123)));
        EmbeddedChannel vanilla = new EmbeddedChannel(new PacketEncoder<>(protocol), new PacketBundleUnpacker(protocol.bundlerInfo()));
        try {
            channel.writeOutbound(new ClientboundSetTimePacket(10, 20, false));
            assertNull(channel.readOutbound());
            channel.writeOutbound(bundle);
            assertEquals(NebPaperConnection.AGGREGATE, readOutbound().type());
            vanilla.writeOutbound(bundle);
            for (int i = 0; i < 4; i++) {
                ByteBuf expected = vanilla.readOutbound();
                ByteBuf actual = channel.readOutbound();
                assertNotNull(expected); assertNotNull(actual);
                try { assertArrayEquals(ByteBufUtil.getBytes(expected), ByteBufUtil.getBytes(actual)); }
                finally { expected.release(); actual.release(); }
            }
            assertNull(channel.readOutbound());
            channel.writeOutbound(new ClientboundSetTimePacket(50, 60, false));
            assertNull(channel.readOutbound());
            channel.advanceTimeBy(21, TimeUnit.MILLISECONDS); channel.runScheduledPendingTasks();
            assertEquals(NebPaperConnection.AGGREGATE, readOutbound().type());
        } finally { vanilla.finishAndReleaseAll(); }
    }
    @Test void cachedChunksInsideVanillaBundleAreNeverReplacedByDeferredReferences() {
        enable();
        var protocol = GameProtocols.CLIENTBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(RegistryAccess.EMPTY));
        List<Packet<?>> delimiters = new ArrayList<>();
        protocol.bundlerInfo().unbundlePacket(new ClientboundBundlePacket(List.of()), delimiters::add);
        assertEquals(2, delimiters.size());
        byte[] snapshot = {1, 2, 3};
        receive("neb:chunk_cache_update", out -> { out.writeVarInt(1); out.writeLong(NebPaperConnection.snapshotHash(snapshot)); });
        int[] chunkId = new int[1];
        GameProtocols.CLIENTBOUND_TEMPLATE.details().listPackets((type, id) -> {
            if (type.id().toString().equals("minecraft:level_chunk_with_light")) chunkId[0] = id;
        });
        channel.writeOutbound(delimiters.getFirst());
        ByteBuf opening = channel.readOutbound(); assertNotNull(opening); opening.release();
        var chunk = new FriendlyByteBuf(Unpooled.buffer());
        chunk.writeVarInt(chunkId[0]); chunk.writeInt(2); chunk.writeInt(3); chunk.writeBytes(snapshot);
        byte[] expected = ByteBufUtil.getBytes(chunk);
        channel.writeOutbound(chunk);
        ByteBuf actual = channel.readOutbound(); assertNotNull(actual);
        try { assertArrayEquals(expected, ByteBufUtil.getBytes(actual)); }
        finally { actual.release(); }
        channel.writeOutbound(delimiters.getLast());
        ByteBuf closing = channel.readOutbound(); assertNotNull(closing); closing.release();
        assertNull(channel.readOutbound());
    }
    @Test void inboundAggregateRestoresVanillaTickPacket() {
        enable(); FriendlyByteBuf raw = new FriendlyByteBuf(Unpooled.buffer());
        byte[] body;
        try { new NebIndex().write(raw, "minecraft:client_tick_end"); raw.writeVarInt(0); body = new byte[raw.readableBytes()]; raw.readBytes(body); }
        finally { raw.release(); }
        receive(NebPaperConnection.AGGREGATE, out -> { out.writeBoolean(false); out.writeBytes(body); });
        assertInstanceOf(ServerboundClientTickEndPacket.class, channel.readInbound());
    }
    @Test void rejectsC2sAggregateWhoseRawBodyExceedsSixteenKiB() {
        enable();
        receive(NebPaperConnection.AGGREGATE, out -> {
            out.writeBoolean(false);
            out.writeBytes(new byte[NebPaperConnection.MAX_C2S_RAW + 1]);
        });
        assertFalse(channel.isActive());
    }
    @Test void arbitraryCacheMissCannotLoadOrGenerateChunks() {
        enable(); receive("neb:chunk_request", out -> { out.writeInt(1000000); out.writeInt(-1000000); });
        verify(world, never()).getChunkIfLoaded(anyInt(), anyInt());
    }
    @Test void preservesVanillaPayloadLimitForNebAndOtherPayloads() {
        var bytes = new FriendlyByteBuf(Unpooled.buffer());
        try {
            bytes.writeIdentifier(Identifier.parse(NebPaperConnection.AGGREGATE)); bytes.writeBytes(new byte[16 * 1024]);
            var decoded = ServerboundCustomPayloadPacket.STREAM_CODEC.decode(bytes);
            assertEquals(16 * 1024, ((DiscardedPayload) decoded.payload()).data().length);
            bytes.clear(); bytes.writeIdentifier(Identifier.parse(NebPaperConnection.AGGREGATE)); bytes.writeBytes(new byte[40000]);
            assertThrows(RuntimeException.class, () -> ServerboundCustomPayloadPacket.STREAM_CODEC.decode(bytes));
            bytes.clear(); bytes.writeIdentifier(Identifier.parse("plugin:ordinary")); bytes.writeBytes(new byte[40000]);
            assertThrows(RuntimeException.class, () -> ServerboundCustomPayloadPacket.STREAM_CODEC.decode(bytes));
        } finally { bytes.release(); }
    }
    @Test void incrementalSavedHashCanReplaceFullChunkWithReference() {
        enable(); byte[] snapshot = {4,5,6,7,8}; long hash = NebPaperConnection.snapshotHash(snapshot);
        receive("neb:chunk_cache_update", out -> { out.writeVarInt(1); out.writeLong(hash); });
        var chunk = new FriendlyByteBuf(Unpooled.buffer());
        GameProtocols.CLIENTBOUND_TEMPLATE.details().listPackets((type, id) -> { if (type.id().toString().equals("minecraft:level_chunk_with_light")) chunk.writeVarInt(id); });
        chunk.writeInt(3); chunk.writeInt(-4); chunk.writeBytes(snapshot); channel.writeOutbound(chunk);
        Payload reference = readOutbound(); assertEquals("neb:chunk_hash", reference.type());
        var data = new FriendlyByteBuf(Unpooled.wrappedBuffer(reference.data()));
        try { assertEquals(3, data.readInt()); assertEquals(-4, data.readInt()); assertEquals(hash, data.readLong()); }
        finally { data.release(); }
    }
    @Test void protocolChangeFlushesAndStopsOutboundBatching() {
        enable(); channel.writeOutbound(new ClientboundSetTimePacket(1,2,false));
        channel.writeOutbound(ClientboundStartConfigurationPacket.INSTANCE);
        assertEquals(NebPaperConnection.AGGREGATE, readOutbound().type());
        ByteBuf start = channel.readOutbound(); assertNotNull(start); start.release();
        // In production the encoder switches protocol here. The handler must now pass bytes through.
        ByteBuf config = Unpooled.wrappedBuffer(new byte[]{7,1,2,3}); channel.writeOutbound(config);
        ByteBuf actual = channel.readOutbound();
        try { assertEquals(4, actual.readableBytes()); assertEquals(7, actual.readByte()); } finally { actual.release(); }
    }
    @Test void configurationAcknowledgementPassesThroughAndRetiresAdapter() {
        enable();
        assertNotNull(channel.pipeline().get(NebPaperConnection.NAME));
        assertTrue(channel.writeInbound(ServerboundConfigurationAcknowledgedPacket.INSTANCE));
        assertSame(ServerboundConfigurationAcknowledgedPacket.INSTANCE, channel.readInbound());
        assertNull(channel.pipeline().get(NebPaperConnection.NAME));
        assertFalse(handler.isEnabled());
        assertTrue(handler.isClosed());
    }
    @Test void compressedBatchCompletesOriginalWritePromises() {
        enable(); var first = channel.newPromise(); var second = channel.newPromise();
        channel.pipeline().write(new ClientboundSetTimePacket(1,2,false), first);
        channel.pipeline().write(new ClientboundSetTimePacket(3,4,false), second); channel.flush();
        assertFalse(first.isDone()); assertFalse(second.isDone());
        channel.advanceTimeBy(21, TimeUnit.MILLISECONDS); channel.runScheduledPendingTasks();
        Payload aggregate = readOutbound(); assertEquals(NebPaperConnection.AGGREGATE, aggregate.type());
        var bytes = new FriendlyByteBuf(Unpooled.wrappedBuffer(aggregate.data()));
        try { assertTrue(bytes.readBoolean()); int length = bytes.readVarInt(); byte[] compressed = new byte[bytes.readableBytes()]; bytes.readBytes(compressed);
            try (var receiver = new NebCompression()) { assertEquals(length, receiver.decompress(compressed, length).length); }
        } finally { bytes.release(); }
        assertTrue(first.isSuccess()); assertTrue(second.isSuccess());
    }
    @Test void actualChunkCodecMatchesClientFixtureIncludingLighting() throws Exception {
        byte[] fixture;
        try (var input = getClass().getResourceAsStream("/neb-light-bearing-chunk.fixture")) { fixture = input.readAllBytes(); }
        var raw = new RegistryFriendlyByteBuf(Unpooled.wrappedBuffer(fixture), RegistryAccess.EMPTY);
        var output = new RegistryFriendlyByteBuf(Unpooled.buffer(), RegistryAccess.EMPTY);
        try {
            var chunk = ClientboundLevelChunkWithLightPacket.STREAM_CODEC.decode(raw);
            chunk.getChunkData().write(output); chunk.getLightData().write(output);
            byte[] snapshot = new byte[output.readableBytes()]; output.readBytes(snapshot);
            assertArrayEquals(Arrays.copyOfRange(fixture,8,fixture.length), snapshot);
        } finally { raw.release(); output.release(); }
    }
    @Test void cacheMissIsRecoveredOnlyOnceAndCannotReferenceLoop() {
        enable(); byte[] snapshot = {1,2,3,4,5}; long hash = NebPaperConnection.snapshotHash(snapshot);
        receive("neb:chunk_cache_update", out -> { out.writeVarInt(1); out.writeLong(hash); });
        int[] chunkId = new int[1];
        GameProtocols.CLIENTBOUND_TEMPLATE.details().listPackets((type,id) -> { if (type.id().toString().equals("minecraft:level_chunk_with_light")) chunkId[0] = id; });
        var chunk = new FriendlyByteBuf(Unpooled.buffer()); chunk.writeVarInt(chunkId[0]); chunk.writeInt(2); chunk.writeInt(3); chunk.writeBytes(snapshot);
        channel.writeOutbound(chunk); assertEquals("neb:chunk_hash", readOutbound().type());
        receive("neb:chunk_request", out -> { out.writeInt(2); out.writeInt(3); });
        receive("neb:chunk_request", out -> { out.writeInt(2); out.writeInt(3); });
        verify(world.getServer(), times(1)).execute(any(Runnable.class));
        chunk = new FriendlyByteBuf(Unpooled.buffer()); chunk.writeVarInt(chunkId[0]); chunk.writeInt(2); chunk.writeInt(3); chunk.writeBytes(snapshot);
        channel.writeOutbound(chunk); channel.advanceTimeBy(21, TimeUnit.MILLISECONDS); channel.runScheduledPendingTasks();
        assertEquals(NebPaperConnection.AGGREGATE, readOutbound().type());
    }
    @Test void unloadingOldViewsKeepsReferencesWorkingAcrossLongSessions() {
        enable(); byte[] snapshot = {3,2,1}; long hash = NebPaperConnection.snapshotHash(snapshot);
        receive("neb:chunk_cache_update", out -> { out.writeVarInt(1); out.writeLong(hash); });
        int[] chunkId = new int[1]; GameProtocols.CLIENTBOUND_TEMPLATE.details().listPackets((type,id) -> {
            if (type.id().toString().equals("minecraft:level_chunk_with_light")) chunkId[0] = id;
        });
        for (int x = 0; x < 4100; x++) {
            var chunk = new FriendlyByteBuf(Unpooled.buffer()); chunk.writeVarInt(chunkId[0]); chunk.writeInt(x); chunk.writeInt(0); chunk.writeBytes(snapshot);
            channel.writeOutbound(chunk);
            Payload payload = readOutbound();
            if (payload.type().equals(NebPaperConnection.AGGREGATE)) payload = readOutbound();
            assertEquals("neb:chunk_hash", payload.type());
            channel.writeOutbound(new ClientboundForgetLevelChunkPacket(new net.minecraft.world.level.ChunkPos(x, 0)));
        }
        channel.advanceTimeBy(21, TimeUnit.MILLISECONDS); channel.runScheduledPendingTasks();
        while (channel.readOutbound() instanceof ByteBuf output) output.release();
    }
    @Test void malformedAggregateClosesConnectionWithoutSilentPacketLoss() {
        enable(); receive(NebPaperConnection.AGGREGATE, out -> { out.writeBoolean(true); out.writeVarInt(Integer.MAX_VALUE); out.writeByte(1); });
        assertFalse(channel.isActive());
    }
}

