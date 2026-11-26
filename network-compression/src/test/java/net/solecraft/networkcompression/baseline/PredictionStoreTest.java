package net.solecraft.networkcompression.baseline;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PredictionStoreTest {
    private static final Logger LOG = Logger.getLogger("test");

    private static byte[][] region(long seed) {
        Random random = new Random(seed);
        byte[][] bodies = new byte[PredictionStore.CHUNKS][];
        for (int i = 0; i < bodies.length; i++) {
            bodies[i] = new byte[100 + random.nextInt(400)];
            random.nextBytes(bodies[i]);
        }
        return bodies;
    }

    @Test void aRegionIsReadBackAsItWasKeptAlsoAfterReopening(@TempDir Path root) throws IOException {
        long key = BaselineWorld.regionKey(-7, 12);
        byte[][] bodies = region(1);
        try (PredictionStore store = PredictionStore.open(root, "one", 10_000_000, LOG)) {
            assertFalse(store.has(key));
            store.save(key, bodies).join();
            assertTrue(store.has(key));
            assertFalse(store.wasExported(key));
            store.markExported(key).join();
        }
        try (PredictionStore store = PredictionStore.open(root, "one", 10_000_000, LOG)) {
            assertEquals(1, store.regions());
            assertTrue(store.bytes() > 0);
            assertTrue(store.wasExported(key));
            assertArrayEquals(bodies, store.load(key).join());
        }
        try (PredictionStore other = PredictionStore.open(root, "two", 10_000_000, LOG)) {
            assertFalse(other.has(key), "copies of other terrain are never read");
        }
    }

    @Test void aDamagedCopyIsDroppedSoThatItsRegionIsGeneratedAgain(@TempDir Path root) throws IOException {
        long key = BaselineWorld.regionKey(1, -1);
        try (PredictionStore store = PredictionStore.open(root, "one", 10_000_000, LOG)) {
            store.save(key, region(2)).join();
            Path file = store.folder().resolve("r.1.-1.neb");
            byte[] data = Files.readAllBytes(file);
            data[data.length / 2] ^= 1;
            Files.write(file, data);
            assertNull(store.load(key).join());
            assertFalse(store.has(key));
            assertFalse(Files.exists(file));
            assertEquals(0, store.bytes());
        }
    }

    @Test void nothingIsKeptBeyondTheSizeLimit(@TempDir Path root) throws IOException {
        try (PredictionStore store = PredictionStore.open(root, "one", 30_000, LOG)) {
            store.save(BaselineWorld.regionKey(0, 0), region(3)).join();
            store.save(BaselineWorld.regionKey(1, 0), region(4)).join();
            assertEquals(1, store.regions());
            assertTrue(store.isFull());
            assertTrue(store.bytes() <= 30_000);
        }
    }

    @Test void shortOrForeignDataIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> PredictionStore.decode(new byte[4]));
        byte[] data = PredictionStore.encode(region(5));
        assertThrows(RuntimeException.class, () -> PredictionStore.decode(java.util.Arrays.copyOf(data, data.length - 3)));
    }

    @Test void theFolderNameChangesWithEverythingTheTerrainDependsOn() {
        String base = BaselineWorld.identity(5, true, "1.21.11", 1);
        assertEquals(base, BaselineWorld.identity(5, true, "1.21.11", 1));
        assertNotEquals(base, BaselineWorld.identity(6, true, "1.21.11", 1));
        assertNotEquals(base, BaselineWorld.identity(5, false, "1.21.11", 1));
        assertNotEquals(base, BaselineWorld.identity(5, true, "1.21.12", 1));
        assertNotEquals(base, BaselineWorld.identity(5, true, "1.21.11", 0));
    }
}
