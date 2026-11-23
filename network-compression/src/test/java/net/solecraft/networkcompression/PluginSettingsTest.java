package net.solecraft.networkcompression;

import static org.junit.jupiter.api.Assertions.*;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

class PluginSettingsTest {
    private static YamlConfiguration bundledDefaults() {
        var resource = PluginSettingsTest.class.getResourceAsStream("/config.yml");
        assertNotNull(resource, "config.yml must be packaged");
        return YamlConfiguration.loadConfiguration(new InputStreamReader(resource, StandardCharsets.UTF_8));
    }

    @Test void bundledConfigIsVersionTwoWithProductionDefaults() {
        YamlConfiguration config = bundledDefaults();
        assertFalse(PluginSettings.isLegacy(config));
        PluginSettings settings = PluginSettings.read(config);
        assertTrue(settings.transportEnabled());
        assertTrue(settings.consoleEnabled());
        assertEquals(10, settings.consoleIntervalSeconds());
        assertFalse(settings.debugFileLogging(), "debug files stay off in production");
        assertFalse(settings.packetRecording());
        assertEquals(64_000_000L, settings.packetRecordingLimitBytes());
    }

    @Test void valuesAreClampedToDocumentedLimits() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("transport.batch-wait-ms", 500);
        config.set("transport.initial-terrain-wait-ms", 5);
        config.set("console.interval-seconds", -3);
        config.set("console.quiet-below-bytes-per-second", -1);
        config.set("debug.summary-interval-seconds", 0);
        config.set("debug.packet-recording-limit-mb", 999_999);
        PluginSettings settings = PluginSettings.read(config);
        assertEquals(50, settings.batchWaitMillis());
        assertEquals(1000, settings.initialTerrainWaitMillis());
        assertEquals(0, settings.consoleIntervalSeconds());
        assertEquals(0, settings.consoleQuietBelowBytesPerSecond());
        assertEquals(1, settings.debugSummarySeconds());
        assertEquals(4096L * 1_000_000L, settings.packetRecordingLimitBytes());
    }

    @Test void legacyConfigChoicesMoveToTheirNewKeys() {
        YamlConfiguration legacy = new YamlConfiguration();
        legacy.set("transport.enabled", false);
        legacy.set("transport.batch-wait-ms", 35);
        legacy.set("transport.field-codec", false);
        legacy.set("diagnostics.enabled", true);
        legacy.set("diagnostics.summary-interval-seconds", 30);
        legacy.set("diagnostics.chunk-details", true);
        legacy.set("logging.enabled", false);
        assertTrue(PluginSettings.isLegacy(legacy));
        YamlConfiguration target = bundledDefaults();
        List<String> notes = PluginSettings.migrateLegacy(legacy, target);
        PluginSettings settings = PluginSettings.read(target);
        assertFalse(settings.transportEnabled());
        assertEquals(35, settings.batchWaitMillis());
        assertFalse(settings.fieldCodec());
        assertTrue(settings.compactHeaders(), "keys absent from the old file keep new defaults");
        assertFalse(settings.consoleEnabled());
        assertEquals(30, settings.debugSummarySeconds());
        assertTrue(settings.debugChunkDetails());
        assertFalse(settings.debugFileLogging(), "old console JSON switch does not turn on debug files");
        assertEquals(PluginSettings.CONFIG_VERSION, target.getInt("config-version"));
        assertFalse(PluginSettings.isLegacy(target));
        assertTrue(notes.stream().anyMatch(note -> note.startsWith("diagnostics.enabled was retired")));
        assertTrue(notes.contains("logging.enabled -> console.enabled = false"));
    }
}
