package net.solecraft.headicons;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.key.InvalidKeyException;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextColor;
import org.bukkit.configuration.ConfigurationSection;

/** Immutable, validated configuration; a failed reload never replaces live settings. */
public record HeadIconSettings(
    boolean enabled, String defaultIcon, Map<String, Icon> icons,
    double heightAboveHead, float scale, int updateIntervalTicks, double movementThreshold,
    double viewDistance, boolean showToSelf, boolean hideWhenSneaking,
    boolean hideWhenInvisible, boolean hideInSpectator, boolean shadow, boolean seeThrough
) {
    private static final Pattern ID = Pattern.compile("[a-z0-9_-]{1,32}");

    public record Icon(Component text, String permission) {}

    public HeadIconSettings {
        icons = Collections.unmodifiableMap(new LinkedHashMap<>(icons));
    }

    public static HeadIconSettings load(ConfigurationSection config) {
        ConfigurationSection section = config.getConfigurationSection("icons");
        if (section == null || section.getKeys(false).isEmpty() || section.getKeys(false).size() > 64) {
            throw new IllegalArgumentException("icons must contain between 1 and 64 entries");
        }
        Map<String, Icon> icons = new LinkedHashMap<>();
        for (String id : section.getKeys(false)) {
            if (!ID.matcher(id).matches() || switch (id) {
                case "list", "off", "reset", "status", "set", "reload" -> true;
                default -> false;
            }) throw new IllegalArgumentException("Invalid or reserved icon ID: " + id);
            ConfigurationSection entry = section.getConfigurationSection(id);
            if (entry == null) throw new IllegalArgumentException("icons." + id + " must be a section");
            String text = entry.getString("text", "");
            if (text.isBlank() || text.codePointCount(0, text.length()) > 16
                || text.codePoints().anyMatch(c -> Character.isISOControl(c) || (c >= 0xd800 && c <= 0xdfff))) {
                throw new IllegalArgumentException("icons." + id + ".text must be 1-16 visible code points on one line");
            }
            String colorValue = entry.getString("color", "#ffffff");
            TextColor color = TextColor.fromHexString(colorValue);
            if (color == null || !colorValue.matches("#[0-9a-fA-F]{6}")) {
                throw new IllegalArgumentException("icons." + id + ".color must be #RRGGBB");
            }
            String font = entry.getString("font", "minecraft:default");
            Component component;
            try { component = Component.text(text, color).font(Key.key(font)); }
            catch (InvalidKeyException invalid) {
                throw new IllegalArgumentException("icons." + id + ".font must be a namespaced font key", invalid);
            }
            String permission = entry.getString("permission", "").trim();
            if (!permission.isEmpty() && !permission.matches("[a-z0-9_.-]{1,128}")) {
                throw new IllegalArgumentException("icons." + id + ".permission contains invalid characters");
            }
            icons.put(id, new Icon(component, permission));
        }
        String defaultIcon = config.getString("default-icon", "star");
        if (!defaultIcon.equals("off") && !icons.containsKey(defaultIcon)) {
            throw new IllegalArgumentException("default-icon must name an existing icon or off");
        }
        return new HeadIconSettings(bool(config, "enabled", true), defaultIcon, icons,
            bounded(config, "display.height-above-head", 0.6, 0, 4),
            (float) bounded(config, "display.scale", 1, 0.1, 4),
            integer(config, "display.update-interval-ticks", 5, 1, 20),
            bounded(config, "display.movement-threshold", 0.02, 0, 1),
            bounded(config, "display.view-distance", 32, 4, 64),
            bool(config, "display.show-to-self", true),
            bool(config, "display.hide-when-sneaking", true),
            bool(config, "display.hide-when-invisible", true),
            bool(config, "display.hide-in-spectator", true),
            bool(config, "display.shadow", true), bool(config, "display.see-through", false));
    }

    public static String normalize(String id) { return id.toLowerCase(Locale.ROOT); }

    private static boolean bool(ConfigurationSection config, String path, boolean fallback) {
        Object value = config.get(path, fallback);
        if (!(value instanceof Boolean flag)) throw new IllegalArgumentException(path + " must be true or false (without quotes)");
        return flag;
    }

    private static double bounded(ConfigurationSection config, String path, double fallback, double min, double max) {
        Object value = config.get(path, fallback);
        if (!(value instanceof Number number) || !Double.isFinite(number.doubleValue())
            || number.doubleValue() < min || number.doubleValue() > max) {
            throw new IllegalArgumentException(path + " must be a number between " + min + " and " + max);
        }
        return number.doubleValue();
    }

    private static int integer(ConfigurationSection config, String path, int fallback, int min, int max) {
        double value = bounded(config, path, fallback, min, max);
        if (value != Math.rint(value)) throw new IllegalArgumentException(path + " must be a whole number");
        return (int) value;
    }
}
