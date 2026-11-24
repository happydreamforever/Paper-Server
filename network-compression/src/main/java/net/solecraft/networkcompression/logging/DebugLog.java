package net.solecraft.networkcompression.logging;

import com.google.gson.JsonObject;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Optional development log of JSON lines. File output uses one background thread, a bounded
 * queue, one file per day and a size limit; when the queue is full lines are dropped and counted,
 * so callers on the Netty event loop never wait for disk.
 */
public final class DebugLog implements AutoCloseable {
    public static final DebugLog DISABLED = new DebugLog(null, null);
    private final Consumer<String> output;
    private final FileSink files;

    private DebugLog(Consumer<String> output, FileSink files) {
        this.output = output;
        this.files = files;
    }

    /** Sends every line to {@code output}; used by tests and embedders. */
    public static DebugLog to(Consumer<String> output) {
        return new DebugLog(output, null);
    }

    /** Writes {@code network-YYYY-MM-DD[.N].jsonl} files under {@code directory}. */
    public static DebugLog files(Path directory, long maxFileBytes) {
        FileSink writer = new FileSink(directory, maxFileBytes);
        return new DebugLog(writer::offer, writer);
    }

    public boolean enabled() { return output != null; }

    /** Adds {@code log} and {@code logged_utc} and queues one JSON line. */
    public void write(String log, JsonObject event) {
        if (output == null) return;
        JsonObject line = new JsonObject();
        line.addProperty("log", log);
        line.addProperty("logged_utc", Instant.now().toString());
        event.entrySet().forEach(entry -> line.add(entry.getKey(), entry.getValue()));
        output.accept(line.toString());
    }

    @Override public void close() {
        if (files != null) files.close();
    }

    static final class FileSink implements AutoCloseable {
        private final BlockingQueue<String> queue = new ArrayBlockingQueue<>(16384);
        private final AtomicLong dropped = new AtomicLong();
        private final Path directory;
        private final long maxFileBytes;
        private final Thread thread;
        private volatile boolean closed;

        FileSink(Path directory, long maxFileBytes) {
            this.directory = directory;
            this.maxFileBytes = Math.max(1, maxFileBytes);
            thread = new Thread(this::run, "solecraft-network-debug-log");
            thread.setDaemon(true);
            thread.start();
        }

        void offer(String line) {
            if (closed || !queue.offer(line)) dropped.incrementAndGet();
        }

        private void run() {
            BufferedWriter out = null;
            LocalDate day = null;
            long written = 0;
            try {
                Files.createDirectories(directory);
                while (!closed || !queue.isEmpty()) {
                    String line = queue.poll(250, TimeUnit.MILLISECONDS);
                    if (line == null) {
                        if (out != null) out.flush();
                        continue;
                    }
                    LocalDate today = LocalDate.now();
                    if (out == null || !today.equals(day) || written >= maxFileBytes) {
                        if (out != null) out.close();
                        Path file = nextFile(today);
                        written = Files.exists(file) ? Files.size(file) : 0;
                        out = Files.newBufferedWriter(file, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                        day = today;
                    }
                    long lost = dropped.getAndSet(0);
                    if (lost > 0) {
                        String notice = "{\"log\":\"debug-log\",\"logged_utc\":\"" + Instant.now() + "\",\"dropped_lines\":" + lost + "}";
                        out.write(notice); out.newLine(); written += notice.length() + 1;
                    }
                    out.write(line); out.newLine();
                    written += line.getBytes(StandardCharsets.UTF_8).length + 1;
                }
            } catch (IOException | InterruptedException failure) {
                closed = true;
                queue.clear();
                java.util.logging.Logger.getLogger("SolecraftNetworkCompression").warning("Debug log stopped: " + failure);
            } finally {
                if (out != null) {
                    try { out.close(); } catch (IOException ignored) { /* Best effort on shutdown. */ }
                }
            }
        }

        /** Today's first file that still has room; later parts get a numeric suffix. */
        private Path nextFile(LocalDate day) throws IOException {
            for (int part = 0; ; part++) {
                Path file = directory.resolve("network-" + day + (part == 0 ? "" : "." + part) + ".jsonl");
                if (!Files.exists(file) || Files.size(file) < maxFileBytes) return file;
            }
        }

        @Override public void close() {
            closed = true;
            try { thread.join(2000); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        }
    }
}
