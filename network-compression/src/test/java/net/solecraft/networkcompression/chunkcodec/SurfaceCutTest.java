package net.solecraft.networkcompression.chunkcodec;

import static org.junit.jupiter.api.Assertions.*;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.*;

class SurfaceCutTest {
    static final int MIN_Y = -64;
    static ChunkCodecSupport support;
    static SurfaceCut.Terrain terrain;
    static List<byte[]> chunks = new ArrayList<>();

    @BeforeAll static void setUp() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Bootstrap.validate();
        support = ChunkCodecSupport.get();
        terrain = NmsTerrain.get();
        for (int i = 0; ; i++) {
            try (InputStream in = SurfaceCutTest.class.getResourceAsStream("/net/solecraft/networkcompression/chunkcodec/chunk-" + i + ".bin")) {
                if (in == null) break;
                chunks.add(support.canonical(in.readAllBytes()));
            }
        }
        assertFalse(chunks.isEmpty(), "chunk fixtures");
    }

    @Test void onlyNaturalGroundCounts() {
        for (var block : List.of(Blocks.STONE, Blocks.DEEPSLATE, Blocks.GRASS_BLOCK, Blocks.SAND, Blocks.IRON_ORE, Blocks.WHITE_TERRACOTTA)) {
            assertTrue(terrain.ground(Block.getId(block.defaultBlockState())), block.toString());
        }
        for (var block : List.of(Blocks.AIR, Blocks.WATER, Blocks.OAK_LOG, Blocks.OAK_LEAVES, Blocks.OAK_PLANKS, Blocks.COBBLESTONE,
                Blocks.GLASS, Blocks.ICE, Blocks.WHITE_GLAZED_TERRACOTTA, Blocks.STONE_BRICKS)) {
            assertFalse(terrain.ground(Block.getId(block.defaultBlockState())), block.toString());
        }
        assertEquals(Block.getId(Blocks.DEEPSLATE.defaultBlockState()), terrain.filler(-1));
        assertEquals(Block.getId(Blocks.STONE.defaultBlockState()), terrain.filler(0));
    }

    @Test void realChunksShrinkAndKeepTheirSurface() {
        long whole = 0, shell = 0;
        int cut = 0;
        for (byte[] body : chunks) {
            byte[] surface = support.surfaceOnly(body, terrain, MIN_Y, Integer.MAX_VALUE);
            if (surface == null) continue;
            cut++;
            assertArrayEquals(surface, support.canonical(surface), "written in the form both ends use");
            ChunkBodyCodec.Parsed before = ChunkBodyCodec.parse(body), after = ChunkBodyCodec.parse(surface);
            assertArrayEquals(Arrays.copyOfRange(body, before.hmStart, before.hmEnd), Arrays.copyOfRange(surface, after.hmStart, after.hmEnd));
            assertEquals(before.sections.size(), after.sections.size());
            int changed = 0;
            for (int s = 0; s < before.sections.size(); s++) {
                int[] was = before.sections.get(s).cells, now = after.sections.get(s).cells;
                for (int i = 0; i < was.length; i++) {
                    if (was[i] == now[i]) continue;
                    changed++;
                    assertEquals(terrain.filler(MIN_Y + s * 16 + (i >> 8)), now[i]);
                    // Nothing at or above the topmost natural ground of its column is touched.
                    boolean groundAbove = false;
                    for (int a = s * 16 + (i >> 8) + 1; a < before.sections.size() * 16 && !groundAbove; a++) {
                        groundAbove = terrain.ground(before.sections.get(a / 16).cells[(a % 16) << 8 | (i & 255)]);
                    }
                    assertTrue(groundAbove, "column " + (i & 255) + " section " + s);
                }
            }
            assertTrue(changed > 0);
            LightModel.Tail light = LightModel.parse(surface, after.tailStart, after.end);
            assertNotNull(light, "block entities, light masks and arrays stay well formed");
            byte[] coded = support.encode(surface, ChunkBodyCodecTest.class.hashCode() * 31L + cut, MIN_Y);
            assertNotNull(coded);
            assertArrayEquals(surface, support.decode(coded, MIN_Y));
            whole += support.encode(body, ChunkBodyCodecTest.class.hashCode() * 37L + cut, MIN_Y).length;
            shell += coded.length;
        }
        assertTrue(cut > 0, "some fixture has hidden terrain");
        assertTrue(shell < whole * 0.7, "surface " + shell + " of " + whole + " coded bytes");
    }

    @Test void nothingAboveTheGivenHeightIsHidden() {
        for (byte[] body : chunks) {
            assertNull(support.surfaceOnly(body, terrain, MIN_Y, MIN_Y), "nothing below the bottom of the world");
            byte[] surface = support.surfaceOnly(body, terrain, MIN_Y, MIN_Y + 40);
            if (surface == null) continue;
            ChunkBodyCodec.Parsed before = ChunkBodyCodec.parse(body), after = ChunkBodyCodec.parse(surface);
            for (int s = 0; s < before.sections.size(); s++) {
                int[] was = before.sections.get(s).cells, now = after.sections.get(s).cells;
                for (int i = 0; i < was.length; i++) {
                    if (s * 16 + (i >> 8) >= 40) assertEquals(was[i], now[i]);
                }
            }
        }
    }

    @Test void hidingAgainChangesNothing() {
        for (byte[] body : chunks) {
            byte[] surface = support.surfaceOnly(body, terrain, MIN_Y, Integer.MAX_VALUE);
            if (surface != null) assertNull(support.surfaceOnly(surface, terrain, MIN_Y, Integer.MAX_VALUE));
        }
    }
}
