package io.papermc.paper.configuration;

import net.minecraft.core.RegistryAccess;
import org.spongepowered.configurate.serialize.SerializationException;

/** Creates Paper's complete mapped default configuration without importing the server's test suite. */
public final class NetworkCompressionTestConfiguration {
    private NetworkCompressionTestConfiguration() {
    }

    public static void install(RegistryAccess registryAccess) {
        if (GlobalConfiguration.get() != null) return;
        try {
            GlobalConfiguration.set(PaperConfigurations.createForTesting(registryAccess)
                    .require(GlobalConfiguration.class));
        } catch (SerializationException failure) {
            throw new IllegalStateException("Could not create Paper test configuration", failure);
        }
    }
}
