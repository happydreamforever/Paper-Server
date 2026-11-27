package net.solecraft.networkcompression.baseline;

import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.logging.Logger;
import ca.spottedleaf.concurrentutil.util.Priority;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.ChunkEntitySlices;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkTaskScheduler;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder;
import io.netty.buffer.Unpooled;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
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
 * generated in the stages the client uses (the block of the region and its ring to CARVERS, then FEATURES on
 * it, then FULL on the inner 8x8), with features in the client's row-major order wherever the order can show, because vanilla
 * generation is only repeatable for a fixed order of features. A region starts from an empty world and its
 * chunks are dropped afterwards, so it depends on nothing but the seed and its own place. Only the regions
 * clients ask for are generated, asynchronously, one region at a time, behind the real world's own chunks.
 * <p>
 * Because a region always comes out the same, it can be kept on disk ({@link PredictionStore}) and read
 * instead of generated, and pre-generation can write it into the real world ({@link Pregeneration}).
 */
public final class BaselineWorld {
    public static final int REGION = 8;
    private static final Executor GENERATION = ForkJoinPool.commonPool();
    private static final int MIN_KEPT = 32, MAX_KEPT = 256, KEPT_PER_PLAYER = 20, MAX_QUEUE = 128;
    /** Chunks around a region that are decorated with it, so that what grows across its border is there. */
    private static final int RING = 1;
    /** Chunks of a region and its ring along one side. */
    private static final int SIDE = REGION + 2 * RING;
    /** Features write into the eight chunks around their own: chunks this far apart share nothing. */
    private static final int APART = 3;
    /** Paper unloads some chunks per call. Calls made per tick, and ticks after which chunks still loaded are left. */
    private static final int CLEAR_CALLS = 32, CLEAR_TICKS = 40;
    private static final int EXTRACT_PER_TICK = 8;
    private static final String NAME = "neb_baseline";
    private static volatile BaselineWorld instance;

    private final Plugin plugin;
    private final Logger log;
    private final long seed;
    private final boolean structures;
    private final World world;
    private final ServerLevel level;
    private final int minSection;
    private final int sections;
    private final PredictionStore store;
    private final Map<Long, Region> ready = new LinkedHashMap<>(16, 0.75f, true);
    private final ArrayDeque<Long> queue = new ArrayDeque<>();
    private final Set<Long> queued = new HashSet<>();
    private final Set<Long> loading = new HashSet<>();
    /** Regions to be generated for pre-generation, in the order asked, after everything players wait for. */
    private final Map<Long, Export> exports = new LinkedHashMap<>();
    private boolean running;
    private int kept = MIN_KEPT;
    private boolean unclearedLogged;
    private long generated, generatedNanos, loaded, loadedNanos;

    /** One generated region: per chunk (row-major in the region) its packet body, as a client receives it. */
    private static final class Region {
        final byte[][] bodies = new byte[REGION * REGION][];
        final byte[][] fingerprints = new byte[REGION * REGION][];
        /** Computed when first asked for; guarded by the world. */
        Long digest;

        static Region of(byte[][] bodies) {
            Region region = new Region();
            for (int i = 0; i < bodies.length; i++) {
                region.bodies[i] = bodies[i];
                region.fingerprints[i] = ChunkCodecSupport.fingerprint(bodies[i]);
            }
            return region;
        }
    }

    public static BaselineWorld get() { return instance; }

    /** One chunk of a generated region as it can be saved into another world of the same seed. */
    record Saved(int x, int z, SerializableChunkData chunk, CompoundTag entities) {}

    /** A generated region's chunks, and the parts of its trees that lie outside it. */
    record Exported(List<Saved> chunks, List<TreeJoin.Placed> trees) {}

    private record Export(TreeJoin join, CompletableFuture<Exported> result) {}

    /** Drops the world without saving: its chunks are throwaway and saving them delays server stop. */
    public static void shutdown() {
        BaselineWorld current = instance;
        instance = null;
        if (current != null) {
            try { Bukkit.unloadWorld(current.world, false); } catch (RuntimeException ignored) { }
            if (current.store != null) current.store.close();
        }
    }

    public static long regionKey(int regionX, int regionZ) { return ((long) regionZ << 32) | (regionX & 0xffffffffL); }

    public static int regionOf(int chunk) { return Math.floorDiv(chunk, REGION); }

