package net.solecraft.networkcompression.logging;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DebugLogTest {
    @TempDir Path directory;

    @Test void disabledLogDoesNothing() {
        assertFalse(DebugLog.DISABLED.enabled());
        DebugLog.DISABLED.write("network-log", new JsonObject());
        DebugLog.DISABLED.close();
    }

    @Test void linesCarryTheirLogNameAndTime() {
        List<String> lines = new ArrayList<>();
        DebugLog log = DebugLog.to(lines::add);
        JsonObject event = new JsonObject();
        event.addProperty("action", "neb_enabled");
        log.write("player-network", event);
        JsonObject line = JsonParser.parseString(lines.getFirst()).getAsJsonObject();
        assertEquals("player-network", line.get("log").getAsString());
        assertEquals("neb_enabled", line.get("action").getAsString());
        assertTrue(line.has("logged_utc"));
    }

    @Test void filesRollOverAtTheSizeLimitAndDrainOnClose() throws Exception {
        DebugLog log = DebugLog.files(directory, 400);
        for (int i = 0; i < 20; i++) {
            JsonObject event = new JsonObject();
            event.addProperty("index", i);
            event.addProperty("padding", "x".repeat(40));
            log.write("network-log", event);
        }
        log.close();
        List<Path> files;
        try (Stream<Path> list = Files.list(directory)) { files = list.sorted().toList(); }
        assertTrue(files.size() > 1, "a 400-byte limit must start new files");
        long lines = 0;
        for (Path file : files) {
            assertTrue(file.getFileName().toString().matches("network-\\d{4}-\\d{2}-\\d{2}(\\.\\d+)?\\.jsonl"), file.toString());
            lines += Files.readAllLines(file).size();
        }
        assertEquals(20, lines, "every queued line is written before close returns");
    }
}
