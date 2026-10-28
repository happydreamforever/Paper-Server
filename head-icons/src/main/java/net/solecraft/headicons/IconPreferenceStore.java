package net.solecraft.headicons;

import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

/** UUID-based choices, atomically saved before an in-memory change is acknowledged. */
public final class IconPreferenceStore {
    private final Path path;
    private Map<UUID, String> choices = new HashMap<>();

    public IconPreferenceStore(Path path) { this.path = path; }

    public void load() throws IOException {
        if (!Files.exists(path)) return;
        YamlConfiguration yaml = new YamlConfiguration();
        try { yaml.load(path.toFile()); }
        catch (InvalidConfigurationException invalid) { throw new IOException("Invalid icon preferences; file preserved", invalid); }
        Map<UUID, String> loaded = new HashMap<>();
        for (String id : yaml.getKeys(false)) {
            try {
                Object value = yaml.get(id);
                if (!(value instanceof String icon) || !icon.matches("[a-z0-9_-]{1,32}")) {
                    throw new IllegalArgumentException("Invalid icon choice");
                }
                loaded.put(UUID.fromString(id), icon);
            } catch (IllegalArgumentException invalid) {
                throw new IOException("Invalid preference for " + id + "; file preserved", invalid);
            }
        }
        choices = loaded;
    }

    public String get(UUID player) { return choices.get(player); }

    /** null removes the override and restores the configurable default. */
    public void set(UUID player, String icon) throws IOException {
        if (icon != null && !icon.matches("[a-z0-9_-]{1,32}")) throw new IllegalArgumentException("Invalid icon ID");
        if (Objects.equals(choices.get(player), icon)) return;
        Map<UUID, String> next = new HashMap<>(choices);
        if (icon == null) next.remove(player); else next.put(player, icon);
        YamlConfiguration yaml = new YamlConfiguration();
        next.entrySet().stream().sorted(Map.Entry.comparingByKey())
            .forEach(entry -> yaml.set(entry.getKey().toString(), entry.getValue()));
        Files.createDirectories(path.toAbsolutePath().getParent());
        Path temporary = Files.createTempFile(path.toAbsolutePath().getParent(), "head-icons-", ".tmp");
        try {
            try (FileOutputStream output = new FileOutputStream(temporary.toFile())) {
                output.write(yaml.saveToString().getBytes(StandardCharsets.UTF_8));
                output.getFD().sync();
            }
            try { Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException unsupported) { Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING); }
            choices = next;
        } finally { Files.deleteIfExists(temporary); }
    }
}
