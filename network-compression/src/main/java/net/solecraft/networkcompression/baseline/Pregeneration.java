package net.solecraft.networkcompression.baseline;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ForkJoinPool;
import java.util.function.Consumer;
import ca.spottedleaf.concurrentutil.util.Priority;
import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.plugin.Plugin;

/**
 * Writes baseline regions into the real world before anyone goes there. Such terrain is exactly what a
 * client computes for itself, so sending it costs a small part of ordinary terrain, and it is only read from
 * disk when a player arrives. A chunk the real world already has in full is left as it is. One region at a
 * time, behind the regions players wait for; running the same area again continues where it was stopped.
 * When the regions are written, the {@link TreeStitcher trees along their borders} are joined.
 */
public final class Pregeneration {
    /** Largest area accepted at once, in regions: about 25,000 blocks square. */
    public static final int MAX_REGIONS = 40_000;
    private static final int CHUNKS = BaselineWorld.REGION * BaselineWorld.REGION;
    private static final int MAX_FAILURES = 3;
    private static final long REPORT_NANOS = 30_000_000_000L;

    private final Plugin plugin;
    private final BaselineWorld baseline;
    private final ServerLevel target;
    private final Consumer<String> report;
    private final ArrayDeque<Long> left;
    private final int total;
    private final long started = System.nanoTime();
    private long reported = started;
    /** Regions finished in all, and those that needed no work. */
    private int done, skipped, failures;
    private long written, unchanged, busy;
    private boolean stopped, finished, joining;
    private final List<Long> regions;
    private final TreeStitcher stitcher;

    private Pregeneration(Plugin plugin, BaselineWorld baseline, ServerLevel target, List<Long> regions, Consumer<String> report) {
        this.plugin = plugin; this.baseline = baseline; this.target = target; this.report = report;
        this.left = new ArrayDeque<>(regions); this.total = regions.size(); this.regions = regions;
        this.stitcher = new TreeStitcher(plugin, target, plugin.getDataFolder().toPath().resolve("trees").resolve(baseline.identity()));
    }

    /** Why the baseline terrain must not be written into this world, or null when it may. Main thread. */
    public static String refusal(World main, BaselineWorld baseline) {
        if (main.getEnvironment() != World.Environment.NORMAL) return "the main world is not an overworld";
        if (main.getGenerator() != null || main.getBiomeProvider() != null) return "the main world uses a custom generator";
        ServerLevel real = ((CraftWorld) main).getHandle(), model = baseline.level();
        if (real.getSeed() != model.getSeed()) return "the main world has another seed";
        if (real.getMinY() != model.getMinY() || real.getHeight() != model.getHeight()) return "the main world has another height";
        Tag realGenerator = describe(real), modelGenerator = describe(model);
        if (realGenerator == null || !realGenerator.equals(modelGenerator)) {
            return "the main world's generator settings differ from the baseline's (world type or generator settings)";
        }
        return null;
    }

    private static Tag describe(ServerLevel level) {
        return ChunkGenerator.CODEC.encodeStart(level.registryAccess().createSerializationContext(NbtOps.INSTANCE),
            level.getChunkSource().getGenerator()).result().orElse(null);
    }

    /**
     * The regions covering a rectangle of chunks (inclusive), those nearest its centre first.
     *
     * @throws IllegalArgumentException when there are more than {@link #MAX_REGIONS}
     */
    public static List<Long> regions(int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ) {
        int x0 = BaselineWorld.regionOf(Math.min(minChunkX, maxChunkX)), x1 = BaselineWorld.regionOf(Math.max(minChunkX, maxChunkX));
        int z0 = BaselineWorld.regionOf(Math.min(minChunkZ, maxChunkZ)), z1 = BaselineWorld.regionOf(Math.max(minChunkZ, maxChunkZ));
        long count = (x1 - x0 + 1L) * (z1 - z0 + 1L);
        if (count > MAX_REGIONS) throw new IllegalArgumentException("the area has " + count + " regions; at most " + MAX_REGIONS + " at once");
        List<long[]> all = new ArrayList<>((int) count);
        for (int z = z0; z <= z1; z++) for (int x = x0; x <= x1; x++) {
            // Twice the distance from the centre, so that it stays a whole number.
            long dx = Math.abs(2L * x - x0 - x1), dz = Math.abs(2L * z - z0 - z1);
            all.add(new long[] {BaselineWorld.regionKey(x, z), Math.max(dx, dz), dx * dx + dz * dz});
        }
        all.sort(Comparator.<long[]>comparingLong(r -> r[1]).thenComparingLong(r -> r[2]));
        return all.stream().map(r -> r[0]).toList();
    }

