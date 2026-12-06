package me.najian.lvlTimelimit;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.bukkit.configuration.ConfigurationSection;

record AccessPolicy(boolean allUnlimited, Set<String> exemptNames, Set<String> unlimitedPlayers) {
    private static final Pattern USERNAME = Pattern.compile("[\\p{L}\\p{N}_. -]{1,32}");

    static AccessPolicy read(ConfigurationSection config) {
        Object all = config.get("unlimited-for-all", false);
        if (!(all instanceof Boolean enabled)) {
            throw new IllegalArgumentException("unlimited-for-all must be true or false.");
        }
        return new AccessPolicy(enabled, entries(config, "exempt-players", false),
                entries(config, "unlimited-players", true));
    }

    private static Set<String> entries(ConfigurationSection config, String key, boolean supportsUuid) {
        Object raw = config.get(key, List.of());
        if (!(raw instanceof List<?> values)) throw new IllegalArgumentException(key + " must be a list.");
        Set<String> result = new LinkedHashSet<>();
        for (Object value : values) {
            if (!(value instanceof String text)) throw new IllegalArgumentException("Player entries must be text.");
            result.add(target(text, supportsUuid));
        }
        return Set.copyOf(result);
    }

    static String target(String value, boolean supportsUuid) {
        String normalized = TimeLedger.normalized(value.strip());
        if (supportsUuid) {
            try {
                String uuid = UUID.fromString(normalized).toString();
                if (uuid.equals(normalized)) return uuid;
            } catch (IllegalArgumentException ignored) {
                // Try it as a username.
            }
        }
        if (normalized.isEmpty() || !USERNAME.matcher(normalized).matches()) throw new TimeLedger.InvalidTarget();
        return normalized;
    }

    boolean exempt(String name) {
        return name != null && exemptNames.contains(TimeLedger.normalized(name));
    }

    boolean unlimited(UUID id, String name) {
        return allUnlimited || exempt(name) || (id != null && unlimitedPlayers.contains(id.toString()))
                || (name != null && unlimitedPlayers.contains(TimeLedger.normalized(name)));
    }

    boolean isUnlimited(TimeLedger.Identity identity) {
        return allUnlimited || exempt(identity.name()) || unlimitedPlayers.contains(identity.id())
                || unlimitedPlayers.contains(TimeLedger.normalized(identity.name()));
    }
}
