package me.najian.lvlTimelimit;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/** Balances include fractions of minutes. Only a running session has a monotonic start time. */
final class TimeLedger {
    static final long MINUTE = 60_000;
    private static final Pattern NAME = Pattern.compile("[\\p{L}\\p{N}_. -]{1,32}");
    private final Map<String, Account> accounts = new HashMap<>();
    private final Map<String, Set<String>> byName = new HashMap<>();
    private final Map<String, Long> sessions = new HashMap<>();
    private final Set<String> paused = new HashSet<>();
    private Map<String, Account> dirty = new HashMap<>();
    private Period period;
    record Period(String policy, long day) {}

    record Account(String id, String name, long balance) {}
    record Identity(String id, String name) {}
    record Join(boolean first, long balance) {}
    record Step(long before, long after) {}
    record Edit(String id, long balance, int count) {}
    enum Action { SET, ADD, REMOVE, RESET }
    enum Group {
        ALL, ONLINE, OFFLINE;

        static Group parse(String target) {
            return switch (normalized(target)) {
                case "all" -> ALL;
                case "online" -> ONLINE;
                case "offline" -> OFFLINE;
                default -> null;
            };
        }

        boolean includes(boolean online) {
            return this == ALL || online == (this == ONLINE);
        }
    }
    static final class InvalidTarget extends IllegalArgumentException {}
    static final class AmbiguousName extends IllegalArgumentException {}

    TimeLedger(Collection<Account> saved) {
        for (Account account : saved) {
            accounts.put(account.id, account);
            index(account);
        }
    }

    static String normalized(String name) { return name.toLowerCase(Locale.ROOT); }
    static String pending(String name) { return "name:" + normalized(name); }
    static long minutes(long value) {
        if (value < 0) throw new IllegalArgumentException("negative minutes");
        return Math.multiplyExact(value, MINUTE);
    }

    private void index(Account account) {
        byName.computeIfAbsent(normalized(account.name), unused -> new HashSet<>()).add(account.id);
    }

    private void unindex(Account account) {
        String name = normalized(account.name);
        Set<String> ids = byName.get(name);
        ids.remove(account.id);
        if (ids.isEmpty()) byName.remove(name);
    }

    private void put(Account next) {
        Account old = accounts.put(next.id, next);
        if (next.equals(old)) return;
        if (old == null || !old.name.equals(next.name)) {
            if (old != null) unindex(old);
            index(next);
        }
        dirty.put(next.id, next);
    }

    private long remaining(Account account, long now) {
        Long since = sessions.get(account.id);
        if (since == null || paused.contains(account.id)) return account.balance;
        return Math.max(0, account.balance - Math.max(0, now - since));
    }

    synchronized long admission(UUID uuid, String name, long defaultBalance, long now) {
        Long saved = recorded(uuid, name, now);
        return saved == null ? defaultBalance : saved;
    }

    synchronized Long recorded(UUID uuid, String name, long now) {
        Account account = accounts.get(uuid.toString());
        if (account == null && name != null) account = accounts.get(pending(name));
        return account == null ? null : remaining(account, now);
    }

    synchronized Join join(UUID uuid, String name, long defaultBalance, long now) {
        String id = uuid.toString();
        Account known = accounts.get(id);
        Account reserved = accounts.remove(pending(name));
        if (reserved != null) {
            unindex(reserved);
            dirty.put(reserved.id, null); // Delete the reservation in the same transaction as the UUID insert.
        }
        long balance = known != null ? remaining(known, now) : reserved != null ? reserved.balance : defaultBalance;
        put(new Account(id, name, balance));
        sessions.put(id, now);
        return new Join(known == null && reserved == null, balance);
    }

    synchronized Step tick(UUID uuid, long now) {
        String id = uuid.toString();
        Account account = accounts.get(id);
        if (!sessions.containsKey(id)) return null;
        long balance = remaining(account, now);
        put(new Account(id, account.name, balance));
        sessions.put(id, now);
        return new Step(account.balance, balance);
    }

    synchronized void quit(UUID uuid, long now) {
        tick(uuid, now);
        String id = uuid.toString();
        sessions.remove(id);
        paused.remove(id);
    }

    synchronized void pause(UUID uuid, boolean unlimited, long now) {
        String id = uuid.toString();
        if (paused.contains(id) == unlimited || !sessions.containsKey(id)) return;
        tick(uuid, now);
        if (unlimited) paused.add(id);
        else paused.remove(id);
    }

