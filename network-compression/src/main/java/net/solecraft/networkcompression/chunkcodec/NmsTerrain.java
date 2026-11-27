package net.solecraft.networkcompression.chunkcodec;

import java.util.BitSet;
import java.util.Set;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** The overworld's natural ground and rock, read from this server's block registry; see {@link SurfaceCut}. */
public final class NmsTerrain implements SurfaceCut.Terrain {
    /** Blocks the world is made of. Ores and plain (not glazed) terracotta count too. */
    private static final Set<String> GROUND = Set.of("stone", "granite", "diorite", "andesite", "deepslate", "tuff",
        "calcite", "dripstone_block", "smooth_basalt", "bedrock", "grass_block", "dirt", "coarse_dirt", "rooted_dirt",
        "podzol", "mycelium", "mud", "moss_block", "pale_moss_block", "clay", "gravel", "sand", "red_sand", "sandstone",
        "red_sandstone", "snow_block", "powder_snow", "packed_ice", "blue_ice");

    private static volatile NmsTerrain instance;

    /** The shared instance, read from the registry on first use. */
    public static NmsTerrain get() {
        NmsTerrain current = instance;
        if (current == null) instance = current = new NmsTerrain();
        return current;
    }

    private final BitSet ground = new BitSet();
    private final int stone = Block.getId(Blocks.STONE.defaultBlockState());
    private final int deepslate = Block.getId(Blocks.DEEPSLATE.defaultBlockState());

    private NmsTerrain() {
        for (int id = 0; id < Block.BLOCK_STATE_REGISTRY.size(); id++) {
            BlockState state = Block.BLOCK_STATE_REGISTRY.byId(id);
            if (state == null) continue;
            String name = BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
            if (GROUND.contains(name) || name.endsWith("_ore") || name.endsWith("terracotta") && !name.endsWith("glazed_terracotta")) {
                ground.set(id);
            }
        }
    }

    @Override public boolean ground(int state) { return state >= 0 && ground.get(state); }

    @Override public int filler(int worldY) { return worldY < 0 ? deepslate : stone; }
}
