package me.najian.lvlTimelimit;

import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import static me.najian.lvlTimelimit.TimeLedger.MINUTE;
import static org.junit.jupiter.api.Assertions.*;

class SettingsAndStoreTest {
    @TempDir Path temp;
    private final Logger logger = Logger.getLogger("timelimit-test");

    private YamlConfiguration resource(String name) throws Exception {
        YamlConfiguration result = new YamlConfiguration();
        try (var reader = new InputStreamReader(getClass().getResourceAsStream("/" + name), StandardCharsets.UTF_8)) {
            result.load(reader);
        }
        return result;
    }

    @Test void bundledDefaultsLoadAndHaveAUsefulTwoMinuteWarning() throws Exception {
        var defaults = resource("messages.yml");
        var settings = Settings.read(resource("config.yml"), resource("schedule.yml"), Settings.Messages.read(defaults, defaults));
        assertEquals(5 * MINUTE, settings.defaultBalance());
        assertFalse(settings.schedule().enabled);
        assertEquals(2, settings.warning(new TimeLedger.Step(2 * MINUTE + 1, 2 * MINUTE)));
        assertEquals(0, settings.warning(new TimeLedger.Step(2 * MINUTE, 2 * MINUTE - 1)));
        assertEquals(1, settings.warning(new TimeLedger.Step(6 * MINUTE, MINUTE)));
        assertEquals(0, settings.warning(new TimeLedger.Step(6 * MINUTE, 0)));
    }

    @Test void customMessagesKeepColorsAndSubstituteMinutesAndSeconds() throws Exception {
        var defaults = resource("messages.yml");
        var custom = new YamlConfiguration();
        custom.set("left", "&a{player} {minutes}m {seconds}s");
        var messages = Settings.Messages.read(defaults, custom);
        var component = messages.balance("left", "Alex", 60_001);
        assertEquals("Alex 1m 1s", PlainTextComponentSerializer.plainText().serialize(component));
        assertNotNull(component.color());
        assertEquals(defaults.getString("exhausted"), messages.text("exhausted"));
        custom.set("left", List.of("bad"));
        assertThrows(IllegalArgumentException.class, () -> Settings.Messages.read(defaults, custom));
    }

    @Test void invalidSettingsFailBeforeTheyCanReplaceRunningSettings() throws Exception {
        var config = resource("config.yml");
        var schedule = resource("schedule.yml");
        var messages = Settings.Messages.read(resource("messages.yml"), new YamlConfiguration());
        config.set("default-time", -1);
        assertThrows(IllegalArgumentException.class, () -> Settings.read(config, schedule, messages));
        config.set("default-time", 5);
        schedule.set("enabled", "on purpose wrong");
        assertThrows(IllegalArgumentException.class, () -> Settings.read(config, schedule, messages));
        schedule.set("enabled", true);
        schedule.set("days.MONDAY", "10:00-11:00");
        assertThrows(IllegalArgumentException.class, () -> Settings.read(config, schedule, messages));
    }

    @Test void importsLegacyOnlyOnceAndSettlesFractionalTimeAcrossRestart() throws Exception {
        var config = new YamlConfiguration();
        config.loadFromString("players:\n  Alice: 5\n  ALICE: 3\n  Bob: -2\n");
        Path db = temp.resolve("playtime.db");
        UUID uuid = UUID.randomUUID();
        var first = new BalanceStore(db, () -> Settings.legacy(config), logger);
        var ledger = new TimeLedger(first.load());
        assertEquals(0L, ledger.lookup("bob", 0));
        assertEquals(3 * MINUTE, ledger.join(uuid, "alice", 0, 1_000).balance());
        first.checkpoint(ledger);
        ledger.quit(uuid, 1_650);
        first.close(ledger);
        var second = new BalanceStore(db, () -> { throw new AssertionError("Re-imported old config"); }, logger);
        var reloaded = new TimeLedger(second.load());
        assertEquals(3 * MINUTE - 650, reloaded.lookup(uuid.toString(), 1_000_000));
        assertEquals(0, reloaded.admission(UUID.randomUUID(), "Alice", 0, 1_000_000));
        second.close(reloaded);
    }

    @Test void invalidLegacyMigrationCanBeCorrectedWithoutPartialRows() throws Exception {
        Path db = temp.resolve("playtime.db");
        var config = new YamlConfiguration();
        config.loadFromString("players:\n  Alice: 8\n  Bob: incorrect\n");
        assertThrows(IllegalArgumentException.class, () -> new BalanceStore(db, () -> Settings.legacy(config), logger));
        config.set("players.Bob", 4);
        var fixed = new BalanceStore(db, () -> Settings.legacy(config), logger);
        assertEquals(2, fixed.load().size());
        fixed.close(null);
    }

    @Test void unsupportedDatabaseVersionIsNotOverwritten() throws Exception {
        Path db = temp.resolve("future.db");
        try (var raw = DriverManager.getConnection("jdbc:sqlite:" + db); var stmt = raw.createStatement()) {
            stmt.executeUpdate("PRAGMA user_version=99");
        }
        assertThrows(java.sql.SQLException.class, () -> new BalanceStore(db, List::of, logger));
        try (var raw = DriverManager.getConnection("jdbc:sqlite:" + db); var stmt = raw.createStatement();
             var result = stmt.executeQuery("PRAGMA user_version")) {
            assertTrue(result.next());
            assertEquals(99, result.getInt(1));
        }
    }
}