    private String targetId(String target) {
        try {
            UUID uuid = UUID.fromString(target);
            if (uuid.toString().equalsIgnoreCase(target)) return uuid.toString();
        } catch (IllegalArgumentException ignored) {
            // Ordinary player name.
        }
        if (!NAME.matcher(target).matches() || target.isBlank()) throw new InvalidTarget();
        Set<String> ids = byName.get(normalized(target));
        if (ids == null) return pending(target);
        if (ids.size() == 1) return ids.iterator().next();
        List<String> online = ids.stream().filter(sessions::containsKey).toList();
        if (online.size() == 1) return online.getFirst();
        throw new AmbiguousName();
    }

    synchronized Long lookup(String target, long now) {
        Account account = accounts.get(targetId(target));
        return account == null ? null : remaining(account, now);
    }

    synchronized Identity identity(String target) {
        String id = targetId(target);
        Account account = accounts.get(id);
        return new Identity(id.startsWith("name:") ? normalized(target) : id,
                account == null ? target : account.name);
    }

    private Collection<Account> groupAccounts(Group group, Collection<Identity> known, long defaultBalance) {
        Map<String, Account> selected = new HashMap<>();
        for (Account account : accounts.values()) {
            if (group.includes(sessions.containsKey(account.id))) selected.put(account.id, account);
        }
        for (Identity player : known) {
            String key = accounts.containsKey(player.id) || !accounts.containsKey(pending(player.name))
                    ? player.id : pending(player.name);
            selected.putIfAbsent(key, accounts.getOrDefault(key, new Account(key, player.name, defaultBalance)));
        }
        return selected.values();
    }

    synchronized List<Identity> groupIdentities(Group group, Collection<Identity> known) {
        return groupAccounts(group, known, 0).stream()
                .map(account -> new Identity(account.id.startsWith("name:") ? normalized(account.name) : account.id,
                        account.name)).toList();
    }

    synchronized Period period() { return period; }

    synchronized void restorePeriod(Period saved) { period = saved; }

    synchronized boolean refillDue(Refill policy, java.time.Instant instant) {
        return period != null && !policy.key().isEmpty() && period.policy.equals(policy.key())
                && policy.period(instant) > period.day;
    }

    synchronized void applyRefill(Refill policy, java.time.Instant instant, long now) {
        String key = policy.key();
        if (key.isEmpty()) {
            period = new Period("", 0);
            return;
        }
        long day = policy.period(instant);
        if (refillDue(policy, instant)) edit(Action.SET, "all", policy.balance(), 0, now);
        if (period == null || !period.policy.equals(key) || day > period.day) period = new Period(key, day);
    }

    private static long changed(Action action, long balance, long amount, long defaultBalance) {
        return switch (action) {
            case SET -> amount;
            case ADD -> Math.addExact(balance, amount);
            case REMOVE -> Math.max(0, balance - amount);
            case RESET -> defaultBalance;
        };
    }

    synchronized Edit edit(Action action, String target, long amount, long defaultBalance, long now) {
        return edit(action, target, amount, defaultBalance, now, List.of());
    }

    synchronized Edit edit(Action action, String target, long amount, long defaultBalance, long now,
                           Collection<Identity> known) {
        if (amount < 0 || defaultBalance < 0) throw new IllegalArgumentException("negative balance");
        Group group = Group.parse(target);
        Collection<Account> targets;
        if (group != null) {
            targets = groupAccounts(group, known, defaultBalance);
        } else {
            String id = targetId(target);
            targets = List.of(accounts.getOrDefault(id, new Account(id, target, defaultBalance)));
        }
        // Calculate the whole command first. An overflow must not update half of an "all" request.
        List<Account> updates = new ArrayList<>(targets.size());
        for (Account account : targets) {
            long balance = changed(action, remaining(account, now), amount, defaultBalance);
            updates.add(new Account(account.id, account.name, balance));
        }
        for (Account account : updates) {
            put(account);
            sessions.computeIfPresent(account.id, (id, previous) -> now);
        }
        if (group != null) return new Edit(null, 0, updates.size());
        Account single = updates.getFirst();
        return new Edit(single.id, single.balance, 1);
    }

    synchronized Map<String, Account> drain() {
        Map<String, Account> batch = dirty;
        dirty = new HashMap<>();
        return batch;
    }

    synchronized void retry(Map<String, Account> failed) {
        // New edits (including an explicit deletion) win over the failed snapshot.
        failed.putAll(dirty);
        dirty = failed;
    }
}
