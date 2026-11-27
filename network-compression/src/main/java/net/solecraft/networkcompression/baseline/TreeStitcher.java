package net.solecraft.networkcompression.baseline;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ForkJoinPool;
import java.util.function.BooleanSupplier;
import java.util.function.LongPredicate;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import ca.spottedleaf.concurrentutil.util.Priority;
import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import com.mojang.serialization.Codec;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

/**
 * Pre-generation's second pass: {@link TreeJoin joins the trees} along region borders, in the chunks that
 * pre-generation wrote and nothing has saved since. The parts of each region's trees that lie outside it are
 * kept in one small file per region, so that a later run can join an area to one made before.
 */
final class TreeStitcher {
    /** Marks a chunk written by pre-generation. The game drops it when it saves the chunk itself. */
    static final String MARK = "neb_pregenerated";
    private static final int VERSION = 1, AT_ONCE = 8;

    private final Plugin plugin;
    private final ServerLevel level;
    private final Path folder;
    private final TreeJoin join = new TreeJoin(state -> state.is(BlockTags.LOGS));
    private int changedChunks, changedBlocks, busy;

    TreeStitcher(Plugin plugin, ServerLevel level, Path folder) {
        this.plugin = plugin; this.level = level; this.folder = folder;
    }

    TreeJoin join() { return join; }

    private Path file(long region) { return folder.resolve("r." + (int) region + "." + (int) (region >> 32) + ".trees"); }

    boolean has(long region) { return Files.isRegularFile(file(region)); }

