package me.najian.lvlTimelimit;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class WeeklySchedule {
    private static final int DAY = 24 * 60;
    private static final Pattern RANGE = Pattern.compile("([0-9]{2}):([0-9]{2})\\s*-\\s*([0-9]{2}):([0-9]{2})");
    private final BitSet open = new BitSet(7 * DAY);
    final ZoneId zone;
    final boolean enabled;

    WeeklySchedule(boolean enabled, ZoneId zone, Map<String, List<String>> days) {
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
        return open.get((local.getDayOfWeek().getValue() - 1) * DAY + local.getHour() * 60 + local.getMinute());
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
