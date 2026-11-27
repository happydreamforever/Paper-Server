package net.solecraft.networkcompression.baseline;

import static org.junit.jupiter.api.Assertions.*;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A region is 128 blocks: x 0..127 is region 0, x 128 and beyond its eastern neighbour (chunk 8 and on). */
class TreeJoinTest {
    private static TreeJoin join;
    private static BlockState log;

    @BeforeAll static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Bootstrap.validate();
        log = Blocks.OAK_LOG.defaultBlockState();
        join = new TreeJoin(state -> state.is(Blocks.OAK_LOG));
    }

    private static BlockState leaf(int distance) {
        return Blocks.OAK_LEAVES.defaultBlockState().setValue(LeavesBlock.DISTANCE, distance);
    }

    private static long at(int x, int y, int z) { return BlockPos.asLong(x, y, z); }

    private static Long2ObjectOpenHashMap<BlockState> trees(Object... placed) {
        var map = new Long2ObjectOpenHashMap<BlockState>();
        for (int i = 0; i < placed.length; i += 2) map.put((long) placed[i], (BlockState) placed[i + 1]);
        return map;
    }

    @Test void onlyTheRegionsOwnTreesSpillOver() {
        var grown = trees(
            // A trunk inside with a branch crossing the border, corner to corner, and leaves beyond.
            at(127, 70, 5), log, at(128, 71, 5), log, at(129, 71, 5), leaf(1), at(130, 71, 5), leaf(2), at(127, 71, 5), leaf(1),
            // A neighbour's tree whose crown touches it: the leaf nearer to that trunk is the neighbour's.
            at(131, 71, 5), leaf(1), at(132, 71, 5), log,
            // A neighbour's trunk just across, with a leaf of its crown on this side.
            at(128, 60, 40), log, at(127, 60, 40), leaf(1),
            // A neighbour's tree in the ring, apart from it.
            at(137, 70, 5), log, at(138, 70, 5), leaf(1),
            // A leaf no log holds.
            at(129, 90, 5), leaf(7));
        var spill = join.spill(grown, 0, 0).stream().collect(Collectors.toMap(TreeJoin.Placed::pos, TreeJoin.Placed::state));
        assertEquals(java.util.Set.of(at(128, 71, 5), at(129, 71, 5), at(130, 71, 5), at(127, 60, 40)), spill.keySet());
        assertTrue(spill.get(at(127, 60, 40)).isAir(), "the neighbour's leaf inside the region is to go");
    }

    @Test void missingHalvesArriveAndLeavesWithoutTrunkLeave() {
        // Chunk 8, as the neighbouring region grew it: a leaf of a tree that is not there, one waterlogged,
        // a leaf far from the border, and a trunk of its own.
        var grown = trees(at(129, 80, 60), leaf(2), at(130, 80, 60), leaf(3).setValue(BlockStateProperties.WATERLOGGED, true),
            at(140, 80, 60), leaf(7), at(133, 60, 60), log, at(134, 60, 60), leaf(4),
            // Held leaves of the neighbouring region's version of another tree: one goes, one is replaced.
            at(133, 61, 60), leaf(1), at(132, 60, 60), leaf(1),
            // The trunk just west of the border, as the world has it.
            at(127, 70, 60), log);
        var air = Blocks.AIR.defaultBlockState();
        var spills = List.of(new TreeJoin.Placed(at(133, 61, 60), air), new TreeJoin.Placed(at(132, 60, 60), air),
            new TreeJoin.Placed(at(132, 60, 60), Blocks.OAK_LEAVES.defaultBlockState()),
            new TreeJoin.Placed(at(128, 70, 60), leaf(7)), new TreeJoin.Placed(at(129, 70, 60), leaf(7)),
            // Where the world has stone, and far from any log.
            new TreeJoin.Placed(at(128, 69, 60), leaf(1)), new TreeJoin.Placed(at(131, 100, 60), leaf(1)));
        Map<BlockPos, BlockState> changes = join.join(grown, pos -> pos.getY() != 69, spills, 8, 3);
        assertEquals(Map.of(
            new BlockPos(129, 80, 60), Blocks.AIR.defaultBlockState(),
            new BlockPos(130, 80, 60), Blocks.WATER.defaultBlockState(),
            new BlockPos(128, 70, 60), leaf(1),
            new BlockPos(129, 70, 60), leaf(2),
            new BlockPos(134, 60, 60), leaf(1),
            new BlockPos(133, 61, 60), Blocks.AIR.defaultBlockState(),
            new BlockPos(132, 60, 60), leaf(1)), changes);
    }

    @Test void aLeafThePlayerPlacedIsNeverConcerned() {
        assertFalse(join.concerns(leaf(1).setValue(LeavesBlock.PERSISTENT, true)));
        assertTrue(join.concerns(leaf(7)));
        assertEquals(0, TreeJoin.borderDistance(at(128, 0, 64)));
        assertEquals(0, TreeJoin.borderDistance(at(-1, 0, 64)));
        assertEquals(7, TreeJoin.borderDistance(at(64, 0, 120)));
    }

    @Test void chunksAreJoinedOnlyWhenEveryRegionAroundThemIsListed() {
        long centre = BaselineWorld.regionKey(0, 0);
        var around = new ArrayList<Long>();
        for (int z = -1; z <= 1; z++) for (int x = -1; x <= 1; x++) around.add(BaselineWorld.regionKey(x, z));
        assertEquals(64, TreeStitcher.candidates(List.of(centre), around::contains).size(), "the border chunks on both sides");
        assertTrue(TreeStitcher.candidates(List.of(centre), key -> key == centre).isEmpty());
        long east = BaselineWorld.regionKey(1, 0);
        var two = TreeStitcher.candidates(List.of(centre, east), key -> key == centre || key == east);
        // Only chunks whose neighbours all lie in the two: columns 7 and 8, rows 1 to 6.
        assertEquals(12, two.size());
    }

    @Test void aRegionsTreesAreKeptAcrossRuns(@TempDir Path folder) {
        var stitcher = new TreeStitcher(null, null, folder.resolve("trees"));
        long region = BaselineWorld.regionKey(-3, 7);
        assertFalse(stitcher.has(region));
        assertEquals(List.of(), stitcher.load(region));
        var spill = List.of(new TreeJoin.Placed(at(-300, -10, 900), log), new TreeJoin.Placed(at(5, 200, -5), leaf(3)));
        stitcher.save(region, spill);
        assertTrue(stitcher.has(region));
        assertEquals(spill, stitcher.load(region));
    }
}