    /** Keeps {@link TreeJoin#spill} of a region. Any thread. */
    void save(long region, List<TreeJoin.Placed> spill) {
        try {
            Files.createDirectories(folder);
            Path part = folder.resolve(file(region).getFileName() + ".part");
            try (var out = new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(part)))) {
                out.writeInt(VERSION);
                out.writeInt(spill.size());
                for (TreeJoin.Placed placed : spill) {
                    out.writeLong(placed.pos());
                    out.writeInt(Block.getId(placed.state()));
                }
            }
            Files.move(part, file(region), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException failure) { throw new UncheckedIOException(failure); }
    }

    List<TreeJoin.Placed> load(long region) {
        if (!has(region)) return List.of();
        try (var in = new DataInputStream(new GZIPInputStream(Files.newInputStream(file(region))))) {
            if (in.readInt() != VERSION) return List.of();
            int count = in.readInt();
            if (count < 0 || count > 1_000_000) throw new IOException("tree list of " + count);
            List<TreeJoin.Placed> spill = new ArrayList<>(count);
            for (int i = 0; i < count; i++) spill.add(new TreeJoin.Placed(in.readLong(), Block.stateById(in.readInt())));
            return spill;
        } catch (IOException failure) { throw new UncheckedIOException(failure); }
    }

    private static long chunkKey(int x, int z) { return ((long) z << 32) | (x & 0xffffffffL); }

    private static long regionOfChunk(int x, int z) {
        return BaselineWorld.regionKey(BaselineWorld.regionOf(x), BaselineWorld.regionOf(z));
    }

    /**
     * The chunks along and just outside the borders of these regions whose trees can be joined: every region
     * that touches the chunk or its neighbours must have its tree list.
     */
    static List<Long> candidates(List<Long> regions, LongPredicate listed) {
        var chunks = new LinkedHashSet<Long>();
        int side = BaselineWorld.REGION;
        for (long region : regions) {
            int x0 = (int) region * side, z0 = (int) (region >> 32) * side;
            for (int z = z0 - 1; z <= z0 + side; z++) {
                for (int x = x0 - 1; x <= x0 + side; x++) {
                    if (x > x0 && x < x0 + side - 1 && z > z0 && z < z0 + side - 1) continue;
                    boolean all = true;
                    for (int dz = -1; dz <= 1 && all; dz++) {
                        for (int dx = -1; dx <= 1 && all; dx++) all = listed.test(regionOfChunk(x + dx, z + dz));
                    }
                    if (all) chunks.add(chunkKey(x, z));
                }
            }
        }
        return new ArrayList<>(chunks);
    }

    /** Joins the trees around these regions. Main thread; the future completes on the main thread. */
    CompletableFuture<String> run(List<Long> regions, BooleanSupplier stopped) {
        changedChunks = changedBlocks = busy = 0;
        var done = new CompletableFuture<String>();
        CompletableFuture.supplyAsync(() -> candidates(regions, this::has), ForkJoinPool.commonPool())
            .whenComplete((chunks, failure) -> onMain(() -> {
                if (failure != null) done.completeExceptionally(failure);
                else batch(chunks, 0, new HashMap<>(), stopped, done);
            }));
        return done;
    }

    private void batch(List<Long> chunks, int from, Map<Long, List<TreeJoin.Placed>> lists, BooleanSupplier stopped,
                       CompletableFuture<String> done) {
        if (stopped.getAsBoolean() || from >= chunks.size()) {
            done.complete("Trees along region borders: " + changedBlocks + " blocks changed in " + changedChunks + " chunks"
                + (busy == 0 ? "" : ", " + busy + " chunks in use were left as they are") + ".");
            return;
        }
        var work = new ArrayList<CompletableFuture<Void>>();
        for (int i = from; i < Math.min(chunks.size(), from + AT_ONCE); i++) {
            long chunk = chunks.get(i);
            work.add(one((int) chunk, (int) (chunk >> 32), lists));
        }
        CompletableFuture.allOf(work.toArray(CompletableFuture<?>[]::new)).whenComplete((ok, failure) -> onMain(() -> {
            if (failure != null) done.completeExceptionally(failure);
            else {
                if (lists.size() > 256) lists.clear();
                batch(chunks, from + AT_ONCE, lists, stopped, done);
            }
        }));
    }

    private CompletableFuture<Void> one(int x, int z, Map<Long, List<TreeJoin.Placed>> lists) {
        var reads = new ArrayList<CompletableFuture<CompoundTag>>(9);
        for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++) reads.add(read(x + dx, z + dz));
        return CompletableFuture.allOf(reads.toArray(CompletableFuture<?>[]::new)).thenApplyAsync(ignored -> {
            var spills = new ArrayList<TreeJoin.Placed>();
            var regions = new LinkedHashSet<Long>();
            for (int dz = -2; dz <= 2; dz++) for (int dx = -2; dx <= 2; dx++) regions.add(regionOfChunk(x + dx, z + dz));
            for (long region : regions) {
                synchronized (lists) { spills.addAll(lists.computeIfAbsent(region, this::load)); }
            }
            CompoundTag[] tags = reads.stream().map(CompletableFuture::join).toArray(CompoundTag[]::new);
            return change(tags, spills, x, z);
        }, ForkJoinPool.commonPool()).thenCompose(changed -> {
            var written = new CompletableFuture<Void>();
            if (changed == null) written.complete(null);
            else onMain(() -> {
                try {
                    var holders = ((ChunkSystemServerLevel) level).moonrise$getChunkTaskScheduler().chunkHolderManager;
                    if (holders.getChunkHolder(x, z) != null) busy++;
                    else {
                        MoonriseRegionFileIO.scheduleSave(level, x, z, changed.tag(), MoonriseRegionFileIO.RegionFileType.CHUNK_DATA);
                        changedChunks++;
                        changedBlocks += changed.blocks();
                    }
                    written.complete(null);
                } catch (RuntimeException | LinkageError problem) { written.completeExceptionally(problem); }
            });
            return written;
        });
    }

    private CompletableFuture<CompoundTag> read(int x, int z) {
        var read = new CompletableFuture<CompoundTag>();
        MoonriseRegionFileIO.loadDataAsync(level, x, z, MoonriseRegionFileIO.RegionFileType.CHUNK_DATA, (data, failure) -> {
            if (failure != null) read.completeExceptionally(failure);
            else read.complete(data);
        }, false, Priority.LOW);
        return read;
    }

    /** A chunk's saved form with its trees joined, and how many blocks that changed. */
    record Changed(CompoundTag tag, int blocks) {}

    /**
     * @param tags the saved chunk {@code x, z} and its neighbours, row by row from the north-west; null where
     *             nothing is saved
     * @return null when the chunk is to stay as it is
     */
    private Changed change(CompoundTag[] tags, List<TreeJoin.Placed> spills, int x, int z) {
        CompoundTag centre = tags[4];
        if (centre == null || !centre.contains(MARK) || centre.getLongOr("InhabitedTime", 0) != 0) return null;
        Codec<PalettedContainer<BlockState>> codec = level.palettedContainerFactory().blockStatesContainerCodec();
        Map<Long, Section> sections = new HashMap<>();
        var trees = new Long2ObjectOpenHashMap<BlockState>();
        for (int i = 0; i < 9; i++) {
            if (tags[i] == null) continue;
            int cx = x + i % 3 - 1, cz = z + i / 3 - 1;
            ListTag list = tags[i].getListOrEmpty("sections");
            for (int s = 0; s < list.size(); s++) {
                CompoundTag saved = list.getCompoundOrEmpty(s);
                if (saved.getCompound("block_states").isEmpty()) continue;
                int sy = saved.getByteOr("Y", (byte) 0);
                Section section = new Section(saved);
                sections.put(BlockPos.asLong(cx, sy, cz), section);
                if (!mayHoldTrees(saved)) continue;
                PalettedContainer<BlockState> blocks = section.blocks(codec);
                for (int at = 0; at < 4096; at++) {
                    BlockState state = blocks.get(at & 15, at >> 8, at >> 4 & 15);
                    if (join.concerns(state)) trees.put(BlockPos.asLong(cx * 16 + (at & 15), sy * 16 + (at >> 8), cz * 16 + (at >> 4 & 15)), state);
                }
            }
        }
        Map<BlockPos, BlockState> changes = join.join(trees, pos -> {
            Section section = sections.get(BlockPos.asLong(pos.getX() >> 4, pos.getY() >> 4, pos.getZ() >> 4));
            if (section == null) return false;
            BlockState there = section.blocks(codec).get(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
            // Air and plants give way to a tree, as they do when it grows.
            return there.isAir() || there.canBeReplaced() && there.getFluidState().isEmpty() && !there.is(Blocks.SNOW);
        }, spills, x, z);
        if (changes.isEmpty()) return null;
        var touched = new LinkedHashSet<Section>();
        for (var change : changes.entrySet()) {
            BlockPos pos = change.getKey();
            Section section = sections.get(BlockPos.asLong(x, pos.getY() >> 4, z));
            section.blocks(codec).getAndSetUnchecked(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15, change.getValue());
            touched.add(section);
        }
        for (Section section : touched) {
            section.saved.put("block_states", codec.encodeStart(NbtOps.INSTANCE, section.blocks).getOrThrow());
        }
        // Both are worked out again when the chunk is loaded.
        centre.remove("Heightmaps");
        centre.remove("isLightOn");
        return new Changed(centre, changes.size());
    }

    private static boolean mayHoldTrees(CompoundTag section) {
        ListTag palette = section.getCompoundOrEmpty("block_states").getListOrEmpty("palette");
        for (int i = 0; i < palette.size(); i++) {
            String name = palette.getCompoundOrEmpty(i).getStringOr("Name", "");
            if (name.endsWith("_leaves") || name.endsWith("_log") || name.endsWith("_wood") || name.endsWith("_stem")) return true;
        }
        return false;
    }

    /** One saved section, its blocks read when first needed. */
    private static final class Section {
        final CompoundTag saved;
        PalettedContainer<BlockState> blocks;

        Section(CompoundTag saved) { this.saved = saved; }

        PalettedContainer<BlockState> blocks(Codec<PalettedContainer<BlockState>> codec) {
            if (blocks == null) blocks = codec.parse(NbtOps.INSTANCE, saved.getCompoundOrEmpty("block_states")).getOrThrow();
            return blocks;
        }
    }

    private void onMain(Runnable task) {
        if (plugin.isEnabled()) Bukkit.getScheduler().runTask(plugin, task);
    }
}
