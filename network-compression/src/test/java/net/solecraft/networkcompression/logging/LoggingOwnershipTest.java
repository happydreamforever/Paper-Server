package net.solecraft.networkcompression.logging;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.Test;

class LoggingOwnershipTest {
    @Test void activeLegacyLoggerIsDisabledBeforeReplacement() {
        PluginManager manager = mock(PluginManager.class);
        Plugin legacy = mock(Plugin.class);
        when(manager.getPlugin("SolecraftNetworkLogging")).thenReturn(legacy);
        when(legacy.isEnabled()).thenReturn(true);
        assertTrue(NetworkLoggingService.retireLegacyLogger(manager));
        verify(manager).disablePlugin(legacy);
    }

    @Test void absentOrDisabledLoggerNeedsNoDisable() {
        PluginManager manager = mock(PluginManager.class);
        assertFalse(NetworkLoggingService.retireLegacyLogger(manager));
        Plugin legacy = mock(Plugin.class);
        when(manager.getPlugin("SolecraftNetworkLogging")).thenReturn(legacy);
        assertFalse(NetworkLoggingService.retireLegacyLogger(manager));
        verify(manager, never()).disablePlugin(any());
    }

    @Test void activationCheckpointMatchesTheInstalledCounterAndDoesNotConsumeData() {
        TrafficCounter counter = new TrafficCounter();
        EmbeddedChannel channel = new EmbeddedChannel(counter);
        var tx = Unpooled.wrappedBuffer(new byte[] {1,2,3});
        var rx = Unpooled.wrappedBuffer(new byte[] {4,5});
        channel.writeOutbound(tx); channel.writeInbound(rx);
        assertEquals(new NetworkLoggingService.WireSnapshot(3, 2), NetworkLoggingService.wireSnapshot(channel));
        assertSame(tx, channel.readOutbound()); assertSame(rx, channel.readInbound());
        tx.release(); rx.release(); channel.finishAndReleaseAll();
        EmbeddedChannel uninstrumented = new EmbeddedChannel();
        assertNull(NetworkLoggingService.wireSnapshot(uninstrumented));
        uninstrumented.finishAndReleaseAll();
    }
}
