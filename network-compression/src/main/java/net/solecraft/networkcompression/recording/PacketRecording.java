package net.solecraft.networkcompression.recording;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.util.AttributeKey;
import java.io.*;
import java.nio.file.*;
import java.util.Objects;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Optional raw test data; never waits for disk on the networking thread. */
public final class PacketRecording {
    private static final AttributeKey<PacketRecording> KEY = AttributeKey.valueOf("solecraft.packet-recording.v1");
    private static final int MAX_RECORD = 2 * 1024 * 1024;
    /**
     * Records waiting for the writer thread. Bounded by bytes, not by count: one chunk batch is
     * dozens of ~40 KB packets arriving at once, which a short count-bounded queue had to drop.
     */
    static final long MAX_QUEUED_BYTES = 16L * 1024 * 1024;
    /** Default per-connection limit (64 MiB), used when no explicit limit is configured. */
    public static final long DEFAULT_LIMIT = 64L * 1024 * 1024;
    private static final Logger DEFAULT_LOGGER = Logger.getLogger("SolecraftNetworkCompression");
    private final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<>();
    private final long start = System.nanoTime();
    private final long limit;
    private final Logger logger;
    private long accepted, dropped, queuedBytes;
    private boolean limitReached;
    private volatile boolean closed;

    /** Recording switch, output folder, per-connection byte limit and log destination from config.yml. */
    public record Settings(boolean enabled, Path directory, long limitBytes, Logger logger) {
        public static final Settings DISABLED = new Settings(false, Path.of("packet-recordings"), DEFAULT_LIMIT);
        public Settings(boolean enabled, Path directory, long limitBytes) {
            this(enabled, directory, limitBytes, DEFAULT_LOGGER);
        }
        public Settings { Objects.requireNonNull(logger, "logger"); }
    }

    private PacketRecording(Channel channel, Path directory, long limit, Logger logger) {
        this.limit = limit;
        this.logger = logger;
        channel.closeFuture().addListener(f -> closed = true);
        Thread worker = new Thread(() -> write(directory, channel.id().asLongText()), "solecraft-packet-recording");
        worker.setDaemon(true);
        worker.start();
    }
    public static void capture(Channel channel, boolean enabled, Path directory,
                               String view, String direction, String type, ByteBuf bytes) {
        capture(channel, new Settings(enabled, directory, DEFAULT_LIMIT), view, direction, type, bytes);
    }
    public static void capture(Channel channel, Settings settings, String view, String direction, String type, ByteBuf bytes) {
        if (!settings.enabled()) return;
        try {
            PacketRecording recorder = channel.attr(KEY).get();
            if (recorder == null) {
                recorder = new PacketRecording(channel, settings.directory(), settings.limitBytes(), settings.logger());
                channel.attr(KEY).set(recorder); // Called only on the channel event loop.
            }
            recorder.offer(view, direction, type, bytes);
        } catch (RuntimeException failure) {
            settings.logger().warning("Packet recording unavailable: " + failure);
        }
    }
    private synchronized void offer(String view, String direction, String type, ByteBuf bytes) {
        int size = bytes.readableBytes();
        if (accepted + size + 1024 > limit) limitReached = true;
        if (closed || size > MAX_RECORD || limitReached || queuedBytes + size + 1024 > MAX_QUEUED_BYTES) {
            dropped++; return;
        }
        try {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream(size + 128);
            DataOutputStream record = new DataOutputStream(buffer);
            record.writeLong(System.nanoTime() - start);
            record.writeUTF(view); record.writeUTF(direction); record.writeUTF(type == null ? "unknown" : type);
            record.writeInt(size);
            byte[] body = new byte[size]; bytes.getBytes(bytes.readerIndex(), body); record.write(body);
            byte[] encoded = buffer.toByteArray();
            queue.add(encoded);
            queuedBytes += encoded.length;
            accepted += encoded.length + 4;
        } catch (IOException impossible) { dropped++; }
    }
    private byte[] next() throws InterruptedException {
        byte[] record = queue.poll(250, TimeUnit.MILLISECONDS);
        if (record != null) synchronized (this) { queuedBytes -= record.length; }
        return record;
    }
    private void write(Path directory, String id) {
        Path file = directory.resolve(System.currentTimeMillis() + "-" + id + ".scpr");
        try {
            Files.createDirectories(directory);
            try (DataOutputStream output = new DataOutputStream(new BufferedOutputStream(
                    Files.newOutputStream(file, StandardOpenOption.CREATE_NEW), 1 << 16))) {
                output.writeBytes("SCPR"); output.writeInt(1);
                logger.info("Packet recording started: " + file.toAbsolutePath());
                while (!closed || !queue.isEmpty()) {
                    byte[] record = next();
                    if (record != null) { output.writeInt(record.length); output.write(record); }
                    // Flush only once caught up, so a burst is written in large blocks.
                    if (queue.isEmpty()) output.flush();
                }
            }
            synchronized (this) {
                Files.writeString(Path.of(file + ".txt"), "format=1\naccepted_bytes=" + accepted + "\ndropped_records=" + dropped
                    + "\nlimit_bytes=" + limit + "\nlimit_reached=" + limitReached + "\n");
                logger.info("Packet recording finished: " + file + " (" + accepted + " bytes, " + dropped + " records dropped"
                    + (limitReached ? ", size limit reached" : "") + ")");
            }
        } catch (Exception failure) {
            closed = true; queue.clear();
            logger.log(Level.WARNING, "Packet recording stopped: " + failure);
        }
    }
}
