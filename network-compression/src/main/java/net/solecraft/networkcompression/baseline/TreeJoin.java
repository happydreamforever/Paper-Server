package net.solecraft.networkcompression.baseline;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

/**
 * Makes the trees along region borders whole. Each region is generated on its own, together with a ring of
 * chunks that belong to its neighbours, and the two may grow different trees there. The ring of a region holds
 * the far parts of its own trees; those are copied into the neighbour that is written to the world. Leaves a
 * region grew for its version of the neighbour's trees are taken away, as are others no log holds. Pure block
 * work, so it may run on any thread.
 */
final class TreeJoin {
    /** Leaves this close to a region border, in blocks, are removed when no log holds them. */
    static final int BAND = 8;
    /** Most leaf steps from a log before a leaf decays. */
    private static final int HELD = 6;
    private static final int SIDE = BaselineWorld.REGION * 16;

    /** A tree block at a place, packed as {@link BlockPos#asLong}; air where a leaf is to be taken away. */
    record Placed(long pos, BlockState state) {}

    private final Predicate<BlockState> log;

    TreeJoin(Predicate<BlockState> log) { this.log = log; }

    /** Leaves that grew there; leaves a player placed are persistent and never touched. */
    static boolean naturalLeaf(BlockState state) {
        return state.getBlock() instanceof LeavesBlock && !state.getValue(LeavesBlock.PERSISTENT);
    }

    boolean concerns(BlockState state) { return naturalLeaf(state) || log.test(state); }

    /**
     * What joining needs to know of a region: the parts of its own trees that lie outside it, and, as air, the
     * leaves inside it that belong to trees of its neighbours.
     *
     * @param trees the logs and natural leaves of the region and its ring
     * @param minX  the region's lowest block x
     * @param minZ  the region's lowest block z
     */
    List<Placed> spill(Long2ObjectMap<BlockState> trees, int minX, int minZ) {
        // Logs of the region's trees: those in the region, and logs touching them, corners included.
        LongOpenHashSet own = new LongOpenHashSet();
        LongArrayList open = new LongArrayList();
        for (var entry : trees.long2ObjectEntrySet()) {
            long pos = entry.getLongKey();
            if (inside(pos, minX, minZ) && log.test(entry.getValue()) && own.add(pos)) open.add(pos);
        }
        for (int i = 0; i < open.size(); i++) {
            long at = open.getLong(i);
            for (int dx = -1; dx <= 1; dx++) for (int dy = -1; dy <= 1; dy++) for (int dz = -1; dz <= 1; dz++) {
                long near = BlockPos.offset(at, dx, dy, dz);
                BlockState state = trees.get(near);
                if (state != null && log.test(state) && own.add(near)) open.add(near);
            }
        }
        Long2IntOpenHashMap leaves = held(trees, open);
        // The ring also holds this region's version of the neighbours' trees. A leaf nearer to one of their
        // logs is theirs, and the neighbour has its own, inside this region too.
        LongArrayList others = new LongArrayList();
        for (var entry : trees.long2ObjectEntrySet()) {
            if (log.test(entry.getValue()) && !own.contains(entry.getLongKey())) others.add(entry.getLongKey());
        }
        Long2IntOpenHashMap theirs = held(trees, others);
        List<Placed> spill = new ArrayList<>();
        for (long pos : open) if (!inside(pos, minX, minZ)) spill.add(new Placed(pos, trees.get(pos)));
        for (var leaf : leaves.long2IntEntrySet()) {
            long pos = leaf.getLongKey();
            int other = theirs.get(pos);
            if (!inside(pos, minX, minZ) && (other == 0 || leaf.getIntValue() <= other)) spill.add(new Placed(pos, trees.get(pos)));
        }
        for (var leaf : theirs.long2IntEntrySet()) {
            long pos = leaf.getLongKey();
            int mine = leaves.get(pos);
            if (inside(pos, minX, minZ) && (mine == 0 || leaf.getIntValue() < mine)) spill.add(new Placed(pos, Blocks.AIR.defaultBlockState()));
        }
        return spill;
    }

