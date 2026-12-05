package me.najian.lvlTimelimit;

import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class WeeklyScheduleTest {
    private WeeklySchedule schedule(String zone, Map<String, List<String>> days) {
        return new WeeklySchedule(true, ZoneId.of(zone), days);
    }

    @Test void disabledIsOpenEvenWithNoWindows() {
        assertTrue(new WeeklySchedule(false, ZoneId.of("UTC"), Map.of()).isOpen(Instant.EPOCH));
        assertFalse(schedule("UTC", Map.of()).isOpen(Instant.EPOCH));
    }

    @Test void tehranFridayHasTwoDistinctWindowsWithExclusiveEnds() {
        var schedule = schedule("Asia/Tehran", Map.of("FRIDAY", List.of("10:00-13:00", "17:00-22:00")));
        assertFalse(schedule.isOpen(Instant.parse("2026-12-04T06:29:59Z")));
        assertTrue(schedule.isOpen(Instant.parse("2026-12-04T06:30:00Z")));
        assertFalse(schedule.isOpen(Instant.parse("2026-12-04T09:30:00Z")));
        assertTrue(schedule.isOpen(Instant.parse("2026-12-04T13:30:00Z")));
        assertFalse(schedule.isOpen(Instant.parse("2026-12-04T18:30:00Z")));
        assertFalse(schedule.isOpen(Instant.parse("2026-12-05T06:30:00Z")));
    }

    @Test void overnightWrapsIntoNextWeekAndOverlapsMerge() {
        var schedule = schedule("UTC", Map.of("SUNDAY", List.of("23:00-02:00"), "MONDAY", List.of("01:00-03:00")));
        assertEquals(List.of("00:00–03:00"), schedule.windows(DayOfWeek.MONDAY));
        assertEquals(List.of("23:00–24:00"), schedule.windows(DayOfWeek.SUNDAY));
        assertTrue(schedule.isOpen(Instant.parse("2026-12-07T02:59:59Z")));
        assertFalse(schedule.isOpen(Instant.parse("2026-12-07T03:00:00Z")));
    }

    @Test void aWholeDayEndsAtFollowingMidnight() {
        var schedule = schedule("UTC", Map.of("FRIDAY", List.of("00:00-24:00")));
        assertTrue(schedule.isOpen(Instant.parse("2026-12-04T23:59:59Z")));
        assertFalse(schedule.isOpen(Instant.parse("2026-12-05T00:00:00Z")));
    }

    @Test void repeatedLocalHourOnDstFallbackWorksForBothOccurrences() {
        var schedule = schedule("Europe/Berlin", Map.of("SUNDAY", List.of("02:15-02:45")));
        assertTrue(schedule.isOpen(Instant.parse("2026-10-25T00:30:00Z")));
        assertTrue(schedule.isOpen(Instant.parse("2026-10-25T01:30:00Z")));
        assertFalse(schedule.isOpen(Instant.parse("2026-10-25T02:30:00Z")));
    }

    @Test void rejectsMalformedRangesAndDayNames() {
        for (String invalid : List.of("24:01-02:00","12:60-15:00","00:00-00:00","10:00-24:01","9-17")) {
            assertThrows(IllegalArgumentException.class, () -> schedule("UTC", Map.of("MONDAY", List.of(invalid))));
        }
        assertThrows(IllegalArgumentException.class, () -> schedule("UTC", Map.of("FUNDAY", List.of())));
    }
}
