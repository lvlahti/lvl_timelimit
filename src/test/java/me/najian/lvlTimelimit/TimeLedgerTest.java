package me.najian.lvlTimelimit;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.UUID;

import static me.najian.lvlTimelimit.TimeLedger.Action.*;
import static me.najian.lvlTimelimit.TimeLedger.MINUTE;
import static org.junit.jupiter.api.Assertions.*;

class TimeLedgerTest {
    private final UUID alice = UUID.fromString("d34d40ad-4679-4ab4-afdc-5934519e8c21");
    private final UUID bob = UUID.fromString("d34d40ad-4679-4ab4-afdc-5934519e8c22");
    private final TimeLedger ledger = new TimeLedger(List.of());

    @Test void repeatedShortSessionsChargeOnlyTimeActuallyOnline() {
        ledger.join(alice, "Alice", 5 * MINUTE, 59_700);
        assertEquals(299_700, ledger.tick(alice, 60_000).after());
        ledger.quit(alice, 60_450);
        assertEquals(299_250, ledger.admission(alice, "Alice", 0, 100_000));
        ledger.join(alice, "Alice", 0, 200_000);
        ledger.quit(alice, 200_125);
        assertEquals(299_125L, ledger.lookup("aLIce", 600_000));
    }

    @Test void aLagSpikeCanUseTheLastOfAQuotaWithoutGoingNegative() {
        ledger.join(alice, "Alice", MINUTE, 500);
        assertEquals(new TimeLedger.Step(MINUTE, 0), ledger.tick(alice, 99_000));
        assertEquals(0, ledger.admission(alice, "Alice", 1, 100_000));
        var result = ledger.edit(ADD, "ALICE", 2 * MINUTE, 0, 101_000);
        assertEquals(2 * MINUTE, result.balance());
        assertEquals(2 * MINUTE - 4, ledger.tick(alice, 101_004).after());
    }

    @Test void aReservationTransfersOnceAndSurvivesRename() {
        ledger.edit(SET, "Alice", 9 * MINUTE, MINUTE, 0);
        assertEquals(9 * MINUTE, ledger.admission(alice, "aLiCe", 1, 0));
        var joined = ledger.join(alice, "aLiCe", 1, 300);
        assertFalse(joined.first());
        ledger.quit(alice, 500);
        assertEquals(9 * MINUTE - 200, ledger.join(alice, "Renamed", 0, 700).balance());
        assertNull(ledger.lookup("Alice", 700));
        assertEquals(9 * MINUTE - 200, ledger.lookup("RENAMED", 700));
        assertEquals(MINUTE, ledger.admission(bob, "Alice", MINUTE, 700));
    }

    @Test void unknownPlayerCanGetTimeByUuidBeforeJoining() {
        ledger.edit(SET, alice.toString(), 2 * MINUTE, 0, 0);
        assertEquals(2 * MINUTE, ledger.join(alice, "Alice", 0, 100).balance());
        assertEquals(2 * MINUTE, ledger.lookup("alice", 100));
    }

    @Test void duplicateNamesRequireUuidWhenBothAreOffline() {
        ledger.join(alice, "Alice", MINUTE, 0);
        ledger.quit(alice, 0);
        ledger.join(bob, "ALICE", 2 * MINUTE, 0);
        assertEquals(2 * MINUTE, ledger.lookup("alice", 0));
        ledger.quit(bob, 0);
        assertThrows(TimeLedger.AmbiguousName.class, () -> ledger.edit(SET, "alice", 1, 0, 0));
        assertEquals(MINUTE, ledger.lookup(alice.toString(), 0));
    }

    @Test void resetAndBulkEditsIncludeOfflineAndReservedAccounts() {
        ledger.join(alice, "Alice", 2 * MINUTE, 0);
        ledger.edit(SET, "Bob", 5 * MINUTE, 0, 0);
        assertEquals(2, ledger.edit(REMOVE, "all", 3 * MINUTE, 0, 20_000).count());
        assertEquals(0, ledger.lookup("alice", 20_000));
        assertEquals(2 * MINUTE, ledger.lookup("bob", 20_000));
        ledger.quit(alice, 20_000);
        ledger.edit(RESET, "all", 0, MINUTE, 30_000);
        assertEquals(MINUTE, ledger.lookup("bob", 30_000));
        assertEquals(MINUTE, ledger.lookup("alice", 30_000));
    }

    @Test void overflowingAllDoesNotPartiallyApply() {
        ledger.edit(SET, "Alice", Long.MAX_VALUE, 0, 0);
        ledger.edit(SET, "Bob", 10, 0, 0);
        assertThrows(ArithmeticException.class, () -> ledger.edit(ADD, "all", 1, 0, 0));
        assertEquals(10L, ledger.lookup("Bob", 0));
        assertEquals(Long.MAX_VALUE, ledger.lookup("Alice", 0));
    }

    @Test void badInputsCreateNoAccounts() {
        assertThrows(IllegalArgumentException.class, () -> TimeLedger.minutes(-1));
        assertThrows(ArithmeticException.class, () -> TimeLedger.minutes(Long.MAX_VALUE));
        assertThrows(TimeLedger.InvalidTarget.class, () -> ledger.edit(SET, "bad/target", 1, 0, 0));
        assertTrue(ledger.drain().isEmpty());
    }

    @Test void failedSnapshotCannotRestoreAConsumedReservationOrOverwriteANewerEdit() {
        ledger.edit(SET, "Alice", 10, 0, 0);
        var stale = ledger.drain();
        ledger.join(alice, "Alice", 0, 1);
        ledger.edit(SET, "Alice", 55, 0, 2);
        ledger.retry(new HashMap<>(stale));
        var next = ledger.drain();
        assertTrue(next.containsKey("name:alice"));
        assertNull(next.get("name:alice"));
        assertEquals(55, next.get(alice.toString()).balance());
    }
}