    /**
     * The blocks of one chunk to change so that the trees around it are whole.
     *
     * @param trees  the logs and natural leaves of the chunk and its eight neighbours; the parts taken from
     *               {@code spills} are added to it
     * @param at     the block now at a place of those chunks
     * @param spills {@link #spill} of the neighbouring regions
     */
    Map<BlockPos, BlockState> join(Long2ObjectMap<BlockState> trees, Predicate<BlockPos> free, List<Placed> spills,
                                   int chunkX, int chunkZ) {
        LongOpenHashSet added = new LongOpenHashSet();
        // Taken away first, so that a neighbour's own leaf may take the same place.
        var removed = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<BlockState>();
        for (Placed placed : spills) {
            BlockState there = placed.state().isAir() ? trees.get(placed.pos()) : null;
            if (there != null && naturalLeaf(there)) removed.put(placed.pos(), trees.remove(placed.pos()));
        }
        for (Placed placed : spills) {
            long pos = placed.pos();
            if (placed.state().isAir()
                || Math.abs((BlockPos.getX(pos) >> 4) - chunkX) > 1 || Math.abs((BlockPos.getZ(pos) >> 4) - chunkZ) > 1) continue;
            if (!trees.containsKey(pos) && (removed.containsKey(pos) || free.test(BlockPos.of(pos)))) {
                trees.put(pos, placed.state());
                added.add(pos);
            }
        }
        LongArrayList logs = new LongArrayList();
        for (var entry : trees.long2ObjectEntrySet()) if (log.test(entry.getValue())) logs.add(entry.getLongKey());
        Long2IntOpenHashMap held = held(trees, logs);
        Map<BlockPos, BlockState> changes = new HashMap<>();
        for (var entry : trees.long2ObjectEntrySet()) {
            long pos = entry.getLongKey();
            if (BlockPos.getX(pos) >> 4 != chunkX || BlockPos.getZ(pos) >> 4 != chunkZ) continue;
            BlockState state = entry.getValue();
            boolean fresh = added.contains(pos);
            if (!naturalLeaf(state)) {
                if (fresh) changes.put(BlockPos.of(pos), state);
                continue;
            }
            boolean near = borderDistance(pos) < BAND;
            int distance = held.getOrDefault(pos, 0);
            if (distance == 0) {
                // A copy no log holds is simply not placed.
                if (near && !fresh) changes.put(BlockPos.of(pos), without(state));
                else if (removed.containsKey(pos)) changes.put(BlockPos.of(pos), without(removed.get(pos)));
            } else {
                BlockState right = state.setValue(LeavesBlock.DISTANCE, distance);
                // A wrong distance would make the game take the leaf for one without a trunk later.
                if (fresh || near && right != state) changes.put(BlockPos.of(pos), right);
            }
        }
        for (var gone : removed.long2ObjectEntrySet()) {
            long pos = gone.getLongKey();
            if (!trees.containsKey(pos) && BlockPos.getX(pos) >> 4 == chunkX && BlockPos.getZ(pos) >> 4 == chunkZ) {
                changes.put(BlockPos.of(pos), without(gone.getValue()));
            }
        }
        return changes;
    }

    /** What stays when a leaf is removed. */
    private static BlockState without(BlockState leaf) {
        return leaf.getValue(BlockStateProperties.WATERLOGGED) ? Blocks.WATER.defaultBlockState() : Blocks.AIR.defaultBlockState();
    }

    /** Every natural leaf a log holds, with its number of steps from the nearest one (1 to 6). */
    private static Long2IntOpenHashMap held(Long2ObjectMap<BlockState> trees, LongArrayList logs) {
        Long2IntOpenHashMap steps = new Long2IntOpenHashMap();
        LongArrayList edge = logs;
        for (int distance = 1; distance <= HELD && !edge.isEmpty(); distance++) {
            LongArrayList next = new LongArrayList();
            for (long at : edge) {
                for (net.minecraft.core.Direction side : net.minecraft.core.Direction.values()) {
                    long near = BlockPos.offset(at, side);
                    BlockState state = trees.get(near);
                    if (state != null && naturalLeaf(state) && !steps.containsKey(near)) {
                        steps.put(near, distance);
                        next.add(near);
                    }
                }
            }
            edge = next;
        }
        return steps;
    }

    private static boolean inside(long pos, int minX, int minZ) {
        int x = BlockPos.getX(pos) - minX, z = BlockPos.getZ(pos) - minZ;
        return x >= 0 && x < SIDE && z >= 0 && z < SIDE;
    }

    /** Blocks between a place and the nearest region border; 0 right at it. */
    static int borderDistance(long pos) {
        int x = Math.floorMod(BlockPos.getX(pos), SIDE), z = Math.floorMod(BlockPos.getZ(pos), SIDE);
        return Math.min(Math.min(x, SIDE - 1 - x), Math.min(z, SIDE - 1 - z));
    }
}
