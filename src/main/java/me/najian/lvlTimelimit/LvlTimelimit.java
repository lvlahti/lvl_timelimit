package me.najian.lvlTimelimit;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.Gson;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.sql.SQLException;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

public final class LvlTimelimit extends JavaPlugin implements Listener {
    private static final String ADMIN = "lvl.timelimit.admin";
    private static final List<String> EDIT_COMMANDS = List.of("set", "add", "remove", "reset");
    private static final List<String> ACCESS_COMMANDS = List.of("exempt", "unexempt", "unlimited", "limited");
    private static final long UNLIMITED = -1;
    private volatile Settings settings; // Published to async pre-login only after a complete, valid load.
    private Settings.Messages fallback;
    private YamlConfiguration messageDefaults;
    private TimeLedger ledger;
    private BalanceStore store;
    private UpdateCheck updates;
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("uuuu-MM-dd EEEE HH:mm z", Locale.ENGLISH);

    @Override public void onEnable() {
        try (var reader = new InputStreamReader(Objects.requireNonNull(getResource("messages.yml")), StandardCharsets.UTF_8)) {
            messageDefaults = new YamlConfiguration();
            messageDefaults.load(reader);
            fallback = Settings.Messages.read(messageDefaults, messageDefaults);
        } catch (IOException | InvalidConfigurationException e) {
            throw new IllegalStateException("Cannot read packaged messages.yml", e);
        }
        saveDefaultConfig();
        updates = new UpdateCheck(this, "lvlahti/lvl_timelimit", "", (key, detail) ->
                (settings == null ? fallback : settings.messages()).text("update-" + key, "detail", detail));
        for (String name : List.of("schedule.yml", "messages.yml")) {
            if (!new File(getDataFolder(), name).exists()) saveResource(name, false);
        }
        Bukkit.getPluginManager().registerEvents(this, this);
        try {
            migrateDefaultMessages();
            configure();
        } catch (Exception e) {
            getLogger().log(Level.SEVERE, "Login paused. Fix the configuration or database, then run /timelimit reload.", e);
            for (Player player : Bukkit.getOnlinePlayers()) player.kick(fallback.message("unavailable"));
        }
        Bukkit.getScheduler().runTaskTimer(this, this::heartbeat, 20L, 20L);
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            if (store != null) store.checkpoint(ledger);
        }, 300L, 300L);
        if (getConfig().getBoolean("check-updates", true)) updates.check(null);
    }

    private YamlConfiguration yaml(String name) throws IOException, InvalidConfigurationException {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.load(new File(getDataFolder(), name));
        return yaml;
    }

    private void migrateDefaultMessages() throws IOException, InvalidConfigurationException {
        var directory = getDataFolder().toPath();
        var backup = directory.resolve("messages-before-english.yml.bak");
        if (Files.exists(backup)) return;
        var previous = new YamlConfiguration();
        try (var reader = new InputStreamReader(Objects.requireNonNull(getResource("messages-legacy-fa.yml")), StandardCharsets.UTF_8)) {
            previous.load(reader);
        }
        var current = yaml("messages.yml");
        if (!Settings.Messages.replaceLegacyDefaults(current, previous, messageDefaults)) return;
        var path = directory.resolve("messages.yml");
        var temporary = Files.createTempFile(directory, "messages-", ".tmp");
        try {
            current.save(temporary.toFile());
            Files.copy(path, backup);
            try {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException failed) {
                Files.deleteIfExists(backup);
                throw failed;
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private void configure() throws IOException, InvalidConfigurationException, SQLException, ClassNotFoundException {
        YamlConfiguration config = yaml("config.yml");
        var messages = Settings.Messages.read(messageDefaults, yaml("messages.yml"));
        var next = Settings.read(config, yaml("schedule.yml"), messages);
        boolean starting = store == null;
        if (starting) {
            var database = new BalanceStore(new File(getDataFolder(), "playtime.db").toPath(),
                    () -> Settings.legacy(config), getLogger());
            try {
                ledger = new TimeLedger(database.load());
                ledger.restorePeriod(database.period());
            } catch (SQLException | RuntimeException e) {
                database.close(null);
                throw e;
            }
            store = database;
        }
        ledger.applyRefill(next.refill(), Instant.now(), now());
        store.checkpoint(ledger);
        settings = next;
        if (starting) {
            for (Player player : Bukkit.getOnlinePlayers()) begin(player);
        } else {
            heartbeat();
        }
    }

    private static long now() { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()); }

    public Long finderRemainingMillis(UUID player, String name) {
        var current = settings;
        if (current == null) return null;
        if (current.access().unlimited(player, name)) return UNLIMITED;
        return ledger.recorded(player, name, now());
    }

    private Long balanceFor(String target, Settings current) {
        if (current.access().isUnlimited(resolveIdentity(target))) return UNLIMITED;
        return ledger.lookup(target, now());
    }

    private TimeLedger.Identity resolveIdentity(String target) {
        var player = ledger.identity(target);
        if (!player.id().equalsIgnoreCase(player.name())) return player;
        UUID id;
        try {
            id = UUID.fromString(player.id());
        } catch (IllegalArgumentException notUuid) {
            return player;
        }
        String knownName = Bukkit.getOfflinePlayer(id).getName();
        return knownName == null ? player : new TimeLedger.Identity(player.id(), knownName);
    }

    /** Called on the server thread by the authenticated Finder Bridge. */
    public String finderTimeLimit(String json) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("Server thread required");
        var result = new JsonObject();
        try {
            if (settings == null) throw new IllegalArgumentException("TimeLimit could not load its settings.");
            var request = JsonParser.parseString(json).getAsJsonObject();
            switch (request.get("action").getAsString()) {
                case "timelimit-read", "timelimit-save" -> editFile(request, result);
                case "timelimit-balance" -> {
                    String target = request.get("target").getAsString();
                    String action = request.get("operation").getAsString();
                    if (action.equals("left")) {
                        if (TimeLedger.Group.parse(target) != null) {
                            throw new IllegalArgumentException("Select one player to view a balance.");
                        }
                        Long balance = balanceFor(target, settings);
                        if (balance == null) throw new IllegalArgumentException("Player has no recorded balance.");
                        result.addProperty("remainingMillis", balance);
                    } else if (ACCESS_COMMANDS.contains(action)) {
                        editAccess(action, target, result);
                    } else {
                        if (!EDIT_COMMANDS.contains(action)) throw new IllegalArgumentException("Unknown balance operation.");
                        String[] args = action.equals("reset") ? new String[]{action, target}
                                : new String[]{action, target, request.get("minutes").getAsString()};
                        edit(Bukkit.getConsoleSender(), settings, action, args);
                        result.addProperty("saved", true);
                    }
                }
                default -> throw new IllegalArgumentException("Unknown TimeLimit operation.");
            }
        } catch (Exception e) {
            result.addProperty("error", e.getMessage() == null ? "TimeLimit operation failed." : e.getMessage());
        }
        return result.toString();
    }

    private void editAccess(String action, String target, JsonObject result) throws IOException, InvalidConfigurationException {
        var config = yaml("config.yml");
        boolean exempt = action.equals("exempt") || action.equals("unexempt");
        boolean enabled = action.equals("exempt") || action.equals("unlimited");
        var changes = new JsonObject();
        var group = TimeLedger.Group.parse(target);
        if (!exempt && group == TimeLedger.Group.ALL) {
            changes.addProperty("unlimited-for-all", enabled);
        } else {
            String key = exempt ? "exempt-players" : "unlimited-players";
            var entries = new java.util.LinkedHashSet<String>();
            for (String existing : config.getStringList(key)) entries.add(AccessPolicy.target(existing, !exempt));
            if (exempt) {
                String name = AccessPolicy.target(target, false);
                if (enabled) entries.add(name);
                else entries.remove(name);
            } else {
                var players = group == null ? List.of(resolveIdentity(target))
                        : ledger.groupIdentities(group, knownPlayers(group));
                for (var player : players) {
                    if (enabled) entries.add(player.id());
                    else {
                        entries.remove(player.id());
                        entries.remove(TimeLedger.normalized(player.name()));
                    }
                }
                if (!enabled && group == null) entries.remove(TimeLedger.normalized(target));
            }
            changes.add(key, new Gson().toJsonTree(entries));
        }
        var request = new JsonObject();
        request.addProperty("action", "timelimit-save");
        request.addProperty("file", "config.yml");
        var original = Files.readString(getDataFolder().toPath().resolve("config.yml"));
        request.addProperty("revision", UUID.nameUUIDFromBytes(original.getBytes(StandardCharsets.UTF_8)).toString());
        request.add("fields", changes);
        editFile(request, result);
    }

    private static List<TimeLedger.Identity> knownPlayers(TimeLedger.Group group) {
        if (group == null) return List.of();
        java.util.Collection<? extends org.bukkit.OfflinePlayer> players = group == TimeLedger.Group.ONLINE
                ? Bukkit.getOnlinePlayers() : java.util.Arrays.asList(Bukkit.getOfflinePlayers());
        return players.stream().filter(player -> group.includes(player.isOnline())).map(player -> {
            String id = player.getUniqueId().toString();
            return new TimeLedger.Identity(id, Objects.requireNonNullElse(player.getName(), id));
        }).toList();
    }

    private void editFile(JsonObject request, JsonObject result) throws IOException, InvalidConfigurationException {
        String file = request.get("file").getAsString();
        if (!List.of("config.yml", "schedule.yml", "messages.yml").contains(file)) {
            throw new IllegalArgumentException("Unknown TimeLimit settings file.");
        }
        var path = getDataFolder().toPath().resolve(file);
        if (Files.size(path) > 32768) throw new IllegalArgumentException("Settings file exceeds 32 KiB. Edit it on the server.");
        String original = Files.readString(path);
        String revision = UUID.nameUUIDFromBytes(original.getBytes(StandardCharsets.UTF_8)).toString();
        if (request.get("action").getAsString().equals("timelimit-save")) {
            if (!revision.equals(request.get("revision").getAsString())) {
                throw new IllegalArgumentException("Settings changed on the server. Reload the file before saving.");
            }
            String edited = request.has("fields") ? applyFields(file, original, request.getAsJsonObject("fields"))
                    : request.get("content").getAsString();
            if (edited.getBytes(StandardCharsets.UTF_8).length > 32768) throw new IllegalArgumentException("Settings exceed 32 KiB.");
            var replacement = new YamlConfiguration();
            replacement.loadFromString(edited);
            var config = file.equals("config.yml") ? replacement : yaml("config.yml");
            var schedule = file.equals("schedule.yml") ? replacement : yaml("schedule.yml");
            var messages = file.equals("messages.yml") ? replacement : yaml("messages.yml");
            var next = Settings.read(config, schedule, Settings.Messages.read(messageDefaults, messages));
            var temporary = Files.createTempFile(path.getParent(), "timelimit-", ".tmp");
            try {
                Files.writeString(temporary, edited);
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(temporary);
            }
            settings = next;
            heartbeat();
            store.checkpoint(ledger);
            result.addProperty("saved", true);
            result.addProperty("revision", UUID.nameUUIDFromBytes(edited.getBytes(StandardCharsets.UTF_8)).toString());
        } else {
            result.addProperty("revision", revision);
            result.addProperty("content", editableSource(file, original));
            result.add("fields", new Gson().toJsonTree(formFields(file)));
        }
        Instant instant = Instant.now();
        var current = settings;
        if (!current.schedule().isOpen(instant)) {
            Instant next = current.schedule().nextOpening(instant);
            if (next != null) result.addProperty("nextOpening", DATE.format(next.atZone(current.schedule().zone)));
        }
        result.addProperty("open", current.schedule().isOpen(instant));
        Instant refill = current.refill().next(instant);
        if (refill != null) result.addProperty("nextRefill", DATE.format(refill.atZone(current.schedule().zone)));
    }

    private java.util.Map<String, Object> formFields(String file) throws IOException, InvalidConfigurationException {
        var source = yaml(file);
        var fields = new java.util.LinkedHashMap<String, Object>();
        switch (file) {
            case "config.yml" -> {
                fields.put("default-time", source.getLong("default-time", 5));
                fields.put("check-updates", source.getBoolean("check-updates", true));
                fields.put("unlimited-for-all", source.getBoolean("unlimited-for-all", false));
                fields.put("exempt-players", source.getStringList("exempt-players"));
                fields.put("unlimited-players", source.getStringList("unlimited-players"));
                fields.put("warning-minutes", source.get("warning-minutes", List.of(60, 30, 10, 5, 2, 1)));
                fields.put("refill.mode", source.getString("refill.mode", "manual"));
                fields.put("refill.day", source.getString("refill.day", "MONDAY"));
                fields.put("refill.time", source.getString("refill.time", "00:00"));
                fields.put("refill.minutes", source.getLong("refill.minutes", 60));
            }
            case "schedule.yml" -> {
                fields.put("enabled", source.getBoolean("enabled"));
                fields.put("timezone", source.getString("timezone"));
                for (String section : List.of("days", "exceptions")) {
                    var values = source.getConfigurationSection(section);
                    fields.put(section, values == null ? java.util.Map.of() : values.getValues(false));
                }
            }
            case "messages.yml" -> {
                for (String key : messageDefaults.getKeys(true)) {
                    if (!messageDefaults.isConfigurationSection(key)) {
                        fields.put(key, source.getString(key, messageDefaults.getString(key)));
                    }
                }
            }
            default -> throw new IllegalArgumentException("Unknown TimeLimit file.");
        }
        return fields;
    }

    private String applyFields(String file, String original, JsonObject changes) throws IOException, InvalidConfigurationException {
        var allowed = formFields(file);
        var source = new YamlConfiguration();
        source.loadFromString(original);
        for (var entry : changes.entrySet()) {
            String key = entry.getKey();
            Object expected = allowed.get(key);
            var value = entry.getValue();
            if (expected instanceof String && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
                source.set(key, value.getAsString());
            } else if (expected instanceof Boolean && value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean()) {
                source.set(key, value.getAsBoolean());
            } else if (expected instanceof Number && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
                source.set(key, value.getAsBigDecimal().longValueExact());
            } else if (expected instanceof List<?> && value.isJsonArray()) {
                if (key.equals("warning-minutes")) {
                    var minutes = new ArrayList<Long>();
                    for (var item : value.getAsJsonArray()) minutes.add(item.getAsBigDecimal().longValueExact());
                    source.set(key, minutes);
                } else {
                    var names = new ArrayList<String>();
                    for (var item : value.getAsJsonArray()) {
                        if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) {
                            throw new IllegalArgumentException("Player entries must be text.");
                        }
                        names.add(AccessPolicy.target(item.getAsString(), key.equals("unlimited-players")));
                    }
                    source.set(key, names);
                }
            } else if (expected instanceof java.util.Map<?, ?> && value.isJsonObject()) {
                var section = source.createSection(key);
                for (var day : value.getAsJsonObject().entrySet()) {
                    if (key.equals("days")) DayOfWeek.valueOf(day.getKey());
                    else java.time.LocalDate.parse(day.getKey());
                    var ranges = new ArrayList<String>();
                    for (var range : day.getValue().getAsJsonArray()) ranges.add(range.getAsString());
                    section.set(day.getKey(), ranges);
                }
            } else {
                throw new IllegalArgumentException("Invalid TimeLimit field: " + key);
            }
        }
        return source.saveToString();
    }

    private String editableSource(String file, String source) throws IOException, InvalidConfigurationException {
        var existing = yaml(file);
        var additions = new YamlConfiguration();
        if (file.equals("config.yml") && !existing.contains("refill")) {
            additions.set("refill.mode", "manual");
            additions.set("refill.day", "MONDAY");
            additions.set("refill.time", "00:00");
            additions.set("refill.minutes", 60);
        } else if (file.equals("schedule.yml") && !existing.contains("exceptions")) {
            additions.createSection("exceptions");
        } else if (file.equals("messages.yml")) {
            for (String key : List.of("next-opening", "next-refill")) {
                if (!existing.contains(key)) additions.set(key, messageDefaults.getString(key));
            }
        }
        return additions.getKeys(false).isEmpty() ? source : source.stripTrailing() + "\n\n" + additions.saveToString();
    }

    private static net.kyori.adventure.text.Component accessMessage(Settings setting, String key, Instant now) {
        var messages = setting.messages();
        boolean closed = key.equals("closed") || key.equals("schedule-closed");
        Instant next = closed ? setting.schedule().nextOpening(now) : setting.refill().next(now);
        var result = messages.message(key, "timezone", setting.schedule().zone);
        if (next != null) {
            result = result.append(net.kyori.adventure.text.Component.newline())
                    .append(messages.message(closed ? "next-opening" : "next-refill", "time", DATE.format(next.atZone(setting.schedule().zone))));
        }
        return result;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        if (event.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED) return;
        var current = settings;
        Instant instant = Instant.now();
        var denied = AsyncPlayerPreLoginEvent.Result.KICK_OTHER;
        if (current == null) {
            event.disallow(denied, fallback.message("unavailable"));
        } else if (!current.access().exempt(event.getName()) && !current.schedule().isOpen(instant)) {
            event.disallow(denied, accessMessage(current, "closed", instant));
        } else if (!current.access().unlimited(event.getUniqueId(), event.getName())
                && ledger.admission(event.getUniqueId(), event.getName(), current.grant(), now()) == 0
                && !(ledger.refillDue(current.refill(), instant) && current.refill().balance() > 0)) {
            event.disallow(denied, accessMessage(current, "no-time", instant));
        }
    }

    @EventHandler public void onJoin(PlayerJoinEvent event) { begin(event.getPlayer()); }

    private void begin(Player player) {
        var current = settings;
        if (current == null) {
            player.kick(fallback.message("unavailable"));
            return;
        }
        Instant instant = Instant.now();
        if (!current.access().exempt(player.getName()) && !current.schedule().isOpen(instant)) {
            player.kick(accessMessage(current, "closed", instant));
            return;
        }
        ledger.applyRefill(current.refill(), instant, now());
        long joinedAt = now();
        var joined = ledger.join(player.getUniqueId(), player.getName(), current.grant(), joinedAt);
        boolean unlimited = current.access().unlimited(player.getUniqueId(), player.getName());
        ledger.pause(player.getUniqueId(), unlimited, joinedAt);
        if (unlimited) player.sendMessage(current.messages().message("unlimited-time", "player", player.getName()));
        else if (joined.balance() == 0) player.kick(accessMessage(current, "no-time", instant));
        else if (joined.first()) player.sendMessage(current.messages().balance("join-grant", player.getName(), joined.balance()));
        store.checkpoint(ledger);
    }

    @EventHandler public void onQuit(PlayerQuitEvent event) {
        if (ledger != null) {
            ledger.quit(event.getPlayer().getUniqueId(), now());
            store.checkpoint(ledger);
        }
    }

    private void heartbeat() {
        var current = settings;
        if (current == null) return;
        Instant instant = Instant.now();
        boolean open = current.schedule().isOpen(instant);
        long now = now();
        boolean due = ledger.refillDue(current.refill(), instant);
        ledger.applyRefill(current.refill(), instant, now);
        if (due) store.checkpoint(ledger);
        var players = Bukkit.getOnlinePlayers();
        var closedMessage = open || players.isEmpty() ? null : accessMessage(current, "closed", instant);
        for (Player player : players) {
            boolean unlimited = current.access().unlimited(player.getUniqueId(), player.getName());
            ledger.pause(player.getUniqueId(), unlimited, now);
            var step = ledger.tick(player.getUniqueId(), now);
            if (!open && !current.access().exempt(player.getName())) {
                player.kick(closedMessage);
            } else if (!unlimited && step != null) {
                if (step.after() == 0) player.kick(accessMessage(current, "exhausted", instant));
                else {
                    long warning = current.warning(step);
                    if (warning > 0) player.sendMessage(current.messages().message("warning", "minutes", warning, "player", player.getName()));
                }
            }
        }
    }

    @Override public void onDisable() {
        settings = null;
        if (store == null) return;
        long end = now();
        for (Player player : Bukkit.getOnlinePlayers()) ledger.quit(player.getUniqueId(), end);
        try {
            store.close(ledger);
        } catch (SQLException e) {
            getLogger().log(Level.SEVERE, "Could not save final playtime balances during shutdown.", e);
        }
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        var current = settings;
        var msg = current == null ? fallback : current.messages();
        String action = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);
        boolean admin = sender.hasPermission(ADMIN);
        try {
            if (action.equals("help")) {
                sender.sendMessage(msg.message("help-player"));
                if (admin) sender.sendMessage(msg.message("help-admin"));
            } else if ((action.equals("check-update") || action.equals("update")) && args.length == 1 && admin) {
                updates.check(sender);
            } else if (action.equals("reload") && args.length == 1 && admin) {
                try {
                    configure();
                    sender.sendMessage(settings.messages().message("reloaded"));
                } catch (Exception e) {
                    getLogger().log(Level.WARNING, "Time limit reload failed", e);
                    sender.sendMessage(msg.message("reload-failed", "error", e.getMessage()));
                }
            } else if (current == null) {
                sender.sendMessage(msg.message("unavailable"));
            } else if (action.equals("schedule") && args.length == 1) {
                showSchedule(sender, current);
            } else if (action.equals("left") && args.length == 1) {
                if (sender instanceof Player player) {
                    long balance = ledger.admission(player.getUniqueId(), player.getName(), current.grant(), now());
                    sender.sendMessage(current.access().unlimited(player.getUniqueId(), player.getName())
                            ? msg.message("unlimited-time", "player", player.getName())
                            : msg.balance("left", player.getName(), balance));
                } else sender.sendMessage(msg.message("console-target"));
            } else if (!admin) {
                sender.sendMessage(msg.message("no-permission"));
            } else if (action.equals("left") && args.length == 2) {
                Long balance = balanceFor(args[1], current);
                if (balance == null) sender.sendMessage(msg.message("not-found", "player", args[1]));
                else if (balance == UNLIMITED) sender.sendMessage(msg.message("unlimited-time", "player", args[1]));
                else sender.sendMessage(msg.balance("left", args[1], balance));
            } else if (ACCESS_COMMANDS.contains(action) && args.length == 2) {
                editAccess(action, args[1], new JsonObject());
                sender.sendMessage(msg.message("access-updated", "target", args[1]));
            } else if (EDIT_COMMANDS.contains(action) && args.length == (action.equals("reset") ? 2 : 3)) {
                edit(sender, current, action, args);
            } else {
                sender.sendMessage(msg.message("usage"));
            }
        } catch (TimeLedger.AmbiguousName e) {
            sender.sendMessage(msg.message("ambiguous-target"));
        } catch (TimeLedger.InvalidTarget e) {
            sender.sendMessage(msg.message("invalid-target"));
        } catch (IOException | InvalidConfigurationException e) {
            sender.sendMessage(msg.message("reload-failed", "error", e.getMessage()));
        } catch (ArithmeticException | IllegalArgumentException e) {
            sender.sendMessage(msg.message("invalid-amount"));
        }
        return true;
    }

    private void edit(CommandSender sender, Settings current, String action, String[] args) {
        var msg = current.messages();
        long amount = args.length == 3 ? TimeLedger.minutes(Long.parseLong(args[2])) : 0;
        var group = TimeLedger.Group.parse(args[1]);
        var result = ledger.edit(TimeLedger.Action.valueOf(action.toUpperCase(Locale.ROOT)), args[1], amount,
                current.grant(), now(), knownPlayers(group));
        store.checkpoint(ledger);
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (group == TimeLedger.Group.OFFLINE) break;
            if (result.id() != null && !result.id().equals(player.getUniqueId().toString())) continue;
            if (current.access().unlimited(player.getUniqueId(), player.getName())) continue;
            long balance = ledger.admission(player.getUniqueId(), player.getName(), current.grant(), now());
            if (balance == 0) player.kick(accessMessage(current, "exhausted", Instant.now()));
            else player.sendMessage(msg.balance("balance-updated", player.getName(), balance));
        }
        sender.sendMessage(result.id() == null ? msg.message("edit-all", "count", result.count())
                : msg.balance("edit-one", args[1], result.balance()));
    }

    private static void showSchedule(CommandSender sender, Settings current) {
        var schedule = current.schedule();
        var msg = current.messages();
        if (!schedule.enabled) {
            sender.sendMessage(msg.message("schedule-disabled"));
            return;
        }
        Instant instant = Instant.now();
        sender.sendMessage(schedule.isOpen(instant) ? msg.message("schedule-open", "timezone", schedule.zone)
                : accessMessage(current, "schedule-closed", instant));
        for (DayOfWeek day : DayOfWeek.values()) {
            var windows = schedule.windows(day);
            sender.sendMessage(msg.message("schedule-day", "day", msg.text("weekdays." + day),
                    "windows", windows.isEmpty() ? msg.text("day-closed") : String.join(", ", windows)));
        }
    }

    @Override public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 0) return List.of();
        boolean admin = sender.hasPermission(ADMIN);
        List<String> offers = new ArrayList<>();
        if (args.length == 1) {
            offers.addAll(List.of("help", "left", "schedule"));
            if (admin) {
                offers.addAll(EDIT_COMMANDS);
                offers.addAll(ACCESS_COMMANDS);
                offers.add("reload");
                offers.add("check-update");
            }
        } else if (args.length == 2 && admin) {
            String action = args[0].toLowerCase(Locale.ROOT);
            if (!EDIT_COMMANDS.contains(action) && !ACCESS_COMMANDS.contains(action) && !action.equals("left")) return List.of();
            if (EDIT_COMMANDS.contains(action) || action.equals("unlimited") || action.equals("limited")) {
                offers.addAll(List.of("all", "online", "offline"));
            }
            for (Player player : Bukkit.getOnlinePlayers()) offers.add(player.getName());
        }
        String prefix = args[args.length - 1].toLowerCase(Locale.ROOT);
        return offers.stream().filter(name -> name.toLowerCase(Locale.ROOT).startsWith(prefix)).toList();
    }
}
