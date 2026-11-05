package net.solecraft.networkcompression.transport.wire;

import com.github.luben.zstd.*;
import java.nio.ByteBuffer;

/** Per-connection, per-direction magicless Zstd streams used by NEB 1.21.11. */
public final class NebCompression implements AutoCloseable {
    public static final int MAX_RAW = 1024 * 1024;
    private final ZstdCompressCtx encoder = new ZstdCompressCtx();
    private final ZstdDecompressCtx decoder = new ZstdDecompressCtx();
    public NebCompression() {
        encoder.setLevel(3).setContentSize(false).setMagicless(true).setWindowLog(21);
        decoder.setMagicless(true);
    }
    public byte[] compress(byte[] bytes) {
        if (bytes.length == 0 || bytes.length > MAX_RAW) throw new IllegalArgumentException("Invalid NEB raw size");
        ByteBuffer input = ByteBuffer.allocateDirect(bytes.length).put(bytes); input.flip();
        ByteBuffer output = ByteBuffer.allocateDirect((int) Zstd.compressBound(bytes.length) + 64);
        while (!encoder.compressDirectByteBufferStream(output, input, EndDirective.FLUSH)) {
            if (!output.hasRemaining()) throw new IllegalArgumentException("NEB compression output overflow");
        }
        output.flip(); byte[] result = new byte[output.remaining()]; output.get(result); return result;
    }
    public byte[] decompress(byte[] bytes, int length) {
        if (length < 1 || length > MAX_RAW || bytes.length > MAX_RAW + 65536) throw new IllegalArgumentException("NEB decompression limit");
        ByteBuffer input = ByteBuffer.allocateDirect(bytes.length).put(bytes); input.flip();
        ByteBuffer output = ByteBuffer.allocateDirect(length);
        decoder.decompressDirectByteBufferStream(output, input);
        if (input.hasRemaining() || output.position() != length) throw new IllegalArgumentException("NEB decompressed size mismatch");
        output.flip(); byte[] result = new byte[length]; output.get(result); return result;
    }
    @Override public void close() { encoder.close(); decoder.close(); }
}
