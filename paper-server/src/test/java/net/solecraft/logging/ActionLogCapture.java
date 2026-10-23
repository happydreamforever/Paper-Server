package net.solecraft.logging;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.List;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;

/** Captures the actual structured logger, not a copy of its formatting logic. */
public final class ActionLogCapture extends AbstractAppender implements AutoCloseable {
    private final Logger logger = (Logger) LogManager.getLogger("net.solecraft.player-actions");
    public final List<JsonObject> actions = new ArrayList<>();
    public final List<JsonObject> network = new ArrayList<>();
    public ActionLogCapture() { super("action-test-capture", null, null, true); start(); logger.addAppender(this); }
    @Override public void append(LogEvent event) {
        String message = event.getMessage().getFormattedMessage();
        if (message.startsWith("[player-action] ")) actions.add(JsonParser.parseString(message.substring(16)).getAsJsonObject());
        if (message.startsWith("[player-network] ")) network.add(JsonParser.parseString(message.substring(17)).getAsJsonObject());
    }
    @Override public void close() { logger.removeAppender(this); stop(); }
}
