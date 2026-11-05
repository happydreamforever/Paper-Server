package net.solecraft.networkcompression.transport;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;

import net.minecraft.network.PacketDecoder;
import net.minecraft.network.PacketListener;
import net.minecraft.network.ProtocolInfo;
import org.junit.jupiter.api.Test;

class NebProtocolAccessTest {
    @Test
    @SuppressWarnings("unchecked")
    void readsEachActualDecoderProtocolWithoutAPatchedMinecraftGetter() {
        ProtocolInfo<PacketListener> first = mock(ProtocolInfo.class);
        ProtocolInfo<PacketListener> second = mock(ProtocolInfo.class);
        NebPaperConnection.verifyCompatibility();
        assertSame(first, NebPaperConnection.protocolInfo(new PacketDecoder<>(first)));
        assertSame(second, NebPaperConnection.protocolInfo(new PacketDecoder<>(second)));
    }
}