    /** Must be called on the main thread. The baseline world folder is wiped on every start. */
    public static BaselineWorld create(Plugin plugin, long seed, boolean structures, long storeBytes) {
        File folder = new File(Bukkit.getWorldContainer(), NAME);
        if (folder.exists()) deleteTree(folder);
        seedFromMainWorld(plugin, folder);
        World world = new WorldCreator(NAME).seed(seed).environment(World.Environment.NORMAL)
            .type(org.bukkit.WorldType.NORMAL).generateStructures(structures).createWorld();
        if (world == null) throw new IllegalStateException("Could not create the baseline world");
        world.setAutoSave(false);
        BaselineWorld created = new BaselineWorld(plugin, seed, structures, world, openStore(plugin, seed, structures, storeBytes));
        instance = created;
        // Creating a world loads chunks around its spawn; no region may start from those.
        synchronized (created) { created.running = true; }
        created.clear(0);
        return created;
    }

    public static boolean isBaselineWorld(World world) { return world.getName().equals(NAME); }

    /** The disk copies of this seed's regions, or null when none are to be kept or the folder cannot be used. */
    private static PredictionStore openStore(Plugin plugin, long seed, boolean structures, long limitBytes) {
        if (limitBytes <= 0) return null;
        String identity = identity(seed, structures, Bukkit.getMinecraftVersion(), RandomPrecision.flags());
        try {
            PredictionStore store = PredictionStore.open(plugin.getDataFolder().toPath().resolve("prediction"), identity,
                limitBytes, plugin.getLogger());
            plugin.getLogger().info("Terrain copies: " + store.regions() + " regions (" + store.bytes() / 1_000_000
                + " MB) in plugins/" + plugin.getName() + "/prediction/" + identity);
            return store;
        } catch (java.io.IOException | RuntimeException failure) {
            plugin.getLogger().warning("Terrain copies cannot be kept on disk: " + failure);
            return null;
        }
    }

