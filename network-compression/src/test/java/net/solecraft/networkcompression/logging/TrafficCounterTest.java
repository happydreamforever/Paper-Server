package net.solecraft.networkcompression.logging;

import static org.junit.jupiter.api.Assertions.*;

import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;

class TrafficCounterTest {
    @Test void countsBothDirectionsWithoutConsumingOrChangingFrames() {
        TrafficCounter counter = new TrafficCounter();
        EmbeddedChannel channel = new EmbeddedChannel(counter);
        var input = Unpooled.wrappedBuffer(new byte[] {1, 2, 3});
        assertTrue(channel.writeInbound(input)); assertSame(input, channel.readInbound());
        assertEquals(3, counter.rxBytes()); assertEquals(0, input.readerIndex()); input.release();
        var output = Unpooled.wrappedBuffer(new byte[] {4, 5});
        assertTrue(channel.writeOutbound(output)); assertSame(output, channel.readOutbound());
        assertEquals(2, counter.txBytes()); assertEquals(0, output.readerIndex()); output.release();
        channel.finishAndReleaseAll();
    }

    @Test void ignoresNonByteBufMessagesWithoutBlockingThem() {
        TrafficCounter counter = new TrafficCounter();
        EmbeddedChannel channel = new EmbeddedChannel(counter);
        Object marker = new Object();
        assertTrue(channel.writeOutbound(marker)); assertSame(marker, channel.readOutbound());
        assertEquals(0, counter.txBytes()); assertEquals(0, counter.rxBytes());
        channel.finishAndReleaseAll();
    }
}
