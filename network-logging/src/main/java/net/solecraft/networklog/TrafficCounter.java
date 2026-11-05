package net.solecraft.networklog;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;

/** Accessed exclusively on the connection's event loop. Counts attempted writes, not TCP acknowledgements. */
public final class TrafficCounter extends ChannelDuplexHandler {
    long tx, rx;
    @Override public void channelRead(ChannelHandlerContext ctx, Object message) throws Exception {
        if (message instanceof ByteBuf bytes) rx += bytes.readableBytes();
        ctx.fireChannelRead(message);
    }
    @Override public void write(ChannelHandlerContext ctx, Object message, ChannelPromise promise) throws Exception {
        if (message instanceof ByteBuf bytes) tx += bytes.readableBytes();
        ctx.write(message, promise);
    }
}
