package net.solecraft.networkcompression.recording;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.util.AttributeKey;
import java.io.*;
import java.nio.file.*;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Optional raw test data; never waits for disk on the networking thread. */
public final class PacketRecording {
    private static final AttributeKey<PacketRecording> KEY = AttributeKey.valueOf("solecraft.packet-recording.v1");
    private static final int MAX_RECORD = 2 * 1024 * 1024;
    /** Default per-connection limit (64 MiB), used when no explicit limit is configured. */
    public static final long DEFAULT_LIMIT = 64L * 1024 * 1024;
    private final ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(16);
    private final long start = System.nanoTime();
    private final long limit;
    private long accepted, dropped;
    private boolean limitReached;
    private volatile boolean closed;

    /** Recording switch, output folder and per-connection byte limit from config.yml. */
    public record Settings(boolean enabled, Path directory, long limitBytes) {
        public static final Settings DISABLED = new Settings(false, Path.of("packet-recordings"), DEFAULT_LIMIT);
    }

    private PacketRecording(Channel channel, Path directory, long limit) {
        this.limit = limit;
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
                recorder = new PacketRecording(channel, settings.directory(), settings.limitBytes());
                channel.attr(KEY).set(recorder); // Called only on the channel event loop.
            }
            recorder.offer(view, direction, type, bytes);
        } catch (RuntimeException failure) {
            System.err.println("[packet-recording] capture unavailable: " + failure.getClass().getSimpleName());
        }
    }
    private synchronized void offer(String view, String direction, String type, ByteBuf bytes) {
        int size = bytes.readableBytes();
        if (accepted + size + 1024 > limit) limitReached = true;
        if (closed || size > MAX_RECORD || limitReached || queue.remainingCapacity() == 0) {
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
            if (queue.offer(encoded)) accepted += encoded.length + 4; else dropped++;
        } catch (IOException impossible) { dropped++; }
    }
    private void write(Path directory, String id) {
        Path file = directory.resolve(System.currentTimeMillis() + "-" + id + ".scpr");
        try {
            Files.createDirectories(directory);
            try (DataOutputStream output = new DataOutputStream(new BufferedOutputStream(
                    Files.newOutputStream(file, StandardOpenOption.CREATE_NEW)))) {
                output.writeBytes("SCPR"); output.writeInt(1);
                System.out.println("[packet-recording] started " + file.toAbsolutePath());
                while (!closed || !queue.isEmpty()) {
                    byte[] record = queue.poll(250, TimeUnit.MILLISECONDS);
                    if (record != null) { output.writeInt(record.length); output.write(record); }
                    output.flush();
                }
            }
            synchronized (this) {
                Files.writeString(Path.of(file + ".txt"), "format=1\naccepted_bytes=" + accepted + "\ndropped_records=" + dropped
                    + "\nlimit_bytes=" + limit + "\nlimit_reached=" + limitReached + "\n");
            }
            System.out.println("[packet-recording] finished " + file + " dropped=" + dropped);
        } catch (Exception failure) {
            closed = true; queue.clear();
            System.err.println("[packet-recording] stopped: " + failure);
        }
    }
}
