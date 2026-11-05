package net.solecraft.networkcompression.logging;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;

/** Counts attempted framed game writes and reads without consuming the buffers. Event-loop confined. */
final class TrafficCounter extends ChannelDuplexHandler {
    private long txBytes;
    private long rxBytes;

    @Override public void channelRead(ChannelHandlerContext context, Object message) throws Exception {
        if (message instanceof ByteBuf bytes) rxBytes += bytes.readableBytes();
        context.fireChannelRead(message);
    }

    @Override public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) throws Exception {
        if (message instanceof ByteBuf bytes) txBytes += bytes.readableBytes();
        context.write(message, promise);
    }

    long txBytes() { return txBytes; }
    long rxBytes() { return rxBytes; }
}
