package net.solecraft.headicons;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class IconPreferenceStoreTest {
    @TempDir Path directory;

    @Test void choicesIncludingOffSurviveAProcessRestartAndResetRemovesOnlyOnePlayer() throws Exception {
        Path file = directory.resolve("players.yml");
        UUID alice = UUID.randomUUID(), bob = UUID.randomUUID();
        IconPreferenceStore original = new IconPreferenceStore(file);
        original.load(); original.set(alice, "heart"); original.set(bob, "off");
        IconPreferenceStore restarted = new IconPreferenceStore(file); restarted.load();
        assertEquals("heart", restarted.get(alice)); assertEquals("off", restarted.get(bob));
        restarted.set(alice, null);
        IconPreferenceStore again = new IconPreferenceStore(file); again.load();
        assertNull(again.get(alice)); assertEquals("off", again.get(bob));
    }

    @Test void corruptDataIsPreservedAndDoesNotBecomeAnEmptyDatabase() throws Exception {
        for (String bad : new String[] {"not-a-uuid: star\n", UUID.randomUUID() + ": [broken\n", UUID.randomUUID() + ": [star, heart]\n"}) {
            Path file = directory.resolve("players.yml"); Files.writeString(file, bad);
            assertThrows(IOException.class, () -> new IconPreferenceStore(file).load());
            assertEquals(bad, Files.readString(file));
        }
    }

    @Test void failedSaveLeavesTheLastAcknowledgedChoiceUnchanged() throws Exception {
        Path file = directory.resolve("players.yml"); UUID player = UUID.randomUUID();
        IconPreferenceStore store = new IconPreferenceStore(file); store.set(player, "star");
        Files.delete(file); Files.createDirectory(file); Files.writeString(file.resolve("blocker"), "keep");
        assertThrows(IOException.class, () -> store.set(player, "heart"));
        assertEquals("star", store.get(player));
        try (var entries = Files.list(directory)) { assertEquals(1, entries.count()); }
    }

    @Test void rejectsInvalidIdsBeforeWriting() {
        IconPreferenceStore store = new IconPreferenceStore(directory.resolve("players.yml"));
        assertThrows(IllegalArgumentException.class, () -> store.set(UUID.randomUUID(), "bad\nvalue"));
        assertFalse(Files.exists(directory.resolve("players.yml")));
    }
}
