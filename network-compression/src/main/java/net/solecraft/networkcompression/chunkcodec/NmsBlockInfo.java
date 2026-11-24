package net.solecraft.networkcompression.chunkcodec;

import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

/** {@link BlockInfo} read from this server's own vanilla block-state registry and heightmap predicates. */
public final class NmsBlockInfo implements BlockInfo {
    private final boolean[] air;
    private final boolean[][] heightmap;

    public NmsBlockInfo() {
        int count = Block.BLOCK_STATE_REGISTRY.size();
        Heightmap.Types[] types = Heightmap.Types.values();
        air = new boolean[count];
        heightmap = new boolean[types.length][count];
        for (int id = 0; id < count; id++) {
            BlockState state = Block.BLOCK_STATE_REGISTRY.byId(id);
            if (state == null) continue;
            air[id] = state.isAir();
            for (int type = 0; type < types.length; type++) heightmap[type][id] = types[type].isOpaque().test(state);
        }
    }

    @Override public boolean isAir(int stateId) { return stateId >= 0 && stateId < air.length && air[stateId]; }

    @Override public boolean heightmapTest(int typeId, int stateId) {
        return typeId >= 0 && typeId < heightmap.length && stateId >= 0 && stateId < air.length && heightmap[typeId][stateId];
    }

    @Override public int stateCount() { return air.length; }
}
