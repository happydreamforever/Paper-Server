package net.solecraft.networkcompression;

import java.util.ArrayList;
import java.util.List;
import org.bukkit.configuration.Configuration;
import org.bukkit.configuration.ConfigurationSection;

/** Typed, bounded view of config.yml, the plugin's only settings source. */
public record PluginSettings(boolean transportEnabled, int batchWaitMillis, boolean earlyTerrainGate,
                             int initialTerrainWaitMillis, boolean compactHeaders, boolean fieldCodec,
                             boolean consoleEnabled, int consoleIntervalSeconds, long consoleQuietBelowBytesPerSecond,
                             boolean debugFileLogging, int debugSummarySeconds, boolean debugChunkDetails,
                             boolean packetRecording, long packetRecordingLimitBytes, long debugMaxFileBytes) {
    public static final int CONFIG_VERSION = 2;
    /** Deprecated JVM switch from 1.0.x; still honoured so old launch scripts keep recording. */
    public static final String LEGACY_RECORDING_PROPERTY = "solecraft.recordPackets";
    private static final long MB = 1_000_000L;

    /** Reads every value, applying the documented limits. Missing keys fall back to the defaults. */
    public static PluginSettings read(Configuration config) {
        return new PluginSettings(
            config.getBoolean("transport.enabled", true),
            clamp(config.getInt("transport.batch-wait-ms", 20), 1, 50),
            config.getBoolean("transport.early-terrain-gate", true),
            clamp(config.getInt("transport.initial-terrain-wait-ms", 15000), 1000, 60000),
            config.getBoolean("transport.compact-headers", true),
            config.getBoolean("transport.field-codec", true),
            config.getBoolean("console.enabled", true),
            clamp(config.getInt("console.interval-seconds", 10), 0, 3600),
            Math.max(0L, config.getLong("console.quiet-below-bytes-per-second", 0L)),
            config.getBoolean("debug.file-logging", false),
            clamp(config.getInt("debug.summary-interval-seconds", 10), 1, 60),
            config.getBoolean("debug.chunk-details", false),
            config.getBoolean("debug.packet-recording", false) || Boolean.getBoolean(LEGACY_RECORDING_PROPERTY),
            clamp(config.getInt("debug.packet-recording-limit-mb", 64), 1, 4096) * MB,
            clamp(config.getInt("debug.max-file-size-mb", 64), 1, 1024) * MB);
    }

    /** True for files written by plugin 1.0.x, which had no {@code config-version}. */
    public static boolean isLegacy(ConfigurationSection storedValues) {
        return !storedValues.contains("config-version", true);
    }

    /**
     * Copies a 1.0.x file's choices into a freshly written version-2 config. The old
     * {@code diagnostics.enabled} printed JSON to the console; JSON now goes to optional debug
     * files, so it is not carried over. Returns human-readable notes for the startup log.
     */
    public static List<String> migrateLegacy(ConfigurationSection legacy, Configuration target) {
        List<String> notes = new ArrayList<>();
        for (String key : List.of("enabled", "batch-wait-ms", "early-terrain-gate", "initial-terrain-wait-ms",
                "compact-headers", "field-codec")) {
            copy(legacy, "transport." + key, target, "transport." + key, notes);
        }
        copy(legacy, "logging.enabled", target, "console.enabled", notes);
        copy(legacy, "diagnostics.summary-interval-seconds", target, "debug.summary-interval-seconds", notes);
        copy(legacy, "diagnostics.chunk-details", target, "debug.chunk-details", notes);
        if (legacy.contains("diagnostics.enabled", true)) {
            notes.add("diagnostics.enabled was retired: detailed JSON now goes to debug files (debug.file-logging, default false)");
        }
        target.set("config-version", CONFIG_VERSION);
        return notes;
    }

    private static void copy(ConfigurationSection from, String fromKey, Configuration to, String toKey, List<String> notes) {
        if (!from.contains(fromKey, true)) return;
        Object value = from.get(fromKey);
        to.set(toKey, value);
        if (!fromKey.equals(toKey)) notes.add(fromKey + " -> " + toKey + " = " + value);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
