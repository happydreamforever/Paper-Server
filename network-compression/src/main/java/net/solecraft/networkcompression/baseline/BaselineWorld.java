package net.solecraft.networkcompression.baseline;

import java.io.File;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.logging.Logger;
import io.netty.buffer.Unpooled;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.solecraft.networkcompression.chunkcodec.ChunkCodecSupport;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.plugin.Plugin;

/**
 * A second overworld with the real world's seed, used only to be compared with: its terrain is what
 * a phone's own vanilla generation produces, so a chunk can be sent as its differences from this one.
 * <p>
 * Regions are 8x8 chunks on a grid fixed by the protocol (region r covers chunks 8r..8r+7). Each region is
 * generated in the stages the client uses (a 10x10 block to CARVERS, then FEATURES one chunk at a time in
 * row-major order, then FULL on the inner 8x8), because vanilla generation is only repeatable for a fixed
 * order of features. Only the regions clients ask for are generated, asynchronously, one region at a time.
 */
public final class BaselineWorld {
    public static final int REGION = 8;
    private static final Executor GENERATION = ForkJoinPool.commonPool();
    private static final int MIN_KEPT = 32, MAX_KEPT = 256, KEPT_PER_PLAYER = 20, MAX_QUEUE = 128;
    private static final String NAME = "neb_baseline";
    private static volatile BaselineWorld instance;

    private final Plugin plugin;
    private final Logger log;
    private final long seed;
    private final World world;
    private final ServerLevel level;
    private final int minSection;
    private final int sections;
    private final Map<Long, Region> ready = new LinkedHashMap<>(16, 0.75f, true);
    private final ArrayDeque<Long> queue = new ArrayDeque<>();
    private final Set<Long> queued = new HashSet<>();
    private boolean running;
    private int kept = MIN_KEPT;
    private long generated, generatedNanos;

    /** One generated region: per chunk (row-major in the region) its packet body, as a client receives it. */
    private static final class Region {
        final byte[][] bodies = new byte[REGION * REGION][];
        final byte[][] fingerprints = new byte[REGION * REGION][];
    }

    public static BaselineWorld get() { return instance; }

    /** Drops the world without saving: its chunks are throwaway and saving them delays server stop. */
    public static void shutdown() {
        BaselineWorld current = instance;
        instance = null;
        if (current != null) {
            try { Bukkit.unloadWorld(current.world, false); } catch (RuntimeException ignored) { }
        }
    }

    public static long regionKey(int regionX, int regionZ) { return ((long) regionZ << 32) | (regionX & 0xffffffffL); }

    public static int regionOf(int chunk) { return Math.floorDiv(chunk, REGION); }

    /** Must be called on the main thread. The baseline world folder is wiped on every start. */
    public static BaselineWorld create(Plugin plugin, long seed, boolean structures) {
        File folder = new File(Bukkit.getWorldContainer(), NAME);
        if (folder.exists()) deleteTree(folder);
        seedFromMainWorld(plugin, folder);
        World world = new WorldCreator(NAME).seed(seed).environment(World.Environment.NORMAL)
            .type(org.bukkit.WorldType.NORMAL).generateStructures(structures).createWorld();
        if (world == null) throw new IllegalStateException("Could not create the baseline world");
        world.setAutoSave(false);
        BaselineWorld created = new BaselineWorld(plugin, seed, world);
        instance = created;
        return created;
    }

    public static boolean isBaselineWorld(World world) { return world.getName().equals(NAME); }

    /**
     * An initialized level.dat makes the server skip its spawn search, which can block the main thread for
     * minutes on a slow machine; it also gives the baseline the real world's seed and generator settings.
     */
    private static void seedFromMainWorld(Plugin plugin, File folder) {
        try {
            File source = new File(Bukkit.getWorlds().get(0).getWorldFolder(), "level.dat");
            if (!source.isFile()) return;
            java.nio.file.Files.createDirectories(folder.toPath());
            java.nio.file.Files.copy(source.toPath(), new File(folder, "level.dat").toPath());
        } catch (java.io.IOException | RuntimeException failure) {
            plugin.getLogger().warning("Baseline world will select its own spawn (slow): " + failure);
            deleteTree(folder);
        }
    }

