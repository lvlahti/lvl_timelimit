package me.najian.lvlTimelimit;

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
import java.sql.SQLException;
import java.time.DayOfWeek;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

public final class LvlTimelimit extends JavaPlugin implements Listener {
    private static final String ADMIN = "lvl.timelimit.admin";
    private static final List<String> EDIT_COMMANDS = List.of("set", "add", "remove", "reset");
    private volatile Settings settings; // Published to async pre-login only after a complete, valid load.
    private Settings.Messages fallback;
    private YamlConfiguration messageDefaults;
    private TimeLedger ledger;
    private BalanceStore store;
    private UpdateCheck updates;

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
            } catch (SQLException | RuntimeException e) {
                database.close(null);
                throw e;
            }
            store = database;
        }
        settings = next;
        if (starting) {
            for (Player player : Bukkit.getOnlinePlayers()) begin(player);
        } else {
            heartbeat();
        }
    }

    private static long now() { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()); }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        if (event.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED) return;
        var current = settings;
        var denied = AsyncPlayerPreLoginEvent.Result.KICK_OTHER;
        if (current == null) {
            event.disallow(denied, fallback.message("unavailable"));
        } else if (!current.schedule().isOpen(Instant.now())) {
            event.disallow(denied, current.messages().message("closed", "timezone", current.schedule().zone));
        } else if (ledger.admission(event.getUniqueId(), event.getName(), current.defaultBalance(), now()) == 0) {
            event.disallow(denied, current.messages().message("no-time"));
        }
    }

    @EventHandler public void onJoin(PlayerJoinEvent event) { begin(event.getPlayer()); }

    private void begin(Player player) {
        var current = settings;
        if (current == null) {
            player.kick(fallback.message("unavailable"));
            return;
        }
        if (!current.schedule().isOpen(Instant.now())) {
            player.kick(current.messages().message("closed", "timezone", current.schedule().zone));
            return;
        }
        var joined = ledger.join(player.getUniqueId(), player.getName(), current.defaultBalance(), now());
        if (joined.balance() == 0) player.kick(current.messages().message("no-time"));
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
        boolean open = current.schedule().isOpen(Instant.now());
        long now = now();
        for (Player player : Bukkit.getOnlinePlayers()) {
            var step = ledger.tick(player.getUniqueId(), now);
            if (!open) {
                player.kick(current.messages().message("closed", "timezone", current.schedule().zone));
            } else if (step != null) {
                if (step.after() == 0) player.kick(current.messages().message("exhausted"));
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
                    long balance = ledger.admission(player.getUniqueId(), player.getName(), current.defaultBalance(), now());
                    sender.sendMessage(msg.balance("left", player.getName(), balance));
                } else sender.sendMessage(msg.message("console-target"));
            } else if (!admin) {
                sender.sendMessage(msg.message("no-permission"));
            } else if (action.equals("left") && args.length == 2) {
                Long balance = ledger.lookup(args[1], now());
                sender.sendMessage(balance == null ? msg.message("not-found", "player", args[1]) : msg.balance("left", args[1], balance));
            } else if (EDIT_COMMANDS.contains(action) && args.length == (action.equals("reset") ? 2 : 3)) {
                edit(sender, current, action, args);
            } else {
                sender.sendMessage(msg.message("usage"));
            }
        } catch (TimeLedger.AmbiguousName e) {
            sender.sendMessage(msg.message("ambiguous-target"));
        } catch (TimeLedger.InvalidTarget e) {
            sender.sendMessage(msg.message("invalid-target"));
        } catch (ArithmeticException | IllegalArgumentException e) {
            sender.sendMessage(msg.message("invalid-amount"));
        }
        return true;
    }

    private void edit(CommandSender sender, Settings current, String action, String[] args) {
        var msg = current.messages();
        long amount = args.length == 3 ? TimeLedger.minutes(Long.parseLong(args[2])) : 0;
        var result = ledger.edit(TimeLedger.Action.valueOf(action.toUpperCase(Locale.ROOT)), args[1], amount, current.defaultBalance(), now());
        store.checkpoint(ledger);
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (result.id() != null && !result.id().equals(player.getUniqueId().toString())) continue;
            long balance = ledger.admission(player.getUniqueId(), player.getName(), current.defaultBalance(), now());
            if (balance == 0) player.kick(msg.message("exhausted"));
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
        sender.sendMessage(msg.message(schedule.isOpen(Instant.now()) ? "schedule-open" : "schedule-closed", "timezone", schedule.zone));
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
                offers.add("reload");
                offers.add("check-update");
            }
        } else if (args.length == 2 && admin) {
            String action = args[0].toLowerCase(Locale.ROOT);
            if (!EDIT_COMMANDS.contains(action) && !action.equals("left")) return List.of();
            if (!action.equals("left")) offers.add("all");
            for (Player player : Bukkit.getOnlinePlayers()) offers.add(player.getName());
        }
        String prefix = args[args.length - 1].toLowerCase(Locale.ROOT);
        return offers.stream().filter(name -> name.toLowerCase(Locale.ROOT).startsWith(prefix)).toList();
    }
}
