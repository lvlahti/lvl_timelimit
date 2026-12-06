package me.najian.lvlTimelimit;

import java.util.List;
import java.util.UUID;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AccessPolicyTest {
    @Test void exemptionIsCaseInsensitiveAndDifferentFromAnUnlimitedQuota() throws Exception {
        var config = new YamlConfiguration();
        UUID id = UUID.randomUUID();
        config.loadFromString("exempt-players: [Alice]\nunlimited-players: ['" + id + "']\n");
        var policy = AccessPolicy.read(config);
        assertTrue(policy.exempt("aLiCe"));
        assertTrue(policy.unlimited(null, "ALICE"));
        assertFalse(policy.exempt("Bob"));
        assertTrue(policy.unlimited(id, "Bob"));
        assertFalse(policy.unlimited(UUID.randomUUID(), "Bob"));
        config.set("unlimited-for-all", true);
        assertTrue(AccessPolicy.read(config).unlimited(null, "FuturePlayer"));
        assertFalse(AccessPolicy.read(config).exempt("FuturePlayer"));
    }

    @Test void enteringAndLeavingUnlimitedDoesNotChargeThePausedInterval() {
        var ledger = new TimeLedger(List.of());
        UUID id = UUID.randomUUID();
        ledger.join(id, "Alice", 10_000, 0);
        ledger.pause(id, true, 1_000);
        assertEquals(9_000, ledger.recorded(id, "Alice", 200_000));
        ledger.tick(id, 210_000);
        ledger.pause(id, false, 300_000);
        assertEquals(8_000, ledger.recorded(id, "Alice", 301_000));
        ledger.pause(id, true, 302_000);
        ledger.quit(id, 500_000);
        assertEquals(7_000, ledger.join(id, "Alice", 0, 600_000).balance());
        assertEquals(6_000, ledger.recorded(id, "Alice", 601_000));
    }

    @Test void onlineAndOfflineChangesSelectOnlyTheirGroupIncludingKnownUntrackedPlayers() {
        var ledger = new TimeLedger(List.of(new TimeLedger.Account("name:old", "Old", 500)));
        UUID online = UUID.randomUUID(), offline = UUID.randomUUID();
        ledger.join(online, "Alex", 1000, 0);
        var known = List.of(new TimeLedger.Identity(offline.toString(), "Bea"));
        assertEquals(2, ledger.edit(TimeLedger.Action.SET, "offline", 700, 500, 0, known).count());
        assertEquals(700, ledger.recorded(offline, "Bea", 0));
        assertEquals(700, ledger.lookup("Old", 0));
        assertEquals(1000, ledger.recorded(online, "Alex", 0));
        assertEquals(1, ledger.edit(TimeLedger.Action.RESET, "online", 0, 100, 0).count());
        assertEquals(100, ledger.lookup("Alex", 0));
        assertEquals(700, ledger.lookup("Bea", 0));
    }
}