    /** Names everything a region's content depends on: copies under another name belong to other terrain. */
    static String identity(long seed, boolean structures, String minecraftVersion, int randomFlags) {
        try {
            var sha = java.security.MessageDigest.getInstance("SHA-256");
            String all = ChunkCodecSupport.baselineGenerator() + "|" + seed + "|" + structures + "|" + minecraftVersion + "|" + randomFlags;
            return java.util.HexFormat.of().formatHex(sha.digest(all.getBytes(java.nio.charset.StandardCharsets.UTF_8)), 0, 8);
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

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

    private BaselineWorld(Plugin plugin, long seed, boolean structures, World world, PredictionStore store) {
        this.plugin = plugin; this.log = plugin.getLogger(); this.seed = seed; this.world = world; this.store = store;
        this.structures = structures;
        this.level = ((CraftWorld) world).getHandle();
        this.minSection = level.getMinSectionY();
        this.sections = level.getSectionsCount();
    }

    public long seed() { return seed; }

    public int minY() { return level.getMinY(); }

    /** A baseline chunk: its packet body and the value the client reports when it holds the same. */
    public record Chunk(byte[] body, byte[] fingerprint) {}

    /** The baseline chunk, or null when its region is not at hand yet (it is read or queued). */
    public synchronized Chunk chunk(int chunkX, int chunkZ) {
        int rx = regionOf(chunkX), rz = regionOf(chunkZ);
        Region region = ready.get(regionKey(rx, rz));
        if (region == null) { enqueue(rx, rz); return null; }
        int slot = slot(chunkX, chunkZ);
        return region.bodies[slot] == null ? null : new Chunk(region.bodies[slot], region.fingerprints[slot]);
    }

    public synchronized boolean isReady(int rx, int rz) { return ready.containsKey(regionKey(rx, rz)); }

    /** {@link ChunkCodecSupport#regionDigest} of a region at hand, or null (nothing is read or generated). */
    public synchronized Long digest(long key) {
        Region region = ready.get(key);
        if (region == null) return null;
        if (region.digest == null) region.digest = ChunkCodecSupport.regionDigest(region.fingerprints);
        return region.digest;
    }

    public synchronized void enqueue(int rx, int rz) {
        long key = regionKey(rx, rz);
        if (ready.containsKey(key) || queued.contains(key) || load(key) || queue.size() >= MAX_QUEUE) return;
        queued.add(key); queue.add(key);
        if (!running) startNext();
    }

    /** Keeps enough finished regions for this many players using prediction. */
    public synchronized void players(int count) { kept = Math.max(MIN_KEPT, Math.min(MAX_KEPT, 12 + KEPT_PER_PLAYER * count)); }

    /**
     * Replaces the waiting regions with exactly these (most urgent first): a moving player must never wait behind
     * regions it has already left. A region that is being generated finishes first. Regions with a copy on disk
     * are read at once.
     */
    public synchronized void want(List<long[]> regions) {
        queue.clear(); queued.clear();
        for (long[] region : regions) {
            if (queue.size() >= MAX_QUEUE) break;
            int rx = (int) region[0], rz = (int) region[1];
            long key = regionKey(rx, rz);
            if (queued.contains(key)) continue;
            if (ready.containsKey(key)) { ready.get(key); continue; } // keep it recent
            if (load(key)) continue;
            queued.add(key); queue.add(key);
        }
        if (!running) startNext();
    }

    /** Reads the copies of these regions into memory, where there are any; nothing is generated. */
    public synchronized void read(long[] regions) {
        for (long key : regions) if (!ready.containsKey(key)) load(key);
    }

    /** {@link #read} for the regions within {@code reach} chunks of this chunk, as when a player is about to see them. */
    public void readAround(int chunkX, int chunkZ, int reach) {
        read(Pregeneration.regions(chunkX - reach, chunkZ - reach, chunkX + reach, chunkZ + reach)
            .stream().mapToLong(Long::longValue).toArray()); // nearest first
    }

    /** Starts reading a region from disk, or reports that it is being read already; false when there is no copy. */
    private boolean load(long key) {
        if (loading.contains(key)) return true;
        if (store == null || !store.has(key)) return false;
        loading.add(key);
        long started = System.nanoTime();
        store.load(key).thenApplyAsync(bodies -> bodies == null ? null : Region.of(bodies), GENERATION).whenComplete((region, failure) -> {
            synchronized (this) {
                loading.remove(key);
                if (region != null) {
                    keep(key, region);
                    loaded++; loadedNanos += System.nanoTime() - started;
                } else if (failure != null) log.warning("Could not read a terrain copy: " + failure);
            }
        });
        return true;
    }

    private void keep(long key, Region region) {
        ready.put(key, region);
        while (ready.size() > kept) { var it = ready.keySet().iterator(); it.next(); it.remove(); }
    }

    /**
     * Generates a region, from an empty world like any other, and hands out its chunks in the form they are saved
     * in. Main thread; the future completes on the main thread.
     */
    synchronized CompletableFuture<Exported> export(long key, TreeJoin join) {
        Export export = exports.computeIfAbsent(key, ignored -> new Export(join, new CompletableFuture<>()));
        if (!running) startNext();
        return export.result();
    }

    /** What the copies of this seed's terrain are kept under. */
    String identity() { return identity(seed, structures, Bukkit.getMinecraftVersion(), RandomPrecision.flags()); }

    /** Forgets the regions asked for pre-generation that have not started. */
    synchronized void cancelExports() { exports.clear(); }

    PredictionStore store() { return store; }

    ServerLevel level() { return level; }

    World world() { return world; }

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
            + (generated == 0 ? "" : " avg " + generatedNanos / generated / 1_000_000 + " ms/region")
            + (store == null ? "" : "; read from disk=" + loaded
                + (loaded == 0 ? "" : " avg " + loadedNanos / loaded / 1_000_000 + " ms/region")
                + ", copies=" + store.regions() + " regions " + store.bytes() / 1_000_000 + " MB" + (store.isFull() ? " (full)" : ""));
    }

    private void startNext() {
        Long key = queue.poll();
        // Players first; pre-generation uses the time left over.
        if (key == null) key = exports.isEmpty() ? null : exports.keySet().iterator().next();
        if (key == null) { running = false; return; }
        running = true;
        boolean asked = queued.remove(key);
        // The region that was just finished may have been asked for again meanwhile.
        if (ready.containsKey(key) && !exports.containsKey(key)) { startNext(); return; }
        generate(key, asked ? Priority.LOW : Priority.LOWER);
    }

    private void generate(long key, Priority priority) {
        int rx = (int) key, rz = (int) (key >> 32);
        long started = System.nanoTime();
        Region region = new Region();
        ChunkTaskScheduler source = ((ChunkSystemServerLevel) level).moonrise$getChunkTaskScheduler();
        int x0 = rx * REGION, z0 = rz * REGION;
        // Noise, surface and carvers of a chunk depend on nothing generated here, so all of them may run at once.
        var terrain = new ArrayList<CompletableFuture<?>>();
        for (int z = z0 - RING; z < z0 + REGION + RING; z++) for (int x = x0 - RING; x < x0 + REGION + RING; x++) {
            terrain.add(step(CompletableFuture.completedFuture(null), source, priority, x, z, ChunkStatus.CARVERS, null));
        }
        CompletableFuture<?> carved = all(terrain);
        // Features of chunks near each other must run in the client's order, row by row; a chunk waits for the
        // one before it in its row and for the last of the row above that it shares anything with.
        var decorated = new CompletableFuture<?>[SIDE][SIDE];
        for (int j = 0; j < SIDE; j++) {
            for (int i = 0; i < SIDE; i++) {
                CompletableFuture<?> before = i > 0 ? decorated[j][i - 1] : carved;
                if (j > 0) before = CompletableFuture.allOf(before, decorated[j - 1][Math.min(SIDE - 1, i + APART - 1)]);
                decorated[j][i] = step(before, source, priority, x0 - RING + i, z0 - RING + j, ChunkStatus.FEATURES, null);
            }
        }
        var full = new ArrayList<CompletableFuture<?>>();
        for (int z = z0; z < z0 + REGION; z++) for (int x = x0; x < x0 + REGION; x++) {
            full.add(step(decorated[SIDE - 1][SIDE - 1], source, priority, x, z, ChunkStatus.FULL, null));
        }
        // Serialize only once every inner chunk is complete, as the client does, so the light matches.
        CompletableFuture<?> lit = all(full);
        var bodies = new ArrayList<CompletableFuture<?>>();
        for (int z = z0; z < z0 + REGION; z++) {
            for (int x = x0; x < x0 + REGION; x++) {
                int slot = (z - z0) * REGION + (x - x0);
                bodies.add(step(lit, source, priority, x, z, ChunkStatus.FULL, chunk -> {
                    region.bodies[slot] = ChunkCodecSupport.get().canonical(serialize(level, chunk));
                    region.fingerprints[slot] = ChunkCodecSupport.fingerprint(region.bodies[slot]);
                }));
            }
        }
        all(bodies).whenComplete((ok, failure) -> Bukkit.getScheduler().runTask(plugin, () -> finish(key, region, started, failure)));
    }

    /** Main thread, while the region's chunks are still loaded. */
    private void finish(long key, Region region, long started, Throwable failure) {
        if (instance != this) return;
        Export export;
        synchronized (this) {
            export = exports.remove(key);
            if (failure == null) {
                keep(key, region);
                generated++; generatedNanos += System.nanoTime() - started;
                if (store != null) store.save(key, region.bodies);
            } else log.warning("Baseline region " + (int) key + "," + (int) (key >> 32) + " failed: " + failure);
        }
        if (export == null) clear(0);
        else if (failure != null) {
            export.result().completeExceptionally(failure);
            clear(0);
        } else extract(key, new ArrayList<>(REGION * REGION), export);
    }

    /**
     * Takes the region's chunks in saved form, a few per tick so the server keeps its pace. They stay loaded
     * meanwhile, because nothing unloads in this world before {@link #clear}. Main thread.
     */
    private void extract(long key, List<Saved> saved, Export export) {
        if (instance != this) return;
        var holders = ((ChunkSystemServerLevel) level).moonrise$getChunkTaskScheduler().chunkHolderManager;
        try {
            for (int taken = 0; taken < EXTRACT_PER_TICK && saved.size() < REGION * REGION; taken++) {
                int x = (int) key * REGION + saved.size() % REGION, z = (int) (key >> 32) * REGION + saved.size() / REGION;
                NewChunkHolder holder = holders.getChunkHolder(x, z);
                ChunkAccess chunk = holder == null ? null : holder.getCurrentChunk();
                if (chunk instanceof ImposterProtoChunk imposter) chunk = imposter.getWrapped();
                if (!(chunk instanceof LevelChunk full)) throw new IllegalStateException("chunk " + x + "," + z + " is no longer loaded");
                ChunkEntitySlices entities = holder.getEntityChunk();
                saved.add(new Saved(x, z, SerializableChunkData.copyOf(level, full), entities == null ? null : entities.save()));
            }
        } catch (RuntimeException | LinkageError problem) {
            export.result().completeExceptionally(problem);
            clear(0);
            return;
        }
        if (saved.size() < REGION * REGION) {
            Bukkit.getScheduler().runTaskLater(plugin, () -> extract(key, saved, export), 1L);
            return;
        }
        List<TreeJoin.Placed> trees;
        try { trees = export.join().spill(trees(key, export.join()), (int) key * REGION * 16, (int) (key >> 32) * REGION * 16); }
        catch (RuntimeException | LinkageError problem) {
            export.result().completeExceptionally(problem);
            clear(0);
            return;
        }
        // Cleared first: completing may ask for the next region at once.
        clear(0);
        export.result().complete(new Exported(saved, trees));
    }

    /** The logs and natural leaves of a region and its ring, while they are still loaded. Main thread. */
    private it.unimi.dsi.fastutil.longs.Long2ObjectMap<net.minecraft.world.level.block.state.BlockState> trees(long key, TreeJoin join) {
        var trees = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<net.minecraft.world.level.block.state.BlockState>();
        var holders = ((ChunkSystemServerLevel) level).moonrise$getChunkTaskScheduler().chunkHolderManager;
        int x0 = (int) key * REGION - RING, z0 = (int) (key >> 32) * REGION - RING;
        for (int z = z0; z < z0 + SIDE; z++) {
            for (int x = x0; x < x0 + SIDE; x++) {
                NewChunkHolder holder = holders.getChunkHolder(x, z);
                ChunkAccess chunk = holder == null ? null : holder.getCurrentChunk();
                if (chunk == null) throw new IllegalStateException("chunk " + x + "," + z + " is no longer loaded");
                var parts = chunk.getSections();
                for (int s = 0; s < parts.length; s++) {
                    if (!parts[s].maybeHas(join::concerns)) continue;
                    int base = (minSection + s) * 16;
                    for (int at = 0; at < 4096; at++) {
                        var state = parts[s].getBlockState(at & 15, at >> 8, at >> 4 & 15);
                        if (join.concerns(state)) {
                            trees.put(net.minecraft.core.BlockPos.asLong(x * 16 + (at & 15), base + (at >> 8), z * 16 + (at >> 4 & 15)), state);
                        }
                    }
                }
            }
        }
        return trees;
    }

    private static CompletableFuture<?> all(List<CompletableFuture<?>> steps) {
        return CompletableFuture.allOf(steps.toArray(CompletableFuture<?>[]::new));
    }

    /**
     * Unloads every chunk of the baseline world without saving it, then starts the next region. A chunk kept
     * from an earlier region would depend on when a side unloads and reloads it, which the two sides cannot do
     * alike. It also keeps this world from growing: a world that does not save never unloads chunks by itself.
     * Main thread.
     */
    private void clear(int tick) {
        if (instance != this) return;
        var chunks = ((ChunkSystemServerLevel) level).moonrise$getChunkTaskScheduler().chunkHolderManager;
        if (chunks.size() > 0) {
            for (org.bukkit.entity.Entity entity : world.getEntities()) entity.remove();
            for (NewChunkHolder holder : chunks.getChunkHolders()) discard(holder.getCurrentChunk());
            for (int call = 0, before = 0; call < CLEAR_CALLS && chunks.size() > 0 && chunks.size() != before; call++) {
                before = chunks.size();
                chunks.processUnloads();
            }
        }
        if (chunks.size() > 0 && tick < CLEAR_TICKS) {
            Bukkit.getScheduler().runTaskLater(plugin, () -> clear(tick + 1), 1L);
            return;
        }
        synchronized (this) {
            if (chunks.size() > 0 && !unclearedLogged) {
                unclearedLogged = true;
                log.warning(chunks.size() + " chunks of the baseline world stay loaded (held by another plugin?); "
                    + "terrain near them may be predicted less well");
            }
            startNext();
        }
    }

    /** Marks a chunk so that unloading it writes nothing. */
    private static void discard(ChunkAccess chunk) {
        if (chunk == null) return;
        if (chunk instanceof ImposterProtoChunk imposter) chunk = imposter.getWrapped();
        if (chunk instanceof LevelChunk full) full.mustNotSave = true;
        chunk.tryMarkSaved();
    }

    private interface Extract { void accept(ChunkAccess chunk); }

    /**
     * Brings a chunk to {@code status} after {@code previous}, then runs {@code then} on it. Requested below the
     * priority of the real world's chunks, so that comparing terrain never makes the world itself appear later.
     */
    private static CompletableFuture<?> step(CompletableFuture<?> previous, ChunkTaskScheduler source, Priority priority,
                                             int x, int z, ChunkStatus status, Extract then) {
        // The scheduler hands the request to the thread that owns the chunk by itself; it never blocks here.
        return previous.thenComposeAsync(ignored -> {
            var arrived = new CompletableFuture<ChunkAccess>();
            source.scheduleChunkLoad(x, z, status, true, priority, arrived::complete);
            return arrived.thenAcceptAsync(chunk -> {
                if (chunk == null) throw new IllegalStateException("chunk " + x + "," + z + " unavailable at " + status);
                if (then != null) then.accept(chunk);
            }, GENERATION);
        }, GENERATION);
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
