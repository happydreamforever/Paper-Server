package net.solecraft.networklog;

import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TrafficCounterTest {
    @Test void countsBothDirectionsWithoutConsumingOrChangingBytes() {
        TrafficCounter counter = new TrafficCounter();
        EmbeddedChannel channel = new EmbeddedChannel(counter);
        var input = Unpooled.wrappedBuffer(new byte[]{1,2,3});
        assertTrue(channel.writeInbound(input)); assertSame(input, channel.readInbound());
        assertEquals(3, counter.rx); assertEquals(0, input.readerIndex()); input.release();
        var output = Unpooled.wrappedBuffer(new byte[]{4,5});
        assertTrue(channel.writeOutbound(output)); assertSame(output, channel.readOutbound());
        assertEquals(2, counter.tx); assertEquals(0, output.readerIndex()); output.release();
        channel.finishAndReleaseAll();
    }
}
