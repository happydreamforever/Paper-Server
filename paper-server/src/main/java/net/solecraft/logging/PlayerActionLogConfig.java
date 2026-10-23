package net.solecraft.logging;

import io.papermc.paper.configuration.ConfigurationPart;
import org.spongepowered.configurate.objectmapping.meta.Comment;

/** Settings under logging.player-actions in paper-global.yml. */
public final class PlayerActionLogConfig extends ConfigurationPart {
    @Comment("Write structured [player-action] and [player-network] records to the normal server logs.")
    public boolean enabled = true;
    public boolean sessions = true;
    public boolean movement = true;
    @Comment("Minimum seconds between movement records per player. Rotation alone is ignored. Minimum 1.")
    public int movementIntervalSeconds = 5;
    public boolean gameplay = true;
    public boolean commands = true;
    @Comment("Include command arguments, which may contain passwords. The default records only the command name and argument count.")
    public boolean commandArguments = false;
    public boolean cancelledActions = true;
    @Comment("Maximum detailed gameplay records per player per second. Session records are always retained. Minimum 1.")
    public int maxEventsPerPlayerPerSecond = 20;
    public boolean network = true;
    @Comment("Seconds between NEB traffic/cache summaries, even when the client HUD is closed. Minimum 1.")
    public int networkSummaryIntervalSeconds = 10;
    @Comment("Also log individual full chunks and references. Detail is limited to 20 records per connection per 10 seconds.")
    public boolean networkChunkDetails = false;
}