    private BaselineWorld(Plugin plugin, long seed, World world) {
        this.plugin = plugin; this.log = plugin.getLogger(); this.seed = seed; this.world = world;
        this.level = ((CraftWorld) world).getHandle();
        this.minSection = level.getMinSectionY();
        this.sections = level.getSectionsCount();
    }

    public long seed() { return seed; }

    public int minY() { return level.getMinY(); }

    /** A baseline chunk: its packet body and the value the client reports when it holds the same. */
    public record Chunk(byte[] body, byte[] fingerprint) {}

    /** The baseline chunk, or null when its region is not generated yet (it is queued). */
    public synchronized Chunk chunk(int chunkX, int chunkZ) {
        int rx = regionOf(chunkX), rz = regionOf(chunkZ);
        Region region = ready.get(regionKey(rx, rz));
        if (region == null) { enqueue(rx, rz); return null; }
        int slot = slot(chunkX, chunkZ);
        return region.bodies[slot] == null ? null : new Chunk(region.bodies[slot], region.fingerprints[slot]);
    }

    public synchronized boolean isReady(int rx, int rz) { return ready.containsKey(regionKey(rx, rz)); }

    public synchronized void enqueue(int rx, int rz) {
        long key = regionKey(rx, rz);
        if (ready.containsKey(key) || queued.contains(key) || queue.size() >= MAX_QUEUE) return;
        queued.add(key); queue.add(key);
        if (!running) startNext();
    }

    /** Keeps enough finished regions for this many players using prediction. */
    public synchronized void players(int count) { kept = Math.max(MIN_KEPT, Math.min(MAX_KEPT, 12 + KEPT_PER_PLAYER * count)); }

    /**
     * Replaces the waiting regions with exactly these (most urgent first): a moving player must never wait behind
     * regions it has already left. A region that is being generated finishes first.
     */
    public synchronized void want(java.util.List<long[]> regions) {
        queue.clear(); queued.clear();
        for (long[] region : regions) {
            if (queue.size() >= MAX_QUEUE) break;
            int rx = (int) region[0], rz = (int) region[1];
            long key = regionKey(rx, rz);
            if (queued.contains(key)) continue;
            if (ready.containsKey(key)) { ready.get(key); continue; } // keep it recent
            queued.add(key); queue.add(key);
        }
        if (!running) startNext();
    }

    /** Regions a client may have generated at once, and how far beyond its view distance (in chunks) they may lie. */
    private static final int MAX_ASKED = 24, ASKED_REACH = 24;

    /**
     * The part of a client's request that is honoured: the first regions whose centre lies near the player.
     * A client chooses what is generated, but must not make the server generate terrain anywhere it likes.
     */
    public static long[] nearby(long[] asked, int chunkX, int chunkZ, int viewDistance) {
        int reach = Math.max(2, viewDistance) + ASKED_REACH;
        return java.util.Arrays.stream(asked).filter(key -> Math.abs((long) (int) key * REGION + REGION / 2 - chunkX) <= reach
            && Math.abs((long) (int) (key >> 32) * REGION + REGION / 2 - chunkZ) <= reach).limit(MAX_ASKED).toArray();
    }

    /** Index of a chunk inside its region. */
    private static int slot(int chunkX, int chunkZ) { return Math.floorMod(chunkZ, REGION) * REGION + Math.floorMod(chunkX, REGION); }


    public synchronized String status() {
        return "baseline regions ready=" + ready.size() + " queued=" + queue.size() + " generated=" + generated
            + (generated == 0 ? "" : " avg " + generatedNanos / generated / 1_000_000 + " ms/region");
    }

