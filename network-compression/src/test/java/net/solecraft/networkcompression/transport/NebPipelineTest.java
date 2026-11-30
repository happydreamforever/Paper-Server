package net.solecraft.networkcompression.transport;

import io.netty.buffer.*;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.TimeUnit;
import io.papermc.paper.configuration.NetworkCompressionTestConfiguration;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.solecraft.networkcompression.chunkcodec.BaselineReport;
import net.solecraft.networkcompression.chunkcodec.ChunkCodecSupport;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.ChunkPos;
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
import net.solecraft.networkcompression.metrics.ConnectionMetrics;
import net.solecraft.networkcompression.metrics.ConnectionMetrics.TransportView;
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
        NebPaperConnection.chunkCoder(Runnable::run); // chunks are coded in place unless a test says otherwise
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
    @AfterEach void close() {
        if (channel != null) channel.finishAndReleaseAll();
        NebPaperConnection.chunkCoder(null);
    }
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
        enable(readOutbound());
    }
    private void enable(Payload hello) {
        assertEquals(NebPaperConnection.HELLO, hello.type());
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
    private void installEarly() {
        drainOutbound();
        channel.pipeline().remove(NebPaperConnection.NAME);
        handler = NebPaperConnection.install(listener, new NebPaperConnection.Options(true, false, 10, 20, 1000), true);
        channel.runPendingTasks();
        assertEquals("minecraft:register", readOutbound().type());
    }
    private Packet<?> readVanilla() {
        ByteBuf output = channel.readOutbound(); assertNotNull(output);
        try {
            return GameProtocols.CLIENTBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(RegistryAccess.EMPTY))
                .codec().decode(new RegistryFriendlyByteBuf(output, RegistryAccess.EMPTY));
        } finally { output.release(); }
    }
    @Test void capableColdJoinHoldsWholeChunkBatchUntilCompressionReady() throws Exception {
        installEarly(); Payload hello = readOutbound();
        var chunk = heightmapChunk(false, 0);
        channel.writeOutbound(ClientboundChunkBatchStartPacket.INSTANCE);
        channel.writeOutbound(chunk);
        channel.writeOutbound(new ClientboundChunkBatchFinishedPacket(1));
        assertNull(channel.readOutbound());
        assertEquals(1, chunk.refCnt());
        assertEquals(3, handler.chunkDiagnostics().get("initial_terrain_waiting_packets").getAsInt());
        enable(hello);
        assertInstanceOf(ClientboundChunkBatchStartPacket.class, readVanilla());
        Payload aggregate = readOutbound(); assertEquals(NebPaperConnection.AGGREGATE, aggregate.type());
        var data = new FriendlyByteBuf(Unpooled.wrappedBuffer(aggregate.data()));
        try (var decoder = new NebCompression()) {
            assertTrue(data.readBoolean()); int length = data.readVarInt();
            byte[] encoded = new byte[data.readableBytes()]; data.readBytes(encoded);
            var raw = new FriendlyByteBuf(Unpooled.wrappedBuffer(decoder.decompress(encoded, length)));
            try {
                assertEquals("minecraft:level_chunk_with_light", new NebIndex().read(raw));
                int size = raw.readVarInt(); assertEquals(size, raw.readableBytes());
            } finally { raw.release(); }
        } finally { data.release(); }
        assertInstanceOf(ClientboundChunkBatchFinishedPacket.class, readVanilla());
        assertEquals(0, chunk.refCnt());
        assertEquals(0, handler.chunkDiagnostics().getAsJsonObject("chunk_full_reasons").get("pre_activation").getAsInt());
        assertEquals(1, metric("full")); assertNull(channel.readOutbound());
    }
    @Test void capableWarmJoinCanReferenceItsFirstQueuedChunk() throws Exception {
        installEarly(); Payload hello = readOutbound();
        byte[] snapshot = {0, 5, 6, 7};
        channel.writeOutbound(encodedChunk(2, 3, snapshot)); assertNull(channel.readOutbound());
        FriendlyByteBuf bytes = new FriendlyByteBuf(Unpooled.wrappedBuffer(hello.data()));
        long nonce;
        try { bytes.readVarInt(); nonce = bytes.readLong(); } finally { bytes.release(); }
        receive(NebPaperConnection.HELLO, out -> { out.writeVarInt(1); out.writeLong(nonce); out.writeBoolean(true); });
        readOutbound(); readOutbound();
        var bloom = com.google.common.hash.BloomFilter.create(com.google.common.hash.Funnels.longFunnel(), 16384, .01);
        bloom.put(NebPaperConnection.snapshotHash(snapshot));
        var bloomBytes = new java.io.ByteArrayOutputStream(); bloom.writeTo(bloomBytes);
        receive("neb:chunk_cache_manifest", out -> { out.writeVarInt(bloomBytes.size()); out.writeBytes(bloomBytes.toByteArray()); });
        receive("neb:ack", out -> {});
        assertEquals("neb:chunk_hash", readOutbound().type());
        assertEquals(0, handler.chunkDiagnostics().get("chunk_full_total").getAsInt());
        assertEquals(0, handler.chunkDiagnostics().get("initial_terrain_waiting_bytes").getAsInt());
    }
    @Test void earlyTimeoutFallsBackInOrderAndKeepAliveNeverWaits() throws Exception {
        installEarly(); readOutbound();
        channel.writeOutbound(ClientboundChunkBatchStartPacket.INSTANCE);
        channel.writeOutbound(heightmapChunk(false, 0));
        channel.writeOutbound(new ClientboundChunkBatchFinishedPacket(1));
        channel.writeOutbound(new ClientboundKeepAlivePacket(9));
        assertInstanceOf(ClientboundKeepAlivePacket.class, readVanilla());
        channel.advanceTimeBy(1001, TimeUnit.MILLISECONDS); channel.runScheduledPendingTasks();
        assertInstanceOf(ClientboundChunkBatchStartPacket.class, readVanilla());
        assertInstanceOf(ClientboundLevelChunkWithLightPacket.class, readVanilla());
        assertInstanceOf(ClientboundChunkBatchFinishedPacket.class, readVanilla());
        assertFalse(handler.isEnabled());
        assertEquals(1, handler.chunkDiagnostics().getAsJsonObject("chunk_full_reasons").get("pre_activation").getAsInt());
        channel.writeOutbound(new ClientboundSetTimePacket(1, 2, false));
        assertInstanceOf(ClientboundSetTimePacket.class, readVanilla());
        assertNull(channel.readOutbound());
    }
    @Test void closingDuringEarlyWaitReleasesBuffersAndFailsPromises() {
        installEarly(); readOutbound();
        ByteBuf chunk = encodedChunk(1, 2, new byte[]{0});
        var promise = channel.newPromise();
        channel.pipeline().writeAndFlush(chunk, promise);
        assertFalse(promise.isDone());
        channel.close(); channel.runPendingTasks();
        assertEquals(0, chunk.refCnt()); assertTrue(promise.isDone()); assertFalse(promise.isSuccess());
    }
    @Test void earlyQueueLimitFallsBackWithoutLosingTheTriggeringPacket() {
        installEarly(); readOutbound();
        channel.writeOutbound(ClientboundChunkBatchStartPacket.INSTANCE);
        ByteBuf large = Unpooled.buffer(NebPaperConnection.MAX_INITIAL_BYTES + 1).writeZero(NebPaperConnection.MAX_INITIAL_BYTES + 1);
        channel.writeOutbound(large);
        assertInstanceOf(ClientboundChunkBatchStartPacket.class, readVanilla());
        ByteBuf output = channel.readOutbound(); assertNotNull(output);
        try { assertEquals(NebPaperConnection.MAX_INITIAL_BYTES + 1, output.readableBytes()); }
        finally { output.release(); }
        assertEquals(0, handler.chunkDiagnostics().get("initial_terrain_waiting_packets").getAsInt());
        assertFalse(handler.isEnabled());
    }
    @Test void earlyWaitDoesNotTrapHandshakeInsideAnOpenBundle() throws Exception {
        installEarly(); Payload hello = readOutbound();
        var delimiters = bundleDelimiters();
        channel.writeOutbound(delimiters.getFirst());
        channel.writeOutbound(heightmapChunk(false, 0));
        channel.writeOutbound(delimiters.getLast());
        assertNull(channel.readOutbound());
        enable(hello);
        assertInstanceOf(ClientboundBundleDelimiterPacket.class, readVanilla());
        assertInstanceOf(ClientboundLevelChunkWithLightPacket.class, readVanilla());
        assertInstanceOf(ClientboundBundleDelimiterPacket.class, readVanilla());
        assertEquals(0, handler.chunkDiagnostics().getAsJsonObject("chunk_full_reasons").get("pre_activation").getAsInt());
        assertNull(channel.readOutbound());
    }
    @Test void ackBeforeFirstTerrainNeverStartsAWait() throws Exception {
        installEarly(); enable();
        channel.writeOutbound(heightmapChunk(false, 0));
        channel.advanceTimeBy(21, TimeUnit.MILLISECONDS); channel.runScheduledPendingTasks();
        assertEquals(NebPaperConnection.AGGREGATE, readOutbound().type());
        assertEquals(0, handler.chunkDiagnostics().get("initial_terrain_held_packets").getAsInt());
    }
    @Test void invalidHandshakeCannotActivateCompression() {
        readOutbound(); receive(NebPaperConnection.HELLO, out -> { out.writeVarInt(2); out.writeLong(0); out.writeBoolean(true); });
        receive("neb:ack", out -> {}); assertFalse(handler.isEnabled()); assertNull(channel.readOutbound());
    }
    private Payload installCompact() {
        drainOutbound(); channel.pipeline().remove(NebPaperConnection.NAME);
        handler = NebPaperConnection.install(listener, new NebPaperConnection.Options(true, false, 10, 20), true, true);
        channel.runPendingTasks();
        Payload registration = readOutbound(); assertEquals("minecraft:register", registration.type());
        assertTrue(new String(registration.data(), java.nio.charset.StandardCharsets.UTF_8).contains("\0neb:a"));
        return readOutbound();
    }
    private void negotiateCompact(Payload hello, int replyVersion) {
        assertEquals(NebPaperConnection.HELLO, hello.type());
        var data = new FriendlyByteBuf(Unpooled.wrappedBuffer(hello.data()));
        long nonce;
        try { assertEquals(2, data.readVarInt()); nonce = data.readLong(); assertFalse(data.readBoolean()); }
        finally { data.release(); }
        receive(NebPaperConnection.HELLO, out -> { out.writeVarInt(replyVersion); out.writeLong(nonce); out.writeBoolean(true); });
        assertEquals("neb:dictionary_sync", readOutbound().type());
        Payload index = readOutbound(); assertEquals("neb:index_sync", index.type());
        var indexed = new FriendlyByteBuf(Unpooled.wrappedBuffer(index.data()));
        try {
            assertEquals(NebIndex.PAYLOADS.size(), indexed.readVarInt());
            for (String type : NebIndex.PAYLOADS) assertEquals(type, indexed.readIdentifier().toString());
            assertFalse(NebIndex.PAYLOADS.contains(NebPaperConnection.COMPACT_AGGREGATE));
        } finally { indexed.release(); }
        receive("neb:ack", out -> {}); assertTrue(handler.isEnabled());
    }
    private void receiveTickAggregate(String envelope) {
        var raw = new FriendlyByteBuf(Unpooled.buffer());
        try {
            new NebIndex().write(raw, "minecraft:client_tick_end"); raw.writeVarInt(0);
            byte[] body = ByteBufUtil.getBytes(raw);
            receive(envelope, out -> { out.writeBoolean(false); out.writeBytes(body); });
        } finally { raw.release(); }
    }
    @Test void compactModeDecodesUploadAndCompressesFirstQueuedChunk() throws Exception {
        Payload hello = installCompact();
        channel.writeOutbound(heightmapChunk(false, 0)); assertNull(channel.readOutbound());
        negotiateCompact(hello, 2);
        channel.advanceTimeBy(21, TimeUnit.MILLISECONDS); channel.runScheduledPendingTasks();
        assertEquals(NebPaperConnection.COMPACT_AGGREGATE, readOutbound().type());
        assertEquals(0, handler.chunkDiagnostics().getAsJsonObject("chunk_full_reasons").get("pre_activation").getAsInt());
        receiveTickAggregate(NebPaperConnection.COMPACT_AGGREGATE);
        assertInstanceOf(ServerboundClientTickEndPacket.class, channel.readInbound());
        assertEquals(1, metric("inboundBatches"));
    }
    @Test void versionOneReplyDowngradesCompactOfferToLegacyBothDirections() {
        negotiateCompact(installCompact(), 1);
        channel.writeOutbound(new ClientboundSetTimePacket(1, 2, false));
        channel.advanceTimeBy(21, TimeUnit.MILLISECONDS); channel.runScheduledPendingTasks();
        assertEquals(NebPaperConnection.AGGREGATE, readOutbound().type());
        receiveTickAggregate(NebPaperConnection.AGGREGATE);
        assertInstanceOf(ServerboundClientTickEndPacket.class, channel.readInbound());
    }
    @Test void compactModeRejectsLegacyEnvelopeAfterNegotiation() {
        negotiateCompact(installCompact(), 2);
        receiveTickAggregate(NebPaperConnection.AGGREGATE);
        assertFalse(channel.isActive());
    }
    @Test void legacyModeRejectsUnnegotiatedCompactEnvelope() {
        enable(); receiveTickAggregate(NebPaperConnection.COMPACT_AGGREGATE);
        assertFalse(channel.isActive());
    }
    @Test void compactEnvelopeBeforeAckCannotDeliverPackets() {
        installCompact(); readOutbound();
        receiveTickAggregate(NebPaperConnection.COMPACT_AGGREGATE);
        assertFalse(channel.isActive()); assertNull(channel.readInbound());
    }
    @Test void compactAndLegacyHaveIdenticalContentsWithTwentyFourFewerEnvelopeBytes() {
        enable();
        channel.writeOutbound(new ClientboundSetTimePacket(1, 2, false));
        channel.advanceTimeBy(21, TimeUnit.MILLISECONDS); channel.runScheduledPendingTasks();
        ByteBuf legacy = channel.readOutbound(); assertNotNull(legacy);
        negotiateCompact(installCompact(), 2);
        channel.writeOutbound(new ClientboundSetTimePacket(1, 2, false));
        channel.advanceTimeBy(21, TimeUnit.MILLISECONDS); channel.runScheduledPendingTasks();
        ByteBuf compact = channel.readOutbound(); assertNotNull(compact);
        try {
            assertEquals(24, legacy.readableBytes() - compact.readableBytes());
            assertEquals(24, NebPaperConnection.IDENTIFIER_BYTES_SAVED);
            var oldFrame = new FriendlyByteBuf(legacy); var newFrame = new FriendlyByteBuf(compact);
            assertEquals(oldFrame.readVarInt(), newFrame.readVarInt());
            assertEquals(NebPaperConnection.AGGREGATE, oldFrame.readIdentifier().toString());
            assertEquals(NebPaperConnection.COMPACT_AGGREGATE, newFrame.readIdentifier().toString());
            assertArrayEquals(ByteBufUtil.getBytes(oldFrame), ByteBufUtil.getBytes(newFrame));
        } finally { legacy.release(); compact.release(); }
    }
    private Payload installFields() {
        drainOutbound(); channel.pipeline().remove(NebPaperConnection.NAME);
        handler = NebPaperConnection.install(listener, new NebPaperConnection.Options(true, false, 10, 20), true, true, true);
        channel.runPendingTasks();
        assertEquals("minecraft:register", readOutbound().type());
        return readOutbound();
    }
    private void negotiateFields(Payload hello, int replyVersion) {
        var data = new FriendlyByteBuf(Unpooled.wrappedBuffer(hello.data()));
        long nonce;
        try { assertEquals(3, data.readVarInt()); nonce = data.readLong(); assertFalse(data.readBoolean()); }
        finally { data.release(); }
        receive(NebPaperConnection.HELLO, out -> { out.writeVarInt(replyVersion); out.writeLong(nonce); out.writeBoolean(true); });
        assertEquals("neb:dictionary_sync", readOutbound().type());
        assertEquals("neb:index_sync", readOutbound().type());
        receive("neb:ack", out -> {}); assertTrue(handler.isEnabled());
    }
    private void receiveFieldFrames(java.util.function.Consumer<FriendlyByteBuf> writer) {
        receive(NebPaperConnection.COMPACT_AGGREGATE, out -> { out.writeBoolean(false); writer.accept(out); });
    }
    @Test void protocolThreeRestoresCompactKeepAliveAndEveryTickInOrder() {
        negotiateFields(installFields(), 3);
        receiveFieldFrames(out -> {
            out.writeVarInt(3); out.writeVarInt(2); out.writeVarInt(0);
            out.writeVarInt(3); out.writeVarInt(1); out.writeVarInt(8); out.writeLong(0xfefdfcfbfaf9f8f7L);
            out.writeVarInt(3); out.writeVarInt(2); out.writeVarInt(0);
        });
        assertInstanceOf(ServerboundClientTickEndPacket.class, channel.readInbound());
        assertEquals(0xfefdfcfbfaf9f8f7L, ((ServerboundKeepAlivePacket) channel.readInbound()).getId());
        assertInstanceOf(ServerboundClientTickEndPacket.class, channel.readInbound());
        assertNull(channel.readInbound()); assertTrue(channel.isActive());
    }
    @Test void protocolThreeAlsoAcceptsOrdinaryIndexedPackets() {
        negotiateFields(installFields(), 3);
        receiveTickAggregate(NebPaperConnection.COMPACT_AGGREGATE);
        assertInstanceOf(ServerboundClientTickEndPacket.class, channel.readInbound());
    }
    @Test void fieldOfferCanDowngradeToProtocolTwoWithoutChangingFrames() {
        negotiateFields(installFields(), 2);
        receiveTickAggregate(NebPaperConnection.COMPACT_AGGREGATE);
        assertInstanceOf(ServerboundClientTickEndPacket.class, channel.readInbound());
        channel.writeOutbound(new ClientboundSetTimePacket(1, 2, false));
        channel.advanceTimeBy(21, TimeUnit.MILLISECONDS); channel.runScheduledPendingTasks();
        assertEquals(NebPaperConnection.COMPACT_AGGREGATE, readOutbound().type());
    }
    @Test void fieldOfferCanDowngradeToProtocolOne() {
        negotiateFields(installFields(), 1);
        receiveTickAggregate(NebPaperConnection.AGGREGATE);
        assertInstanceOf(ServerboundClientTickEndPacket.class, channel.readInbound());
    }
    @Test void protocolThreeCannotBeSelectedWithoutCapability() {
        Payload hello = installCompact();
        var data = new FriendlyByteBuf(Unpooled.wrappedBuffer(hello.data()));
        long nonce;
        try { data.readVarInt(); nonce = data.readLong(); } finally { data.release(); }
        receive(NebPaperConnection.HELLO, out -> { out.writeVarInt(3); out.writeLong(nonce); out.writeBoolean(true); });
        receive("neb:ack", out -> {});
        assertFalse(handler.isEnabled()); assertNull(channel.readOutbound());
    }
    @Test void fieldFramesAreRejectedInProtocolTwo() {
        negotiateCompact(installCompact(), 2);
        receiveFieldFrames(out -> { out.writeVarInt(3); out.writeVarInt(2); out.writeVarInt(0); });
        assertFalse(channel.isActive()); assertNull(channel.readInbound());
    }
    @Test void wrongSizedFieldFrameClosesWithoutDeliveringEarlierTicks() {
        negotiateFields(installFields(), 3);
        receiveFieldFrames(out -> {
            out.writeVarInt(3); out.writeVarInt(2); out.writeVarInt(0);
            out.writeVarInt(3); out.writeVarInt(1); out.writeVarInt(7); out.writeZero(7);
        });
        assertFalse(channel.isActive()); assertNull(channel.readInbound());
    }
    @Test void entityDeltaUploadIsRejected() {
        negotiateFields(installFields(), 3);
        receiveFieldFrames(out -> { out.writeVarInt(3); out.writeVarInt(0); out.writeVarInt(0); });
        assertFalse(channel.isActive()); assertNull(channel.readInbound());
    }
    @Test void unknownFieldKindsAreRejected() {
        negotiateFields(installFields(), 3);
        receiveFieldFrames(out -> { out.writeVarInt(3); out.writeVarInt(99); out.writeVarInt(0); });
        assertFalse(channel.isActive()); assertNull(channel.readInbound());
    }
    @Test void tickFieldCannotCarryAnExtraByte() {
        negotiateFields(installFields(), 3);
        receiveFieldFrames(out -> { out.writeVarInt(3); out.writeVarInt(2); out.writeVarInt(1); out.writeByte(0); });
        assertFalse(channel.isActive()); assertNull(channel.readInbound());
    }
    @Test void fieldFramesStillHonorPacketCountLimit() {
        negotiateFields(installFields(), 3);
        receiveFieldFrames(out -> { for (int i = 0; i < 513; i++) { out.writeVarInt(3); out.writeVarInt(2); out.writeVarInt(0); } });
        assertFalse(channel.isActive()); assertNull(channel.readInbound());
    }
    private FriendlyByteBuf encodedEntitySync(byte[] body) {
        var packet = new FriendlyByteBuf(Unpooled.buffer());
        GameProtocols.CLIENTBOUND_TEMPLATE.details().listPackets((type, id) -> {
            if (type.id().toString().equals("minecraft:entity_position_sync")) packet.writeVarInt(id);
        });
        packet.writeBytes(body); return packet;
    }
    @Test void fieldModeEmitsLosslessEntityDeltasAcrossAggregatesAndWorldChanges() throws Exception {
        negotiateFields(installFields(), 3);
        var body = new FriendlyByteBuf(Unpooled.buffer());
        byte[] original;
        try {
            body.writeVarInt(9315);
            body.writeDouble(73.5); body.writeDouble(9.0625); body.writeDouble(-158.5);
            body.writeDouble(0); body.writeDouble(0); body.writeDouble(0);
            body.writeFloat(19); body.writeFloat(23); body.writeBoolean(true);
            original = ByteBufUtil.getBytes(body);
        } finally { body.release(); }
        var receiver = new EntitySyncDeltaCodec();
        try (var decompressor = new NebCompression()) {
            for (int i = 0; i < 4; i++) {
                if (i == 2) original[9] ^= 1;
                if (i == 2) { handler.beginWorldChange(); handler.changeWorld(world); channel.runPendingTasks(); }
                channel.writeOutbound(encodedEntitySync(original));
                channel.advanceTimeBy(21, TimeUnit.MILLISECONDS); channel.runScheduledPendingTasks();
                Payload aggregate = readOutbound(); assertEquals(NebPaperConnection.COMPACT_AGGREGATE, aggregate.type());
                var encoded = new FriendlyByteBuf(Unpooled.wrappedBuffer(aggregate.data()));
                FriendlyByteBuf raw;
                try {
                    boolean compressed = encoded.readBoolean();
                    int size = compressed ? encoded.readVarInt() : encoded.readableBytes();
                    byte[] content = ByteBufUtil.getBytes(encoded);
                    raw = new FriendlyByteBuf(Unpooled.wrappedBuffer(compressed ? decompressor.decompress(content, size) : content));
                } finally { encoded.release(); }
                try {
                    byte[] reconstructed;
                    if (i == 0 || i == 2) {
                        assertEquals("minecraft:entity_position_sync", new NebIndex().read(raw));
                        int size = raw.readVarInt(); assertEquals(original.length, size);
                        reconstructed = new byte[size]; raw.readBytes(reconstructed); receiver.remember(reconstructed);
                    } else {
                        assertEquals(3, raw.readVarInt()); assertEquals(0, raw.readVarInt());
                        int size = raw.readVarInt(); assertTrue(size < original.length);
                        byte[] delta = new byte[size]; raw.readBytes(delta); reconstructed = receiver.decode(delta);
                    }
                    assertArrayEquals(original, reconstructed); assertFalse(raw.isReadable());
                    FriendlyByteBuf vanilla = encodedEntitySync(reconstructed);
                    try {
                        assertInstanceOf(ClientboundEntityPositionSyncPacket.class,
                            GameProtocols.CLIENTBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(RegistryAccess.EMPTY)).codec()
                                .decode(new RegistryFriendlyByteBuf(vanilla, RegistryAccess.EMPTY)));
                        assertFalse(vanilla.isReadable());
                    } finally { vanilla.release(); }
                } finally { raw.release(); }
            }
        }
        assertEquals(2, metric("entityDeltaFrames"));
        assertTrue(metric("fieldInputBytesAvoided") > 0);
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
        byte[] snapshot = {0, 1, 2, 3}; // Empty heightmap map followed by an opaque snapshot tail.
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
    private void installInline() {
        drainOutbound();
        channel.pipeline().remove(NebPaperConnection.NAME);
        handler = NebPaperConnection.install(listener, new NebPaperConnection.Options(true, false, 10, 20), false, false, false, true);
        channel.runPendingTasks();
        assertEquals("minecraft:register", readOutbound().type());
    }
    private record Entry(String type, byte[] body) {}
    /** Decodes one aggregate; {@code client} keeps the stateful Zstd stream across calls. */
    private List<Entry> entries(NebCompression client, Payload aggregate) throws Exception {
        var data = new FriendlyByteBuf(Unpooled.wrappedBuffer(aggregate.data()));
        try {
            boolean compressed = data.readBoolean(); int length = compressed ? data.readVarInt() : data.readableBytes();
            byte[] body = new byte[data.readableBytes()]; data.readBytes(body);
            if (compressed) body = client.decompress(body, length);
            var raw = new FriendlyByteBuf(Unpooled.wrappedBuffer(body)); var index = new NebIndex();
            List<Entry> entries = new ArrayList<>();
            try {
                while (raw.isReadable()) {
                    String type = index.read(raw); byte[] member = new byte[raw.readVarInt()]; raw.readBytes(member);
                    entries.add(new Entry(type, member));
                }
            } finally { raw.release(); }
            return entries;
        } finally { data.release(); }
    }
    private void installCodec() {
        drainOutbound();
        channel.pipeline().remove(NebPaperConnection.NAME);
        handler = NebPaperConnection.install(listener, new NebPaperConnection.Options(true, false, 10, 20), false, false, false, true, true);
        channel.runPendingTasks();
        assertEquals("minecraft:register", readOutbound().type());
    }
    private static byte[] codecFixture() throws Exception {
        try (var input = NebPipelineTest.class.getResourceAsStream("/net/solecraft/networkcompression/chunkcodec/chunk-1.bin")) { return input.readAllBytes(); }
    }
    @Test void codedChunkRebuildsTheOriginalBodyAndARejectedOneFallsBackToTheOrdinaryPacket() throws Exception {
        installCodec(); enable();
        byte[] snapshot = codecFixture();
        channel.writeOutbound(encodedChunk(4, -5, snapshot));
        Payload aggregate = flushBatch();
        try (var client = new NebCompression()) { // one stream per connection: both batches go through it
            List<Entry> entries = entries(client, aggregate);
            assertEquals(List.of("neb:chunk_v2"), entries.stream().map(Entry::type).toList());
            var frame = new FriendlyByteBuf(Unpooled.wrappedBuffer(entries.getFirst().body()));
            try {
                assertEquals(8, frame.readVarInt()); assertEquals(9, frame.readVarInt()); // zigzag 4 and -5
                int hash = frame.readInt(); // the server hashes the canonical (heightmap-ordered) body, not the fixture's order
                int minY = frame.readByte() * 16;
                byte[] coded = new byte[frame.readableBytes()]; frame.readBytes(coded);
                assertTrue(coded.length < snapshot.length);
                byte[] rebuilt = net.solecraft.networkcompression.chunkcodec.ChunkCodecSupport.get().decode(coded, minY);
                assertEquals((int) (NebPaperConnection.snapshotHash(rebuilt) >>> 32), hash);
                assertEquals(snapshot.length, rebuilt.length);
            } finally { frame.release(); }
        assertEquals(1, metric("codecChunks"));
        // The client could not rebuild it: it asks again and the same content must now arrive unchanged.
        receive("neb:chunk_request", out -> { out.writeInt(4); out.writeInt(-5); });
        channel.writeOutbound(encodedChunk(4, -5, snapshot));
            assertEquals(List.of("minecraft:level_chunk_with_light"), entries(client, flushBatch()).stream().map(Entry::type).toList());
        assertEquals(1, metric("codecChunks"));
        }
    }
    @Test void whileAChunkIsCodedWhatFollowsItWaitsInOrderButKeepAlivesDoNot() throws Exception {
        List<Runnable> coding = new ArrayList<>();
        NebPaperConnection.chunkCoder(coding::add);
        installCodec(); enable();
        try (var client = new NebCompression()) {
            channel.writeOutbound(encodedChunk(4, -5, codecFixture()));
            channel.writeOutbound(new ClientboundBlockUpdatePacket(new BlockPos(-3, 70, 2), Blocks.STONE.defaultBlockState()));
            channel.writeOutbound(new ClientboundKeepAlivePacket(9));
            // The chunk is being coded elsewhere: the event loop is free, and only the keep-alive goes meanwhile.
            assertEquals(List.of("minecraft:keep_alive"), entries(client, flushBatch()).stream().map(Entry::type).toList());
            assertEquals(1, coding.size());
            coding.removeFirst().run();
            assertEquals(List.of("neb:chunk_v2", "minecraft:block_update"), entries(client, flushBatch()).stream().map(Entry::type).toList());
            assertEquals(1, metric("codecChunks"));
        }
    }
    @Test void whenCodingAChunkTakesTooLongTheNextOnesGoUncodedForAWhile() throws Exception {
        installCodec(); enable();
        handler.slowCodingNanos = 0; // every chunk counts as slow
        try (var client = new NebCompression()) {
            channel.writeOutbound(encodedChunk(4, -5, codecFixture()));
            assertEquals(List.of("neb:chunk_v2"), entries(client, flushBatch()).stream().map(Entry::type).toList());
            channel.writeOutbound(encodedChunk(5, -5, codecFixture()));
            assertEquals(List.of("minecraft:level_chunk_with_light"), entries(client, flushBatch()).stream().map(Entry::type).toList());
            assertEquals(1, metric("codecChunks"));
            assertEquals(1, metric("uncodedWhileSlow"));
        }
    }
    @Test void aStoringClientGetsAReferenceTheSecondTimeWithoutAnnouncingTheChunk() throws Exception {
        drainOutbound();
        channel.pipeline().remove(NebPaperConnection.NAME);
        handler = NebPaperConnection.install(listener, new NebPaperConnection.Options(true, false, 10, 20), false, false, false,
            true, true, false, false, new NebPaperConnection.Extras(false, true, false, false));
        channel.runPendingTasks();
        Payload register = readOutbound();
        assertTrue(new String(register.data(), java.nio.charset.StandardCharsets.UTF_8).contains(NebPaperConnection.IMPLICIT_CACHE_CAPABILITY));
        enable();
        byte[] snapshot = codecFixture();
        try (var client = new NebCompression()) {
            channel.writeOutbound(encodedChunk(4, -5, snapshot));
            assertEquals(List.of("neb:chunk_v2"), entries(client, flushBatch()).stream().map(Entry::type).toList());
            channel.writeOutbound(encodedChunk(4, -5, snapshot));
            assertEquals(List.of("neb:chunk_hash"), entries(client, flushBatch()).stream().map(Entry::type).toList());
            // It did not have it after all: the ordinary packet follows, not another reference.
            receive("neb:chunk_request", out -> { out.writeInt(4); out.writeInt(-5); });
            channel.writeOutbound(encodedChunk(4, -5, snapshot));
            assertEquals(List.of("minecraft:level_chunk_with_light"), entries(client, flushBatch()).stream().map(Entry::type).toList());
        }
    }
    @Test void aChunkWaitsForTheClientsTerrainAndWhatFollowsItWaitsToo() throws Exception {
        when(world.dimension()).thenReturn(net.minecraft.world.level.Level.OVERWORLD);
        drainOutbound();
        channel.pipeline().remove(NebPaperConnection.NAME);
        handler = NebPaperConnection.install(listener, new NebPaperConnection.Options(true, false, 10, 20), false, false, false,
            true, true, true, false, new NebPaperConnection.Extras(false, false, true, false));
        handler.serverTerrain(position -> true);
        channel.runPendingTasks();
        assertEquals("minecraft:register", readOutbound().type());
        enable();
        try (var client = new NebCompression()) {
            channel.writeOutbound(new ClientboundSetChunkCacheCenterPacket(0, 0));
            channel.writeOutbound(encodedChunk(5, 0, codecFixture()));
            channel.writeOutbound(new ClientboundBlockUpdatePacket(new BlockPos(83, 70, 2), Blocks.STONE.defaultBlockState()));
            channel.writeOutbound(new ClientboundBlockUpdatePacket(new BlockPos(-3, 70, 2), Blocks.STONE.defaultBlockState()));
            // Only the packets about other chunks go; chunk 5,0 and its block update wait.
            assertEquals(List.of("minecraft:set_chunk_cache_center", "minecraft:block_update"),
                entries(client, flushBatch()).stream().map(Entry::type).toList());
            // The client reports its terrain for that chunk.
            byte[] print = new byte[ChunkCodecSupport.FINGERPRINT_HEAD];
            byte[] report = new BaselineReport(new long[] {0}, new long[] {0}, List.of(new BaselineReport.Chunk(5, 0, print))).write();
            receive("neb:baseline_ready", out -> out.writeBytes(report));
            assertEquals(List.of("neb:chunk_v2", "minecraft:block_update"), entries(client, flushBatch()).stream().map(Entry::type).toList());
        }
    }
    @Test void afterTheSeedTerrainWaitsForTheClientsOwnUntilTheJoinWaitEnds() throws Exception {
        when(world.dimension()).thenReturn(net.minecraft.world.level.Level.OVERWORLD);
        drainOutbound();
        channel.pipeline().remove(NebPaperConnection.NAME);
        handler = NebPaperConnection.install(listener, new NebPaperConnection.Options(true, false, 10, 20), false, false, false,
            true, true, true, false, new NebPaperConnection.Extras(false, false, false, false, 0, 0, 0, 100, 60));
        long[] now = {0};
        handler.holdClock(() -> now[0]);
        handler.serverTerrain(position -> true);
        handler.baselineSeed(() -> 42L);
        channel.runPendingTasks();
        assertEquals("minecraft:register", readOutbound().type());
        enable();
        try (var client = new NebCompression()) {
            assertEquals("neb:baseline_hello", flushBatch().type(), "the seed goes first");
            channel.writeOutbound(new ClientboundSetChunkCacheCenterPacket(0, 0));
            channel.writeOutbound(encodedChunk(0, 0, codecFixture()));
            channel.writeOutbound(encodedChunk(5, 0, codecFixture()));
            channel.writeOutbound(new ClientboundBlockUpdatePacket(new BlockPos(3, 70, 2), Blocks.STONE.defaultBlockState()));
            // No terrain at all, not even the player's own chunk, nor what follows it.
            assertEquals(List.of("minecraft:set_chunk_cache_center"), entries(client, flushBatch()).stream().map(Entry::type).toList());
            now[0] = TimeUnit.SECONDS.toNanos(40);
            channel.advanceTimeBy(250, TimeUnit.MILLISECONDS);
            channel.runScheduledPendingTasks();
            assertNull(flushBatch(), "40 s on, nothing is ready and nothing is sent");
            // The client has generated the player's chunk: it goes, with its block update.
            byte[] print = new byte[ChunkCodecSupport.FINGERPRINT_HEAD];
            byte[] report = new BaselineReport(new long[] {0}, new long[] {0}, List.of(new BaselineReport.Chunk(0, 0, print))).write();
            receive("neb:baseline_ready", out -> out.writeBytes(report));
            assertEquals(List.of("neb:chunk_v2", "minecraft:block_update"), entries(client, flushBatch()).stream().map(Entry::type).toList());
            // At the end of the wait the rest goes, ready or not.
            now[0] = TimeUnit.SECONDS.toNanos(60);
            channel.advanceTimeBy(250, TimeUnit.MILLISECONDS);
            channel.runScheduledPendingTasks();
            assertEquals(List.of("neb:chunk_v2"), entries(client, flushBatch()).stream().map(Entry::type).toList());
            // Later terrain is sent at once (near-terrain-first is off).
            channel.writeOutbound(encodedChunk(6, 0, codecFixture()));
            assertEquals(List.of("neb:chunk_v2"), entries(client, flushBatch()).stream().map(Entry::type).toList());
        }
    }
    @Test void afterATeleportTerrainWaitsForBothEndsUntilTheTeleportWaitEnds() throws Exception {
        when(world.dimension()).thenReturn(net.minecraft.world.level.Level.OVERWORLD);
        drainOutbound();
        channel.pipeline().remove(NebPaperConnection.NAME);
        handler = NebPaperConnection.install(listener, new NebPaperConnection.Options(true, false, 10, 20), false, false, false,
            true, true, true, false, new NebPaperConnection.Extras(false, false, false, false, 0, 0, 0, 100, 0, 30));
        long[] now = {0};
        handler.holdClock(() -> now[0]);
        java.util.Set<Long> serverHas = new java.util.HashSet<>();
        handler.serverTerrain(serverHas::contains);
        handler.baselineSeed(() -> 42L);
        channel.runPendingTasks();
        assertEquals("minecraft:register", readOutbound().type());
        enable();
        try (var client = new NebCompression()) {
            assertEquals("neb:baseline_hello", flushBatch().type());
            // No join wait: the first terrain goes at once.
            channel.writeOutbound(new ClientboundSetChunkCacheCenterPacket(0, 0));
            channel.writeOutbound(encodedChunk(0, 0, codecFixture()));
            assertEquals(List.of("minecraft:set_chunk_cache_center", "neb:chunk_v2"),
                entries(client, flushBatch()).stream().map(Entry::type).toList());
            // Walking one chunk on is no teleport.
            channel.writeOutbound(new ClientboundSetChunkCacheCenterPacket(1, 0));
            channel.writeOutbound(encodedChunk(7, 0, codecFixture()));
            assertEquals(List.of("minecraft:set_chunk_cache_center", "neb:chunk_v2"),
                entries(client, flushBatch()).stream().map(Entry::type).toList());
            // Teleported 99 chunks away: even the player's own new chunk waits.
            channel.writeOutbound(new ClientboundSetChunkCacheCenterPacket(100, 0));
            channel.writeOutbound(encodedChunk(100, 0, codecFixture()));
            channel.writeOutbound(encodedChunk(103, 0, codecFixture()));
            assertEquals(List.of("minecraft:set_chunk_cache_center"), entries(client, flushBatch()).stream().map(Entry::type).toList());
            // The client reports its terrain of both, but the server holds only the first one's copy yet.
            byte[] print = new byte[ChunkCodecSupport.FINGERPRINT_HEAD];
            long region = 12; // chunks 96-103, z 0
            byte[] report = new BaselineReport(new long[] {region}, new long[] {region},
                List.of(new BaselineReport.Chunk(100, 0, print), new BaselineReport.Chunk(103, 0, print))).write();
            receive("neb:baseline_ready", out -> out.writeBytes(report));
            assertNull(flushBatch(), "nothing goes before the server has its copy too");
            serverHas.add(((long) 0 << 32) | 100);
            now[0] = TimeUnit.SECONDS.toNanos(12);
            channel.advanceTimeBy(250, TimeUnit.MILLISECONDS);
            channel.runScheduledPendingTasks();
            assertEquals(List.of("neb:chunk_v2"), entries(client, flushBatch()).stream().map(Entry::type).toList());
            // After 30 s the other one goes as well.
            now[0] = TimeUnit.SECONDS.toNanos(30);
            channel.advanceTimeBy(250, TimeUnit.MILLISECONDS);
            channel.runScheduledPendingTasks();
            assertEquals(List.of("neb:chunk_v2"), entries(client, flushBatch()).stream().map(Entry::type).toList());
        }
    }
    @Test void withoutAJoinWaitTerrainIsSentAtOnce() throws Exception {
        when(world.dimension()).thenReturn(net.minecraft.world.level.Level.OVERWORLD);
        drainOutbound();
        channel.pipeline().remove(NebPaperConnection.NAME);
        handler = NebPaperConnection.install(listener, new NebPaperConnection.Options(true, false, 10, 20), false, false, false,
            true, true, true, false, new NebPaperConnection.Extras(false, false, false, false, 0, 0, 0, 100, 0));
        handler.baselineSeed(() -> 42L);
        channel.runPendingTasks();
        assertEquals("minecraft:register", readOutbound().type());
        enable();
        try (var client = new NebCompression()) {
            assertEquals("neb:baseline_hello", flushBatch().type());
            channel.writeOutbound(encodedChunk(5, 0, codecFixture()));
            assertEquals(List.of("neb:chunk_v2"), entries(client, flushBatch()).stream().map(Entry::type).toList());
        }
    }
    /**
     * Sends a real chunk that the client and the server predict as {@code predicted}, with the given accepted
     * share, and returns what the client rebuilds from the frame (checked against the frame's hash).
     */
    private byte[] predictedChunkAsRebuilt(double acceptPercent, byte[] real, byte[] predicted) throws Exception {
        try (var client = new NebCompression()) { return predictedChunkAsRebuilt(client, acceptPercent, real, predicted); }
    }
    private byte[] predictedChunkAsRebuilt(NebCompression client, double acceptPercent, byte[] real, byte[] predicted) throws Exception {
        when(world.dimension()).thenReturn(net.minecraft.world.level.Level.OVERWORLD);
        when(world.getMinY()).thenReturn(-64);
        drainOutbound();
        channel.pipeline().remove(NebPaperConnection.NAME);
        handler = NebPaperConnection.install(listener, new NebPaperConnection.Options(true, false, 10, 20), false, false, false,
            true, true, true, false, new NebPaperConnection.Extras(false, false, false, false, 0, 0, 0, acceptPercent));
        byte[] print = ChunkCodecSupport.fingerprint(predicted);
        long chunk = ((long) 0 << 32) | 5;
        handler.predictedChunk((minY, position) -> minY == -64 && position == chunk
            ? new net.solecraft.networkcompression.baseline.BaselineWorld.Chunk(predicted, print) : null);
        channel.runPendingTasks();
        assertEquals("minecraft:register", readOutbound().type());
        enable();
        // The client generated the same terrain as the server's prediction.
        byte[] report = new BaselineReport(new long[] {0}, new long[] {0}, List.of(new BaselineReport.Chunk(5, 0, print))).write();
        receive("neb:baseline_ready", out -> out.writeBytes(report));
        channel.runPendingTasks();
        drainOutbound();
        channel.writeOutbound(encodedChunk(5, 0, real));
        List<Entry> entries = entries(client, flushBatch());
        assertEquals(List.of("neb:chunk_v2"), entries.stream().map(Entry::type).toList());
        var frame = new FriendlyByteBuf(Unpooled.wrappedBuffer(entries.getFirst().body()));
        try {
            assertEquals(10, frame.readVarInt()); assertEquals(0, frame.readVarInt()); // zigzag 5 and 0
            int hash = frame.readInt();
            int minY = frame.readByte() * 16;
            byte[] coded = new byte[frame.readableBytes()]; frame.readBytes(coded);
            byte[] rebuilt = ChunkCodecSupport.get().decode(coded, minY, predicted);
            assertEquals((int) (NebPaperConnection.snapshotHash(rebuilt) >>> 32), hash, "the client's check passes");
            return rebuilt;
        } finally { frame.release(); }
    }
    @Test void aPredictedChunkCloseEnoughIsLeftAsTheClientGeneratedItAndOtherwiseCorrected() throws Exception {
        var support = ChunkCodecSupport.get();
        byte[] real = support.canonical(codecFixture());
        int cells = net.solecraft.networkcompression.chunkcodec.TestTerrain.cells(real);
        byte[] close = support.canonical(net.solecraft.networkcompression.chunkcodec.TestTerrain.withBlocksChanged(real, cells / 100));
        byte[] far = support.canonical(net.solecraft.networkcompression.chunkcodec.TestTerrain.withBlocksChanged(real, cells / 100 + 1));
        assertTrue(ChunkCodecSupport.identicalBlockShare(real, close) >= 0.99);
        assertTrue(ChunkCodecSupport.identicalBlockShare(real, far) < 0.99);

        // At 99 % the client keeps its own terrain: nothing but the reference to it is sent.
        assertArrayEquals(close, predictedChunkAsRebuilt(99, real, close));
        // One block more than 1 % different: corrected to the real chunk.
        assertArrayEquals(real, predictedChunkAsRebuilt(99, real, far));
        // 100 sends only exact terrain, however close the prediction.
        assertArrayEquals(real, predictedChunkAsRebuilt(100, real, close));
        // Even an identical prediction rebuilds the real chunk (it is the same body).
        assertArrayEquals(real, predictedChunkAsRebuilt(99, real, real));
    }
    @Test void anAcceptedPredictionTheClientCannotRebuildIsRecoveredExactly() throws Exception {
        var support = ChunkCodecSupport.get();
        byte[] real = support.canonical(codecFixture());
        byte[] close = support.canonical(net.solecraft.networkcompression.chunkcodec.TestTerrain.withBlocksChanged(real, 10));
        try (var client = new NebCompression()) { // one stream per connection: both batches go through it
            assertArrayEquals(close, predictedChunkAsRebuilt(client, 99, real, close));
            // The client's terrain did not match after all: it asks again and gets the exact chunk, without prediction.
            receive("neb:chunk_request", out -> { out.writeInt(5); out.writeInt(0); });
            channel.writeOutbound(encodedChunk(5, 0, real));
            List<Entry> entries = entries(client, flushBatch());
            assertEquals(List.of("neb:chunk_v2"), entries.stream().map(Entry::type).toList());
            var frame = new FriendlyByteBuf(Unpooled.wrappedBuffer(entries.getFirst().body()));
            try {
                frame.readVarInt(); frame.readVarInt(); int hash = frame.readInt(); int minY = frame.readByte() * 16;
                byte[] coded = new byte[frame.readableBytes()]; frame.readBytes(coded);
                byte[] rebuilt = support.decode(coded, minY); // coded without any prediction
                assertArrayEquals(real, rebuilt);
                assertEquals((int) (NebPaperConnection.snapshotHash(rebuilt) >>> 32), hash);
            } finally { frame.release(); }
        }
    }
    @Test void aRegionTheServerSeesDifferentlyIsDisputedOnce() throws Exception {
        drainOutbound();
        channel.pipeline().remove(NebPaperConnection.NAME);
        handler = NebPaperConnection.install(listener, new NebPaperConnection.Options(true, false, 10, 20), false, false, false,
            true, true, true, false, new NebPaperConnection.Extras(false, false, false, false));
        long differing = 1;
        handler.serverDigest(region -> region == differing ? Long.valueOf(5) : region == 0 ? Long.valueOf(6) : null);
        channel.runPendingTasks();
        assertEquals("minecraft:register", readOutbound().type());
        enable();
        long[] regions = {0, 1, 2};
        byte[] parts = new byte[BaselineReport.PARTS];
        var checks = List.of(new BaselineReport.Check(0, 6, parts), new BaselineReport.Check(1, 6, parts), new BaselineReport.Check(2, 6, parts));
        byte[] report = new BaselineReport(regions, regions, checks, List.of()).write();
        receive("neb:baseline_ready", out -> out.writeBytes(report));
        channel.runPendingTasks();
        // Only the region whose digest differs; the one the server does not hold yet waits to be compared.
        Payload dispute = readOutbound();
        assertEquals("neb:baseline_dispute", dispute.type());
        assertArrayEquals(new byte[] {0, 0, 0, 1, 0, 0, 0, 0}, dispute.data());
        assertNull(readOutbound());
        assertTrue(handler.hasClientTerrain(0, 0));
        assertFalse(handler.hasClientTerrain(8, 0));
        assertTrue(handler.hasClientTerrain(16, 0));
    }
    @Test void aDistantChunkGoesWithoutItsHiddenTerrainAndFollowsWholeWhenThePlayerComesNear() throws Exception {
        when(world.dimension()).thenReturn(net.minecraft.world.level.Level.OVERWORLD);
        when(world.getMinY()).thenReturn(-64);
        when(listener.player.getY()).thenReturn(200.0);
        drainOutbound();
        channel.pipeline().remove(NebPaperConnection.NAME);
        handler = NebPaperConnection.install(listener, new NebPaperConnection.Options(true, false, 10, 20), false, false, false,
            true, true, false, false, new NebPaperConnection.Extras(false, false, false, false, 0, 0, 2));
        List<Long> asked = new ArrayList<>();
        handler.resend(asked::addAll);
        channel.runPendingTasks();
        assertEquals("minecraft:register", readOutbound().type());
        enable();
        var support = ChunkCodecSupport.get();
        byte[] snapshot = codecFixture();
        long position = ((long) 0 << 32) | 5;
        try (var client = new NebCompression()) {
            // Next to the player a chunk goes whole.
            channel.writeOutbound(encodedChunk(1, 1, snapshot));
            byte[] whole = rebuilt(entries(client, flushBatch()));
            assertEquals(snapshot.length, whole.length);
            byte[] surface = support.surfaceOnly(whole, net.solecraft.networkcompression.chunkcodec.NmsTerrain.get(), -64, Integer.MAX_VALUE);
            assertNotNull(surface, "the fixture has hidden terrain");
            channel.writeOutbound(encodedChunk(5, 0, snapshot));
            assertArrayEquals(surface, rebuilt(entries(client, flushBatch())));
            assertTrue(asked.isEmpty());
            when(listener.player.getX()).thenReturn(70.0);
            channel.advanceTimeBy(100, TimeUnit.MILLISECONDS);
            channel.runScheduledPendingTasks();
            assertEquals(List.of(position), asked);
            // What the server then sends goes whole, even before the player is next to it.
            when(listener.player.getX()).thenReturn(0.0);
            channel.writeOutbound(encodedChunk(5, 0, snapshot));
            assertArrayEquals(whole, rebuilt(entries(client, flushBatch())));
        }
    }
    /** The body a client rebuilds from the batch's one coded chunk. */
    private static byte[] rebuilt(List<Entry> sent) {
        assertEquals(List.of("neb:chunk_v2"), sent.stream().map(Entry::type).toList());
        var frame = new FriendlyByteBuf(Unpooled.wrappedBuffer(sent.getFirst().body()));
        try {
            frame.readVarInt(); frame.readVarInt();
            int hash = frame.readInt(), minY = frame.readByte() * 16;
            byte[] coded = new byte[frame.readableBytes()]; frame.readBytes(coded);
            byte[] body = ChunkCodecSupport.get().decode(coded, minY);
            assertEquals((int) (NebPaperConnection.snapshotHash(body) >>> 32), hash);
            return body;
        } finally { frame.release(); }
    }
    @Test void changesOfFarBlocksAreGatheredAndNearOnesSentAtOnce() throws Exception {
        drainOutbound();
        channel.pipeline().remove(NebPaperConnection.NAME);
        handler = NebPaperConnection.install(listener, new NebPaperConnection.Options(true, false, 10, 20), false, false, false,
            true, false, false, false, new NebPaperConnection.Extras(false, false, false, false, 0, 500));
        when(listener.player.getY()).thenReturn(70.0);
        channel.runPendingTasks();
        assertEquals("minecraft:register", readOutbound().type());
        enable();
        BlockPos far = new BlockPos(83, 70, 2), farToo = new BlockPos(-40, -12, 7), gone = new BlockPos(200, 70, 200);
        try (var client = new NebCompression()) {
            channel.writeOutbound(new ClientboundBlockUpdatePacket(far, Blocks.WATER.defaultBlockState()));
            channel.writeOutbound(new ClientboundBlockUpdatePacket(far, Blocks.STONE.defaultBlockState()));
            channel.writeOutbound(new ClientboundBlockUpdatePacket(farToo, Blocks.LAVA.defaultBlockState()));
            channel.writeOutbound(new ClientboundBlockUpdatePacket(gone, Blocks.LAVA.defaultBlockState()));
            channel.writeOutbound(new ClientboundForgetLevelChunkPacket(new ChunkPos(gone)));
            channel.writeOutbound(new ClientboundBlockUpdatePacket(new BlockPos(-3, 70, 2), Blocks.STONE.defaultBlockState()));
            assertEquals(List.of("minecraft:forget_level_chunk", "minecraft:block_update"),
                entries(client, flushBatch()).stream().map(Entry::type).toList());
            channel.advanceTimeBy(500, TimeUnit.MILLISECONDS);
            channel.runScheduledPendingTasks();
            List<Entry> sent = entries(client, flushBatch());
            assertEquals(List.of("neb:block_batch"), sent.stream().map(Entry::type).toList());
            Map<BlockPos, Integer> changes = new HashMap<>();
            net.solecraft.networkcompression.chunkcodec.BlockBatch.read(sent.getFirst().body(), (x, y, z, place, state) ->
                changes.put(new BlockPos(x * 16 + (place >> 8), y * 16 + (place & 15), z * 16 + (place >> 4 & 15)), state));
            assertEquals(Map.of(far, net.minecraft.world.level.block.Block.getId(Blocks.STONE.defaultBlockState()),
                farToo, net.minecraft.world.level.block.Block.getId(Blocks.LAVA.defaultBlockState())), changes);
        }
    }
    @Test void aLeafThatOnlyChangesItsDistanceIsNotSentButEveryOtherChangeIs() throws Exception {
        drainOutbound();
        channel.pipeline().remove(NebPaperConnection.NAME);
        handler = NebPaperConnection.install(listener, new NebPaperConnection.Options(true, false, 10, 20), false, false, false,
            true, false, false, false, new NebPaperConnection.Extras(false, false, false, false, 0, 500, 0, 100, 0, 0, true, 0));
        when(listener.player.getY()).thenReturn(70.0);
        channel.runPendingTasks();
        assertEquals("minecraft:register", readOutbound().type());
        enable();
        var leaf = Blocks.OAK_LEAVES.defaultBlockState();
        var distance = net.minecraft.world.level.block.LeavesBlock.DISTANCE;
        BlockPos far = new BlockPos(83, 70, 2), farToo = new BlockPos(84, 70, 2), grown = new BlockPos(85, 70, 2);
        try (var client = new NebCompression()) {
            channel.writeOutbound(new ClientboundBlockUpdatePacket(far, leaf.setValue(distance, 7)));
            channel.writeOutbound(new ClientboundBlockUpdatePacket(farToo, leaf.setValue(distance, 7)));
            channel.advanceTimeBy(500, TimeUnit.MILLISECONDS);
            channel.runScheduledPendingTasks();
            assertEquals(List.of("neb:block_batch"), entries(client, flushBatch()).stream().map(Entry::type).toList());
            // The server corrects the distances; one leaf decays, a birch leaf takes the place of another, and one is new.
            channel.writeOutbound(new ClientboundBlockUpdatePacket(far, leaf.setValue(distance, 3)));
            channel.writeOutbound(new ClientboundBlockUpdatePacket(far, leaf.setValue(distance, 2)));
            channel.writeOutbound(new ClientboundBlockUpdatePacket(farToo, leaf.setValue(distance, 4)));
            channel.advanceTimeBy(600, TimeUnit.MILLISECONDS);
            channel.runScheduledPendingTasks();
            assertNull(readOutbound(), "nothing a client could show has changed");
            assertEquals(3, metric("leafUpdatesLeftOut"));
            channel.writeOutbound(new ClientboundBlockUpdatePacket(far, Blocks.AIR.defaultBlockState()));
            channel.writeOutbound(new ClientboundBlockUpdatePacket(farToo, Blocks.BIRCH_LEAVES.defaultBlockState()));
            channel.writeOutbound(new ClientboundBlockUpdatePacket(grown, leaf.setValue(distance, 5)));
            channel.writeOutbound(new ClientboundBlockUpdatePacket(grown, leaf.setValue(distance, 1)));
            channel.advanceTimeBy(500, TimeUnit.MILLISECONDS);
            channel.runScheduledPendingTasks();
            List<Entry> sent = entries(client, flushBatch());
            assertEquals(List.of("neb:block_batch"), sent.stream().map(Entry::type).toList());
            Map<BlockPos, Integer> changes = new HashMap<>();
            net.solecraft.networkcompression.chunkcodec.BlockBatch.read(sent.getFirst().body(), (x, y, z, place, state) ->
                changes.put(new BlockPos(x * 16 + (place >> 8), y * 16 + (place & 15), z * 16 + (place >> 4 & 15)), state));
            assertEquals(Map.of(far, 0, farToo, net.minecraft.world.level.block.Block.getId(Blocks.BIRCH_LEAVES.defaultBlockState()),
                grown, net.minecraft.world.level.block.Block.getId(leaf.setValue(distance, 5))), changes);
        }
    }
    @Test void entityMovementLosesOnlyWhatTheClientCannotShow() throws Exception {
        drainOutbound();
        channel.pipeline().remove(NebPaperConnection.NAME);
        handler = NebPaperConnection.install(listener, new NebPaperConnection.Options(true, false, 10, 20), false, false, false,
            true, false, false, false, new NebPaperConnection.Extras(false, false, false, false, 0, 0, 0, 100, 0, 0, true, 0));
        channel.runPendingTasks();
        assertEquals("minecraft:register", readOutbound().type());
        enable();
        var protocol = GameProtocols.CLIENTBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(RegistryAccess.EMPTY));
        try (var client = new NebCompression()) {
            var place = new net.minecraft.world.entity.PositionMoveRotation(new net.minecraft.world.phys.Vec3(10.123456789, 64, -3.3),
                new net.minecraft.world.phys.Vec3(0.07, -0.08, 0.09), 37.3f, 12.9f);
            channel.writeOutbound(new ClientboundEntityPositionSyncPacket(77, place, true));
            channel.writeOutbound(new ClientboundMoveEntityPacket.Pos(77, (short) 5, (short) 0, (short) 5, true));
            channel.writeOutbound(new ClientboundMoveEntityPacket.Pos(77, (short) 100, (short) 0, (short) 5, true));
            List<Entry> sent = entries(client, flushBatch());
            assertEquals(List.of("minecraft:entity_position_sync", "minecraft:move_entity_pos"), sent.stream().map(Entry::type).toList());
            ByteBuf body = Unpooled.buffer();
            try {
                net.minecraft.network.VarInt.write(body, packetId("minecraft:entity_position_sync"));
                body.writeBytes(sent.getFirst().body());
                var sync = (ClientboundEntityPositionSyncPacket) protocol.codec().decode(body);
                assertEquals(77, sync.id());
                assertEquals(Math.round(10.123456789 * 4096) / 4096.0, sync.values().position().x);
                assertEquals(net.minecraft.world.phys.Vec3.ZERO, sync.values().deltaMovement());
                assertEquals(net.minecraft.util.Mth.unpackDegrees(net.minecraft.util.Mth.packDegrees(37.3f)), sync.values().yRot());
                assertTrue(sync.onGround());
            } finally { body.release(); }
            // 5 + 100 = 105 -> 96 (three steps of 1/128 block), 5 + 5 = 10 -> 0.
            java.nio.ByteBuffer move = java.nio.ByteBuffer.wrap(sent.get(1).body(), 1, 6);
            assertEquals(96, move.getShort()); assertEquals(0, move.getShort()); assertEquals(0, move.getShort());
        }
    }
    @Test void aForgottenChunkThatWasStillWaitingIsNeverSent() throws Exception {
        when(world.dimension()).thenReturn(net.minecraft.world.level.Level.OVERWORLD);
        drainOutbound();
        channel.pipeline().remove(NebPaperConnection.NAME);
        handler = NebPaperConnection.install(listener, new NebPaperConnection.Options(true, false, 10, 20), false, false, false,
            true, true, true, false, new NebPaperConnection.Extras(false, false, true, false));
        channel.runPendingTasks();
        assertEquals("minecraft:register", readOutbound().type());
        enable();
        try (var client = new NebCompression()) {
            channel.writeOutbound(new ClientboundSetChunkCacheCenterPacket(0, 0));
            var chunk = encodedChunk(5, 0, codecFixture());
            channel.writeOutbound(chunk);
            channel.writeOutbound(new ClientboundForgetLevelChunkPacket(new ChunkPos(5, 0)));
            assertEquals(0, chunk.refCnt());
            assertEquals(List.of("minecraft:set_chunk_cache_center", "minecraft:forget_level_chunk"),
                entries(client, flushBatch()).stream().map(Entry::type).toList());
        }
    }
    @Test void compactMovementFramesBecomeVanillaPacketsInOrder() {
        drainOutbound(); channel.pipeline().remove(NebPaperConnection.NAME);
        handler = NebPaperConnection.install(listener, new NebPaperConnection.Options(true, false, 10, 20), true, true, true,
            false, false, false, false, new NebPaperConnection.Extras(true, false, false, false));
        channel.runPendingTasks();
        assertTrue(new String(readOutbound().data(), java.nio.charset.StandardCharsets.UTF_8).contains(NebPaperConnection.MOVE_CAPABILITY));
        negotiateFields(readOutbound(), 3);
        var writer = new MoveCodec();
        receiveFieldFrames(out -> {
            for (int tick = 0; tick < 3; tick++) {
                var body = java.nio.ByteBuffer.allocate(33).putDouble(700.5 + tick * 0.25).putDouble(110).putDouble(-3.75)
                    .putFloat(-90).putFloat(20).put((byte) 1);
                byte[] frame = writer.encode(true, true, body.array());
                out.writeVarInt(3); out.writeVarInt(MoveCodec.FIELD_KIND); out.writeVarInt(frame.length); out.writeBytes(frame);
                out.writeVarInt(3); out.writeVarInt(2); out.writeVarInt(0);
            }
        });
        for (int tick = 0; tick < 3; tick++) {
            var move = assertInstanceOf(ServerboundMovePlayerPacket.PosRot.class, channel.readInbound());
            assertEquals(700.5 + tick * 0.25, move.getX(0), 1e-6);
            assertEquals(110, move.getY(0), 1e-6);
            assertEquals(-3.75, move.getZ(0), 1e-6);
            assertEquals(-90, move.getYRot(0), 1e-3);
            assertTrue(move.isOnGround());
            assertInstanceOf(ServerboundClientTickEndPacket.class, channel.readInbound());
        }
        assertNull(channel.readInbound()); assertTrue(channel.isActive());
    }
    @Test void movementFramesNeedNegotiation() {
        negotiateFields(installFields(), 3);
        receiveFieldFrames(out -> { out.writeVarInt(3); out.writeVarInt(MoveCodec.FIELD_KIND); out.writeVarInt(1); out.writeByte(0); });
        assertFalse(channel.isActive()); assertNull(channel.readInbound());
    }
    @Test void chunkCodecStaysOffUnlessTheClientNegotiatedIt() throws Exception {
        installInline(); enable();
        channel.writeOutbound(encodedChunk(1, 1, codecFixture()));
        try (var client = new NebCompression()) {
            assertEquals(List.of("minecraft:level_chunk_with_light"), entries(client, flushBatch()).stream().map(Entry::type).toList());
        }
        assertEquals(0, metric("codecChunks"));
    }
    private Payload flushBatch() {
        channel.advanceTimeBy(21, TimeUnit.MILLISECONDS); channel.runScheduledPendingTasks();
        return readOutbound();
    }
    @Test void inlineClientGetsWholeVanillaBundleInsideTheAggregateStream() throws Exception {
        installInline(); enable();
        var protocol = GameProtocols.CLIENTBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(RegistryAccess.EMPTY));
        channel.pipeline().addAfter("encoder", "unbundler", new PacketBundleUnpacker(protocol.bundlerInfo()));
        channel.writeOutbound(new ClientboundSetTimePacket(10, 20, false));
        channel.writeOutbound(new ClientboundBundlePacket(List.of(new ClientboundSetTimePacket(30, 40, false),
            new ClientboundKeepAlivePacket(123))));
        assertNull(channel.readOutbound(), "bundle and keep-alive wait for the batch instead of separate frames");
        Payload aggregate = flushBatch();
        assertEquals(NebPaperConnection.AGGREGATE, aggregate.type());
        assertNull(channel.readOutbound());
        try (var client = new NebCompression()) {
            assertEquals(List.of("minecraft:set_time", "minecraft:bundle_delimiter", "minecraft:set_time",
                "minecraft:keep_alive", "minecraft:bundle_delimiter"), entries(client, aggregate).stream().map(Entry::type).toList());
        }
        assertEquals(3, metric("inlineFramesSent"));
        assertTrue(ConnectionMetrics.get(channel).transport().inlineFrames());
    }
    @Test void inlineClientGetsCacheReferencesInsideTheAggregateStream() throws Exception {
        installInline(); enable();
        byte[] snapshot = {0, 4, 5, 6, 7, 8}; long hash = NebPaperConnection.snapshotHash(snapshot);
        receive("neb:chunk_cache_update", out -> { out.writeVarInt(1); out.writeLong(hash); });
        var promise = channel.newPromise();
        channel.pipeline().write(encodedChunk(3, -4, snapshot), promise); channel.flush();
        assertNull(channel.readOutbound(), "the reference waits for the batch instead of its own frame");
        assertFalse(promise.isDone());
        Payload aggregate = flushBatch();
        assertEquals(NebPaperConnection.AGGREGATE, aggregate.type());
        try (var client = new NebCompression()) {
            List<Entry> entries = entries(client, aggregate);
            assertEquals(1, entries.size()); assertEquals("neb:chunk_hash", entries.getFirst().type());
            var body = java.nio.ByteBuffer.wrap(entries.getFirst().body());
            assertEquals(3, body.getInt()); assertEquals(-4, body.getInt()); assertEquals(hash, body.getLong());
            assertFalse(body.hasRemaining());
        }
        assertTrue(promise.isSuccess());
        assertEquals(1, metric("hits"));
    }
    private void manifest(long... hashes) throws Exception {
        // Sized like a solecraft.10 manifest: the cached hashes plus a little headroom, not 16,384.
        var bloom = com.google.common.hash.BloomFilter.create(com.google.common.hash.Funnels.longFunnel(), 512, .01);
        for (long hash : hashes) bloom.put(hash);
        var bytes = new java.io.ByteArrayOutputStream(); bloom.writeTo(bytes);
        receive("neb:chunk_cache_manifest", out -> { out.writeVarInt(bytes.size()); out.writeBytes(bytes.toByteArray()); });
    }
    @Test void sessionCacheUpdatesAreTrackedExactlyBesideASmallManifest() throws Exception {
        installInline(); enable();
        byte[] joined = {0, 1, 1}, later = {0, 2, 2};
        manifest(NebPaperConnection.snapshotHash(joined));
        channel.writeOutbound(encodedChunk(0, 0, joined));
        channel.writeOutbound(encodedChunk(1, 0, later));
        assertEquals(1, metric("hits")); assertEquals(1, metric("full"));
        receive("neb:chunk_cache_update", out -> { out.writeVarInt(1); out.writeLong(NebPaperConnection.snapshotHash(later)); });
        channel.writeOutbound(encodedChunk(2, 0, later));
        assertEquals(2, metric("hits"), "a hash cached this session is referenced without growing the filter");
        manifest(NebPaperConnection.snapshotHash(joined));
        channel.writeOutbound(encodedChunk(3, 0, later));
        assertEquals(2, metric("full"), "a refreshed manifest replaces the session list (the client may have evicted it)");
        flushBatch(); channel.releaseOutbound();
    }
    @Test void inlineKeepAliveJoinsTheBatchButChunkBatchesStillFlushIt() throws Exception {
        installInline(); enable();
        channel.writeOutbound(new ClientboundSetTimePacket(123, 456, false));
        channel.writeOutbound(new ClientboundKeepAlivePacket(987));
        assertNull(channel.readOutbound());
        channel.writeOutbound(ClientboundChunkBatchStartPacket.INSTANCE);
        Payload aggregate = readOutbound();
        assertEquals(NebPaperConnection.AGGREGATE, aggregate.type());
        try (var client = new NebCompression()) {
            assertEquals(List.of("minecraft:set_time", "minecraft:keep_alive"), entries(client, aggregate).stream().map(Entry::type).toList());
        }
        assertInstanceOf(ClientboundChunkBatchStartPacket.class, readVanilla(), "chunk batch markers keep their own frame for pacing");
        assertNull(channel.readOutbound());
    }
    @Test void chunkInsideInlineBundleStaysCompleteAndUnreferenced() throws Exception {
        installInline(); enable();
        byte[] snapshot = {0, 1, 2, 3};
        receive("neb:chunk_cache_update", out -> { out.writeVarInt(1); out.writeLong(NebPaperConnection.snapshotHash(snapshot)); });
        List<Packet<?>> delimiters = bundleDelimiters();
        channel.writeOutbound(delimiters.getFirst());
        channel.writeOutbound(encodedChunk(2, 3, snapshot));
        channel.writeOutbound(delimiters.getLast());
        assertNull(channel.readOutbound());
        Payload aggregate = flushBatch();
        try (var client = new NebCompression()) {
            List<Entry> entries = entries(client, aggregate);
            assertEquals(List.of("minecraft:bundle_delimiter", "minecraft:level_chunk_with_light", "minecraft:bundle_delimiter"),
                entries.stream().map(Entry::type).toList());
            assertArrayEquals(new byte[]{0, 0, 0, 2, 0, 0, 0, 3, 0, 1, 2, 3}, entries.get(1).body());
        }
        assertEquals(0, metric("hits"));
        assertEquals(1, handler.chunkDiagnostics().getAsJsonObject("chunk_full_reasons").get("bundle_passthrough").getAsInt());
    }
    @Test void bundleOpenedBeforeActivationStaysOrdinaryForInlineClients() throws Exception {
        installInline();
        Payload hello = readOutbound();
        List<Packet<?>> delimiters = bundleDelimiters();
        channel.writeOutbound(delimiters.getFirst());
        ByteBuf opening = channel.readOutbound(); assertNotNull(opening); opening.release();
        enable(hello);
        channel.writeOutbound(new ClientboundSetTimePacket(1, 2, false));
        ByteBuf member = channel.readOutbound(); assertNotNull(member, "members follow their ordinary delimiter");
        try { assertNotEquals(customId, VarInt.read(member)); } finally { member.release(); }
        channel.writeOutbound(delimiters.getLast());
        ByteBuf closing = channel.readOutbound(); assertNotNull(closing); closing.release();
        assertEquals(0, metric("inlineFramesSent"));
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
        enable(); byte[] snapshot = {0,4,5,6,7,8}; long hash = NebPaperConnection.snapshotHash(snapshot);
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
    @Test void transportStateIsPublishedForConsoleReportsThroughClose() {
        var metrics = ConnectionMetrics.get(channel);
        assertNotNull(metrics, "the adapter attaches shared metrics to its channel");
        assertEquals(TransportView.State.NEGOTIATING, metrics.transport().state());
        enable();
        assertEquals(TransportView.State.ACTIVE, metrics.transport().state());
        assertEquals(1, metrics.transport().protocol());
        assertTrue(channel.writeInbound(ServerboundConfigurationAcknowledgedPacket.INSTANCE)); channel.readInbound();
        assertEquals(TransportView.State.CLOSED, metrics.transport().state());
    }
    @Test void neverActivatedConnectionStaysUncompressedAfterClose() {
        readOutbound();
        var metrics = ConnectionMetrics.get(channel);
        assertTrue(channel.writeInbound(ServerboundConfigurationAcknowledgedPacket.INSTANCE)); channel.readInbound();
        assertEquals(TransportView.State.UNCOMPRESSED, metrics.transport().state());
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
        enable(); byte[] snapshot = {0,1,2,3,4,5}; long hash = NebPaperConnection.snapshotHash(snapshot);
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
        enable(); byte[] snapshot = {0,3,2,1}; long hash = NebPaperConnection.snapshotHash(snapshot);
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
    @Test void firstOrdinaryChunkIsCanonicalAndLaterMapOrderReusesItsSnapshot() throws Exception {
        Payload hello = readOutbound();
        FriendlyByteBuf cold = heightmapChunk(true, 3);
        channel.writeOutbound(cold);
        assertEquals(0, cold.refCnt());
        ByteBuf canonical = channel.readOutbound();
        assertNotNull(canonical);
        long hash;
        try {
            assertEquals(0, canonical.readerIndex());
            ByteBuf body = canonical.duplicate(); VarInt.read(body); body.skipBytes(8);
            hash = NebPaperConnection.snapshotHash(ByteBufUtil.getBytes(body));
            FriendlyByteBuf sorted = heightmapChunk(false, 0);
            try { assertArrayEquals(ByteBufUtil.getBytes(sorted), ByteBufUtil.getBytes(canonical)); }
            finally { sorted.release(); }
        } finally { canonical.release(); }
        assertEquals(1, handler.chunkDiagnostics().getAsJsonObject("chunk_full_reasons").get("pre_activation").getAsLong());
        assertEquals(1, handler.chunkDiagnostics().get("total_normalized").getAsLong());
        assertEquals(0, metric("full"));

        enable(hello);
        receive("neb:chunk_cache_update", out -> { out.writeVarInt(1); out.writeLong(hash); });
        channel.writeOutbound(heightmapChunk(false, 0));
        Payload reference = readOutbound();
        assertEquals("neb:chunk_hash", reference.type());
        var data = new FriendlyByteBuf(Unpooled.wrappedBuffer(reference.data()));
        try { assertEquals(12, data.readInt()); assertEquals(-9, data.readInt()); assertEquals(hash, data.readLong()); }
        finally { data.release(); }
        assertEquals(2, handler.chunkDiagnostics().get("chunk_packets_seen").getAsLong());
        assertEquals(1, handler.chunkDiagnostics().get("chunk_full_total").getAsLong());
        assertEquals(0, metric("full"));
    }
    @Test void bundledChunkIsCanonicalBeforeOrdinaryPassthrough() throws Exception {
        enable();
        List<Packet<?>> delimiters = bundleDelimiters();
        channel.writeOutbound(delimiters.getFirst());
        ByteBuf opening = channel.readOutbound(); opening.release();
        FriendlyByteBuf original = heightmapChunk(true, 2);
        channel.writeOutbound(original);
        assertEquals(0, original.refCnt());
        ByteBuf output = channel.readOutbound();
        FriendlyByteBuf sorted = heightmapChunk(false, 0);
        try { assertArrayEquals(ByteBufUtil.getBytes(sorted), ByteBufUtil.getBytes(output)); }
        finally { output.release(); sorted.release(); }
        channel.writeOutbound(delimiters.getLast());
        ByteBuf closing = channel.readOutbound(); closing.release();
        assertNull(channel.readOutbound());
        var diagnostics = handler.chunkDiagnostics();
        assertEquals(1, diagnostics.get("total_normalized").getAsLong());
        assertEquals(1, diagnostics.getAsJsonObject("chunk_full_reasons").get("bundle_passthrough").getAsLong());
        assertEquals(0, metric("full"));
    }
    @Test void allFullReasonsAreCountedWithoutChangingVanillaOrManagedFullSemantics() throws Exception {
        byte[] first = {0, 1, 2, 3}, second = {0, 9, 8, 7};
        Payload hello = readOutbound();
        channel.writeOutbound(encodedChunk(1, 1, first));
        drainOutbound();
        enable(hello);
        List<Packet<?>> delimiters = bundleDelimiters();
        channel.writeOutbound(delimiters.getFirst());
        channel.writeOutbound(encodedChunk(2, 2, first));
        channel.writeOutbound(delimiters.getLast());
        drainOutbound();
        channel.writeOutbound(encodedChunk(3, 3, first)); // No manifest yet.
        receive("neb:chunk_cache_update", out -> { out.writeVarInt(1); out.writeLong(NebPaperConnection.snapshotHash(second)); });
        channel.writeOutbound(encodedChunk(4, 4, first)); // This exact hash was not advertised.
        handler.beginWorldChange(); channel.runPendingTasks();
        channel.writeOutbound(encodedChunk(5, 5, first));
        handler.changeWorld(world); channel.runPendingTasks();
        receive("neb:chunk_cache_update", out -> { out.writeVarInt(1); out.writeLong(NebPaperConnection.snapshotHash(first)); });
        channel.writeOutbound(encodedChunk(7, 8, first));
        receive("neb:chunk_request", out -> { out.writeInt(7); out.writeInt(8); });
        channel.writeOutbound(encodedChunk(7, 8, first)); // Miss recovery suppresses the known hash.
        for (int x = 0; x < 4096; x++) channel.writeOutbound(encodedChunk(x, 100, second));
        channel.writeOutbound(encodedChunk(9000, 100, second));
        channel.writeOutbound(new ClientboundKeepAlivePacket(1));
        drainOutbound();
        FriendlyByteBuf invalid = encodedChunk(10, 10, new byte[]{3}); // Truncated heightmap entries.
        byte[] unchanged = ByteBufUtil.getBytes(invalid);
        channel.writeOutbound(invalid);
        ByteBuf output = channel.readOutbound();
        assertNotNull(output);
        try { assertArrayEquals(unchanged, ByteBufUtil.getBytes(output)); }
        finally { output.release(); }
        assertTrue(channel.isActive());
        var diagnostics = handler.chunkDiagnostics();
        var reasons = diagnostics.getAsJsonObject("chunk_full_reasons");
        for (String reason : List.of("pre_activation", "bundle_passthrough", "world_transition", "no_manifest",
            "hash_not_advertised", "hash_suppressed", "reference_limit", "invalid_snapshot")) {
            assertEquals(1, reasons.get(reason).getAsLong(), reason);
        }
        assertEquals(4105, diagnostics.get("chunk_packets_seen").getAsLong());
        assertEquals(8, diagnostics.get("chunk_full_total").getAsLong());
        assertEquals(4096, diagnostics.get("offered_references").getAsLong());
        assertEquals(diagnostics.get("pending_references"), diagnostics.get("offered_references"));
        assertEquals(6, metric("full"));
    }

    private static int packetId(String name) {
        int[] found = {-1};
        GameProtocols.CLIENTBOUND_TEMPLATE.details().listPackets((type, id) -> { if (type.id().toString().equals(name)) found[0] = id; });
        return found[0];
    }
    private long metric(String name) throws ReflectiveOperationException {
        Field field = NebPaperConnection.class.getDeclaredField(name); field.setAccessible(true);
        return field.getLong(handler);
    }
    private void drainOutbound() {
        ByteBuf output;
        while ((output = channel.readOutbound()) != null) output.release();
    }
    private List<Packet<?>> bundleDelimiters() {
        var protocol = GameProtocols.CLIENTBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(RegistryAccess.EMPTY));
        List<Packet<?>> packets = new ArrayList<>();
        protocol.bundlerInfo().unbundlePacket(new ClientboundBundlePacket(List.of()), packets::add);
        return packets;
    }
    private FriendlyByteBuf encodedChunk(int x, int z, byte[] snapshot) {
        var packet = new FriendlyByteBuf(Unpooled.buffer());
        GameProtocols.CLIENTBOUND_TEMPLATE.details().listPackets((type, id) -> {
            if (type.id().toString().equals("minecraft:level_chunk_with_light")) packet.writeVarInt(id);
        });
        packet.writeInt(x); packet.writeInt(z); packet.writeBytes(snapshot);
        return packet;
    }
    private FriendlyByteBuf heightmapChunk(boolean reversed, int prefixBytes) throws java.io.IOException {
        byte[] fixture;
        try (var input = getClass().getResourceAsStream("/neb-light-bearing-chunk.fixture")) { fixture = input.readAllBytes(); }
        var packet = new FriendlyByteBuf(Unpooled.buffer());
        packet.writeZero(prefixBytes); packet.readerIndex(prefixBytes);
        GameProtocols.CLIENTBOUND_TEMPLATE.details().listPackets((type, id) -> {
            if (type.id().toString().equals("minecraft:level_chunk_with_light")) packet.writeVarInt(id);
        });
        packet.writeBytes(fixture, 0, 8);
        packet.writeVarInt(2);
        for (int type : reversed ? new int[]{4, 1} : new int[]{1, 4}) {
            packet.writeVarInt(type); packet.writeVarInt(1); packet.writeLong(type * 111111L);
        }
        packet.writeBytes(fixture, 9, fixture.length - 9);
        return packet;
    }
}

