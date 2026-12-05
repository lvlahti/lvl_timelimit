package me.najian.lvlTimelimit;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.function.BiFunction;
import java.util.regex.Pattern;

final class UpdateCheck {
    private static final Pattern VERSION = Pattern.compile("v?([0-9]{1,9})\\.([0-9]{1,9})\\.([0-9]{1,9})");
    private final JavaPlugin plugin;
    private final String repository;
    private final String tagPrefix;
    private final BiFunction<String, String, String> messages;
    private boolean running;

    UpdateCheck(JavaPlugin plugin, String repository, String tagPrefix, BiFunction<String, String, String> messages) {
        this.plugin = plugin;
        this.repository = repository;
        this.tagPrefix = tagPrefix;
        this.messages = messages;
    }

    void check(CommandSender sender) {
        if (running) {
            if (sender != null) sender.sendMessage(messages.apply("busy", ""));
            return;
        }
        running = true;
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            String result;
            try {
                result = fetch();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                result = messages.apply("interrupted", "");
            } catch (IOException | RuntimeException e) {
                result = messages.apply("failed", "");
            }
            String message = result;
            if (!plugin.isEnabled()) return;
            try {
                plugin.getServer().getScheduler().runTask(plugin, () -> {
                    running = false;
                    if (sender == null) plugin.getLogger().info(message);
                    else sender.sendMessage(message);
                });
            } catch (org.bukkit.plugin.IllegalPluginAccessException ignored) {
                // The server disabled the plugin while this request finished.
            }
        });
    }

    private String fetch() throws IOException, InterruptedException {
        String current = plugin.getDescription().getVersion();
        var request = HttpRequest.newBuilder(URI.create("https://api.github.com/repos/" + repository + "/releases?per_page=30"))
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", plugin.getName() + "/" + current)
                .timeout(Duration.ofSeconds(8)).build();
        try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) throw new IOException("GitHub HTTP " + response.statusCode());
            String latest = latestTag(response.body(), tagPrefix);
            if (latest == null || !newer(latest.substring(tagPrefix.length()), current)) {
                return messages.apply("current", current);
            }
            return messages.apply("available", "(" + current + " → " + latest.substring(tagPrefix.length())
                    + ") https://github.com/" + repository + "/releases/tag/" + latest);
        }
    }

    static String latestTag(String json, String prefix) {
        String latest = null;
        for (JsonElement entry : JsonParser.parseString(json).getAsJsonArray()) {
            var release = entry.getAsJsonObject();
            if (release.get("draft").getAsBoolean()) continue;
            String tag = release.get("tag_name").getAsString();
            if (!tag.startsWith(prefix) || !VERSION.matcher(tag.substring(prefix.length())).matches()) continue;
            if (latest == null || newer(tag.substring(prefix.length()), latest.substring(prefix.length()))) latest = tag;
        }
        return latest;
    }

    private static boolean newer(String candidate, String current) {
        var next = VERSION.matcher(candidate);
        var installed = VERSION.matcher(current);
        if (!next.matches() || !installed.matches()) return false;
        for (int field = 1; field <= 3; field++) {
            int comparison = Integer.compare(Integer.parseInt(next.group(field)), Integer.parseInt(installed.group(field)));
            if (comparison != 0) return comparison > 0;
        }
        return false;
    }
}
