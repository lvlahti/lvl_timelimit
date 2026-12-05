package me.najian.lvlTimelimit;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class WeeklySchedule {
    private static final int DAY = 24 * 60;
    private static final Pattern RANGE = Pattern.compile("([0-9]{2}):([0-9]{2})\\s*-\\s*([0-9]{2}):([0-9]{2})");
    private final BitSet open = new BitSet(7 * DAY);
    private final TreeMap<LocalDate, BitSet> exceptions = new TreeMap<>();
    final ZoneId zone;
    final boolean enabled;

    WeeklySchedule(boolean enabled, ZoneId zone, Map<String, List<String>> days) {
        this(enabled, zone, days, Map.of());
    }

    WeeklySchedule(boolean enabled, ZoneId zone, Map<String, List<String>> days, Map<String, List<String>> overrides) {
        this.enabled = enabled;
        this.zone = zone;
        for (var entry : days.entrySet()) {
            DayOfWeek day = DayOfWeek.valueOf(entry.getKey().toUpperCase(Locale.ROOT));
            int startOfDay = (day.getValue() - 1) * DAY;
            for (String spec : entry.getValue()) {
                Matcher range = RANGE.matcher(spec.trim());
                if (!range.matches()) throw new IllegalArgumentException("Invalid range on " + day + ": " + spec);
                int from = minute(range.group(1), range.group(2), false);
                int to = minute(range.group(3), range.group(4), true);
                if (from == to) throw new IllegalArgumentException("Empty range on " + day + ": " + spec);
                if (to > from) {
                    open.set(startOfDay + from, startOfDay + to);
                } else {
                    open.set(startOfDay + from, startOfDay + DAY);
                    int next = (startOfDay + DAY) % (7 * DAY);
                    open.set(next, next + to);
                }
            }
        }
        for (var entry : overrides.entrySet()) {
            var date = LocalDate.parse(entry.getKey());
            var minutes = new BitSet(DAY);
            for (String spec : entry.getValue()) {
                Matcher range = RANGE.matcher(spec.trim());
                if (!range.matches()) throw new IllegalArgumentException("Invalid range on " + date + ": " + spec);
                int from = minute(range.group(1), range.group(2), false);
                int to = minute(range.group(3), range.group(4), true);
                if (to <= from) throw new IllegalArgumentException("Split overnight exceptions into two dates: " + date);
                minutes.set(from, to);
            }
            exceptions.put(date, minutes);
        }
    }

    private static int minute(String hour, String min, boolean end) {
        int h = Integer.parseInt(hour);
        int m = Integer.parseInt(min);
        if (end && h == 24 && m == 0) return DAY;
        if (h > 23 || m > 59) throw new IllegalArgumentException("Invalid time: " + hour + ":" + min);
        return h * 60 + m;
    }

    boolean isOpen(Instant instant) {
        if (!enabled) return true;
        ZonedDateTime local = instant.atZone(zone);
        int minute = local.getHour() * 60 + local.getMinute();
        BitSet override = exceptions.get(local.toLocalDate());
        return override == null ? open.get((local.getDayOfWeek().getValue() - 1) * DAY + minute) : override.get(minute);
    }

    Instant nextOpening(Instant now) {
        if (isOpen(now)) return now;
        LocalDate date = now.atZone(zone).toLocalDate();
        if (open.isEmpty()) {
            for (LocalDate candidate : exceptions.tailMap(date).keySet()) {
                Instant opening = openingOn(candidate, now);
                if (opening != null) return opening;
            }
            return null;
        }
        int ordinaryDays = 0;
        while (ordinaryDays < 14) {
            Instant opening = openingOn(date, now);
            if (opening != null) return opening;
            if (!exceptions.containsKey(date)) ordinaryDays++;
            else ordinaryDays = 0;
            date = date.plusDays(1);
        }
        return null;
    }

    private Instant openingOn(LocalDate date, Instant now) {
        int dayStart = (date.getDayOfWeek().getValue() - 1) * DAY;
        BitSet override = exceptions.get(date);
        int first = override == null ? open.nextSetBit(dayStart) : override.nextSetBit(0);
        if (first < 0 || (override == null && first >= dayStart + DAY)) return null;
        Instant start = date.atStartOfDay(zone).toInstant();
        Instant end = date.plusDays(1).atStartOfDay(zone).toInstant();
        Instant cursor = now.isAfter(start) ? now.truncatedTo(ChronoUnit.MINUTES).plusSeconds(60) : start;
        for (; cursor.isBefore(end); cursor = cursor.plusSeconds(60)) {
            if (isOpen(cursor)) return cursor;
        }
        return null;
    }

    List<String> windows(DayOfWeek day) {
        List<String> result = new ArrayList<>();
        int base = (day.getValue() - 1) * DAY;
        for (int start = open.nextSetBit(base); start >= base && start < base + DAY;) {
            int end = Math.min(open.nextClearBit(start), base + DAY);
            result.add(clock(start - base) + "–" + clock(end - base));
            start = open.nextSetBit(end);
        }
        return result;
    }

    private static String clock(int minute) {
        return String.format(Locale.ROOT, "%02d:%02d", minute / 60, minute % 60);
    }
}
