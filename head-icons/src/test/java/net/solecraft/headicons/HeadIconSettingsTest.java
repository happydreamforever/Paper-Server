package net.solecraft.headicons;

import static org.junit.jupiter.api.Assertions.*;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.TextComponent;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

class HeadIconSettingsTest {
    static YamlConfiguration defaults() {
        return YamlConfiguration.loadConfiguration(new InputStreamReader(
            HeadIconSettingsTest.class.getResourceAsStream("/config.yml"), StandardCharsets.UTF_8));
    }

    @Test void shippedConfigurationIsValidAndUsesNativeFont() {
        HeadIconSettings settings = HeadIconSettings.load(defaults());
        assertEquals("star", settings.defaultIcon());
        assertEquals(5, settings.updateIntervalTicks());
        assertEquals(32, settings.viewDistance());
        assertEquals("★", ((TextComponent) settings.icons().get("star").text()).content());
        assertEquals(Key.key("minecraft:default"), settings.icons().get("star").text().font());
        assertTrue(settings.hideWhenInvisible());
        assertThrows(UnsupportedOperationException.class, () -> settings.icons().clear());
    }

    @Test void acceptsCustomFontSupplementaryEmojiAndLiteralFormatting() {
        YamlConfiguration config = defaults();
        config.set("icons.custom.text", "\uE000");
        config.set("icons.custom.font", "solecraft:head_icons");
        config.set("icons.emoji.text", "😂");
        config.set("icons.literal.text", "<red>VIP");
        HeadIconSettings settings = HeadIconSettings.load(config);
        assertEquals(Key.key("solecraft:head_icons"), settings.icons().get("custom").text().font());
        assertEquals("😂", ((TextComponent) settings.icons().get("emoji").text()).content());
        assertEquals("<red>VIP", ((TextComponent) settings.icons().get("literal").text()).content());
    }

    @Test void rejectsInvalidGlyphsColorsAndMissingDefault() {
        for (Object value : new Object[] {"", "line\nbreak", "\ud800", "x".repeat(17)}) {
            YamlConfiguration config = defaults(); config.set("icons.star.text", value);
            assertThrows(IllegalArgumentException.class, () -> HeadIconSettings.load(config));
        }
        YamlConfiguration color = defaults(); color.set("icons.star.color", "gold");
        assertThrows(IllegalArgumentException.class, () -> HeadIconSettings.load(color));
        YamlConfiguration missing = defaults(); missing.set("default-icon", "deleted");
        assertThrows(IllegalArgumentException.class, () -> HeadIconSettings.load(missing));
    }

    @Test void rejectsInvalidRangesFractionalIntervalsAndReservedIds() {
        for (Object value : new Object[] {0, 21, 1.5, "five", Double.NaN}) {
            YamlConfiguration config = defaults(); config.set("display.update-interval-ticks", value);
            assertThrows(IllegalArgumentException.class, () -> HeadIconSettings.load(config));
        }
        YamlConfiguration range = defaults(); range.set("display.view-distance", Double.POSITIVE_INFINITY);
        assertThrows(IllegalArgumentException.class, () -> HeadIconSettings.load(range));
        YamlConfiguration reserved = defaults(); reserved.set("icons.off.text", "x");
        assertThrows(IllegalArgumentException.class, () -> HeadIconSettings.load(reserved));
    }

    @Test void globalDefaultCanBeOffAndUnknownFontsFailClearly() {
        YamlConfiguration config = defaults(); config.set("default-icon", "off");
        assertEquals("off", HeadIconSettings.load(config).defaultIcon());
        config.set("icons.star.font", "Invalid Font");
        assertThrows(IllegalArgumentException.class, () -> HeadIconSettings.load(config));
    }

    @Test void rejectsMistypedBooleanInsteadOfSilentlyEnablingFeature() {
        for (Object value : new Object[] {"false", "typo", 0}) {
            YamlConfiguration config = defaults(); config.set("enabled", value);
            assertThrows(IllegalArgumentException.class, () -> HeadIconSettings.load(config));
        }
        YamlConfiguration visibility = defaults(); visibility.set("display.hide-when-invisible", "true");
        assertThrows(IllegalArgumentException.class, () -> HeadIconSettings.load(visibility));
        YamlConfiguration disabled = defaults(); disabled.set("enabled", false);
        assertFalse(HeadIconSettings.load(disabled).enabled());
    }
}
