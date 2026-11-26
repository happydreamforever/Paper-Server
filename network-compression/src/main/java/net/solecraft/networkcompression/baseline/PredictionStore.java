package net.solecraft.networkcompression.baseline;

import com.github.luben.zstd.ZstdCompressCtx;
import com.github.luben.zstd.ZstdDecompressCtx;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Generated baseline regions kept on disk, so that each is generated once and read afterwards.
 * <p>
 * One file per region, {@code r.<x>.<z>.neb}: the packet bodies of its chunks, compressed together. A folder
 * holds the copies of one generation (seed, game version and procedure), so copies that no longer match are
 * never read. A damaged file is deleted and its region generated again.
 */
public final class PredictionStore implements AutoCloseable {
    private static final int MAGIC = 0x4E425247, VERSION = 1, HEADER = 9, LEVEL = 9;
    static final int CHUNKS = BaselineWorld.REGION * BaselineWorld.REGION;
    /** Far above any real region; refuses to allocate for a damaged header. */
    private static final int MAX_RAW = 64 * 1024 * 1024;
    private static final Pattern NAME = Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)\\.neb");
    private static final String EXPORTED = "exported.txt";

    private final Path folder;
    private final long limit;
    private final Logger log;
    private final Set<Long> present = ConcurrentHashMap.newKeySet();
    /** Regions whose chunks have been written into the real world by pre-generation. */
    private final Set<Long> exported = ConcurrentHashMap.newKeySet();
    private final AtomicLong bytes = new AtomicLong();
    private volatile boolean full;
    private final ExecutorService io = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "neb-prediction-store");
        thread.setDaemon(true);
        return thread;
    });

    private PredictionStore(Path folder, long limit, Logger log) {
        this.folder = folder; this.limit = limit; this.log = log;
    }

    /** Opens (and creates) the folder of one generation, which {@code identity} names. */
    public static PredictionStore open(Path root, String identity, long limitBytes, Logger log) throws IOException {
        Path folder = root.resolve(identity);
        Files.createDirectories(folder);
        PredictionStore store = new PredictionStore(folder, limitBytes, log);
        try (DirectoryStream<Path> files = Files.newDirectoryStream(folder)) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                Matcher match = NAME.matcher(name);
                if (match.matches()) {
                    store.present.add(BaselineWorld.regionKey(Integer.parseInt(match.group(1)), Integer.parseInt(match.group(2))));
                    store.bytes.addAndGet(Files.size(file));
                } else if (name.endsWith(".tmp")) Files.deleteIfExists(file);
            }
        }
        Path list = folder.resolve(EXPORTED);
        if (Files.isRegularFile(list)) {
            for (String line : Files.readAllLines(list, StandardCharsets.US_ASCII)) {
                try { store.exported.add(Long.parseLong(line.trim())); } catch (NumberFormatException cutOff) { /* an unfinished last line */ }
            }
        }
        return store;
    }

    public Path folder() { return folder; }

    public boolean has(long key) { return present.contains(key); }

    public boolean wasExported(long key) { return exported.contains(key); }

    public int regions() { return present.size(); }

    public long bytes() { return bytes.get(); }

    /** True when the size limit has stopped new copies from being kept. */
    public boolean isFull() { return full; }

    /** The chunk bodies of a stored region, or null when it cannot be read. */
    public CompletableFuture<byte[][]> load(long key) {
        return CompletableFuture.supplyAsync(() -> {
            Path file = file(key);
            try {
                return decode(Files.readAllBytes(file));
            } catch (NoSuchFileException gone) {
                present.remove(key);
                return null;
            } catch (IOException | RuntimeException damaged) {
                log.warning("Dropping the unreadable terrain copy " + file.getFileName() + ": " + damaged);
                delete(key);
                return null;
            }
        }, io);
    }

    /** Keeps a region unless the size limit is reached; {@code bodies} must not change afterwards. */
    public CompletableFuture<Void> save(long key, byte[][] bodies) {
        return CompletableFuture.runAsync(() -> {
            if (present.contains(key)) return;
            Path file = file(key), partial = file.resolveSibling(file.getFileName() + ".tmp");
            try {
                byte[] data = encode(bodies);
                if (bytes.get() + data.length > limit) {
                    if (!full) log.warning("The terrain copies reached their size limit (transport.prediction-store-max-mb); "
                        + "further regions are generated each time they are needed.");
                    full = true;
                    return;
                }
                Files.write(partial, data);
                Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                present.add(key);
                bytes.addAndGet(data.length);
            } catch (IOException | RuntimeException failure) {
                log.warning("Could not keep the terrain copy " + file.getFileName() + ": " + failure);
            }
        }, io);
    }

    public CompletableFuture<Void> markExported(long key) {
        return CompletableFuture.runAsync(() -> {
            if (!exported.add(key)) return;
            try {
                Files.writeString(folder.resolve(EXPORTED), key + "\n", StandardCharsets.US_ASCII,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException failure) {
                log.warning("Could not record a pre-generated region: " + failure);
            }
        }, io);
    }

    private void delete(long key) {
        Path file = file(key);
        try {
            long size = Files.size(file);
            Files.delete(file);
            bytes.addAndGet(-size);
        } catch (IOException ignored) { /* already gone */ }
        present.remove(key);
    }

    private Path file(long key) { return folder.resolve("r." + (int) key + "." + (int) (key >> 32) + ".neb"); }

    static byte[] encode(byte[][] bodies) {
        if (bodies.length != CHUNKS) throw new IllegalArgumentException("a region has " + CHUNKS + " chunks");
        int length = 0;
        for (byte[] body : bodies) length = Math.addExact(length, 4 + body.length);
        if (length > MAX_RAW) throw new IllegalArgumentException("region too large: " + length);
        ByteBuffer raw = ByteBuffer.allocate(length);
        for (byte[] body : bodies) raw.putInt(body.length).put(body);
        try (ZstdCompressCtx compressor = new ZstdCompressCtx()) {
            compressor.setLevel(LEVEL);
            compressor.setChecksum(true);
            byte[] packed = compressor.compress(raw.array());
            return ByteBuffer.allocate(HEADER + packed.length).putInt(MAGIC).put((byte) VERSION).putInt(length).put(packed).array();
        }
    }

    /** Throws on damaged data. */
    static byte[][] decode(byte[] data) {
        ByteBuffer in = ByteBuffer.wrap(data);
        if (data.length <= HEADER || in.getInt() != MAGIC || in.get() != VERSION) throw new IllegalArgumentException("not a terrain copy");
        int length = in.getInt();
        if (length < CHUNKS * 4 || length > MAX_RAW) throw new IllegalArgumentException("terrain copy length " + length);
        byte[] packed = new byte[in.remaining()];
        in.get(packed);
        ByteBuffer raw;
        try (ZstdDecompressCtx decompressor = new ZstdDecompressCtx()) {
            byte[] unpacked = decompressor.decompress(packed, length);
            if (unpacked.length != length) throw new IllegalArgumentException("terrain copy is cut short");
            raw = ByteBuffer.wrap(unpacked);
        }
        byte[][] bodies = new byte[CHUNKS][];
        for (int i = 0; i < CHUNKS; i++) {
            int size = raw.getInt();
            if (size < 1 || size > raw.remaining()) throw new IllegalArgumentException("chunk length " + size);
            bodies[i] = new byte[size];
            raw.get(bodies[i]);
        }
        if (raw.hasRemaining()) throw new IllegalArgumentException("trailing bytes in a terrain copy");
        return bodies;
    }

    /** The regions stored, for tests and pre-generation. */
    Set<Long> keys() { return new HashSet<>(present); }

    /** Finishes pending writes. */
    @Override public void close() {
        io.shutdown();
        try {
            if (!io.awaitTermination(10, TimeUnit.SECONDS)) io.shutdownNow();
        } catch (InterruptedException interrupted) {
            io.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
