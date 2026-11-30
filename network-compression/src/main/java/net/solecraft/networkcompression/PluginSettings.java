package net.solecraft.networkcompression;

import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;
import org.bukkit.configuration.Configuration;
import org.bukkit.configuration.ConfigurationSection;

/**
 * Typed, bounded view of config.yml. The join and teleport waits can also be set with environment variables
 * ({@link #JOIN_WAIT_ENV}, {@link #TELEPORT_WAIT_ENV}), which then take precedence over the file.
 */
public record PluginSettings(boolean transportEnabled, int batchWaitMillis, boolean earlyTerrainGate,
                             int initialTerrainWaitMillis, boolean compactHeaders, boolean fieldCodec, boolean inlineFrames, boolean chunkCodec,
                             boolean consoleEnabled, int consoleIntervalSeconds, long consoleQuietBelowBytesPerSecond,
                             boolean debugFileLogging, int debugSummarySeconds, boolean debugChunkDetails,
                             boolean packetRecording, long packetRecordingLimitBytes, long debugMaxFileBytes,
                             boolean compactMovement, boolean nearTerrainFirst, boolean paceFarEntities, int lightBatchMillis,
                             long predictionStoreBytes, int blockBatchMillis, int hiddenChunksPerSecond,
                             double acceptPredictedPercent, int joinTerrainWaitSeconds, int teleportTerrainWaitSeconds,
                             boolean skipUnseenDetail, int farLightBatchMillis) {
    public static final int CONFIG_VERSION = 14;
    /** Environment variables that override {@code transport.join-terrain-wait-seconds} and the teleport wait. */
    public static final String JOIN_WAIT_ENV = "NETCOMP_JOIN_TERRAIN_WAIT_SECONDS",
        TELEPORT_WAIT_ENV = "NETCOMP_TELEPORT_TERRAIN_WAIT_SECONDS";
    /** Template value of {@code transport.teleport-terrain-wait-seconds}; 0 sends terrain at once. */
    public static final int DEFAULT_TELEPORT_TERRAIN_WAIT_SECONDS = 30;
    /** Template value of {@code transport.join-terrain-wait-seconds}; 0 sends terrain from the start. */
    public static final int DEFAULT_JOIN_TERRAIN_WAIT_SECONDS = 20;
    /** The join wait written by the templates of config versions 11 and 12; such files get the new default once. */
    private static final int OLD_JOIN_TERRAIN_WAIT_SECONDS = 60, SHORTER_JOIN_WAIT_VERSION = 13;
    /** Longest join wait that may be chosen, in seconds. */
    public static final int MAX_JOIN_TERRAIN_WAIT_SECONDS = 600;
    /** Template value of {@code transport.accept-predicted-terrain-percent}; 100 sends only exact terrain. */
    public static final double DEFAULT_ACCEPT_PREDICTED_PERCENT = 99.0;
    /** From this version on, the settings that make terrain appear later are off unless chosen again. */
    private static final int NO_TERRAIN_DELAY_VERSION = 8;
    /** Batch window written by 1.2.0's template; older files keep whatever value they had. */
    public static final int RECOMMENDED_BATCH_WAIT_MS = 100;
    /** Deprecated JVM switch from 1.0.x; still honoured so old launch scripts keep recording. */
    public static final String LEGACY_RECORDING_PROPERTY = "solecraft.recordPackets";
    private static final long MB = 1_000_000L;

    /** Reads every value, applying the documented limits. Missing keys fall back to the defaults. */
    public static PluginSettings read(Configuration config) { return read(config, System::getenv); }

    /** As {@link #read(Configuration)}, with these environment variables ({@code env} returns null for unset ones). */
    public static PluginSettings read(Configuration config, UnaryOperator<String> env) {
        return new PluginSettings(
            config.getBoolean("transport.enabled", true),
            clamp(config.getInt("transport.batch-wait-ms", RECOMMENDED_BATCH_WAIT_MS), 1, 250),
            config.getBoolean("transport.early-terrain-gate", true),
            clamp(initialWait(config.getInt("transport.initial-terrain-wait-ms", 45000)), 1000, 60000),
            config.getBoolean("transport.compact-headers", true),
            config.getBoolean("transport.field-codec", true),
            config.getBoolean("transport.inline-frames", true),
            config.getBoolean("transport.chunk-codec", true),
            config.getBoolean("console.enabled", true),
            clamp(config.getInt("console.interval-seconds", 10), 0, 3600),
            Math.max(0L, config.getLong("console.quiet-below-bytes-per-second", 0L)),
            config.getBoolean("debug.file-logging", false),
            clamp(config.getInt("debug.summary-interval-seconds", 10), 1, 60),
            config.getBoolean("debug.chunk-details", false),
            config.getBoolean("debug.packet-recording", false) || Boolean.getBoolean(LEGACY_RECORDING_PROPERTY),
            clamp(config.getInt("debug.packet-recording-limit-mb", 64), 1, 4096) * MB,
            clamp(config.getInt("debug.max-file-size-mb", 64), 1, 1024) * MB,
            config.getBoolean("transport.compact-movement", true),
            config.getBoolean("transport.near-terrain-first", false),
            config.getBoolean("transport.pace-far-entities", true),
            clamp(config.getInt("transport.light-batch-ms", 500), 0, 2000),
            config.getBoolean("transport.prediction-store", true)
                ? clamp(config.getInt("transport.prediction-store-max-mb", 8000), 0, 1_000_000) * MB : 0,
            clamp(config.getInt("transport.block-batch-ms", 500), 0, 2000),
            config.getBoolean("transport.underground-later", true)
                ? clamp(config.getInt("transport.underground-chunks-per-second", 2), 1, 20) : 0,
            acceptPredicted(config.getDouble("transport.accept-predicted-terrain-percent", DEFAULT_ACCEPT_PREDICTED_PERCENT)),
            seconds(env, JOIN_WAIT_ENV, config.getInt("transport.join-terrain-wait-seconds", DEFAULT_JOIN_TERRAIN_WAIT_SECONDS)),
            seconds(env, TELEPORT_WAIT_ENV,
                config.getInt("transport.teleport-terrain-wait-seconds", DEFAULT_TELEPORT_TERRAIN_WAIT_SECONDS)),
            config.getBoolean("transport.skip-unseen-detail", true),
            clamp(config.getInt("transport.far-light-batch-ms", 4000), 0, 10000));
    }

    /** A wait in seconds, 0-600: the environment variable when it holds a whole number, else the file's value. */
    private static int seconds(UnaryOperator<String> env, String variable, int configured) {
        Integer set = environmentSeconds(env, variable);
        return clamp(set != null ? set : configured, 0, MAX_JOIN_TERRAIN_WAIT_SECONDS);
    }

    private static Integer environmentSeconds(UnaryOperator<String> env, String variable) {
        String value = env.apply(variable);
        if (value == null || value.isBlank()) return null;
        try { return Integer.valueOf(value.trim()); }
        catch (NumberFormatException notANumber) { return null; }
    }

    /** Startup notes about the environment variables that are set: used, or ignored because they are no number. */
    public static List<String> environmentNotes(UnaryOperator<String> env) {
        List<String> notes = new ArrayList<>();
        for (String variable : List.of(JOIN_WAIT_ENV, TELEPORT_WAIT_ENV)) {
            String value = env.apply(variable);
            if (value == null || value.isBlank()) continue;
            Integer seconds = environmentSeconds(env, variable);
            notes.add(seconds != null ? variable + "=" + value.trim() + " is used instead of config.yml"
                : variable + "=" + value.trim() + " is not a whole number of seconds and was ignored");
        }
        return notes;
    }

    /** 0-100; anything that is not a number sends only exact terrain. */
    private static double acceptPredicted(double percent) {
        return Double.isNaN(percent) ? 100 : Math.max(0, Math.min(100, percent));
    }

    /** True for files written by plugin 1.0.x, which had no {@code config-version}. */
    public static boolean isLegacy(ConfigurationSection storedValues) {
        return !storedValues.contains("config-version", true);
    }

    /** Layout version of a stored file: 1 for 1.0.x files without {@code config-version}. */
    public static int storedVersion(ConfigurationSection storedValues) {
        return isLegacy(storedValues) ? 1 : storedValues.getInt("config-version", 1);
    }

    /**
     * Copies an older file's choices into a freshly written current template, so the file gains
     * new keys and up-to-date comments while every value the user set is kept. Returns
     * human-readable notes for the startup log.
     */
    public static List<String> migrate(ConfigurationSection stored, Configuration target) {
        List<String> notes = new ArrayList<>(isLegacy(stored) ? migrateLegacy(stored, target) : List.of());
        if (!isLegacy(stored)) {
            for (String key : stored.getKeys(true)) {
                if (key.equals("config-version") || stored.isConfigurationSection(key)) continue;
                if (target.contains(key, true)) target.set(key, stored.get(key));
                else notes.add(key + " is no longer used and was removed");
            }
        }
        if (storedVersion(stored) < NO_TERRAIN_DELAY_VERSION) notes.addAll(removeTerrainDelays(target));
        if (!stored.contains("transport.inline-frames", true)) {
            notes.add("transport.inline-frames = " + target.getBoolean("transport.inline-frames")
                + " (new: bundles, cache references and keep-alives ride inside aggregates for solecraft.10+ clients)");
        }
        if (!stored.contains("transport.chunk-codec", true)) {
            notes.add("transport.chunk-codec = " + target.getBoolean("transport.chunk-codec")
                + " (new: new terrain is sent in a compact lossless block-state coding to clients that support it)");
        }
        if (!stored.contains("transport.accept-predicted-terrain-percent", true)) {
            notes.add("transport.accept-predicted-terrain-percent = " + target.getDouble("transport.accept-predicted-terrain-percent")
                + " (new: a predicted chunk at least this % identical to the real one is left as the client generated it; 100 = exact)");
        }
        if (!stored.contains("transport.join-terrain-wait-seconds", true)) {
            notes.add("transport.join-terrain-wait-seconds = " + target.getInt("transport.join-terrain-wait-seconds")
                + " (new: after a join, terrain waits up to this long for the client to generate its own; 0 = no wait)");
        }
        if (storedVersion(stored) < SHORTER_JOIN_WAIT_VERSION
                && stored.getInt("transport.join-terrain-wait-seconds", -1) == OLD_JOIN_TERRAIN_WAIT_SECONDS) {
            target.set("transport.join-terrain-wait-seconds", DEFAULT_JOIN_TERRAIN_WAIT_SECONDS);
            notes.add("transport.join-terrain-wait-seconds: " + OLD_JOIN_TERRAIN_WAIT_SECONDS + " -> " + DEFAULT_JOIN_TERRAIN_WAIT_SECONDS
                + " (the old default; phones were disconnected during a 60 s wait. Set it again to keep 60)");
        }
        if (!stored.contains("transport.teleport-terrain-wait-seconds", true)) {
            notes.add("transport.teleport-terrain-wait-seconds = " + target.getInt("transport.teleport-terrain-wait-seconds")
                + " (new: after a teleport, terrain waits up to this long for both sides to generate it; 0 = no wait)");
        }
        if (!stored.contains("transport.skip-unseen-detail", true)) {
            notes.add("transport.skip-unseen-detail = " + target.getBoolean("transport.skip-unseen-detail")
                + " (new: what a client cannot show is not sent: the velocity in entity position syncs, entity moves below"
                + " 1/128 block, changes of a leaf's distance to its log)");
        }
        if (!stored.contains("transport.far-light-batch-ms", true)) {
            notes.add("transport.far-light-batch-ms = " + target.getInt("transport.far-light-batch-ms")
                + " (new: light updates of chunks more than 3 chunks from the player wait up to this long, so that light"
                + " that changes again is sent once; 0 = as light-batch-ms)");
        }
        int batch = target.getInt("transport.batch-wait-ms", RECOMMENDED_BATCH_WAIT_MS);
        if (batch < RECOMMENDED_BATCH_WAIT_MS) {
            notes.add("transport.batch-wait-ms is " + batch + "; " + RECOMMENDED_BATCH_WAIT_MS
                + " is now recommended for lower bandwidth (1-250 allowed). Your value was kept.");
        }
        target.set("config-version", CONFIG_VERSION);
        return notes;
    }

    /**
     * Turns off, once, the two settings that earlier versions recommended and that make the world appear later.
     * Setting them again in the current file is kept.
     */
    private static List<String> removeTerrainDelays(Configuration target) {
        List<String> notes = new ArrayList<>();
        if (target.getBoolean("transport.near-terrain-first", false)) {
            target.set("transport.near-terrain-first", false);
            notes.add("transport.near-terrain-first: true -> false (terrain no longer waits; set it again to trade speed for traffic)");
        }
        double rate = target.getDouble("transport.terrain-chunks-per-second", 0);
        if (rate > 0) {
            target.set("transport.terrain-chunks-per-second", 0);
            notes.add("transport.terrain-chunks-per-second: " + rate + " -> 0 (terrain is no longer slowed down; "
                + "set it again to trade speed for traffic)");
        }
        return notes;
    }

    /**
     * Copies a 1.0.x file's choices into a freshly written current template. The old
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

    /** The old default (15 s) released plain terrain to slow phones that had already advertised NEB. */
    private static int initialWait(int configured) { return configured == 15000 ? 45000 : configured; }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