    /** Starts on {@code regions}, leaving out those wholly outside the world border. Main thread. */
    public static Pregeneration start(Plugin plugin, BaselineWorld baseline, World main, List<Long> regions, Consumer<String> report) {
        WorldBorder border = main.getWorldBorder();
        double reach = border.getSize() / 2, centreX = border.getCenter().getX(), centreZ = border.getCenter().getZ();
        int side = BaselineWorld.REGION * 16;
        List<Long> inside = regions.stream().filter(key -> {
            double x = (int) (long) key * (double) side, z = (int) (key >> 32) * (double) side;
            return x < centreX + reach && x + side > centreX - reach && z < centreZ + reach && z + side > centreZ - reach;
        }).toList();
        Pregeneration job = new Pregeneration(plugin, baseline, ((CraftWorld) main).getHandle(), inside, report);
        job.next();
        return job;
    }

    public boolean isRunning() { return !stopped && !finished; }

    public void stop() {
        if (!isRunning()) return;
        stopped = true;
        baseline.cancelExports();
        report.accept("Pre-generation stopped. " + progress() + " Run the same command again to continue.");
    }

    public String progress() {
        if (joining && !finished) return done + "/" + total + " regions written; now joining the trees along their borders.";
        long seconds = (System.nanoTime() - started) / 1_000_000_000L;
        int worked = done - skipped;
        String pace = worked == 0 ? "" : String.format(", %.1f s per region, about %s left", (double) seconds / worked,
            duration(seconds * (total - done) / worked));
        PredictionStore store = baseline.store();
        return done + "/" + total + " regions" + pace + "; " + written + " chunks written, " + unchanged + " already there"
            + (busy == 0 ? "" : ", " + busy + " in use and left for another run")
            + (store == null ? "; no terrain copies are kept" : "; copies " + store.bytes() / 1_000_000 + " MB") + ".";
    }

    private static String duration(long seconds) {
        return seconds < 120 ? seconds + " s" : seconds < 7200 ? seconds / 60 + " min" : String.format("%.1f h", seconds / 3600.0);
    }

    /** Main thread. */
    private void next() {
        if (!isRunning() || BaselineWorld.get() != baseline) return;
        PredictionStore store = baseline.store();
        while (store != null && !left.isEmpty() && store.wasExported(left.peek())) {
            left.poll(); done++; skipped++; unchanged += CHUNKS;
        }
        Long key = left.poll();
        if (key == null) {
            finish();
            return;
        }
        if (System.nanoTime() - reported >= REPORT_NANOS) {
            reported = System.nanoTime();
            report.accept("Pre-generation: " + progress());
        }
        present(key).whenComplete((full, failure) -> onMain(() -> {
            if (!isRunning()) return;
            if (failure != null) { failed(key, failure); return; }
            if (full.cardinality() == CHUNKS) {
                done++; skipped++; unchanged += CHUNKS;
                if (store != null) store.markExported(key);
                next();
            } else generate(key);
        }));
    }

    private void finish() {
        joining = true;
        report.accept("Pre-generation: all regions written; joining the trees along their borders.");
        stitcher.run(regions, () -> stopped).whenComplete((summary, failure) -> onMain(() -> {
            if (stopped) return;
            finished = true;
            if (failure != null) report.accept("Joining the trees along region borders failed: " + failure);
            else report.accept(summary);
            report.accept("Pre-generation finished in " + duration((System.nanoTime() - started) / 1_000_000_000L) + ": " + progress());
        }));
    }

