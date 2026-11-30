package net.solecraft.networkcompression.chunkcodec;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;

/** The leaves of this server's block registry whose distance to a log can change; see {@link LeafUpdates}. */
public final class NmsLeaves implements LeafUpdates.Leaves {
    private static volatile NmsLeaves instance;
    private final byte[] kinds;

    public static NmsLeaves get() {
        NmsLeaves current = instance;
        if (current == null) instance = current = new NmsLeaves();
        return current;
    }

    private NmsLeaves() {
        kinds = new byte[Block.BLOCK_STATE_REGISTRY.size()];
        // Leaves that differ only in their distance get the same number.
        Map<BlockState, Integer> numbers = new HashMap<>();
        for (BlockState state : Block.BLOCK_STATE_REGISTRY) {
            if (!(state.getBlock() instanceof LeavesBlock) || !state.hasProperty(LeavesBlock.DISTANCE)
                || !state.hasProperty(LeavesBlock.PERSISTENT) || state.getValue(LeavesBlock.PERSISTENT)) continue;
            BlockState alike = state.setValue(LeavesBlock.DISTANCE, 7);
            Integer number = numbers.get(alike);
            if (number == null) {
                if (numbers.size() >= 255) continue; // more kinds than a byte holds: those are sent as ever
                numbers.put(alike, number = numbers.size() + 1);
            }
            int id = Block.getId(state);
            if (id >= 0 && id < kinds.length) kinds[id] = (byte) (int) number;
        }
    }

    @Override public int kind(int state) { return state >= 0 && state < kinds.length ? kinds[state] & 0xFF : 0; }
}
