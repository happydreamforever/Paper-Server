package net.solecraft.networkcompression.transport;

import com.google.common.hash.BloomFilter;
import com.google.common.hash.Funnels;
import org.slf4j.LoggerFactory;
import java.lang.reflect.Field;
import com.google.gson.JsonObject;
import io.netty.buffer.*;
import io.netty.channel.*;
import io.netty.handler.codec.DecoderException;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.security.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import net.minecraft.network.*;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.*;
import net.minecraft.network.protocol.common.custom.DiscardedPayload;
import net.minecraft.network.protocol.game.*;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.solecraft.networkcompression.chunkcodec.BaselineReport;
import net.solecraft.networkcompression.chunkcodec.ChunkCodecSupport;
import net.solecraft.networkcompression.chunkcodec.BlockBatch;
import net.solecraft.networkcompression.chunkcodec.NmsTerrain;
import net.solecraft.networkcompression.chunkcodec.SurfaceCut;
import net.solecraft.networkcompression.transport.wire.*;
import net.solecraft.networkcompression.logging.DebugLog;
import net.solecraft.networkcompression.logging.NetworkLoggingService;
import net.solecraft.networkcompression.metrics.ConnectionMetrics;
import net.solecraft.networkcompression.metrics.ConnectionMetrics.TransportView;
import net.solecraft.networkcompression.recording.PacketRecording;

import org.slf4j.Logger;

/** Event-loop-owned adapter for the pinned NEB 1.21.11 Fabric client. */
public final class NebPaperConnection extends ChannelDuplexHandler {
    private static final Logger LOGGER = LoggerFactory.getLogger(NebPaperConnection.class);
    public static final String NAME = "solecraft-neb";
    public static final String AGGREGATE = "neb:packet_aggregation_packet";
    public static final String COMPACT_AGGREGATE = "neb:a";
    public static final String COMPACT_CAPABILITY = "neb:compact_aggregate_v1";
    public static final String FIELD_CAPABILITY = "neb:field_codec_v1";
    /**
     * Client accepts vanilla bundles, cache references and keep-alives inside aggregates, so they
     * stop costing one network frame (and TCP packet) each. Offered by solecraft.10 and later.
     */
    public static final String INLINE_CAPABILITY = "neb:inline_frames_v1";
    /** The client keeps the server's light arrays and decodes batches of updates sent as differences (neb:light_batch). */
    public static final String LIGHT_BATCH_CAPABILITY = "neb:light_batch_v1";
    /** The client reads block changes gathered by {@link BlockBatch}. */
    public static final String BLOCK_BATCH_CAPABILITY = "neb:block_batch_v1";
    /** The client writes its movement packets in the compact form of {@link MoveCodec}. */
    public static final String MOVE_CAPABILITY = "neb:move_codec_v1";
    /** The client stores every coded chunk it is sent, so it need not announce each one back. */
    public static final String IMPLICIT_CACHE_CAPABILITY = "neb:implicit_cache_v1";
    /** Later client abilities, decided at install time from the client's advertisement and config. */
    public record Extras(boolean moveCodec, boolean implicitCache, boolean waitForTerrain, boolean paceEntities, int lightBatchMillis,
                         int blockBatchMillis, int hiddenChunksPerSecond, double acceptPredictedPercent,
                         int joinTerrainWaitSeconds, int teleportTerrainWaitSeconds, boolean skipUnseen, int farLightBatchMillis) {
        /** Only exact terrain: a chunk the client predicts is corrected in every block. */
        public static final double EXACT = 100;
        /** Longest join or teleport wait that may be chosen, in seconds. */
        public static final int MAX_JOIN_WAIT_SECONDS = 600;
        /** Longest time the light of far chunks may wait, in ms. */
        public static final int MAX_FAR_LIGHT_MILLIS = 10000;
        public static final Extras NONE = new Extras(false, false, false, false);
        /** Without gathering: every light update is sent as a batch of its own, and every block change at once. */
        public Extras(boolean moveCodec, boolean implicitCache, boolean waitForTerrain, boolean paceEntities) {
            this(moveCodec, implicitCache, waitForTerrain, paceEntities, 0);
        }
        public Extras(boolean moveCodec, boolean implicitCache, boolean waitForTerrain, boolean paceEntities, int lightBatchMillis) {
            this(moveCodec, implicitCache, waitForTerrain, paceEntities, lightBatchMillis, 0);
        }
        public Extras(boolean moveCodec, boolean implicitCache, boolean waitForTerrain, boolean paceEntities, int lightBatchMillis,
                      int blockBatchMillis) {
            this(moveCodec, implicitCache, waitForTerrain, paceEntities, lightBatchMillis, blockBatchMillis, 0);
        }
        public Extras(boolean moveCodec, boolean implicitCache, boolean waitForTerrain, boolean paceEntities, int lightBatchMillis,
                      int blockBatchMillis, int hiddenChunksPerSecond) {
            this(moveCodec, implicitCache, waitForTerrain, paceEntities, lightBatchMillis, blockBatchMillis, hiddenChunksPerSecond, EXACT);
        }
        /** Without a join wait: terrain is sent from the start. */
        public Extras(boolean moveCodec, boolean implicitCache, boolean waitForTerrain, boolean paceEntities, int lightBatchMillis,
                      int blockBatchMillis, int hiddenChunksPerSecond, double acceptPredictedPercent) {
            this(moveCodec, implicitCache, waitForTerrain, paceEntities, lightBatchMillis, blockBatchMillis, hiddenChunksPerSecond,
                acceptPredictedPercent, 0);
        }
        /** Without a teleport wait. */
        public Extras(boolean moveCodec, boolean implicitCache, boolean waitForTerrain, boolean paceEntities, int lightBatchMillis,
                      int blockBatchMillis, int hiddenChunksPerSecond, double acceptPredictedPercent, int joinTerrainWaitSeconds) {
            this(moveCodec, implicitCache, waitForTerrain, paceEntities, lightBatchMillis, blockBatchMillis, hiddenChunksPerSecond,
                acceptPredictedPercent, joinTerrainWaitSeconds, 0);
        }
        /** Everything is sent, also what the client cannot show ({@link EntityTrim}, {@code LeafUpdates}). */
        public Extras(boolean moveCodec, boolean implicitCache, boolean waitForTerrain, boolean paceEntities, int lightBatchMillis,
                      int blockBatchMillis, int hiddenChunksPerSecond, double acceptPredictedPercent, int joinTerrainWaitSeconds,
                      int teleportTerrainWaitSeconds) {
            this(moveCodec, implicitCache, waitForTerrain, paceEntities, lightBatchMillis, blockBatchMillis, hiddenChunksPerSecond,
                acceptPredictedPercent, joinTerrainWaitSeconds, teleportTerrainWaitSeconds, false, 0);
        }
        public Extras {
            lightBatchMillis = Math.max(0, Math.min(2000, lightBatchMillis));
            farLightBatchMillis = Math.max(0, Math.min(MAX_FAR_LIGHT_MILLIS, farLightBatchMillis));
            blockBatchMillis = Math.max(0, Math.min(2000, blockBatchMillis));
            hiddenChunksPerSecond = Math.max(0, Math.min(20, hiddenChunksPerSecond));
            acceptPredictedPercent = Double.isNaN(acceptPredictedPercent) ? EXACT : Math.max(0, Math.min(EXACT, acceptPredictedPercent));
            joinTerrainWaitSeconds = Math.max(0, Math.min(MAX_JOIN_WAIT_SECONDS, joinTerrainWaitSeconds));
            teleportTerrainWaitSeconds = Math.max(0, Math.min(MAX_JOIN_WAIT_SECONDS, teleportTerrainWaitSeconds));
        }
    }
    /** Changes of blocks no farther than this from the player, in every direction, are never kept waiting. */
    private static final int NEAR_BLOCKS = 16;
    /** Most chunk fingerprints kept for one client: more than the regions it holds cover. */
    private static final int MAX_CLIENT_CHUNKS = 4096;
    /** Most chunks one connection may ask to have sent again because a light update could not be rebuilt. */
    private static final int MAX_LIGHT_REQUESTS = 512;
    public static final int IDENTIFIER_BYTES_SAVED = AGGREGATE.length() - COMPACT_AGGREGATE.length();
    public static final String HELLO = "neb:paper_handshake";
    public static final String EARLY_CAPABILITY = "neb:early_transport_v1";
    static final int MAX_INITIAL_BYTES = 16 * 1024 * 1024;
    static final int MAX_INITIAL_PACKETS = 4096;
    private static final Set<String> EARLY_CONTROLS = Set.of("minecraft:register", HELLO,
        "neb:dictionary_sync", "neb:index_sync");
    public static final int MAX_C2S_RAW = 16 * 1024;
    private static final Set<String> BARRIERS = Set.of("minecraft:bundle", "minecraft:bundle_delimiter",
        "minecraft:login", "minecraft:respawn", "minecraft:disconnect",
        "minecraft:start_configuration", "minecraft:transfer", "minecraft:keep_alive", "minecraft:chunk_batch_start",
        "minecraft:chunk_batch_finished", "minecraft:player_position", "minecraft:player_chat", "minecraft:system_chat");
    /** Barriers that an inline-capable client receives inside the aggregate stream instead. */
    private static final Set<String> INLINE_INSTEAD_OF_BARRIER = Set.of("minecraft:keep_alive");
    private record Outbound(String type, byte[] body, ChannelPromise promise) {}
    /** A chunk sent in a form the client may fail to rebuild; {@code predicted} when coded against its own terrain. */
    private record Reference(ServerLevel world, long hash, boolean predicted) {}
    private enum FullChunkReason {
        PRE_ACTIVATION, BUNDLE_PASSTHROUGH, WORLD_TRANSITION, NO_MANIFEST,
        HASH_NOT_ADVERTISED, HASH_SUPPRESSED, REFERENCE_LIMIT, INVALID_SNAPSHOT;