    private void startNext() {
        Long key = queue.poll();
        if (key == null) { running = false; return; }
        running = true;
        queued.remove(key);
        // The region that was just finished may have been asked for again meanwhile.
        if (ready.containsKey(key)) { startNext(); return; }
        int rx = (int) (long) key, rz = (int) (key >> 32);
        long started = System.nanoTime();
        Region region = new Region();
        ServerChunkCache source = level.getChunkSource();
        int x0 = rx * REGION, z0 = rz * REGION;
        // Noise, surface and carvers of a chunk depend on nothing generated here, so all of them may run at
        // once; features write into their neighbours and must follow the client's order, one chunk at a time.
        var terrain = new java.util.ArrayList<CompletableFuture<?>>();
        for (int z = z0 - 1; z <= z0 + REGION; z++) for (int x = x0 - 1; x <= x0 + REGION; x++) {
            terrain.add(step(CompletableFuture.completedFuture(null), source, x, z, ChunkStatus.CARVERS, null));
        }
        CompletableFuture<?> chain = CompletableFuture.allOf(terrain.toArray(CompletableFuture<?>[]::new));
        for (int z = z0 - 1; z <= z0 + REGION; z++) for (int x = x0 - 1; x <= x0 + REGION; x++) chain = step(chain, source, x, z, ChunkStatus.FEATURES, null);
        for (int z = z0; z < z0 + REGION; z++) for (int x = x0; x < x0 + REGION; x++) chain = step(chain, source, x, z, ChunkStatus.FULL, null);
        // Serialize only once every inner chunk is complete, as the client does, so the light matches.
        for (int z = z0; z < z0 + REGION; z++) {
            for (int x = x0; x < x0 + REGION; x++) {
                int slot = (z - z0) * REGION + (x - x0);
                chain = step(chain, source, x, z, ChunkStatus.FULL, chunk -> {
                    region.bodies[slot] = ChunkCodecSupport.get().canonical(serialize(level, chunk));
                    region.fingerprints[slot] = ChunkCodecSupport.fingerprint(region.bodies[slot]);
                });
            }
        }
        chain.whenComplete((ok, failure) -> Bukkit.getScheduler().runTask(plugin, () -> {
            synchronized (this) {
                if (failure == null) {
                    ready.put(key, region);
                    generated++; generatedNanos += System.nanoTime() - started;
                    while (ready.size() > kept) { var it = ready.keySet().iterator(); it.next(); it.remove(); }
                } else log.warning("Baseline region " + rx + "," + rz + " failed: " + failure);
                startNext();
            }
        }));
    }

    private interface Extract { void accept(ChunkAccess chunk); }

    private static CompletableFuture<?> step(CompletableFuture<?> previous, ServerChunkCache source, int x, int z, ChunkStatus status, Extract then) {
        // getChunkFuture() blocks when called on the server thread (it drains the main-thread task queue until
        // the chunk is ready). Off-thread it queues the work and returns immediately, so keep both the request
        // and the section extraction on the async executor to avoid freezing ticks during region generation.
        return previous.thenComposeAsync(ignored -> source.getChunkFuture(x, z, status, true).thenAcceptAsync(result -> {
            ChunkAccess chunk = result.orElse(null);
            if (chunk == null) throw new IllegalStateException("chunk " + x + "," + z + " unavailable at " + status);
            if (then != null) then.accept(chunk);
        }, GENERATION), GENERATION);
    }

    /** The body of the chunk-with-light packet after its coordinates, exactly as sent to players. */
    private static byte[] serialize(ServerLevel level, ChunkAccess access) {
        LevelChunk chunk = access instanceof ImposterProtoChunk imposter ? imposter.getWrapped() : (LevelChunk) access;
        var packet = new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), null, null, false);
        RegistryFriendlyByteBuf buffer = new RegistryFriendlyByteBuf(Unpooled.buffer(), level.registryAccess());
        try {
            ClientboundLevelChunkWithLightPacket.STREAM_CODEC.encode(buffer, packet);
            buffer.skipBytes(8);
            byte[] body = new byte[buffer.readableBytes()];
            buffer.readBytes(body);
            return body;
        } finally { buffer.release(); }
    }

    private static void deleteTree(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteTree(child);
        file.delete();
    }
}
