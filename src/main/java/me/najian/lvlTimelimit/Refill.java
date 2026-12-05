package me.najian.lvlTimelimit;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;

record Refill(Mode mode, DayOfWeek day, LocalTime time, ZoneId zone, long balance) {
    enum Mode { MANUAL, DAILY, WEEKLY }

    private Instant boundary(LocalDate date) {
        return date.atTime(time).atZone(zone).toInstant();
    }

    private LocalDate currentDate(Instant now) {
        LocalDate date = now.atZone(zone).toLocalDate();
        if (mode == Mode.WEEKLY) date = date.with(TemporalAdjusters.previousOrSame(day));
        return boundary(date).isAfter(now) ? date.minusDays(interval()) : date;
    }

    private int interval() { return mode == Mode.WEEKLY ? 7 : 1; }

    String key() {
        return mode == Mode.MANUAL ? "" : mode + "|" + (mode == Mode.WEEKLY ? day : "-") + "|" + time + "|" + zone;
    }

    long period(Instant now) { return currentDate(now).toEpochDay(); }

    Instant next(Instant now) {
        return mode == Mode.MANUAL ? null : boundary(currentDate(now).plusDays(interval()));
    }
}
