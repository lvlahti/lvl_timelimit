package me.najian.lvlTimelimit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

final class MessageMigrationTest {
    @Test
    void onlyReplacesUnmodifiedLegacyDefaults() throws Exception {
        var old = resource("messages-legacy-fa.yml");
        var english = resource("messages.yml");
        var playerFile = resource("messages-legacy-fa.yml");
        playerFile.set("warning", "Custom &e{minutes}");
        assertTrue(Settings.Messages.replaceLegacyDefaults(playerFile, old, english));
        assertEquals(english.getString("weekdays.FRIDAY"), playerFile.getString("weekdays.FRIDAY"));
        assertEquals("Custom &e{minutes}", playerFile.getString("warning"));
        assertEquals(english.getString("join-grant"), playerFile.getString("join-grant"));
        assertFalse(Settings.Messages.replaceLegacyDefaults(playerFile, old, english));
    }

    private static YamlConfiguration resource(String name) throws Exception {
        var result = new YamlConfiguration();
        try (var reader = new InputStreamReader(MessageMigrationTest.class.getResourceAsStream("/" + name),
                StandardCharsets.UTF_8)) {
            result.load(reader);
        }
        return result;
    }
}
