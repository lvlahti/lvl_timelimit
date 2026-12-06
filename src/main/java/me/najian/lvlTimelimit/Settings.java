package me.najian.lvlTimelimit;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.time.ZoneId;
import java.time.DayOfWeek;
import java.time.LocalTime;
import java.util.Locale;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

record Settings(long defaultBalance, List<Long> warnings, WeeklySchedule schedule, Messages messages, Refill refill,
                AccessPolicy access) {
    long grant() { return refill.mode() == Refill.Mode.MANUAL ? defaultBalance : refill.balance(); }

    static Settings read(YamlConfiguration config, YamlConfiguration schedule, Messages messages) {
        long defaultBalance = TimeLedger.minutes(integer(config.get("default-time", 5)));
        Object rawWarnings = config.get("warning-minutes", List.of(60, 30, 10, 5, 2, 1));
        if (!(rawWarnings instanceof List<?> list)) throw new IllegalArgumentException("warning-minutes must be a list");
        TreeSet<Long> thresholds = new TreeSet<>();
        for (Object value : list) {
            long threshold = TimeLedger.minutes(integer(value));
            if (threshold == 0) throw new IllegalArgumentException("Warnings must be positive minutes");
            thresholds.add(threshold);
        }
        if (!schedule.isBoolean("enabled") || !schedule.isString("timezone")) {
            throw new IllegalArgumentException("schedule.yml needs enabled (true/false) and timezone");
        }
        ConfigurationSection days = schedule.getConfigurationSection("days");
        if (days == null) throw new IllegalArgumentException("schedule.yml needs a days mapping");
        var zone = ZoneId.of(schedule.getString("timezone"));
        var mode = Refill.Mode.valueOf(config.getString("refill.mode", "manual").toUpperCase(Locale.ROOT));
        var refill = new Refill(mode, DayOfWeek.valueOf(config.getString("refill.day", "MONDAY").toUpperCase(Locale.ROOT)),
                LocalTime.parse(config.getString("refill.time", "00:00")), zone,
                TimeLedger.minutes(integer(config.get("refill.minutes", 60))));
        if (schedule.contains("exceptions") && !schedule.isConfigurationSection("exceptions")) {
            throw new IllegalArgumentException("exceptions must be a mapping of dates to windows");
        }
        return new Settings(defaultBalance, List.copyOf(thresholds),
                new WeeklySchedule(schedule.getBoolean("enabled"), zone, windows(days),
                        windows(schedule.getConfigurationSection("exceptions"))), messages, refill, AccessPolicy.read(config));
    }

    private static Map<String, List<String>> windows(ConfigurationSection days) {
        Map<String, List<String>> windows = new HashMap<>();
        if (days == null) return windows;
        for (var entry : days.getValues(false).entrySet()) {
            if (!(entry.getValue() instanceof List<?> ranges) || !ranges.stream().allMatch(String.class::isInstance)) {
                throw new IllegalArgumentException("Expected a list of windows for " + entry.getKey());
            }
            windows.put(entry.getKey(), ranges.stream().map(String.class::cast).toList());
        }
        return windows;
    }

    // When a lag spike crosses several thresholds, send only the most urgent warning.
    long warning(TimeLedger.Step step) {
        if (step.after() <= 0) return 0;
        for (long limit : warnings) {
            if (step.before() > limit && step.after() <= limit) return limit / TimeLedger.MINUTE;
        }
        return 0;
    }

    static Collection<TimeLedger.Account> legacy(YamlConfiguration config) {
        if (!config.contains("players")) return List.of();
        ConfigurationSection section = config.getConfigurationSection("players");
        if (section == null) throw new IllegalArgumentException("Legacy players must be a name/minutes mapping");
        Map<String, TimeLedger.Account> merged = new HashMap<>();
        for (var entry : section.getValues(false).entrySet()) {
            String name = entry.getKey();
            String id = TimeLedger.pending(name);
            long balance = TimeLedger.minutes(Math.max(0, integer(entry.getValue())));
            var account = new TimeLedger.Account(id, name, balance);
            merged.merge(id, account, (a, b) -> a.balance() <= b.balance() ? a : b);
        }
        return merged.values();
    }

    private static long integer(Object value) {
        if (value instanceof Integer i) return i.longValue();
        if (value instanceof Long l) return l;
        throw new IllegalArgumentException("Expected whole minutes, got " + value);
    }

    record Messages(Map<String, String> values) {
        static boolean replaceLegacyDefaults(YamlConfiguration current, YamlConfiguration previous,
                                             YamlConfiguration english) {
            boolean changed = false;
            for (String key : previous.getKeys(true)) {
                if (previous.get(key) instanceof String original && original.equals(current.get(key))
                        && english.get(key) instanceof String translation && !original.equals(translation)) {
                    current.set(key, translation);
                    changed = true;
                }
            }
            return changed;
        }

        static Messages read(YamlConfiguration defaults, YamlConfiguration custom) {
            Map<String, String> values = new HashMap<>();
            for (String key : defaults.getKeys(true)) {
                if (defaults.isConfigurationSection(key)) continue;
                Object value = custom.get(key, defaults.get(key));
                if (!(value instanceof String text)) throw new IllegalArgumentException("Expected text in messages.yml: " + key);
                values.put(key, text);
            }
            return new Messages(Map.copyOf(values));
        }

        String text(String key, Object... pairs) {
            String result = values.get(key);
            if (result == null) throw new IllegalArgumentException("Unknown message: " + key);
            for (int i = 0; i < pairs.length; i += 2) {
                result = result.replace("{" + pairs[i] + "}", String.valueOf(pairs[i + 1]));
            }
            return result;
        }

        Component message(String key, Object... pairs) {
            return LegacyComponentSerializer.legacyAmpersand().deserialize(text(key, pairs));
        }

        Component balance(String key, String player, long millis) {
            long seconds = millis / 1000 + (millis % 1000 == 0 ? 0 : 1);
            return message(key, "player", player, "minutes", seconds / 60, "seconds", seconds % 60);
        }
    }
}