        String key() { return name().toLowerCase(Locale.ROOT); }
    }
    /**
     * Per-connection settings. {@code diagnostics} enables JSON events in {@code debugLog};
     * {@code console} receives short human-readable state lines (activation, uncompressed clients).
     */
    public record Options(boolean diagnostics, boolean chunkDetails, int summarySeconds, int batchWaitMillis,
                          int initialTerrainWaitMillis, DebugLog debugLog, Consumer<String> console,
                          PacketRecording.Settings recording) {
        public Options(boolean diagnostics, boolean chunkDetails, int summarySeconds, int batchWaitMillis) {
            this(diagnostics, chunkDetails, summarySeconds, batchWaitMillis, 15000);
        }
        /** Embedded/test form: JSON events and state lines go to this class's SLF4J logger. */
        public Options(boolean diagnostics, boolean chunkDetails, int summarySeconds, int batchWaitMillis,
                       int initialTerrainWaitMillis) {
            this(diagnostics, chunkDetails, summarySeconds, batchWaitMillis, initialTerrainWaitMillis,
                DebugLog.to(line -> LOGGER.info("[player-network] {}", line)), line -> LOGGER.info("[neb-paper] {}", line),
                PacketRecording.Settings.DISABLED);
        }
        public Options {
            summarySeconds = Math.max(1, Math.min(60, summarySeconds));
            batchWaitMillis = Math.max(1, Math.min(250, batchWaitMillis));
            initialTerrainWaitMillis = Math.max(1000, Math.min(60000, initialTerrainWaitMillis));
            Objects.requireNonNull(debugLog, "debugLog"); Objects.requireNonNull(console, "console");
            Objects.requireNonNull(recording, "recording");
            diagnostics = diagnostics && debugLog.enabled();
        }
    }
    private final Options options;
    private final ServerGamePacketListenerImpl listener;
    private final NebIndex index = new NebIndex();
    private final Map<Integer, String> outboundTypes = new HashMap<>();
    private final Map<String, Integer> inboundIds = new HashMap<>();
    private final List<Outbound> pending = new ArrayList<>();
    private final LinkedHashMap<Long, Reference> references = new LinkedHashMap<>();
    private final LinkedHashSet<Long> suppressed = new LinkedHashSet<>();
    private final String serverId;
    private final long nonce = java.util.concurrent.ThreadLocalRandom.current().nextLong();
    private volatile boolean enabled;
    private boolean negotiated, reconfiguring, transitioning, passingBundle;
    private volatile boolean closed;
    private int pendingBytes;
    private ChannelHandlerContext context;
    private ConnectionMetrics metrics;
    private boolean everEnabled;
    private io.netty.util.concurrent.ScheduledFuture<?> flushTask;
    private io.netty.util.concurrent.ScheduledFuture<?> logTask;
    private NebCompression compression;
    private boolean compactOffered, compactSelected, fieldsOffered, fieldsSelected;
    /** Inline frames are decided at install time from the client's advertisement and config. */
    private boolean inlineFrames, inlineBundle;
    /** The client decodes neb:chunk_v2 frames (same prior and block registry as this server). */
    private boolean chunkCodec;
    private long codecChunks, codecOriginalBytes, codecEncodedBytes;
    /** The client also generates the baseline world; regions it reports ready may be coded against it. */
    private boolean baselineOffered;
    /** What light this client holds; null when it cannot decode light differences. */
    private net.solecraft.networkcompression.chunkcodec.LightState lightState;
    private long lightFrames, lightBatches, lightVanillaBytes, lightFrameBytes;
    private int lightRequests;
    /** How long a light update may wait to be sent together with others. */
    private int lightBatchMillis;
    private io.netty.util.concurrent.ScheduledFuture<?> lightTask;
    /** Block changes waiting to be sent together; null when switched off. */
    private BlockBatch blocks;
    private int blockBatchMillis;
    private io.netty.util.concurrent.ScheduledFuture<?> blockTask;
    private long blockChanges, blockBatches, blockBytes;
    /** The client's fingerprint of each baseline chunk it has reported; read by the server thread as well. */
    private final java.util.Map<Long, byte[]> clientTerrain = new java.util.concurrent.ConcurrentHashMap<>();
    /** The client's check of each region it holds and has not been disputed; read by the server thread as well. */
    private final java.util.Map<Long, BaselineReport.Check> clientChecks = new java.util.concurrent.ConcurrentHashMap<>();
    /** Regions whose digest differed: the client reports their chunks one by one. */
    private final Set<Long> disputed = new HashSet<>();
    private long regionsDisputed;
    /** Regions the client holds, and those it wants generated, most urgent first. */
    private Set<Long> heldRegions = Set.of();
    private volatile long[] wantedRegions = new long[0];
    /** Positions whose predicted chunk the client could not rebuild: sent again without prediction. */
    private final Set<Long> retryPlain = new HashSet<>();
    private long rebuildFailures;
    /** Gathers the movement of far entities; null when switched off. */
    /** The leaves of the block registry; tests name their own. */
    static java.util.function.Supplier<net.solecraft.networkcompression.chunkcodec.LeafUpdates.Leaves> leafStates =
        net.solecraft.networkcompression.chunkcodec.NmsLeaves::get;
    private EntityPacer pacer;
    /** Leaves out what the client cannot show of entity movement; null when everything is sent. */
    private EntityTrim trim;
    /** Light of chunks farther than {@link #NEAR_LIGHT_CHUNKS} from the player may wait this long, so that what changes again goes once; 0: as near. */
    private long farLightNanos;
    static final int NEAR_LIGHT_CHUNKS = 3;
    private java.util.function.LongSupplier lightClock = System::nanoTime;
    void lightClock(java.util.function.LongSupplier clock) { lightClock = clock; }
    /** Finds the changes of leaves the client cannot show; null when everything is sent. */
    private net.solecraft.networkcompression.chunkcodec.LeafUpdates leaves;
    private long leafUpdatesLeftOut;
    private io.netty.util.concurrent.ScheduledFuture<?> paceTask;
    private static final long PACE_CHECK_MS = 100;
    /** The last chunk body written in the canonical form, and what it was written from. */
    private byte[] lastSnapshot, lastCanonical;
    /** Chunks sent without their hidden terrain and still to be sent whole; null when switched off. */
    private PartialChunks partial;
    private SurfaceCut.Terrain terrain;
    private io.netty.util.concurrent.ScheduledFuture<?> partialTask;
    private long partialChunks;
    private static final long PARTIAL_CHECK_MS = 100;
    /** Terrain this far below the player's feet, and everything above, is never left out. */
    private static final int KEPT_BELOW_PLAYER = 12;
    /** Sends chunks to the client once more, from the server thread. */
    private Consumer<List<Long>> resend = this::sendAgain;
    void terrain(SurfaceCut.Terrain blocks) { terrain = blocks; }
    void resend(Consumer<List<Long>> chunks) { resend = chunks; }
    /** Chunks waiting for the terrain to compare with, with the packets that follow them; null when switched off. */
    private ChunkHold<HeldPacket> chunkHold;
    private boolean releasingChunks;
    private io.netty.util.concurrent.ScheduledFuture<?> holdTask;
    private static final long HOLD_CHECK_MS = 250;
    /** How long, once the seed is sent, new terrain waits for the client to generate its own; 0 for not at all. */
    private long joinWaitNanos;
    /** The same after the view moved farther than {@link #TELEPORT_CHUNKS} at once. */
    private long teleportWaitNanos;
    /** The centre of the client's view moves at most this many chunks at once without a teleport. */
    static final int TELEPORT_CHUNKS = 2;
    private boolean seedSent, centreKnown;
    private int centreX, centreZ, waitsReported;
    private long teleportWaits;
    /** The time held chunks are measured in (nanoseconds). */
    private java.util.function.LongSupplier holdClock = System::nanoTime;
    void holdClock(java.util.function.LongSupplier clock) { holdClock = clock; }
    /** Whether the server holds its own copy of a chunk's baseline terrain. */
    private java.util.function.LongPredicate serverTerrain = position -> {
        var baseline = net.solecraft.networkcompression.baseline.BaselineWorld.get();
        return baseline != null && baseline.isReady(net.solecraft.networkcompression.baseline.BaselineWorld.regionOf((int) position),
            net.solecraft.networkcompression.baseline.BaselineWorld.regionOf((int) (position >> 32)));
    };
    void serverTerrain(java.util.function.LongPredicate ready) { serverTerrain = ready; }
    /** The server's digest of a region it holds, or null. */
    private java.util.function.LongFunction<Long> serverDigest = region -> {
        var baseline = net.solecraft.networkcompression.baseline.BaselineWorld.get();
        return baseline == null ? null : baseline.digest(region);
    };
    void serverDigest(java.util.function.LongFunction<Long> digest) { serverDigest = digest; }
    /** The server's predicted chunk (minimum build height, position), or null when it has none for that world height. */
    private java.util.function.BiFunction<Integer, Long, net.solecraft.networkcompression.baseline.BaselineWorld.Chunk> predictedChunk = (minY, position) -> {
        var baseline = net.solecraft.networkcompression.baseline.BaselineWorld.get();
        return baseline == null || baseline.minY() != minY ? null : baseline.chunk((int) (long) position, (int) (position >> 32));
    };
    void predictedChunk(java.util.function.BiFunction<Integer, Long, net.solecraft.networkcompression.baseline.BaselineWorld.Chunk> chunk) {
        predictedChunk = chunk;
    }
    private MoveCodec moves;
    private boolean implicitCache;
    private long baselineChunks, baselineEncodedBytes, plainCodedChunks, plainCodedBytes, differingSections;
    /**
     * A predicted chunk whose blocks are at least this share (0-1) identical to the real chunk is sent as the
     * client's own terrain, without corrections; 1 sends only exact terrain.
     */
    private double acceptPredictedShare = 1;
    /** Chunks sent as the client's own terrain, and the share of their blocks left different from the real world. */
    private long acceptedChunks;
    private double acceptedDifferingShare;
    public boolean baselineOffered() { return baselineOffered; }
    private long inlineFramesSent;
    private final EntitySyncDeltaCodec entitySyncCodec = new EntitySyncDeltaCodec();
    private long entityDeltaFrames, fieldInputBytesAvoided;
    private long inboundBatches;
    private BloomFilter<Long> bloom;
    /**
     * Hashes the client cached during this session (neb:chunk_cache_update). Kept exactly instead
     * of being added to the join manifest, so solecraft.10+ clients can send a manifest sized to
     * their cache without it filling up during long sessions.
     */
    private final it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet announced = new it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet();
    static final int MAX_ANNOUNCED = 65_536;
    private ServerLevel world;
    private long window = System.nanoTime(), receivedBytes;
    private int requests, controls;
    private long hits, full, misses, avoidedBytes, batches, aggregateRaw, aggregateBytes, inboundRaw, inboundBaked;
    private long chunkPacketsSeen, fullChunkPackets, totalNormalized;
    private final EnumMap<FullChunkReason, Long> fullChunkReasons = new EnumMap<>(FullChunkReason.class);
    private final long[] reasonSamples = new long[FullChunkReason.values().length];
    private long lastStats = System.nanoTime();
    private final long[] statsSamples = new long[4];
    private final long createdAt = System.nanoTime();
    private long lastNetworkSummary = createdAt, detailWindow = createdAt, announcedHashes, omittedDetails;
    private int detailRecords;
    private boolean waitingNotice;
    private final long[] summarySamples = new long[10];
    private record HeldPacket(ByteBuf bytes, ChannelPromise promise) {}
    /**
     * Coding a chunk takes tens of milliseconds, and seconds on a server short of CPU: on the event loop it would hold
     * up everything else of the connection, keep-alives and the client's packets too, until the client times out. It
     * runs here instead; whatever is written meanwhile waits behind the chunk ({@link #behindChunk}), in order.
     */
    private static volatile java.util.concurrent.Executor coder;
    /** Runs chunk coding in place (tests) or on another executor; null restores the shared threads. */
    static void chunkCoder(java.util.concurrent.Executor executor) { coder = executor; }
    private static java.util.concurrent.Executor coder() {
        java.util.concurrent.Executor current = coder;
        if (current != null) return current;
        synchronized (NebPaperConnection.class) {
            if (coder == null) {
                int threads = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 2));
                java.util.concurrent.atomic.AtomicInteger made = new java.util.concurrent.atomic.AtomicInteger();
                coder = java.util.concurrent.Executors.newFixedThreadPool(threads, task -> {
                    Thread thread = new Thread(task, "neb-chunk-coder-" + made.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                });
            }
            return coder;
        }
    }
    /** Stops the shared coding threads (plugin disable). */
    public static void shutdownCoder() {
        java.util.concurrent.Executor current;
        synchronized (NebPaperConnection.class) { current = coder; coder = null; }
        if (current instanceof java.util.concurrent.ExecutorService service) service.shutdownNow();
    }
    /** What a chunk is coded from: everything read from the connection's state beforehand. */
    private record ChunkJob(int x, int z, long position, ServerLevel world, byte[] snapshot, long hash, int minY,
                            byte[] baseline, long use, double acceptShare,
                            net.solecraft.networkcompression.chunkcodec.LeafUpdates.Leaves alike,
                            ByteBuf source, ByteBuf packetBody, ChannelPromise promise) {}
    /** A coded chunk: null {@code encoded} when it goes as it is. {@code nanos}: how long coding took. */
    private record Coded(byte[] encoded, boolean usedBaseline, byte[] body, long bodyHash, double acceptedShare, long nanos) {}
    /** Something written while a chunk was being coded; {@code released}: it came from the chunk hold. */
    private record Behind(Object message, ChannelPromise promise, boolean released) {}
    private boolean chunkInFlight;
    private final ArrayDeque<Behind> behindChunk = new ArrayDeque<>();
    /**
     * Coding one chunk taking this long (normally 10-50 ms) means the server is badly short of CPU: a join would take
     * minutes to send coded, so chunks then go uncoded for a while, at about twice the traffic.
     */
    static final long SLOW_CODING_NANOS = 2_000_000_000L, CODEC_PAUSE_NANOS = 30_000_000_000L;
    long slowCodingNanos = SLOW_CODING_NANOS;
    private boolean codecPaused;
    private long codecPausedUntil, slowCodingPauses, uncodedWhileSlow, slowestCodingNanos;
    private final ArrayDeque<HeldPacket> initialTerrain = new ArrayDeque<>();
    private boolean earlyCapable, initialGateFinished;
    private int initialTerrainBytes;
    private long initialWaitStarted, initialWaitNanos;
    private int initialHeldPackets;
    private io.netty.util.concurrent.ScheduledFuture<?> initialTerrainTimeout;

    private NebPaperConnection(ServerGamePacketListenerImpl listener, ServerLevel world, Options options) {
        this.listener = listener; this.world = world; this.options = options;
        this.serverId = "paper-neb-body-light-v1/" + world.getServer().overworld().getWorld().getUID();
        GameProtocols.CLIENTBOUND_TEMPLATE.details().listPackets((type, id) -> outboundTypes.put(id, type.id().toString()));
        GameProtocols.SERVERBOUND_TEMPLATE.details().listPackets((type, id) -> inboundIds.put(type.id().toString(), id));
    }
    public static NebPaperConnection install(ServerGamePacketListenerImpl listener, Options options) {
        return install(listener, options, false);
    }
    public static NebPaperConnection install(ServerGamePacketListenerImpl listener, Options options, boolean earlyCapable) {
        return install(listener, options, earlyCapable, false);
    }
    public static NebPaperConnection install(ServerGamePacketListenerImpl listener, Options options, boolean earlyCapable, boolean compactCapable) {
        return install(listener, options, earlyCapable, compactCapable, false);
    }
    public static NebPaperConnection install(ServerGamePacketListenerImpl listener, Options options, boolean earlyCapable, boolean compactCapable, boolean fieldCapable) {
        return install(listener, options, earlyCapable, compactCapable, fieldCapable, false);
    }
    public static NebPaperConnection install(ServerGamePacketListenerImpl listener, Options options, boolean earlyCapable,
                                             boolean compactCapable, boolean fieldCapable, boolean inlineCapable) {
        return install(listener, options, earlyCapable, compactCapable, fieldCapable, inlineCapable, false);
    }
    public static NebPaperConnection install(ServerGamePacketListenerImpl listener, Options options, boolean earlyCapable,
                                             boolean compactCapable, boolean fieldCapable, boolean inlineCapable,
                                             boolean chunkCodecCapable) {
        return install(listener, options, earlyCapable, compactCapable, fieldCapable, inlineCapable, chunkCodecCapable, false);
    }
    public static NebPaperConnection install(ServerGamePacketListenerImpl listener, Options options, boolean earlyCapable,
                                             boolean compactCapable, boolean fieldCapable, boolean inlineCapable,
                                             boolean chunkCodecCapable, boolean baselineCapable) {
        return install(listener, options, earlyCapable, compactCapable, fieldCapable, inlineCapable, chunkCodecCapable, baselineCapable, false);
    }
    public static NebPaperConnection install(ServerGamePacketListenerImpl listener, Options options, boolean earlyCapable,
                                             boolean compactCapable, boolean fieldCapable, boolean inlineCapable,
                                             boolean chunkCodecCapable, boolean baselineCapable, boolean lightCapable) {
        return install(listener, options, earlyCapable, compactCapable, fieldCapable, inlineCapable, chunkCodecCapable,
            baselineCapable, lightCapable, Extras.NONE);
    }
    public static NebPaperConnection install(ServerGamePacketListenerImpl listener, Options options, boolean earlyCapable,
                                             boolean compactCapable, boolean fieldCapable, boolean inlineCapable,
                                             boolean chunkCodecCapable, boolean baselineCapable, boolean lightCapable,
                                             Extras extras) {
        if (Boolean.getBoolean("solecraft.neb.disabled")) return null;
        NebPaperConnection handler = new NebPaperConnection(listener, listener.player.level(), options);
        handler.earlyCapable = earlyCapable;
        handler.compactOffered = compactCapable;
        handler.fieldsOffered = compactCapable && fieldCapable;
        handler.inlineFrames = inlineCapable;
        handler.chunkCodec = inlineCapable && chunkCodecCapable;
        handler.baselineOffered = handler.chunkCodec && baselineCapable;
        if (inlineCapable && lightCapable) handler.lightState = new net.solecraft.networkcompression.chunkcodec.LightState();
        handler.lightBatchMillis = extras.lightBatchMillis();
        handler.farLightNanos = extras.farLightBatchMillis() > extras.lightBatchMillis() ? TimeUnit.MILLISECONDS.toNanos(extras.farLightBatchMillis()) : 0;
        if (handler.fieldsOffered && extras.moveCodec()) handler.moves = new MoveCodec();
        if (inlineCapable && extras.blockBatchMillis() > 0) handler.blocks = new BlockBatch();
        handler.blockBatchMillis = extras.blockBatchMillis();
        handler.implicitCache = handler.chunkCodec && extras.implicitCache();
        handler.joinWaitNanos = TimeUnit.SECONDS.toNanos(extras.joinTerrainWaitSeconds());
        handler.teleportWaitNanos = TimeUnit.SECONDS.toNanos(extras.teleportTerrainWaitSeconds());
        if (handler.baselineOffered && (extras.waitForTerrain() || handler.joinWaitNanos > 0 || handler.teleportWaitNanos > 0)) {
            handler.chunkHold = new ChunkHold<>(extras.waitForTerrain());
        }
        if (inlineCapable && extras.hiddenChunksPerSecond() > 0) handler.partial = new PartialChunks(extras.hiddenChunksPerSecond());
        if (inlineCapable && extras.paceEntities()) handler.pacer = new EntityPacer();
        if (extras.skipUnseen()) {
            handler.trim = new EntityTrim();
            if (handler.blocks != null) handler.leaves = new net.solecraft.networkcompression.chunkcodec.LeafUpdates(leafStates.get());
        }
        handler.acceptPredictedShare = extras.acceptPredictedPercent() / Extras.EXACT;
        Channel channel = listener.connection.channel;
        channel.eventLoop().execute(() -> {
            if (!channel.isActive()) return;
            if (channel.pipeline().get(NAME) != null) {
                LOGGER.warn("[neb-paper] {} adapter skipped: an existing handler owns {}", listener.player.getScoreboardName(), NAME);
                handler.closed = true;
                return;
            }
            channel.pipeline().addBefore("encoder", NAME, handler);
            // Advertise accepted C2S channels to Fabric's ordinary networking API.
            handler.sendPayload("minecraft:register", out -> {
                String channels = String.join("\0", NebIndex.PAYLOADS);
                if (compactCapable) channels += "\0" + COMPACT_AGGREGATE;
                if (handler.baselineOffered) channels += "\0neb:baseline_ready";
                // Listed here so the client knows it may use them.
                if (handler.moves != null) channels += "\0" + MOVE_CAPABILITY;
                if (handler.implicitCache) channels += "\0" + IMPLICIT_CACHE_CAPABILITY;
                out.writeBytes(channels.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            });
            handler.sendPayload(HELLO, out -> { out.writeVarInt(handler.fieldsOffered ? 3 : compactCapable ? 2 : 1); out.writeLong(handler.nonce); out.writeBoolean(false); out.writeUtf(handler.serverId, 128); });
            handler.networkLog("neb_offer", true, out -> {
                out.addProperty("protocol", handler.fieldsOffered ? 3 : compactCapable ? 2 : 1);
                out.addProperty("field_codec_offered", handler.fieldsOffered); out.addProperty("cache_namespace", handler.serverId);
                out.addProperty("compact_headers_offered", compactCapable);
                out.addProperty("early_transport_capable", earlyCapable);
                out.addProperty("inline_frames_offered", handler.inlineFrames);
                out.addProperty("chunk_codec_offered", handler.chunkCodec);
                out.addProperty("initial_terrain_timeout_ms", options.initialTerrainWaitMillis());
            });
        });
        return handler;
    }
    public boolean isEnabled() { return enabled; }
    public boolean isClosed() { return closed; }
    private static final Field PROTOCOL_FIELD = protocolField();
    private static Field protocolField() {
        try {
            Field field = PacketDecoder.class.getDeclaredField("protocolInfo");
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }
    static ProtocolInfo<?> protocolInfo(PacketDecoder<?> decoder) {
        try { return (ProtocolInfo<?>) PROTOCOL_FIELD.get(decoder); }
        catch (IllegalAccessException failure) { throw new DecoderException("NEB protocol access unavailable", failure); }
    }
    public static void verifyCompatibility() {
        if (PROTOCOL_FIELD.getType() != ProtocolInfo.class) throw new IllegalStateException("Unsupported 1.21.11 protocol decoder");
    }
    public void beginWorldChange() {
        listener.connection.channel.eventLoop().execute(() -> {
            transitioning = true; references.clear(); suppressed.clear(); retryPlain.clear();
            if (blocks != null) blocks.clear();
            if (leaves != null) leaves.clear();
            if (partial != null) partial.clear();
        });
    }
    public void changeWorld(ServerLevel next) {
        listener.connection.channel.eventLoop().execute(() -> {
            String previous = dimension(world); world = next; transitioning = false; references.clear(); suppressed.clear(); retryPlain.clear();
            if (blocks != null) blocks.clear();
            if (leaves != null) leaves.clear();
            if (partial != null) partial.clear();
            networkLog("neb_world_change", true, out -> out.addProperty("from_dimension", previous));
        });
    }
    @Override public void handlerAdded(ChannelHandlerContext ctx) {
        context = ctx;
        metrics = ConnectionMetrics.attach(ctx.channel(), listener.player.getUUID(), listener.player.getScoreboardName());
        publishTransport();
        logTask = ctx.executor().scheduleAtFixedRate(this::logTick, 1, 1, TimeUnit.SECONDS);
    }
    /** Mirrors transport state into the shared metrics read by console reports and commands. */
    private void publishTransport() {
        if (metrics == null) return;
        // A connection that never activated stays "uncompressed" after close, not "closed NEB".
        TransportView.State state = closed ? (everEnabled ? TransportView.State.CLOSED : TransportView.State.UNCOMPRESSED)
            : enabled ? TransportView.State.ACTIVE : waitingNotice ? TransportView.State.UNCOMPRESSED : TransportView.State.NEGOTIATING;
        metrics.transport(new TransportView(state, selectedProtocol(), compactSelected, fieldsSelected, inlineFrames,
            hits, full, misses, avoidedBytes, codecChunks, codecOriginalBytes, codecEncodedBytes));
    }
    private void console(String message) {
        options.console().accept(listener.player.getScoreboardName() + ": " + message);
    }

    @Override public void write(ChannelHandlerContext ctx, Object message, ChannelPromise promise) throws Exception {
        // Behind a chunk being coded everything waits, in order, except keep-alives: their order does not matter,
        // and the client disconnects when they stop.
        if (chunkInFlight && !isKeepAlive(message)) { behindChunk.addLast(new Behind(message, promise, releasingChunks)); return; }
        if (!(message instanceof ByteBuf source) || reconfiguring) { ctx.write(message, promise); return; }
        ByteBuf copy = source.duplicate();
        String type;
        try { type = outboundTypes.get(VarInt.read(copy)); }
        catch (RuntimeException invalid) { flushPending(); ctx.write(message, promise); return; }
        if (holdInitialTerrain(source, type, promise)) return;
        // The centre of the client's view, also from packets sent before the transport is active.
        if (chunkHold != null && "minecraft:set_chunk_cache_center".equals(type)) {
            FriendlyByteBuf in = new FriendlyByteBuf(copy.duplicate());
            viewCentre(in.readVarInt(), in.readVarInt());
        }
        if (chunkHold != null && enabled && !releasingChunks && type != null && holdForTerrain(type, source, copy, promise)) return;
        if (pacer != null && enabled && type != null && EntityPacer.concerns(type) && pace(type, source, copy, promise)) return;
        recordPacket("original_packet_with_id", "s2c", type, source);
        boolean chunkPacket = "minecraft:level_chunk_with_light".equals(type);
        if (chunkPacket) {
            chunkPacketsSeen++;
            ByteBuf normalized = null;
            try {
                normalized = CanonicalChunkPacket.normalize(source, copy.readerIndex());
                if (normalized != source) {
                    ByteBuf canonicalBody = normalized.duplicate();
                    VarInt.read(canonicalBody);
                    source.release();
                    source = normalized;
                    message = normalized;
                    copy = canonicalBody;
                    totalNormalized++;
                }
            } catch (RuntimeException invalid) {
                if (normalized != null && normalized != source && normalized.refCnt() > 0) normalized.release();
                if (enabled && !passingBundle) { full++; publishTransport(); }
                recordFullChunk(FullChunkReason.INVALID_SNAPSHOT, copy);
                int packetBytes = source.readableBytes();
                networkLog("chunk_normalization_failed", false, out -> {
                    out.addProperty("reason", "invalid_snapshot");
                    out.addProperty("error", invalid.getClass().getSimpleName());
                    out.addProperty("encoded_packet_bytes", packetBytes);
                    out.addProperty("action_taken", "original_packet_sent_without_cache_reference");
                });
                flushPending();
                ctx.write(message, promise);
                // This chunk reached the client without being recorded.
                if (lightState != null) lightState.clear();
                return;
            }
        }
        if (partial != null && type != null) {
            if (chunkPacket && enabled && !passingBundle) {
                ByteBuf shell = withoutHidden(source, copy);
                if (shell != null) {
                    source.release();
                    source = shell;
                    message = shell;
                    copy = shell.duplicate();
                    VarInt.read(copy);
                }
            } else followPartial(type, copy);
        }
        // A chunk sent whole, or forgotten, makes the changes waiting for it pointless.
        if (blocks != null && type != null) dropBlocks(type, copy);
        // Every packet from here on reaches the client, so this is where its light is remembered.
        if (lightState != null && type != null && followLight(type, copy, source, promise)) return;
        if ("minecraft:bundle_delimiter".equals(type)) {
            // Light and blocks that wait must not end up inside a bundle.
            // (With far light waiting longer the timer keeps out of bundles by itself, and an update that goes as it is replaces what waits.)
            if (!passingBundle && lightState != null && farLightNanos == 0) sendLight();
            if (!passingBundle && blocks != null) sendBlocks();
            // Delimiters are pipeline structure, never gameplay packets. Aggregating
            // only the members would defer their replay until after the vanilla
            // bundle is closed, so a bundle travels either completely ordinary or,
            // for inline-capable clients, completely inside the aggregate stream:
            // those clients expand aggregates before vanilla's bundler, which then
            // sees the original delimiter/member sequence. The opening delimiter
            // decides (also before negotiation, so an ACK received between writes
            // cannot switch modes halfway through a bundle).
            boolean opening = !passingBundle;
            passingBundle = opening;
            if (opening) inlineBundle = enabled && inlineFrames;
            boolean inline = inlineBundle;
            if (!opening) inlineBundle = false;
            if (inline) { inlineFramesSent++; enqueue(ctx, type, copy, source, promise); return; }
            flushPending();
            ctx.write(message, promise);
            return;
        }
        if (!enabled || (passingBundle && !inlineBundle)) {
            if (chunkPacket) recordFullChunk(!enabled ? FullChunkReason.PRE_ACTIVATION : FullChunkReason.BUNDLE_PASSTHROUGH, copy);
            ctx.write(message, promise); return;
        }
        boolean inlineBarrier = inlineFrames && type != null && INLINE_INSTEAD_OF_BARRIER.contains(type);
        if (inlineBarrier) inlineFramesSent++;
        if (type == null || (BARRIERS.contains(type) && !inlineBarrier)) {
            if (blocks != null) {
                // The player moves or leaves this world: what waits goes first, or no longer matters.
                if ("minecraft:player_position".equals(type)) sendBlocks();
                else if ("minecraft:respawn".equals(type) || "minecraft:start_configuration".equals(type)
                    || "minecraft:login".equals(type)) {
                    blocks.clear();
                    if (leaves != null) leaves.clear();
                }
            }
            flushPending();
            if ("minecraft:respawn".equals(type)) {
                transitioning = true; references.clear(); suppressed.clear();
            }
            if ("minecraft:start_configuration".equals(type)) reconfiguring = true;
            ctx.write(message, promise); return;
        }
        if (type.equals("minecraft:forget_level_chunk") && copy.readableBytes() == 8) {
            references.remove(copy.getLong(copy.readerIndex()));
        }
        if (type.equals("minecraft:custom_payload")) {
            // Unknown plugin payload codecs belong to their plugins, so preserve their normal wrapper.
            flushPending(); ctx.write(message, promise); return;
        }
        if (chunkPacket) {
            // Inside an (inline) vanilla bundle the snapshot stays complete: a
            // reference would be replayed outside the bundle's atomic delivery.
            FullChunkReason reason = passingBundle ? FullChunkReason.BUNDLE_PASSTHROUGH : tryReference(copy, promise);
            if (reason == null) { source.release(); return; }
            full++;
            publishTransport();
            recordFullChunk(reason, copy);
            // Taken: it is coded off the event loop, and sent (coded or as it is) once that is done.
            if (chunkCodec && !passingBundle && encodeChunk(source, copy, promise)) return;
        }
        if (blocks != null && !passingBundle && gatherBlocks(type, copy)) {
            source.release();
            promise.trySuccess();
            return;
        }
        enqueue(ctx, type, copy, source, promise);
    }

    /**
     * The chunk packet without the terrain hidden from above, for a chunk away from the player that would
     * otherwise be sent from scratch; null when it goes whole. A chunk sent like this is sent again later.
     */
    private ByteBuf withoutHidden(ByteBuf source, ByteBuf packetBody) {
        if (packetBody.readableBytes() <= 8) return null;
        int start = packetBody.readerIndex(), x = packetBody.getInt(start), z = packetBody.getInt(start + 4);
        long position = position(x, z);
        var support = ChunkCodecSupport.get();
        // A chunk sent a second time is being completed, or something went wrong with it: either way it goes whole.
        if (partial.contains(position) || transitioning || support == null || retryPlain.contains(position)
            || world.dimension() != net.minecraft.world.level.Level.OVERWORLD
            || PartialChunks.distance(position, playerChunkX(), playerChunkZ()) <= PartialChunks.FULL_WITHIN
            || predicted(position)) {
            partial.forget(position);
            return null;
        }
        byte[] shell;
        try {
            byte[] whole = chunkBody(packetBody);
            long hash = snapshotHash(whole);
            // A chunk the client stores costs only a reference.
            if (announced.contains(hash) || bloom != null && bloom.mightContain(hash)) return null;
            if (terrain == null) terrain = NmsTerrain.get();
            shell = support.surfaceOnly(whole, terrain, world.getMinY(), (int) Math.floor(listener.player.getY()) - KEPT_BELOW_PLAYER);
        } catch (RuntimeException unusual) {
            return null; // an unforeseen form of a chunk goes as it is
        }
        if (shell == null) return null;
        partial.sent(position, System.nanoTime());
        partialChunks++;
        if (partialTask == null) partialTask = context.executor().scheduleAtFixedRate(this::completeChunks,
            PARTIAL_CHECK_MS, PARTIAL_CHECK_MS, TimeUnit.MILLISECONDS);
        int idLength = start - source.readerIndex();
        ByteBuf out = Unpooled.buffer(idLength + 8 + shell.length);
        out.writeBytes(source, source.readerIndex(), idLength);
        out.writeBytes(packetBody, start, 8);
        out.writeBytes(shell);
        return out;
    }

    /** Forgets partial chunks the client drops. */
    private void followPartial(String type, ByteBuf packetBody) {
        switch (type) {
            case "minecraft:forget_level_chunk" -> {
                if (packetBody.readableBytes() == 8) partial.forget(packetBody.getLong(packetBody.readerIndex()));
            }
            case "minecraft:respawn", "minecraft:start_configuration", "minecraft:login" -> partial.clear();
            // Sent whole before the transport was active, or inside a bundle.
            case "minecraft:level_chunk_with_light" -> {
                if (packetBody.readableBytes() > 8) {
                    partial.forget(position(packetBody.getInt(packetBody.readerIndex()), packetBody.getInt(packetBody.readerIndex() + 4)));
                }
            }
            default -> { }
        }
    }

    private int playerChunkX() { return (int) Math.floor(listener.player.getX()) >> 4; }
    private int playerChunkZ() { return (int) Math.floor(listener.player.getZ()) >> 4; }

    /** Whether the client's own terrain can be used for this chunk now. */
    private boolean predicted(long position) { return baselineOffered && clientHas(position) && serverTerrain.test(position); }

    /** Whether the client is generating, or has reported, the terrain around this chunk. */
    private boolean awaited(long position) {
        if (!baselineOffered) return false;
        long region = regionOfChunk((int) position, (int) (position >> 32));
        if (heldRegions.contains(region)) return true;
        for (long wanted : wantedRegions) if (wanted == region) return true;
        return false;
    }

    private void completeChunks() {
        if (closed || !enabled || reconfiguring || transitioning || partial.size() == 0) return;
        try {
            List<Long> due = partial.due(System.nanoTime(), playerChunkX(), playerChunkZ(), this::predicted, this::awaited);
            if (!due.isEmpty()) resend.accept(due);
        } catch (RuntimeException failure) { fail(failure); }
    }

    private void sendAgain(List<Long> positions) {
        var level = listener.player.level();
        level.getServer().execute(() -> {
            if (listener.player.level() != level) return;
            for (long position : positions) {
                if (!io.papermc.paper.FeatureHooks.isChunkSent(listener.player, position)) continue;
                var chunk = level.getChunkIfLoaded((int) position, (int) (position >> 32));
                if (chunk != null) listener.send(new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), null, null, true));
            }
        });
    }

    /** Forgets waiting block changes that a whole chunk or its removal supersedes. */
    private void dropBlocks(String type, ByteBuf packetBody) {
        int start = packetBody.readerIndex(), length = packetBody.readableBytes();
        if (type.equals("minecraft:level_chunk_with_light") && length > 8) {
            blocks.removeChunk(packetBody.getInt(start), packetBody.getInt(start + 4));
            // The client holds this chunk's leaves from now on, however the chunk is sent.
            if (leaves != null) leaves.chunk(packetBody.getInt(start), packetBody.getInt(start + 4), world.getMinY() >> 4, chunkBody(packetBody));
        } else if (type.equals("minecraft:forget_level_chunk") && length == 8) {
            long position = packetBody.getLong(start);
            blocks.removeChunk((int) position, (int) (position >> 32));
            if (leaves != null) leaves.forget((int) position, (int) (position >> 32));
        } else if (leaves != null && (!enabled || passingBundle) && length >= 8) {
            // A block change that goes as it is, without being looked at: what that section holds is no longer known.
            if (type.equals("minecraft:section_blocks_update")) leaves.forgetSection(packetBody.getLong(start));
            else if (type.equals("minecraft:block_update")) {
                long at = packetBody.getLong(start);
                leaves.forgetSection(BlockBatch.section((int) (at >> 38) >> 4, (int) (at << 52 >> 52) >> 4, (int) (at << 26 >> 38) >> 4));
            }
        }
    }

    /**
     * Lets changes of blocks away from the player wait, to be sent together; true when this packet was taken.
     * Packets that rely on a block being there send what waits first.
     */
    private boolean gatherBlocks(String type, ByteBuf packetBody) {
        boolean single = type.equals("minecraft:block_update");
        if (!single && !type.equals("minecraft:section_blocks_update")) {
            if (type.equals("minecraft:block_entity_data") || type.equals("minecraft:block_event")
                || type.equals("minecraft:block_changed_ack")) sendBlocks();
            return false;
        }
        long section;
        int[] places;
        int[] states;
        try {
            FriendlyByteBuf in = new FriendlyByteBuf(packetBody.duplicate());
            if (single) {
                long at = in.readLong();
                int x = (int) (at >> 38), y = (int) (at << 52 >> 52), z = (int) (at << 26 >> 38);
                section = BlockBatch.section(x >> 4, y >> 4, z >> 4);
                places = new int[] {(x & 15) << 8 | (z & 15) << 4 | (y & 15)};
                states = new int[] {in.readVarInt()};
            } else {
                section = in.readLong();
                int count = in.readVarInt();
                if (count < 1 || count > 4096) return false;
                places = new int[count];
                states = new int[count];
                for (int i = 0; i < count; i++) {
                    long entry = in.readVarLong();
                    places[i] = (int) (entry & 0xFFF);
                    states[i] = (int) (entry >>> 12);
                }
            }
            if (in.isReadable()) return false;
        } catch (RuntimeException unexpected) {
            return false; // an unforeseen form of a packet goes as it is
        }
        // A leaf whose distance to its log changed looks the same: such a change is not sent.
        boolean[] unseen = null;
        int kept = places.length;
        if (leaves != null) {
            for (int i = 0; i < places.length; i++) {
                if (!leaves.unseen(section, places[i], states[i])) continue;
                if (unseen == null) unseen = new boolean[places.length];
                unseen[i] = true;
                kept--;
            }
        }
        if (nearPlayer(section, places)) {
            // Sent at once, so an older change of the same block must not follow it.
            for (int place : places) blocks.remove(section, place);
            return false;
        }
        leafUpdatesLeftOut += places.length - kept;
        if (kept == 0) return true;
        if (blocks.size() + kept > BlockBatch.MAX_CHANGES) sendBlocks();
        for (int i = 0; i < places.length; i++) if (unseen == null || !unseen[i]) blocks.put(section, places[i], states[i]);
        blockChanges += kept;
        scheduleBlocks();
        return true;
    }

    private boolean nearPlayer(long section, int[] places) {
        double px = listener.player.getX(), py = listener.player.getY(), pz = listener.player.getZ();
        int x = BlockBatch.sectionX(section) << 4, y = BlockBatch.sectionY(section) << 4, z = BlockBatch.sectionZ(section) << 4;
        for (int place : places) {
            if (Math.abs(x + (place >> 8) + 0.5 - px) <= NEAR_BLOCKS && Math.abs(y + (place & 15) + 0.5 - py) <= NEAR_BLOCKS
                && Math.abs(z + (place >> 4 & 15) + 0.5 - pz) <= NEAR_BLOCKS) return true;
        }
        return false;
    }

    private void scheduleBlocks() {
        if (blockTask != null) return;
        blockTask = context.executor().schedule(() -> {
            blockTask = null;
            if (closed || reconfiguring || !enabled) return;
            // Never in the middle of a bundle or a change of worlds.
            if (passingBundle || transitioning) { scheduleBlocks(); return; }
            try { sendBlocks(); }
            catch (RuntimeException failure) { fail(failure); }
        }, blockBatchMillis, TimeUnit.MILLISECONDS);
    }

    private void sendBlocks() {
        if (blockTask != null) { blockTask.cancel(false); blockTask = null; }
        byte[] frame = blocks.take();
        if (frame == null) return;
        blockBatches++;
        blockBytes += frame.length;
        enqueue("neb:block_batch", frame, context.newPromise());
    }

    /**
     * Keeps track of the client's light. True when this packet is a light update that was taken into the next
     * batch of differences and needs no sending of its own.
     */
    private boolean followLight(String type, ByteBuf packetBody, ByteBuf source, ChannelPromise promise) {
        int start = packetBody.readerIndex(), length = packetBody.readableBytes();
        switch (type) {
            case "minecraft:level_chunk_with_light" -> {
                if (length > 8) {
                    int x = packetBody.getInt(start), z = packetBody.getInt(start + 4);
                    byte[] body = new byte[length - 8];
                    packetBody.getBytes(start + 8, body);
                    lightState.chunk(position(x, z), body);
                }
            }
            case "minecraft:forget_level_chunk" -> { if (length == 8) lightState.forget(packetBody.getLong(start)); }
            case "minecraft:respawn", "minecraft:start_configuration", "minecraft:login" -> lightState.clear();
            case "minecraft:light_update" -> {
                FriendlyByteBuf in = new FriendlyByteBuf(packetBody.duplicate());
                long position = position(in.readVarInt(), in.readVarInt());
                byte[] data = new byte[in.readableBytes()];
                in.readBytes(data);
                // In a bundle, or before the transport is active, the update goes as it is.
                if (!enabled || passingBundle) {
                    lightState.sentAsIs(position, data);
                    return false;
                }
                if (!lightState.add(position, data, lightClock.getAsLong())) return false;
                lightFrames++;
                lightVanillaBytes += length;
                source.release();
                promise.trySuccess();
                if (lightBatchMillis == 0 || (farLightNanos == 0 ? lightState.isFull() : lightState.isOverfull())) sendLight();
                else scheduleLight();
                return true;
            }
            default -> { }
        }
        return false;
    }

    private void scheduleLight() {
        if (lightTask != null) return;
        lightTask = context.executor().schedule(() -> {
            lightTask = null;
            if (closed || reconfiguring || !enabled) return;
            // Never in the middle of a bundle or a change of worlds.
            if (passingBundle || transitioning) { scheduleLight(); return; }
            try { sendDueLight(); }
            catch (RuntimeException failure) { fail(failure); }
        }, lightBatchMillis, TimeUnit.MILLISECONDS);
    }

    /** Sends the light updates whose time has come: all of them, or with {@link #farLightNanos} those near the player and the far ones that have waited that long. */
    private void sendDueLight() {
        if (farLightNanos == 0) { sendLight(); return; }
        long now = lightClock.getAsLong();
        int centerX = playerChunkX(), centerZ = playerChunkZ();
        byte[] frame;
        while ((frame = lightState.takeDue(now, position -> Math.max(Math.abs((int) position - centerX), Math.abs((int) (position >> 32) - centerZ))
                <= NEAR_LIGHT_CHUNKS ? 0 : farLightNanos)) != null) {
            lightBatches++;
            lightFrameBytes += frame.length;
            enqueue("neb:light_batch", frame, context.newPromise());
        }
        if (lightState.isWaiting()) scheduleLight();
    }

    /** Sends the light updates that wait, as one batch. */
    private void sendLight() {
        if (lightTask != null) { lightTask.cancel(false); lightTask = null; }
        byte[] frame = lightState.take();
        if (frame == null) return;
        lightBatches++;
        lightFrameBytes += frame.length;
        enqueue("neb:light_batch", frame, context.newPromise());
    }

    /** The client could not rebuild a light update: forget what it holds for that chunk and send the chunk again. */
    private void resendForLight(int x, int z) {
        if (++lightRequests > MAX_LIGHT_REQUESTS) return;
        long position = ((long) z << 32) | (x & 0xffffffffL);
        lightState.forget(position);
        // The client cannot follow later batches that build on the lost one.
        lightState.restart();
        console("light update for chunk " + x + "," + z + " could not be rebuilt by the client; sending the chunk again");
        var world = listener.player.level();
        world.getServer().execute(() -> {
            if (listener.player.level() != world || !io.papermc.paper.FeatureHooks.isChunkSent(listener.player, position)) return;
            var chunk = world.getChunkIfLoaded(x, z);
            if (chunk != null) listener.send(new ClientboundLevelChunkWithLightPacket(chunk, world.getLightEngine(), null, null, true));
        });
    }
    /** Moves one encoded packet body into the next aggregate and releases the encoded original. */
    private void enqueue(ChannelHandlerContext ctx, String type, ByteBuf body, ByteBuf source, ChannelPromise promise) {
        int length = body.readableBytes();
        if (length > 256 * 1024) { flushPending(); ctx.write(source, promise); return; }
        byte[] bytes = new byte[length]; body.readBytes(bytes); source.release();
        enqueue(type, bytes, promise);
    }
    private void enqueue(String type, byte[] body, ChannelPromise promise) {
        if (trim != null) {
            body = trim.apply(type, body);
            if (body == null) { promise.trySuccess(); return; }
        }
        if (pendingBytes + body.length + 512 > 256 * 1024 || pending.size() >= 256) flushPending();
        pending.add(new Outbound(type, body, promise)); pendingBytes += body.length + 8;
        if (flushTask == null) flushTask = context.executor().schedule(() -> {
            flushTask = null;
            try { flushPending(); context.flush(); } catch (RuntimeException failure) { fail(failure); }
        }, options.batchWaitMillis(), TimeUnit.MILLISECONDS);
    }
    /** Gathers a far entity's movement; true when this packet was taken and needs no sending of its own. */
    private boolean pace(String type, ByteBuf source, ByteBuf packetBody, ChannelPromise promise) {
        if (passingBundle && !inlineBundle) return false;
        byte[] body = new byte[packetBody.readableBytes()];
        packetBody.getBytes(packetBody.readerIndex(), body);
        List<EntityPacer.Packet> first = new ArrayList<>();
        boolean taken;
        try {
            taken = pacer.take(type, body, listener.player.getX(), listener.player.getZ(), System.nanoTime(), !passingBundle, first);
        } catch (RuntimeException unexpected) {
            return false; // an unforeseen form of a packet goes as it is
        }
        send(first);
        if (!taken) return false;
        source.release();
        promise.trySuccess();
        if (paceTask == null) paceTask = context.executor().scheduleAtFixedRate(this::releaseMovement,
            PACE_CHECK_MS, PACE_CHECK_MS, TimeUnit.MILLISECONDS);
        return true;
    }
    private void send(java.util.Collection<EntityPacer.Packet> packets) {
        for (EntityPacer.Packet packet : packets) enqueue(packet.type(), packet.body(), context.newPromise());
    }
    private void releaseMovement() {
        if (closed || !enabled || reconfiguring || transitioning || passingBundle || !pacer.isWaiting()) return;
        try { send(pacer.due(System.nanoTime())); }
        catch (RuntimeException failure) { fail(failure); }
    }
    /**
     * Keeps back a chunk that will soon be much cheaper to send, and every packet about it until it goes.
     * True when this packet was kept.
     */
    private boolean holdForTerrain(String type, ByteBuf source, ByteBuf packetBody, ChannelPromise promise) {
        int start = packetBody.readerIndex(), length = packetBody.readableBytes();
        long position;
        switch (type) {
            case "minecraft:respawn", "minecraft:start_configuration", "minecraft:login" -> {
                // Another world: what is waiting must never arrive in it.
                discard(chunkHold.takeAll());
                return false;
            }
            case "minecraft:forget_level_chunk" -> {
                if (length == 8) discard(chunkHold.take(packetBody.getLong(start)));
                return false;
            }
            case "minecraft:level_chunk_with_light" -> {
                if (length <= 8) return false;
                position = position(packetBody.getInt(start), packetBody.getInt(start + 4));
                if (!chunkHold.holds(position) && !worthWaiting(position, packetBody)) return false;
                if (chunkHold.holds(position)) chunkHold.append(position, new HeldPacket(source, promise));
                else chunkHold.add(position, new HeldPacket(source, promise), holdClock.getAsLong());
                scheduleHoldTask();
                return true;
            }
            case "minecraft:chunks_biomes" -> {
                if (chunkHold.isEmpty()) return false;
                FriendlyByteBuf in = new FriendlyByteBuf(packetBody.duplicate());
                for (int n = in.readVarInt(); n > 0 && n <= 4096; n--) {
                    long chunk = in.readLong();
                    in.skipBytes(in.readVarInt());
                    sendHeld(chunkHold.take(chunk));
                }
                return false;
            }
            case "minecraft:light_update" -> {
                if (chunkHold.isEmpty()) return false;
                FriendlyByteBuf in = new FriendlyByteBuf(packetBody.duplicate());
                position = position(in.readVarInt(), in.readVarInt());
            }
            case "minecraft:block_update", "minecraft:block_entity_data", "minecraft:block_event" -> {
                if (chunkHold.isEmpty() || length < 8) return false;
                long block = packetBody.getLong(start); // x in the top 26 bits, then z in 26, then y
                position = position((int) (block >> 38) >> 4, (int) (block << 26 >> 38) >> 4);
            }
            case "minecraft:section_blocks_update" -> {
                if (chunkHold.isEmpty() || length < 8) return false;
                long section = packetBody.getLong(start); // x in the top 22 bits, then z in 22, then y
                position = position((int) (section >> 42), (int) (section << 22 >> 42));
            }
            default -> { return false; }
        }
        if (!chunkHold.holds(position)) return false;
        // A bundle must stay whole, so the chunk goes first.
        if (passingBundle) { sendHeld(chunkHold.take(position)); return false; }
        chunkHold.append(position, new HeldPacket(source, promise));
        return true;
    }
    /** "N waited (A until ready, B until the wait ended)" for one kind of wait. */
    private String waited(int kind) {
        long ready = chunkHold.readyByKind[kind], ended = chunkHold.endedByKind[kind];
        return (ready + ended) + " waited (" + ready + " until ready, " + ended + " until the wait ended)";
    }
    private static long position(int x, int z) { return ((long) z << 32) | (x & 0xffffffffL); }
    private static String percent(double share) { return String.format(java.util.Locale.ROOT, "%.2f%%", share * 100); }
    /** A new overworld chunk, away from the player, that is neither stored by the client nor predictable yet. */
    private boolean worthWaiting(long position, ByteBuf packetBody) {
        if (transitioning || passingBundle || world.dimension() != net.minecraft.world.level.Level.OVERWORLD
            || retryPlain.contains(position) || partial != null && partial.contains(position)
            || !chunkHold.mayWait(position, holdClock.getAsLong())) return false;
        if (clientHas(position) && serverTerrain.test(position)) return false;
        long hash = snapshotHash(chunkBody(packetBody));
        // A chunk sent again because the client could not use it must not wait, and one the client stores
        // costs only a reference.
        return !suppressed.contains(hash) && !announced.contains(hash) && (bloom == null || !bloom.mightContain(hash));
    }
    /** Writes held packets as if they arrived now. */
    private void sendHeld(List<HeldPacket> packets) {
        if (packets.isEmpty()) return;
        boolean nested = releasingChunks;
        releasingChunks = true;
        try {
            for (HeldPacket held : packets) {
                if (closed) { discard(List.of(held)); continue; }
                try { write(context, held.bytes(), held.promise()); }
                catch (Exception failure) {
                    if (held.bytes().refCnt() > 0) held.bytes().release();
                    held.promise().tryFailure(failure);
                    fail(failure);
                }
            }
        } finally { releasingChunks = nested; }
    }
    /** Packets that no longer matter: the client never saw the chunk they belong to. */
    private static void discard(List<HeldPacket> packets) {
        for (HeldPacket held : packets) {
            held.bytes().release();
            held.promise().trySuccess();
        }
    }
    private void scheduleHoldTask() {
        if (holdTask == null) holdTask = context.executor().scheduleAtFixedRate(this::releaseReadyChunks,
            HOLD_CHECK_MS, HOLD_CHECK_MS, TimeUnit.MILLISECONDS);
    }
    private void releaseReadyChunks() {
        if (closed || chunkHold == null || reconfiguring || chunkHold.isEmpty() && !chunkHold.waitOpen()) return;
        try {
            List<HeldPacket> due = chunkHold.due(holdClock.getAsLong(), position -> clientHas(position) && serverTerrain.test(position));
            if (!due.isEmpty()) {
                sendHeld(due);
                context.flush();
            }
            if (chunkHold.waitsEnded > waitsReported) {
                waitsReported = chunkHold.waitsEnded;
                String what = chunkHold.lastKind == ChunkHold.JOIN ? "join" : "teleport";
                console(String.format(Locale.ROOT, "%s wait over after %.1f s: %d chunks waited for the client's own terrain, "
                    + "%d left once it was ready, %d when the wait ended", what, chunkHold.lastNanos / 1e9,
                    chunkHold.lastReady + chunkHold.lastEnded, chunkHold.lastReady, chunkHold.lastEnded));
                networkLog("neb_" + what + "_wait_over", true, out -> {
                    out.addProperty("wait_ms", chunkHold.lastNanos / 1_000_000.0);
                    out.addProperty("released_when_ready", chunkHold.lastReady);
                    out.addProperty("sent_at_end", chunkHold.lastEnded);
                });
            }
        } catch (RuntimeException failure) { fail(failure); }
    }
    /**
     * Once the seed is sent: new terrain now waits until the client has generated its own, for at most the join
     * wait, the chunks next to the player too.
     */
    private void startJoinWait() {
        seedSent = true;
        if (chunkHold == null || joinWaitNanos <= 0 || world.dimension() != net.minecraft.world.level.Level.OVERWORLD) return;
        chunkHold.joinWait(holdClock.getAsLong(), joinWaitNanos);
        scheduleHoldTask();
        console(String.format(Locale.ROOT, "seed sent; terrain waits up to %d s for the client to generate its own",
            TimeUnit.NANOSECONDS.toSeconds(joinWaitNanos)));
        networkLog("neb_join_wait", true, out -> out.addProperty("timeout_ms", TimeUnit.NANOSECONDS.toMillis(joinWaitNanos)));
    }
    /**
     * The centre of the client's view moved: when it jumped farther than walking can take it (a teleport, also one
     * by a command, a portal back or a respawn in this world), new terrain waits as after a join.
     */
    private void viewCentre(int chunkX, int chunkZ) {
        int jump = centreKnown ? Math.max(Math.abs(chunkX - centreX), Math.abs(chunkZ - centreZ)) : 0;
        centreKnown = true;
        centreX = chunkX;
        centreZ = chunkZ;
        chunkHold.center(chunkX, chunkZ);
        if (jump <= TELEPORT_CHUNKS || !seedSent || !enabled || teleportWaitNanos <= 0
            || world.dimension() != net.minecraft.world.level.Level.OVERWORLD) return;
        teleportWaits++;
        chunkHold.teleportWait(holdClock.getAsLong(), teleportWaitNanos);
        scheduleHoldTask();
        networkLog("neb_teleport_wait", true, out -> {
            out.addProperty("timeout_ms", TimeUnit.NANOSECONDS.toMillis(teleportWaitNanos));
            out.addProperty("chunks_moved", jump);
        });
    }
    /** Starts at the first chunk-batch boundary; gameplay ordering stays intact.
     * The client must advertise support during configuration, before join. */
    private boolean holdInitialTerrain(ByteBuf source, String type, ChannelPromise promise) {
        if (!earlyCapable || initialGateFinished || enabled) return false;
        // Keep connection liveness independent of client initialization latency.
        if ("minecraft:keep_alive".equals(type)) return false;
        // Dictionary/index are sent through Connection.send after terrain may
        // already be queued. They must bypass the gate to make ACK possible.
        if ("minecraft:custom_payload".equals(type)) {
            var payload = new FriendlyByteBuf(source.duplicate());
            try {
                payload.readVarInt();
                if (EARLY_CONTROLS.contains(payload.readIdentifier().toString())) return false;
            } catch (RuntimeException invalid) { /* Preserve malformed opaque data in order. */ }
        }
        if (Set.of("minecraft:disconnect", "minecraft:start_configuration", "minecraft:transfer").contains(type == null ? "" : type)) {
            releaseInitialTerrain("protocol_transition");
            return false;
        }
        if (initialWaitStarted == 0) {
            // Hold an opening bundle too: otherwise a terrain packet inside it
            // could delay the closing delimiter and trap our handshake in the
            // client's vanilla PacketBundler until the timeout.
            if (!"minecraft:chunk_batch_start".equals(type) && !"minecraft:level_chunk_with_light".equals(type)
                && !"minecraft:bundle_delimiter".equals(type)) return false;
            initialWaitStarted = System.nanoTime();
            initialTerrainTimeout = context.executor().schedule(() -> {
                try { releaseInitialTerrain("timeout"); context.flush(); }
                catch (RuntimeException failure) { fail(failure); }
            }, options.initialTerrainWaitMillis(), TimeUnit.MILLISECONDS);
            networkLog("neb_initial_terrain_wait", true, out -> out.addProperty("timeout_ms", options.initialTerrainWaitMillis()));
        }
        int bytes = source.readableBytes();
        if (initialTerrain.size() >= MAX_INITIAL_PACKETS || bytes > MAX_INITIAL_BYTES - initialTerrainBytes) {
            releaseInitialTerrain("queue_limit");
            return false;
        }
        // Transfer ownership of the encoded packet; do not retain or copy it.
        initialTerrain.addLast(new HeldPacket(source, promise));
        initialTerrainBytes += bytes;
        initialHeldPackets++;
        return true;
    }
    private void releaseInitialTerrain(String reason) {
        if (initialGateFinished) return;
        initialGateFinished = true;
        if (initialTerrainTimeout != null) initialTerrainTimeout.cancel(false);
        if (initialWaitStarted != 0) initialWaitNanos = System.nanoTime() - initialWaitStarted;
        networkLog("neb_initial_terrain_released", true, out -> {
            out.addProperty("reason", reason); out.addProperty("wait_ms", initialWaitNanos / 1_000_000.0);
            out.addProperty("held_packets", initialTerrain.size()); out.addProperty("held_bytes", initialTerrainBytes);
            out.addProperty("compressed_release", enabled);
        });
        while (!initialTerrain.isEmpty() && !closed) {
            HeldPacket held = initialTerrain.removeFirst();
            initialTerrainBytes -= held.bytes().readableBytes();
            try { write(context, held.bytes(), held.promise()); }
            catch (Exception failure) {
                if (held.bytes().refCnt() > 0) held.bytes().release();
                held.promise().tryFailure(failure);
                fail(failure);
                break;
            }
        }
    }
    private void recordFullChunk(FullChunkReason reason, ByteBuf body) {
        fullChunkPackets++;
        fullChunkReasons.merge(reason, 1L, Long::sum);
        if (options.chunkDetails() && body.readableBytes() >= 8) {
            int x = body.getInt(body.readerIndex()), z = body.getInt(body.readerIndex() + 4), bytes = body.readableBytes();
            networkLog("chunk_full", false, out -> {
                out.addProperty("chunk_x", x); out.addProperty("chunk_z", z); out.addProperty("body_bytes", bytes);
                out.addProperty("cache_filter_present", bloom != null); out.addProperty("reason", reason.key());
                if (reason != FullChunkReason.INVALID_SNAPSHOT && bytes > 8 && bytes <= 256 * 1024) {
                    byte[] snapshot = new byte[bytes - 8];
                    body.getBytes(body.readerIndex() + 8, snapshot);
                    out.addProperty("hash", Long.toUnsignedString(snapshotHash(snapshot), 16));
                }
            });
        }
    }
    /** A null result means a reference was written; otherwise explains the full snapshot. */
    private FullChunkReason tryReference(ByteBuf packetBody, ChannelPromise promise) {
        if (transitioning) return FullChunkReason.WORLD_TRANSITION;
        if (bloom == null && announced.isEmpty()) return FullChunkReason.NO_MANIFEST;
        if (packetBody.readableBytes() <= 8) return FullChunkReason.INVALID_SNAPSHOT;
        int start = packetBody.readerIndex(), x = packetBody.getInt(start), z = packetBody.getInt(start + 4);
        final byte[] snapshot = chunkBody(packetBody);
        long hash = snapshotHash(snapshot);
        if (suppressed.contains(hash) || retryPlain.contains(((long) z << 32) | (x & 0xffffffffL))) return FullChunkReason.HASH_SUPPRESSED;
        if (!announced.contains(hash) && (bloom == null || !bloom.mightContain(hash))) return FullChunkReason.HASH_NOT_ADVERTISED;
        long position = ((long) z << 32) | (x & 0xffffffffL);
        if (references.size() >= 4096 && !references.containsKey(position)) return FullChunkReason.REFERENCE_LIMIT;
        references.put(position, new Reference(world, hash, false));
        if (inlineFrames) {
            // Same 16-byte body as the ordinary payload, decoded by the client's payload registry.
            inlineFramesSent++;
            enqueue("neb:chunk_hash", ByteBuffer.allocate(16).putInt(x).putInt(z).putLong(hash).array(), promise);
        } else {
            flushPending();
            writePayloadDirect("neb:chunk_hash", out -> { out.writeInt(x); out.writeInt(z); out.writeLong(hash); }, promise, false);
        }
        hits++; avoidedBytes += snapshot.length;
        publishTransport();
        if (options.chunkDetails()) networkLog("chunk_reference", false, out -> {
            out.addProperty("chunk_x", x); out.addProperty("chunk_z", z); out.addProperty("hash", Long.toUnsignedString(hash, 16));
            out.addProperty("avoided_body_bytes", snapshot.length);
        });
        return null;
    }
    /**
     * The chunk body after X/Z as this client will receive and cache it. For a client that compares terrain
     * with its own, it is written in the canonical form; the client sees the same chunk either way.
     */
    private byte[] chunkBody(ByteBuf packetBody) {
        byte[] snapshot = new byte[packetBody.readableBytes() - 8];
        packetBody.getBytes(packetBody.readerIndex() + 8, snapshot);
        if (!baselineOffered) return snapshot;
        var support = net.solecraft.networkcompression.chunkcodec.ChunkCodecSupport.get();
        if (support == null) return snapshot;
        // One packet is looked at several times on its way out, and writing it anew costs more than comparing.
        if (Arrays.equals(snapshot, lastCanonical)) return lastCanonical;
        if (Arrays.equals(snapshot, lastSnapshot)) return lastCanonical;
        try {
            byte[] canonical = support.canonical(snapshot);
            lastSnapshot = snapshot;
            lastCanonical = canonical;
            return canonical;
        } catch (RuntimeException unusual) { return snapshot; }
    }

    /**
     * Sends the chunk as a neb:chunk_v2 frame (x, z, body hash, minimum build height, coded body) when the
     * lossless codec can represent it. The client rebuilds the exact vanilla bytes and checks the hash; a
     * mismatch there takes the normal neb:chunk_request recovery, which sends the ordinary packet.
     * <p>
     * What the coding needs is read here, the coding runs on {@link #coder()}, and the frame is sent back on the
     * event loop ({@link #chunkCoded}); everything written meanwhile waits behind it. True when the chunk was taken:
     * {@code source} is then released or sent as it is once the coding is done.
     */
    private boolean encodeChunk(ByteBuf source, ByteBuf packetBody, ChannelPromise promise) {
        if (transitioning || packetBody.readableBytes() <= 8) return false;
        if (codecPaused) {
            if (System.nanoTime() - codecPausedUntil < 0) { uncodedWhileSlow++; return false; }
            codecPaused = false;
        }
        int start = packetBody.readerIndex(), x = packetBody.getInt(start), z = packetBody.getInt(start + 4);
        final byte[] snapshot = chunkBody(packetBody);
        long hash = snapshotHash(snapshot);
        long position = ((long) z << 32) | (x & 0xffffffffL);
        boolean retry = retryPlain.remove(position);
        if (!retry && suppressed.contains(hash)) return false;
        if (references.size() >= 4096 && !references.containsKey(position)) return false;
        var support = net.solecraft.networkcompression.chunkcodec.ChunkCodecSupport.get();
        if (support == null) return false;
        int minY = world.getMinY();
        // What the client holds of this chunk, if anything: the parts of the server's copy it may be coded against.
        byte[] baselineBody = null;
        long use = 0;
        if (baselineOffered && !retry && world.dimension() == net.minecraft.world.level.Level.OVERWORLD && clientHas(position)) {
            var baseline = predictedChunk.apply(minY, position);
            byte[] theirs = baseline == null ? null : clientTerrain.get(position);
            if (baseline != null && theirs == null) {
                // The client vouched for the whole region: with the same digest it holds the same block terrain.
                var check = verified(regionOfChunk(x, z));
                if (check != null) theirs = vouched(check, x, z, baseline.fingerprint());
            }
            if (theirs != null) {
                // Only parts the client holds identically may be referred to; a wrong one forces a second, full send.
                use = net.solecraft.networkcompression.chunkcodec.ChunkCodecSupport.trusted(baseline.fingerprint(), theirs);
                baselineBody = baseline.body();
                differingSections += 24 - Long.bitCount(use & 0xffffffL);
            }
        }
        // Leaves that differ only in their distance to a log look alike, so they do not count against the client's terrain.
        ChunkJob job = new ChunkJob(x, z, position, world, snapshot, hash, minY, baselineBody, use, acceptPredictedShare,
            trim != null && baselineBody != null ? leafStates.get() : null, source, packetBody, promise);
        chunkInFlight = true;
        try {
            java.util.concurrent.CompletableFuture.supplyAsync(() -> code(support, job), coder()).whenComplete((coded, failure) -> {
                if (context.executor().inEventLoop()) chunkCoded(job, coded, failure);
                else context.executor().execute(() -> chunkCoded(job, coded, failure));
            });
        } catch (java.util.concurrent.RejectedExecutionException stopping) {
            chunkInFlight = false;
            return false;
        }
        return true;
    }
    /** Codes a chunk; any thread. Reads nothing but the job. */
    private static Coded code(ChunkCodecSupport support, ChunkJob job) {
        long started = System.nanoTime();
        byte[] encoded = null, body = job.snapshot();
        long bodyHash = job.hash();
        double acceptedShare = -1;
        boolean usedBaseline = false;
        if (job.baseline() != null && job.use() != 0) {
            if (job.acceptShare() < 1) {
                // Close enough: the client keeps the terrain it generated, block entities and light included, and
                // the server sends only where the client's copy differs from its own (usually nothing).
                double share = ChunkCodecSupport.identicalBlockShare(job.snapshot(), job.baseline(), job.alike());
                if (share >= job.acceptShare()) {
                    try { encoded = support.encodeWithBaseline(job.baseline(), job.minY(), job.baseline(), job.use()); }
                    catch (RuntimeException failure) { encoded = null; }
                    if (encoded != null) {
                        body = job.baseline();
                        bodyHash = snapshotHash(body);
                        acceptedShare = share;
                        usedBaseline = true;
                    }
                }
            }
            if (encoded == null) {
                try { encoded = support.encodeWithBaseline(job.snapshot(), job.minY(), job.baseline(), job.use()); }
                catch (RuntimeException failure) { encoded = null; }
                usedBaseline = encoded != null;
            }
        }
        if (encoded == null) {
            try { encoded = support.encode(job.snapshot(), job.hash(), job.minY()); }
            catch (RuntimeException failure) { encoded = null; }
        }
        return new Coded(encoded, usedBaseline, body, bodyHash, acceptedShare, System.nanoTime() - started);
    }
    /** Event loop: sends a coded chunk (or the chunk as it is), then what waited behind it. */
    private void chunkCoded(ChunkJob job, Coded coded, Throwable failure) {
        chunkInFlight = false;
        if (closed) {
            job.source().release();
            job.promise().tryFailure(new ClosedChannelException());
            replayBehind();
            return;
        }
        try {
            if (coded != null) codingTook(coded.nanos());
            if (failure != null || coded == null || coded.encoded() == null) {
                enqueue(context, "minecraft:level_chunk_with_light", job.packetBody(), job.source(), job.promise());
            } else {
                job.source().release();
                sendCoded(job, coded);
            }
        } catch (RuntimeException unexpected) { fail(unexpected); }
        replayBehind();
    }
    /** A chunk took this long to code: when that is too long, the next ones go uncoded for a while. */
    private void codingTook(long nanos) {
        slowestCodingNanos = Math.max(slowestCodingNanos, nanos);
        if (nanos < slowCodingNanos) return;
        boolean starting = !codecPaused;
        codecPaused = true;
        codecPausedUntil = System.nanoTime() + CODEC_PAUSE_NANOS;
        if (!starting) return;
        slowCodingPauses++;
        console(String.format(Locale.ROOT, "coding a chunk took %.1f s, so this server is short of CPU; chunks are sent "
            + "without the terrain codec for the next %d s", nanos / 1e9, TimeUnit.NANOSECONDS.toSeconds(CODEC_PAUSE_NANOS)));
        networkLog("neb_codec_paused", true, out -> {
            out.addProperty("coding_ms", nanos / 1_000_000.0);
            out.addProperty("pause_ms", TimeUnit.NANOSECONDS.toMillis(CODEC_PAUSE_NANOS));
        });
    }
    private void sendCoded(ChunkJob job, Coded coded) {
        int x = job.x(), z = job.z();
        long position = job.position();
        byte[] encoded = coded.encoded(), snapshot = job.snapshot();
        if (coded.usedBaseline()) { baselineChunks++; baselineEncodedBytes += encoded.length; }
        else { plainCodedChunks++; plainCodedBytes += encoded.length; }
        if (coded.acceptedShare() >= 0) {
            acceptedChunks++; acceptedDifferingShare += 1 - coded.acceptedShare();
            // The client holds this chunk's own light, so later light differences are taken from it.
            if (lightState != null) lightState.chunk(position, coded.body());
        }
        final int sentLength = encoded.length; final boolean sentBaseline = coded.usedBaseline();
        final long sentHash = coded.bodyHash(); final double sentShare = coded.acceptedShare();
        FriendlyByteBuf frame = new FriendlyByteBuf(Unpooled.buffer(encoded.length + 32));
        byte[] bytes;
        try {
            // Zigzag coordinates, half the content hash (the client checks the rebuilt body against it) and
            // the minimum build height in sections.
            frame.writeVarInt((x << 1) ^ (x >> 31)); frame.writeVarInt((z << 1) ^ (z >> 31));
            frame.writeInt((int) (sentHash >>> 32));
            frame.writeByte(job.minY() >> 4);
            frame.writeBytes(encoded);
            bytes = new byte[frame.readableBytes()]; frame.readBytes(bytes);
        } finally { frame.release(); }
        // A predicted chunk the client cannot rebuild is recovered with the exact one (neb:chunk_request).
        references.put(position, new Reference(job.world(), sentHash, sentBaseline)); // lets neb:chunk_request recover it
        if (implicitCache) remember(sentHash);
        inlineFramesSent++;
        enqueue("neb:chunk_v2", bytes, job.promise());
        codecChunks++; codecOriginalBytes += snapshot.length; codecEncodedBytes += encoded.length;
        publishTransport();
        if (options.chunkDetails()) networkLog("chunk_codec", false, out -> {
            out.addProperty("chunk_x", x); out.addProperty("chunk_z", z); out.addProperty("hash", Long.toUnsignedString(sentHash, 16));
            out.addProperty("body_bytes", snapshot.length); out.addProperty("encoded_bytes", sentLength); out.addProperty("baseline", sentBaseline);
            if (sentShare >= 0) out.addProperty("accepted_identical_share", sentShare);
            out.addProperty("coding_ms", coded.nanos() / 1_000_000.0);
        });
    }
    /** Writes what waited behind a coded chunk, in order, until the next chunk to code (if any) takes over again. */
    private void replayBehind() {
        boolean wrote = false;
        while (!chunkInFlight && !behindChunk.isEmpty()) {
            Behind next = behindChunk.removeFirst();
            if (closed) {
                io.netty.util.ReferenceCountUtil.release(next.message());
                next.promise().tryFailure(new ClosedChannelException());
                continue;
            }
            boolean nested = releasingChunks;
            releasingChunks = next.released();
            try { write(context, next.message(), next.promise()); wrote = true; }
            catch (Exception failure) {
                io.netty.util.ReferenceCountUtil.release(next.message());
                next.promise().tryFailure(failure);
                fail(failure);
            } finally { releasingChunks = nested; }
        }
        if (wrote && !closed) context.flush();
    }
    /** Whether this outbound message is a keep-alive. */
    private boolean isKeepAlive(Object message) {
        if (!(message instanceof ByteBuf bytes) || reconfiguring) return false;
        try { return "minecraft:keep_alive".equals(outboundTypes.get(VarInt.read(bytes.duplicate()))); }
        catch (RuntimeException unreadable) { return false; }
    }
    /** The seed of the baseline world, or null when there is none. */
    private java.util.function.Supplier<Long> baselineSeed = () -> {
        var baselineWorld = net.solecraft.networkcompression.baseline.BaselineWorld.get();
        return baselineWorld == null ? null : baselineWorld.seed();
    };
    void baselineSeed(java.util.function.Supplier<Long> seed) { baselineSeed = seed; }
    private void sendBaselineHello() {
        if (!baselineOffered) return;
        Long seed = baselineSeed.get();
        if (seed == null) return;
        // The client needs the usual send distance: during a join or teleport the server sends less for a while.
        int distance = Math.max(2, listener.player.level().getWorld().getSendViewDistance());
        sendPayload("neb:baseline_hello", out -> {
            out.writeLong(seed); out.writeBoolean(true); out.writeVarInt(distance);
            out.writeByte(net.solecraft.networkcompression.baseline.RandomPrecision.flags());
        });
        startJoinWait();
    }
    private void remember(long hash) {
        if (announced.add(hash) && announced.size() > MAX_ANNOUNCED) announced.removeFirstLong();
    }
    /** Regions this client wants generated, most urgent first. */
    public long[] wantedRegions() { return wantedRegions; }
    /** Whether the client has reported its own terrain for this chunk. */
    public boolean hasClientTerrain(int chunkX, int chunkZ) { return clientHas(((long) chunkZ << 32) | (chunkX & 0xffffffffL)); }
    private boolean clientHas(long position) {
        return clientTerrain.containsKey(position) || clientChecks.containsKey(regionOfChunk((int) position, (int) (position >> 32)));
    }
    /** The client's fingerprint of a chunk of a verified region: the server's, but for the parts told per chunk. */
    private static byte[] vouched(BaselineReport.Check check, int chunkX, int chunkZ, byte[] ours) {
        byte[] theirs = ours.clone();
        int side = net.solecraft.networkcompression.baseline.BaselineWorld.REGION;
        int slot = Math.floorMod(chunkZ, side) * side + Math.floorMod(chunkX, side);
        System.arraycopy(check.parts(), slot * ChunkCodecSupport.CHECKED_BY_CHUNK, theirs, 0, ChunkCodecSupport.CHECKED_BY_CHUNK);
        return theirs;
    }
    /**
     * The client's check of a region once its digest agrees with the server's own, or null. A different digest
     * is disputed: the client then reports that region's chunks one by one.
     */
    private BaselineReport.Check verified(long region) {
        BaselineReport.Check check = clientChecks.get(region);
        if (check == null) return null;
        Long ours = serverDigest.apply(region);
        if (ours == null) return null;
        if (ours == check.digest()) return check;
        clientChecks.remove(region);
        if (disputed.add(region)) {
            regionsDisputed++;
            // After the packet being written now, if any.
            context.executor().execute(() -> {
                if (closed || !disputed.contains(region)) return;
                sendPayload("neb:baseline_dispute", out -> { out.writeInt((int) region); out.writeInt((int) (region >> 32)); });
            });
        }
        return null;
    }
    private void baselineReport(net.solecraft.networkcompression.chunkcodec.BaselineReport report) {
        if (report.wanted() != null) {
            wantedRegions = report.wanted();
            var held = new HashSet<Long>();
            for (long region : report.held()) held.add(region);
            heldRegions = held;
            clientTerrain.keySet().removeIf(chunk -> !held.contains(regionOfChunk((int) (long) chunk, (int) (chunk >> 32))));
            clientChecks.keySet().retainAll(held);
            disputed.retainAll(held);
            readServerTerrain(report.held());
        }
        for (var check : report.checks()) {
            if (!heldRegions.contains(check.region())) continue;
            disputed.remove(check.region());
            clientChecks.put(check.region(), check);
            verified(check.region()); // disputes at once when the server already has the region
        }
        for (var chunk : report.chunks()) {
            long position = ((long) chunk.z() << 32) | (chunk.x() & 0xffffffffL);
            if (heldRegions.contains(regionOfChunk(chunk.x(), chunk.z()))
                && (clientTerrain.size() < MAX_CLIENT_CHUNKS || clientTerrain.containsKey(position))) clientTerrain.put(position, chunk.fingerprint());
        }
    }
    /** The server's own copies of what the client holds, read from disk where there are any. */
    private static void readServerTerrain(long[] regions) {
        var baseline = net.solecraft.networkcompression.baseline.BaselineWorld.get();
        if (baseline != null) baseline.read(regions);
    }
    private static long regionOfChunk(int chunkX, int chunkZ) {
        return net.solecraft.networkcompression.baseline.BaselineWorld.regionKey(
            net.solecraft.networkcompression.baseline.BaselineWorld.regionOf(chunkX), net.solecraft.networkcompression.baseline.BaselineWorld.regionOf(chunkZ));
    }
    public static long snapshotHash(byte[] bytes) {
        try { return ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(bytes)).getLong(); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
    private void flushPending() {
        if (flushTask != null) { flushTask.cancel(false); flushTask = null; }
        if (pending.isEmpty()) return;
        List<Outbound> batch = new ArrayList<>(pending); pending.clear(); pendingBytes = 0;
        FriendlyByteBuf raw = new FriendlyByteBuf(Unpooled.buffer());
        try {
            for (Outbound frame : batch) {
                byte[] delta = fieldsSelected && frame.type().equals("minecraft:entity_position_sync")
                    ? entitySyncCodec.encodeRepeat(frame.body()) : null;
                if (delta != null) {
                    int before = raw.writerIndex();
                    raw.writeVarInt(3); raw.writeVarInt(0); raw.writeVarInt(delta.length); raw.writeBytes(delta);
                    entityDeltaFrames++;
                    fieldInputBytesAvoided += indexedFrameSize(frame.type(), frame.body().length) - (raw.writerIndex() - before);
                } else {
                    index.write(raw, frame.type()); raw.writeVarInt(frame.body().length); raw.writeBytes(frame.body());
                }
            }
            byte[] bytes = new byte[raw.readableBytes()]; raw.readBytes(bytes);
            recordPacket("aggregate_raw", "s2c", fieldsSelected ? "neb:aggregate_fields_v1" : "neb:aggregate", Unpooled.wrappedBuffer(bytes));
            byte[] encoded = bytes.length >= 32 ? compression.compress(bytes) : bytes;
            ChannelPromise combined = context.newPromise();
            combined.addListener(result -> {
                for (Outbound frame : batch) {
                    if (result.isSuccess()) frame.promise().trySuccess(); else frame.promise().tryFailure(result.cause());
                }
            });
            writePayloadDirect(aggregateChannel(), out -> {
                out.writeBoolean(bytes.length >= 32);
                if (bytes.length >= 32) out.writeVarInt(bytes.length);
                out.writeBytes(encoded);
            }, combined, true);
            batches++; aggregateRaw += bytes.length; aggregateBytes += encoded.length;
        } catch (RuntimeException failure) {
            batch.forEach(frame -> frame.promise().tryFailure(failure)); fail(failure);
        } finally { raw.release(); }
    }
    @Override public void channelRead(ChannelHandlerContext ctx, Object message) throws Exception {
        if (message instanceof ServerboundConfigurationAcknowledgedPacket) {
            // A fresh game listener and PlayerJoinEvent follow configuration. Retire
            // this stream so the next login can negotiate independent Zstd contexts.
            enabled = false;
            flushPending();
            cleanup();
            ctx.fireChannelRead(message);
            if (ctx.pipeline().get(NAME) == this) ctx.pipeline().remove(this);
            return;
        }
        if (!(message instanceof ServerboundCustomPayloadPacket packet) || !(packet.payload() instanceof DiscardedPayload payload)
            || !payload.type().id().getNamespace().equals("neb")) { ctx.fireChannelRead(message); return; }
        String type = payload.type().id().toString();
        FriendlyByteBuf data = new FriendlyByteBuf(Unpooled.wrappedBuffer(payload.data()));
        try {
            long now = System.nanoTime();
            if (now - window >= 1_000_000_000L) { window = now; controls = 0; requests = 0; receivedBytes = 0; }
            if (++controls > 1024 || (receivedBytes += data.readableBytes()) > 4 * 1024 * 1024L) throw new DecoderException("NEB input budget exceeded");
            if (type.equals(HELLO)) {
                if (negotiated) return;
                int version = data.readVarInt();
                if (version != 1 && !(version == 2 && compactOffered) && !(version == 3 && fieldsOffered)) {
                    networkLog("neb_handshake_rejected", false, out -> { out.addProperty("reason", "incompatible_version"); out.addProperty("version", version); });
                    return;
                }
                if (data.readLong() != nonce || !data.readBoolean() || data.isReadable()) {
                    networkLog("neb_handshake_rejected", false, out -> out.addProperty("reason", "invalid_reply")); return;
                }
                compression = new NebCompression(); negotiated = true; compactSelected = version >= 2; fieldsSelected = version == 3;
                networkLog("neb_handshake_accepted", true, out -> {
                    out.addProperty("awaiting", "manifest_and_ack"); out.addProperty("protocol", version);
                    out.addProperty("compact_headers", compactSelected); out.addProperty("aggregate_channel", aggregateChannel());
                    out.addProperty("field_codec", fieldsSelected);
                });
                sendPayload("neb:dictionary_sync", out -> out.writeVarInt(0));
                sendPayload("neb:index_sync", out -> {
                    out.writeVarInt(NebIndex.PAYLOADS.size());
                    for (String channel : NebIndex.PAYLOADS) out.writeIdentifier(Identifier.parse(channel));
                    out.writeUtf(serverId);
                });
            } else if (negotiated && type.equals("neb:ack")) {
                requireEnd(data); boolean wasEnabled = enabled; enabled = true;
                if (!wasEnabled) {
                    everEnabled = true;
                    publishTransport();
                    console("compression active (protocol " + selectedProtocol()
                        + (compactSelected ? ", compact headers" : "") + (fieldsSelected ? ", field codec" : "")
                        + (inlineFrames ? ", inline frames" : "") + (chunkCodec ? ", chunk codec" : "")
                        + (bloom != null ? ", terrain cache manifest received" : ", no terrain cache manifest yet")
                        + (earlyCapable && initialWaitStarted != 0
                            ? String.format(Locale.ROOT, ", terrain held %.1f s", (System.nanoTime() - initialWaitStarted) / 1e9) : "")
                        + ")");
                    networkLog("neb_enabled", true, out -> {
                        out.addProperty("cache_filter_present", bloom != null); out.addProperty("compression", "zstd"); out.addProperty("batch_wait_ms", options.batchWaitMillis());
                        out.addProperty("protocol", selectedProtocol()); out.addProperty("compact_headers", compactSelected);
                        out.addProperty("field_codec", fieldsSelected);
                        out.addProperty("inline_frames", inlineFrames);
                        out.addProperty("chunk_codec", chunkCodec);
                        out.addProperty("aggregate_channel", aggregateChannel());
                        out.addProperty("early_transport_capable", earlyCapable);
                        out.addProperty("initial_terrain_queued_packets", initialTerrain.size());
                        var checkpoint = NetworkLoggingService.wireSnapshot(listener.connection.channel);
                        out.addProperty("wire_checkpoint_available", checkpoint != null);
                        if (checkpoint != null) {
                            out.addProperty("framed_game_tx_bytes_at_activation", checkpoint.txBytes());
                            out.addProperty("framed_game_rx_bytes_at_activation", checkpoint.rxBytes());
                        }
                    });
                    sendBaselineHello();
                    if (earlyCapable) {
                        releaseInitialTerrain("transport_ready");
                        context.flush();
                    }
                }
            } else if (negotiated && type.equals("neb:chunk_cache_manifest")) {
                int size = data.readVarInt();
                if (size < 6 || size > 24576 || size != data.readableBytes()) throw new DecoderException("Invalid NEB manifest size");
                byte[] bytes = new byte[size]; data.readBytes(bytes); bloom = readBloom(bytes);
                announced.clear(); // a refreshed manifest already holds every hash the client still has
                networkLog("cache_manifest", false, out -> {
                    out.addProperty("filter_bytes", size); out.addProperty("estimated_false_positive_probability", bloom.expectedFpp());
                });
            } else if (enabled && type.equals("neb:chunk_cache_update")) {
                int count = data.readVarInt();
                if (count < 0 || count > 128 || data.readableBytes() != count * 8) throw new DecoderException("Invalid cache update batch");
                for (int i = 0; i < count; i++) {
                    remember(data.readLong());
                }
                announcedHashes += count;
            } else if (enabled && (type.equals(AGGREGATE) || type.equals(COMPACT_AGGREGATE))) {
                if (!type.equals(aggregateChannel())) throw new DecoderException("Aggregate envelope differs from negotiated protocol");
                decodeAggregate(data);
                inboundBatches++;
            } else if (type.equals(COMPACT_AGGREGATE)) {
                throw new DecoderException("Compact aggregate before negotiation/ACK");
            } else if (negotiated && baselineOffered && type.equals("neb:baseline_ready")) {
                // Also before the transport is active: a rejoining client reports what it kept, so that the
                // first chunks can already be compared with it.
                byte[] bytes = new byte[data.readableBytes()]; data.readBytes(bytes);
                baselineReport(net.solecraft.networkcompression.chunkcodec.BaselineReport.read(bytes));
                releaseReadyChunks();
            } else if (enabled && lightState != null && type.equals("neb:light_request")) {
                int x = data.readInt(), z = data.readInt(); requireEnd(data); resendForLight(x, z);
            } else if (enabled && type.equals("neb:chunk_request")) {
                if (++requests > 256) throw new DecoderException("NEB cache miss budget exceeded");
                int x = data.readInt(), z = data.readInt(); requireEnd(data); recover(x, z);
            } else if (enabled && type.equals("neb:stat_query")) {
                requireEnd(data); if (now - lastStats > 500_000_000L) { sendStats(now); lastStats = now; }
            }
        } catch (IOException | RuntimeException | LinkageError failure) { fail(failure); }
        finally { data.release(); }
    }
    private String aggregateChannel() { return compactSelected ? COMPACT_AGGREGATE : AGGREGATE; }
    private int selectedProtocol() { return fieldsSelected ? 3 : compactSelected ? 2 : 1; }
    private int indexedFrameSize(String type, int bodyLength) {
        FriendlyByteBuf header = new FriendlyByteBuf(Unpooled.buffer());
        try { index.write(header, type); header.writeVarInt(bodyLength); return header.readableBytes() + bodyLength; }
        finally { header.release(); }
    }
    public static BloomFilter<Long> readBloom(byte[] bytes) throws IOException {
        if (bytes.length < 6 || bytes.length > 24576) throw new IOException("Invalid Bloom filter size");
        DataInputStream header = new DataInputStream(new ByteArrayInputStream(bytes));
        int strategy = header.readUnsignedByte(), functions = header.readUnsignedByte(), longs = header.readInt();
        if (strategy > 1 || functions < 1 || functions > 16 || longs < 1 || longs > 3071 || bytes.length != 6 + longs * 8)
            throw new IOException("Invalid Bloom filter header");
        return BloomFilter.readFrom(new ByteArrayInputStream(bytes), Funnels.longFunnel());
    }
    private void decodeAggregate(FriendlyByteBuf data) {
        int baked = data.readableBytes();
        boolean compressed = data.readBoolean();
        int length = compressed ? data.readVarInt() : data.readableBytes();
        if (length < 1 || length > MAX_C2S_RAW) throw new DecoderException("NEB C2S raw frame exceeds 16 KiB");
        byte[] bytes = new byte[data.readableBytes()]; data.readBytes(bytes);
        byte[] body = compressed ? compression.decompress(bytes, length) : bytes;
        recordPacket("aggregate_raw", "c2s", fieldsSelected ? "neb:aggregate_fields_v1" : "neb:aggregate", Unpooled.wrappedBuffer(body));
        inboundRaw += body.length; inboundBaked += baked;
        FriendlyByteBuf raw = new FriendlyByteBuf(Unpooled.wrappedBuffer(body));
        try {
            int count = 0;
            List<Packet<?>> packets = new ArrayList<>();
            while (raw.isReadable()) {
                if (++count > 512) throw new DecoderException("Too many NEB sub-packets");
                String type;
                int expectedSize = -1;
                boolean movement = false;
                if (raw.getUnsignedByte(raw.readerIndex()) == 3) {
                    if (!fieldsSelected) throw new DecoderException("Field frame without protocol 3 negotiation");
                    if (raw.readVarInt() != 3) throw new DecoderException("Invalid field frame namespace");
                    int kind = raw.readVarInt();
                    if (kind == 1) { type = "minecraft:keep_alive"; expectedSize = Long.BYTES; }
                    else if (kind == 2) { type = "minecraft:client_tick_end"; expectedSize = 0; }
                    else if (kind == MoveCodec.FIELD_KIND && moves != null) { type = null; movement = true; }
                    else throw new DecoderException("Unsupported C2S field frame");
                } else type = index.read(raw);
                int size = raw.readVarInt();
                if (size < 0 || size > raw.readableBytes()) throw new DecoderException("Truncated NEB sub-packet");
                if (expectedSize >= 0 && size != expectedSize) throw new DecoderException("Invalid C2S field frame size");
                ByteBuf content;
                if (movement) {
                    byte[] coded = new byte[size]; raw.readBytes(coded);
                    MoveCodec.Move move = moves.decode(coded);
                    type = "minecraft:" + (move.position() ? move.rotation() ? "move_player_pos_rot" : "move_player_pos"
                        : move.rotation() ? "move_player_rot" : "move_player_status_only");
                    content = Unpooled.wrappedBuffer(move.body());
                    size = move.body().length;
                } else {
                    content = raw.readSlice(size);
                }
                if (type.startsWith("neb:")) throw new DecoderException("Nested NEB control message");
                FriendlyByteBuf framed = new FriendlyByteBuf(Unpooled.buffer(size + 512));
                try {
                    if (inboundIds.containsKey(type)) framed.writeVarInt(inboundIds.get(type));
                    else { framed.writeVarInt(inboundIds.get("minecraft:custom_payload")); framed.writeIdentifier(Identifier.parse(type)); }
                    framed.writeBytes(content, size);
                    PacketDecoder<?> decoder = listener.connection.channel.pipeline().get(PacketDecoder.class);
                    if (decoder == null) throw new DecoderException("NEB inbound decoder unavailable");
                    Packet<?> packet = protocolInfo(decoder).codec().decode(framed);
                    requireEnd(framed);
                    if (packet.isTerminal()) throw new DecoderException("Terminal packets must use their normal frame");
                    packets.add(packet);
                } finally { framed.release(); }
            }
            for (Packet<?> packet : packets) context.fireChannelRead(packet);
        } finally { raw.release(); }
    }
    private void recover(int x, int z) {
        long pos = ((long) z << 32) | (x & 0xffffffffL);
        Reference reference = references.remove(pos);
        if (reference == null) {
            networkLog("cache_miss_ignored", false, out -> {
                out.addProperty("chunk_x", x); out.addProperty("chunk_z", z); out.addProperty("reason", "not_offered_or_already_recovered");
            });
            return;
        }
        announced.remove(reference.hash());
        if (reference.predicted()) {
            // Its own terrain did not match after all: the compact coding without it still works.
            retryPlain.add(pos);
            rebuildFailures++;
        } else {
            suppressed.add(reference.hash());
            while (suppressed.size() > 4096) suppressed.remove(suppressed.iterator().next());
        }
        misses++;
        publishTransport();
        networkLog("cache_recovery_scheduled", false, out -> {
            out.addProperty("chunk_x", x); out.addProperty("chunk_z", z); out.addProperty("hash", Long.toUnsignedString(reference.hash(), 16));
        });
        listener.player.level().getServer().execute(() -> {
            if (listener.player.level() != reference.world()) { recoveryResult(x, z, "skipped_world_changed"); return; }
            if (!io.papermc.paper.FeatureHooks.isChunkSent(listener.player, pos)) { recoveryResult(x, z, "skipped_outside_sent_view"); return; }
            var chunk = reference.world().getChunkIfLoaded(x, z);
            if (chunk != null) {
                listener.send(new ClientboundLevelChunkWithLightPacket(chunk, reference.world().getLightEngine(), null, null, true));
                recoveryResult(x, z, "chunk_queued");
            } else recoveryResult(x, z, "skipped_chunk_unloaded");
        });
    }
    private void recoveryResult(int x, int z, String result) {
        try {
            context.executor().execute(() -> {
                if (!closed) networkLog("cache_recovery_result", false, out -> {
                    out.addProperty("chunk_x", x); out.addProperty("chunk_z", z); out.addProperty("result", result);
                });
            });
        } catch (java.util.concurrent.RejectedExecutionException shuttingDown) {
            // Optional logging must not interrupt a server task when Netty is shutting down.
        }
    }
    private static void requireEnd(FriendlyByteBuf data) { if (data.isReadable()) throw new DecoderException("Trailing NEB bytes"); }
    @FunctionalInterface private interface PayloadWriter { void write(FriendlyByteBuf out); }
    private void sendPayload(String channel, PayloadWriter writer) {
        FriendlyByteBuf buffer = new FriendlyByteBuf(Unpooled.buffer());
        try {
            writer.write(buffer); byte[] bytes = new byte[buffer.readableBytes()]; buffer.readBytes(bytes);
            listener.connection.send(new ClientboundCustomPayloadPacket(new DiscardedPayload(Identifier.parse(channel), bytes)));
        } finally { buffer.release(); }
    }
    private void writePayloadDirect(String channel, PayloadWriter writer, ChannelPromise promise, boolean alreadyCompressed) {
        FriendlyByteBuf packet = new FriendlyByteBuf(Unpooled.buffer());
        try {
            int customId = outboundTypes.entrySet().stream().filter(entry -> entry.getValue().equals("minecraft:custom_payload")).findFirst().orElseThrow().getKey();
            packet.writeVarInt(customId); packet.writeIdentifier(Identifier.parse(channel)); writer.write(packet);
            ChannelHandlerContext compressor = context.pipeline().context("compress");
            if (alreadyCompressed && compressor != null) {
                // Zstd output is already compressed. Vanilla's zero prefix denotes an uncompressed outer frame.
                FriendlyByteBuf outer = new FriendlyByteBuf(Unpooled.buffer(packet.readableBytes() + 1));
                outer.writeVarInt(0); outer.writeBytes(packet); packet.release();
                compressor.write(outer, promise);
            } else context.write(packet, promise);
        } catch (RuntimeException failure) { if (packet.refCnt() > 0) packet.release(); throw failure; }
    }
    private void sendStats(long now) {
        double seconds = Math.max(.001, (now - lastStats) / 1_000_000_000.0);
        long[] totals = {inboundBaked, inboundRaw, aggregateBytes, aggregateRaw + avoidedBytes};
        double[] rates = new double[4];
        for (int i = 0; i < rates.length; i++) { rates[i] = (totals[i] - statsSamples[i]) / seconds; statsSamples[i] = totals[i]; }
        // These counters cover NEB-managed flow, not the NIC or vanilla bypass traffic.
        sendPayload("neb:stat_resp", out -> {
            out.writeVarLong(inboundBaked); out.writeVarLong(inboundRaw); out.writeVarLong(aggregateBytes); out.writeVarLong(aggregateRaw + avoidedBytes);
            for (double rate : rates) out.writeDouble(rate);
            for (int i = 0; i < 3; i++) out.writeVarInt(0);
            out.writeVarLong(hits); out.writeVarLong(full); out.writeVarLong(avoidedBytes); out.writeVarLong(0); out.writeVarLong(0);
        });
    }
    private void fail(Throwable failure) {
        networkLog("neb_error", true, out -> {
            out.addProperty("error", failure.getClass().getSimpleName());
            String message = String.valueOf(failure.getMessage());
            out.addProperty("reason", message.substring(0, Math.min(256, message.length())));
        });
        LOGGER.warn("[neb-paper] {} connection closed: {}", listener.player.getScoreboardName(), failure.toString());
        context.close();
    }
    public void close() {
        Channel channel = listener.connection.channel;
        if (channel == null) return;
        channel.eventLoop().execute(() -> {
            if (context == null || context.pipeline().get(NAME) != this) return;
            // A stateful client must reconnect when its negotiated server adapter goes away.
            if (negotiated) context.close();
            cleanup();
            if (context.pipeline().get(NAME) == this) context.pipeline().remove(this);
        });
    }
    private void recordPacket(String view, String direction, String type, ByteBuf bytes) {
        try {
            PacketRecording.capture(context.channel(), options.recording(), view, direction, type, bytes);
        } finally {
            if (view.equals("aggregate_raw")) bytes.release();
        }
    }
    private void cleanup() {
        if (closed) return;
        logSummary("neb_closed");
        if (lightState != null) console("light: " + lightFrames + " updates sent as differences in " + lightBatches + " batches, "
            + lightVanillaBytes / 1000 + " KB as " + lightFrameBytes / 1000 + " KB before stream compression"
            + (lightRequests > 0 ? ", " + lightRequests + " chunks resent" : ""));
        if (partial != null) {
            long[] asked = partial.asked();
            console("underground later: " + partialChunks + " chunks sent without it first; sent whole again "
                + asked[0] + " near the player, " + asked[1] + " from the client's own terrain, " + asked[2] + " after waiting; "
                + partial.size() + " still partial");
        }
        if (baselineOffered) {
            console("baseline: " + baselineChunks + " chunks coded against the client's own terrain"
                + (baselineChunks > 0 ? " (avg " + baselineEncodedBytes / baselineChunks + " B)" : "")
                + ", " + plainCodedChunks + " coded without it"
                + (plainCodedChunks > 0 ? " (avg " + plainCodedBytes / plainCodedChunks + " B)" : "")
                + ", " + differingSections + " sections differed on the client"
                + (acceptPredictedShare < 1 ? ", " + acceptedChunks + " sent as the client's own terrain (at least "
                    + percent(acceptPredictedShare) + " of blocks identical"
                    + (acceptedChunks > 0 ? ", avg " + percent(acceptedDifferingShare / acceptedChunks) + " left different" : "") + ")" : "")
                + ", " + rebuildFailures + " could not be rebuilt and were sent again"
                + (chunkHold != null ? ", " + chunkHold.released + " waited for it and " + chunkHold.timedOut + " stopped waiting" : "")
                + (chunkHold != null && joinWaitNanos > 0 ? ", " + waited(ChunkHold.JOIN) + " at join" : "")
                + (chunkHold != null && teleportWaitNanos > 0 ? ", " + waited(ChunkHold.TELEPORT) + " after " + teleportWaits
                    + (teleportWaits == 1 ? " teleport" : " teleports") + (chunkHold.waitsByKind[ChunkHold.TELEPORT] > 0
                    ? String.format(Locale.ROOT, " (avg wait %.1f s)", chunkHold.nanosByKind[ChunkHold.TELEPORT] / 1e9
                        / chunkHold.waitsByKind[ChunkHold.TELEPORT]) : "") : "")
                + ", client held " + heldRegions.size() + " regions at the end, " + regionsDisputed + " regions disputed");
        }
        if (trim != null) {
            console("unseen detail left out: the velocity of " + trim.syncs + " entity position syncs, " + trim.movesLeftOut + " of "
                + trim.moves + " entity moves (below 1/" + 4096 / EntityTrim.STEP + " block)"
                + (leaves != null ? ", " + leafUpdatesLeftOut + " leaf distance changes" : ""));
        }
        if (slowCodingPauses > 0) {
            console(String.format(Locale.ROOT, "chunk coding was slow (up to %.1f s per chunk): %d chunks were sent without the "
                + "terrain codec during %d pauses", slowestCodingNanos / 1e9, uncodedWhileSlow, slowCodingPauses));
        }
        closed = true; enabled = false;
        if (initialTerrainTimeout != null) initialTerrainTimeout.cancel(false);
        while (!initialTerrain.isEmpty()) {
            HeldPacket held = initialTerrain.removeFirst();
            held.bytes().release(); held.promise().tryFailure(new ClosedChannelException());
        }
        initialTerrainBytes = 0;
        if (holdTask != null) holdTask.cancel(false);
        if (paceTask != null) paceTask.cancel(false);
        if (lightTask != null) lightTask.cancel(false);
        if (blockTask != null) blockTask.cancel(false);
        if (partialTask != null) partialTask.cancel(false);
        if (blocks != null) blocks.clear();
        if (pacer != null) pacer.clear();
        if (chunkHold != null) for (HeldPacket held : chunkHold.takeAll()) {
            held.bytes().release(); held.promise().tryFailure(new ClosedChannelException());
        }
        // A chunk still being coded is released when its coding ends (closed by then).
        while (!behindChunk.isEmpty()) {
            Behind behind = behindChunk.removeFirst();
            io.netty.util.ReferenceCountUtil.release(behind.message()); behind.promise().tryFailure(new ClosedChannelException());
        }
        if (flushTask != null) flushTask.cancel(false);
        if (logTask != null) logTask.cancel(false);
        pending.forEach(frame -> frame.promise().tryFailure(new ClosedChannelException())); pending.clear(); references.clear(); suppressed.clear(); bloom = null; announced.clear();
        entitySyncCodec.clear();
        if (compression != null) compression.close();
        publishTransport();
    }
    @Override public void channelInactive(ChannelHandlerContext ctx) throws Exception { cleanup(); super.channelInactive(ctx); }
    @Override public void handlerRemoved(ChannelHandlerContext ctx) { cleanup(); }

    private void logTick() {
        if (closed) return;
        long now = System.nanoTime();
        if (!enabled && !waitingNotice && now - createdAt >= 10_000_000_000L) {
            waitingNotice = true;
            console(negotiated ? "no compressed transport after 10 s: handshake done but the client never confirmed (ACK)"
                : "no compressed transport after 10 s (vanilla client or an old mod); this player's traffic stays uncompressed");
            networkLog("neb_waiting_for_client", true, out -> out.addProperty("awaiting", negotiated ? "ack" : "compatible_handshake"));
        }
        if (options.diagnostics() && enabled && now - lastNetworkSummary >= options.summarySeconds() * 1_000_000_000L)
            logSummary("neb_summary");
        publishTransport();
    }
    private static String dimension(ServerLevel level) {
        return level.dimension() == null ? "unknown" : level.dimension().identifier().toString();
    }
    private void networkLog(String action, boolean important, Consumer<JsonObject> details) {
        if (!options.diagnostics()) return;
        long now = System.nanoTime();
        if (now - detailWindow >= 10_000_000_000L) { detailWindow = now; detailRecords = 0; }
        if (!important && ++detailRecords > 20) { omittedDetails++; return; }
        JsonObject out = new JsonObject();
        out.addProperty("action", action);
        out.addProperty("player", listener.player.getScoreboardName());
        out.addProperty("uuid", listener.player.getUUID().toString());
        out.addProperty("connection", Long.toUnsignedString(nonce, 16));
        out.addProperty("channel_id", listener.connection.channel.id().asLongText());
        out.addProperty("dimension", dimension(world)); out.addProperty("enabled", enabled);
        if (omittedDetails > 0) out.addProperty("rate_limited_network_details", omittedDetails);
        details.accept(out);
        options.debugLog().write("player-network", out);
        omittedDetails = 0;
    }
    /** Fresh event-loop-owned snapshot; counts include ordinary and bundled chunk packets. */
    JsonObject chunkDiagnostics() {
        JsonObject out = new JsonObject(), reasons = new JsonObject();
        for (FullChunkReason reason : FullChunkReason.values()) reasons.addProperty(reason.key(), fullChunkReasons.getOrDefault(reason, 0L));
        out.addProperty("chunk_packets_seen", chunkPacketsSeen); out.addProperty("chunk_full_total", fullChunkPackets);
        out.addProperty("total_normalized", totalNormalized); out.add("chunk_full_reasons", reasons);
        out.addProperty("pending_references", references.size()); out.addProperty("offered_references", references.size());
        out.addProperty("reference_tracking", "offered chunks retained for miss recovery; no success ACK expected");
        out.addProperty("early_transport_capable", earlyCapable);
        out.addProperty("initial_terrain_waiting_packets", initialTerrain.size());
        out.addProperty("initial_terrain_waiting_bytes", initialTerrainBytes);
        out.addProperty("initial_terrain_held_packets", initialHeldPackets);
        out.addProperty("initial_terrain_wait_ms", initialWaitNanos / 1_000_000.0);
        return out;
    }
    private void logSummary(String action) {
        long now = System.nanoTime();
        double seconds = Math.max(.001, (now - lastNetworkSummary) / 1_000_000_000.0);
        long[] totals = {hits, full, misses, aggregateBytes, inboundBaked, avoidedBytes, announcedHashes,
            chunkPacketsSeen, fullChunkPackets, totalNormalized};
        long[] delta = new long[totals.length];
        for (int i = 0; i < totals.length; i++) { delta[i] = totals[i] - summarySamples[i]; summarySamples[i] = totals[i]; }
        JsonObject chunks = chunkDiagnostics(), intervalReasons = new JsonObject();
        for (FullChunkReason reason : FullChunkReason.values()) {
            long count = fullChunkReasons.getOrDefault(reason, 0L);
            intervalReasons.addProperty(reason.key(), count - reasonSamples[reason.ordinal()]);
            reasonSamples[reason.ordinal()] = count;
        }
        lastNetworkSummary = now;
        networkLog(action, true, out -> {
            out.addProperty("session_seconds", Math.max(0, now - createdAt) / 1_000_000_000L);
            out.addProperty("interval_seconds", seconds);
            out.addProperty("refs", hits); out.addProperty("full", full); out.addProperty("misses", misses);
            out.addProperty("interval_refs", delta[0]); out.addProperty("interval_full", delta[1]); out.addProperty("interval_misses", delta[2]);
            out.addProperty("tx_aggregate_body_bytes", aggregateBytes); out.addProperty("rx_aggregate_body_bytes", inboundBaked);
            out.addProperty("aggregate_channel", aggregateChannel()); out.addProperty("compact_headers", compactSelected);
            out.addProperty("protocol", selectedProtocol()); out.addProperty("field_codec", fieldsSelected);
            out.addProperty("entity_delta_frames", entityDeltaFrames);
            out.addProperty("inline_frames", inlineFrames);
            out.addProperty("inline_frames_sent", inlineFramesSent);
            out.addProperty("field_codec_input_bytes_avoided", fieldInputBytesAvoided);
            out.addProperty("tx_aggregate_input_bytes_before_fields", aggregateRaw + fieldInputBytesAvoided);
            out.addProperty("tx_aggregate_input_bytes", aggregateRaw);
            out.addProperty("field_codec_counter_scope", "raw aggregate input bytes, not saved wire bytes");
            out.addProperty("tx_aggregate_packets", batches); out.addProperty("rx_aggregate_packets", inboundBatches);
            out.addProperty("aggregate_identifier_bytes_avoided", compactSelected ? IDENTIFIER_BYTES_SAVED * (batches + inboundBatches) : 0);
            out.addProperty("tx_aggregate_body_Bps", delta[3] / seconds); out.addProperty("rx_aggregate_body_Bps", delta[4] / seconds);
            out.addProperty("avoided_chunk_body_bytes", avoidedBytes); out.addProperty("announced_new_hashes", announcedHashes);
            out.addProperty("interval_avoided_chunk_body_bytes", delta[5]); out.addProperty("interval_announced_new_hashes", delta[6]);
            out.addProperty("queued_packets", pending.size());
            chunks.entrySet().forEach(entry -> out.add(entry.getKey(), entry.getValue()));
            out.addProperty("interval_chunk_packets_seen", delta[7]); out.addProperty("interval_chunk_full_total", delta[8]);
            out.addProperty("interval_normalized", delta[9]);
            out.add("interval_chunk_full_reasons", intervalReasons);
            out.addProperty("measurement", "NEB aggregate bodies; excludes ordinary packets and TCP/IP");
        });
    }
}
