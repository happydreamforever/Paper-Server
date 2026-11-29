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

    @Test void bundledConfigIsCurrentVersionWithProductionDefaults() {
        YamlConfiguration config = bundledDefaults();
        assertFalse(PluginSettings.isLegacy(config));
        assertEquals(PluginSettings.CONFIG_VERSION, PluginSettings.storedVersion(config));
        PluginSettings settings = PluginSettings.read(config);
        assertTrue(settings.transportEnabled());
        assertEquals(PluginSettings.RECOMMENDED_BATCH_WAIT_MS, settings.batchWaitMillis());
        assertTrue(settings.inlineFrames());
        assertEquals(settings, PluginSettings.read(new YamlConfiguration()), "code defaults match the bundled file");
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
        assertEquals(250, settings.batchWaitMillis());
        assertEquals(1000, settings.initialTerrainWaitMillis());
        assertEquals(0, settings.consoleIntervalSeconds());
        assertEquals(0, settings.consoleQuietBelowBytesPerSecond());
        assertEquals(1, settings.debugSummarySeconds());
        assertEquals(4096L * 1_000_000L, settings.packetRecordingLimitBytes());
    }

    @Test void versionTwoFileKeepsEveryValueAndGainsNewKeys() {
        YamlConfiguration stored = new YamlConfiguration();
        stored.set("config-version", 2);
        stored.set("transport.batch-wait-ms", 20);
        stored.set("transport.field-codec", false);
        stored.set("console.interval-seconds", 30);
        stored.set("debug.packet-recording", true);
        stored.set("obsolete.setting", 1);
        assertEquals(2, PluginSettings.storedVersion(stored));
        YamlConfiguration target = bundledDefaults();
        List<String> notes = PluginSettings.migrate(stored, target);
        PluginSettings settings = PluginSettings.read(target);
        assertEquals(20, settings.batchWaitMillis(), "an explicit value is never replaced by the new default");
        assertFalse(settings.fieldCodec());
        assertEquals(30, settings.consoleIntervalSeconds());
        assertTrue(settings.packetRecording());
        assertTrue(settings.inlineFrames(), "new keys arrive with their defaults");
        assertEquals(PluginSettings.CONFIG_VERSION, target.getInt("config-version"));
        assertFalse(target.contains("obsolete.setting"));
        assertTrue(notes.stream().anyMatch(note -> note.startsWith("transport.batch-wait-ms is 20;")), notes.toString());
        assertTrue(notes.stream().anyMatch(note -> note.startsWith("transport.inline-frames = true")), notes.toString());
        assertTrue(notes.contains("obsolete.setting is no longer used and was removed"), notes.toString());
    }

    @Test void settingsThatMadeTerrainAppearLaterAreTurnedOffOnce() {
        YamlConfiguration stored = new YamlConfiguration();
        stored.set("config-version", 7);
        stored.set("transport.near-terrain-first", true);
        stored.set("transport.terrain-chunks-per-second", 3);
        YamlConfiguration target = bundledDefaults();
        List<String> notes = PluginSettings.migrate(stored, target);
        assertFalse(PluginSettings.read(target).nearTerrainFirst());
        assertEquals(0, target.getDouble("transport.terrain-chunks-per-second"));
        assertEquals(2, notes.stream().filter(note -> note.contains(" -> ")).count(), notes.toString());

        stored.set("config-version", PluginSettings.CONFIG_VERSION);
        YamlConfiguration chosenAgain = bundledDefaults();
        PluginSettings.migrate(stored, chosenAgain);
        assertTrue(PluginSettings.read(chosenAgain).nearTerrainFirst(), "a choice made in the current layout is kept");
        assertEquals(3, chosenAgain.getDouble("transport.terrain-chunks-per-second"));
    }

    @Test void predictedTerrainIsAcceptedAtAConfigurableShare() {
        assertEquals(99.0, PluginSettings.read(new YamlConfiguration()).acceptPredictedPercent());
        assertEquals(99.0, PluginSettings.read(bundledDefaults()).acceptPredictedPercent());
        YamlConfiguration config = new YamlConfiguration();
        config.set("transport.accept-predicted-terrain-percent", 99.5);
        assertEquals(99.5, PluginSettings.read(config).acceptPredictedPercent());
        config.set("transport.accept-predicted-terrain-percent", 97);
        assertEquals(97.0, PluginSettings.read(config).acceptPredictedPercent(), "a whole number works too");
        config.set("transport.accept-predicted-terrain-percent", 150);
        assertEquals(100.0, PluginSettings.read(config).acceptPredictedPercent());
        config.set("transport.accept-predicted-terrain-percent", -5);
        assertEquals(0.0, PluginSettings.read(config).acceptPredictedPercent());
    }

    @Test void anOlderFileGainsTheAcceptedShareAndKeepsAChosenOne() {
        YamlConfiguration stored = new YamlConfiguration();
        stored.set("config-version", 9);
        stored.set("transport.batch-wait-ms", 100);
        YamlConfiguration target = bundledDefaults();
        List<String> notes = PluginSettings.migrate(stored, target);
        assertEquals(99.0, target.getDouble("transport.accept-predicted-terrain-percent"));
        assertTrue(notes.stream().anyMatch(note -> note.startsWith("transport.accept-predicted-terrain-percent = 99.0")), notes.toString());
        assertEquals(PluginSettings.CONFIG_VERSION, target.getInt("config-version"));

        stored.set("config-version", PluginSettings.CONFIG_VERSION);
        stored.set("transport.accept-predicted-terrain-percent", 100.0);
        YamlConfiguration exact = bundledDefaults();
        List<String> kept = PluginSettings.migrate(stored, exact);
        assertEquals(100.0, PluginSettings.read(exact).acceptPredictedPercent());
        assertTrue(kept.stream().noneMatch(note -> note.startsWith("transport.accept-predicted-terrain-percent")));
    }

    @Test void terrainWaitsAtJoinForAConfigurableTime() {
        assertEquals(60, PluginSettings.read(new YamlConfiguration()).joinTerrainWaitSeconds());
        assertEquals(60, PluginSettings.read(bundledDefaults()).joinTerrainWaitSeconds());
        YamlConfiguration config = new YamlConfiguration();
        config.set("transport.join-terrain-wait-seconds", 90);
        assertEquals(90, PluginSettings.read(config).joinTerrainWaitSeconds());
        config.set("transport.join-terrain-wait-seconds", 0);
        assertEquals(0, PluginSettings.read(config).joinTerrainWaitSeconds(), "0 switches it off");
        config.set("transport.join-terrain-wait-seconds", 5000);
        assertEquals(600, PluginSettings.read(config).joinTerrainWaitSeconds());
        config.set("transport.join-terrain-wait-seconds", -3);
        assertEquals(0, PluginSettings.read(config).joinTerrainWaitSeconds());
    }

    @Test void anOlderFileGainsTheJoinWaitAndKeepsAChosenOne() {
        YamlConfiguration stored = new YamlConfiguration();
        stored.set("config-version", 10);
        stored.set("transport.accept-predicted-terrain-percent", 99.0);
        YamlConfiguration target = bundledDefaults();
        List<String> notes = PluginSettings.migrate(stored, target);
        assertEquals(60, target.getInt("transport.join-terrain-wait-seconds"));
        assertTrue(notes.stream().anyMatch(note -> note.startsWith("transport.join-terrain-wait-seconds = 60")), notes.toString());
        assertEquals(PluginSettings.CONFIG_VERSION, target.getInt("config-version"));

        stored.set("config-version", PluginSettings.CONFIG_VERSION);
        stored.set("transport.join-terrain-wait-seconds", 0);
        YamlConfiguration off = bundledDefaults();
        List<String> kept = PluginSettings.migrate(stored, off);
        assertEquals(0, PluginSettings.read(off).joinTerrainWaitSeconds());
        assertTrue(kept.stream().noneMatch(note -> note.startsWith("transport.join-terrain-wait-seconds")));
    }

    @Test void hiddenTerrainFollowsLaterUnlessSwitchedOff() {
        assertEquals(2, PluginSettings.read(new YamlConfiguration()).hiddenChunksPerSecond());
        YamlConfiguration config = new YamlConfiguration();
        config.set("transport.underground-chunks-per-second", 99);
        assertEquals(20, PluginSettings.read(config).hiddenChunksPerSecond());
        config.set("transport.underground-chunks-per-second", 0);
        assertEquals(1, PluginSettings.read(config).hiddenChunksPerSecond(), "completing never stops");
        config.set("transport.underground-later", false);
        assertEquals(0, PluginSettings.read(config).hiddenChunksPerSecond());
    }

    @Test void terrainCopiesHaveASizeLimitAndCanBeTurnedOff() {
        assertEquals(8_000_000_000L, PluginSettings.read(new YamlConfiguration()).predictionStoreBytes());
        YamlConfiguration config = new YamlConfiguration();
        config.set("transport.prediction-store", false);
        assertEquals(0, PluginSettings.read(config).predictionStoreBytes());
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
