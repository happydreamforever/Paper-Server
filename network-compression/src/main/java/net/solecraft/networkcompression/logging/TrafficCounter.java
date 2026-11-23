package net.solecraft.networkcompression.logging;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import net.solecraft.networkcompression.metrics.TrafficMeter;

/** Counts attempted framed game writes, socket flushes and reads without consuming buffers. Event-loop confined. */
final class TrafficCounter extends ChannelDuplexHandler {
    private final TrafficMeter meter;

    TrafficCounter() {
        this(new TrafficMeter(System.nanoTime()));
    }

    TrafficCounter(TrafficMeter meter) {
        this.meter = meter;
    }

    @Override public void channelRead(ChannelHandlerContext context, Object message) throws Exception {
        if (message instanceof ByteBuf bytes) meter.read(bytes.readableBytes(), System.nanoTime());
        context.fireChannelRead(message);
    }

    @Override public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) throws Exception {
        if (message instanceof ByteBuf bytes) meter.write(bytes.readableBytes(), System.nanoTime());
        context.write(message, promise);
    }

    @Override public void flush(ChannelHandlerContext context) throws Exception {
        meter.flush(System.nanoTime());
        context.flush();
    }

    long txBytes() { return meter.txBytes(); }
    long rxBytes() { return meter.rxBytes(); }
}
