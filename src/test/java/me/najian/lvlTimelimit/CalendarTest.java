package me.najian.lvlTimelimit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class CalendarTest {
    @TempDir Path temp;

    @Test void exceptionReplacesWeeklyAndOvernightWindowsAndReportsNextOpening() {
        var calendar = new WeeklySchedule(true, ZoneId.of("Asia/Tehran"),
                Map.of("THURSDAY", List.of("22:00-03:00"), "FRIDAY", List.of("10:00-14:00")),
                Map.of("2026-12-04", List.of(), "2026-12-05", List.of("09:00-12:00")));
        assertFalse(calendar.isOpen(Instant.parse("2026-12-03T22:00:00Z")));
        assertEquals(Instant.parse("2026-12-05T05:30:00Z"),
                calendar.nextOpening(Instant.parse("2026-12-04T06:00:00Z")));
        assertTrue(calendar.isOpen(Instant.parse("2026-12-11T06:30:00Z")));
    }

    @Test void findsAnExceptionEvenWhenAllRegularDaysAreClosed() {
        var calendar = new WeeklySchedule(true, ZoneId.of("UTC"), Map.of(),
                Map.of("2027-12-15", List.of("10:00-12:00")));
        assertEquals(Instant.parse("2027-12-15T10:00:00Z"),
                calendar.nextOpening(Instant.parse("2026-12-05T00:00:00Z")));
    }

    @Test void weeklyRechargeUsesLocalTimeAndDoesNotApplyEarly() {
        var refill = new Refill(Refill.Mode.WEEKLY, DayOfWeek.FRIDAY, LocalTime.of(10, 0), ZoneId.of("Asia/Tehran"), 100);
        Instant boundary = Instant.parse("2026-12-04T06:30:00Z");
        assertEquals(boundary, refill.next(boundary.minusSeconds(1)));
        assertEquals(boundary.plusSeconds(7 * 86400), refill.next(boundary));
    }

    @Test void missedRefillAppliesOnceAndSurvivesRestartAlongsideBalance() throws Exception {
        var policy = new Refill(Refill.Mode.DAILY, DayOfWeek.MONDAY, LocalTime.MIDNIGHT, ZoneId.of("UTC"), 60_000);
        Instant start = Instant.parse("2026-12-01T22:00:00Z");
        Instant later = start.plusSeconds(3 * 86400);
        var db = temp.resolve("time.db");
        var log = Logger.getAnonymousLogger();
        var store = new BalanceStore(db, List::of, log);
        var ledger = new TimeLedger(store.load());
        var id = UUID.randomUUID();
        ledger.join(id, "Alex", 0, 0);
        ledger.applyRefill(policy, start, 0);
        assertEquals(0L, ledger.lookup(id.toString(), 0));
        store.close(ledger);

        store = new BalanceStore(db, List::of, log);
        ledger = new TimeLedger(store.load());
        ledger.restorePeriod(store.period());
        assertTrue(ledger.refillDue(policy, later));
        ledger.applyRefill(policy, later, 0);
        ledger.edit(TimeLedger.Action.REMOVE, id.toString(), 500, 0, 0);
        store.close(ledger);

        store = new BalanceStore(db, List::of, log);
        ledger = new TimeLedger(store.load());
        ledger.restorePeriod(store.period());
        ledger.applyRefill(policy, later.plusSeconds(10), 0);
        assertEquals(59_500L, ledger.lookup(id.toString(), 0));
        store.close(ledger);
    }
}