    private void generate(long key) {
        baseline.export(key, stitcher.join())
            .thenApplyAsync(exported -> {
                List<BaselineWorld.Saved> saved = exported.chunks();
                CompoundTag[] data = new CompoundTag[saved.size()];
                for (int i = 0; i < data.length; i++) {
                    data[i] = saved.get(i).chunk().write();
                    data[i].putByte(TreeStitcher.MARK, (byte) 1);
                }
                // Kept before any chunk is marked written, so a region that is never generated again has it.
                stitcher.save(key, exported.trees());
                return new Written(saved, data);
            }, ForkJoinPool.commonPool())
            // Asked again now: the world may have made some of these chunks meanwhile.
            .thenCompose(prepared -> present(key).thenApply(full -> new Ready(prepared, full)))
            .whenComplete((ready, failure) -> onMain(() -> {
                if (!isRunning()) return;
                if (failure != null) { failed(key, failure); return; }
                try { write(key, ready); }
                catch (RuntimeException | LinkageError problem) { failed(key, problem); return; }
                failures = 0;
                done++;
                next();
            }));
    }

    private record Written(List<BaselineWorld.Saved> chunks, CompoundTag[] data) {}

    private record Ready(Written prepared, BitSet full) {}

    /** Main thread: a chunk is written only while the real world neither has it in full nor has it loaded. */
    private void write(long key, Ready ready) {
        var holders = ((ChunkSystemServerLevel) target).moonrise$getChunkTaskScheduler().chunkHolderManager;
        int skippedBusy = 0;
        for (int i = 0; i < ready.prepared().data().length; i++) {
            BaselineWorld.Saved chunk = ready.prepared().chunks().get(i);
            if (ready.full().get(i)) unchanged++;
            else if (holders.getChunkHolder(chunk.x(), chunk.z()) != null) skippedBusy++;
            else {
                MoonriseRegionFileIO.scheduleSave(target, chunk.x(), chunk.z(), ready.prepared().data()[i],
                    MoonriseRegionFileIO.RegionFileType.CHUNK_DATA);
                if (chunk.entities() != null) MoonriseRegionFileIO.scheduleSave(target, chunk.x(), chunk.z(), chunk.entities(),
                    MoonriseRegionFileIO.RegionFileType.ENTITY_DATA);
                written++;
            }
        }
        busy += skippedBusy;
        if (skippedBusy == 0 && baseline.store() != null) baseline.store().markExported(key);
    }

    /** Which chunks of a region the real world already has in full (or in a form that must not be replaced). */
    private CompletableFuture<BitSet> present(long key) {
        var reads = new ArrayList<CompletableFuture<Boolean>>(CHUNKS);
        for (int i = 0; i < CHUNKS; i++) {
            int x = (int) key * BaselineWorld.REGION + i % BaselineWorld.REGION;
            int z = (int) (key >> 32) * BaselineWorld.REGION + i / BaselineWorld.REGION;
            var read = new CompletableFuture<Boolean>();
            MoonriseRegionFileIO.loadDataAsync(target, x, z, MoonriseRegionFileIO.RegionFileType.CHUNK_DATA, (data, failure) -> {
                if (failure != null) read.completeExceptionally(failure);
                else read.complete(data != null && keep(data));
            }, false, Priority.LOW);
            reads.add(read);
        }
        return CompletableFuture.allOf(reads.toArray(CompletableFuture<?>[]::new)).thenApply(ignored -> {
            BitSet full = new BitSet(CHUNKS);
            for (int i = 0; i < CHUNKS; i++) full.set(i, reads.get(i).join());
            return full;
        });
    }

    /** Only a chunk known to be unfinished may be replaced; saved data without a status is somebody's terrain. */
    static boolean keep(CompoundTag data) {
        ChunkStatus status = data.read("Status", ChunkStatus.CODEC).orElse(null);
        return status == null || status == ChunkStatus.FULL;
    }

    private void failed(long key, Throwable failure) {
        report.accept("Pre-generation of region " + (int) key + "," + (int) (key >> 32) + " failed: " + failure);
        done++; skipped++;
        if (++failures >= MAX_FAILURES) {
            stopped = true;
            baseline.cancelExports();
            report.accept("Pre-generation stopped after " + MAX_FAILURES + " failures in a row. " + progress());
            return;
        }
        next();
    }

    private void onMain(Runnable task) {
        if (plugin.isEnabled()) Bukkit.getScheduler().runTask(plugin, task);
    }
}
