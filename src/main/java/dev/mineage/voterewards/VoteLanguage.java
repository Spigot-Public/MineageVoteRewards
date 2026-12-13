package dev.mineage.voterewards;

import org.bukkit.ChatColor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

final class VoteLanguage {
    private static final String FILE_NAME = "lang.yml";
    private final YamlConfiguration messages;

    private VoteLanguage(YamlConfiguration messages) {
        this.messages = messages;
    }

    static VoteLanguage load(JavaPlugin plugin, boolean useDefaultsOnFailure)
            throws IOException, InvalidConfigurationException {
        YamlConfiguration defaults = new YamlConfiguration();
        try (InputStream resource = plugin.getResource(FILE_NAME)) {
            if (resource == null) throw new IOException("Bundled " + FILE_NAME + " is missing.");
            defaults.load(new InputStreamReader(resource, StandardCharsets.UTF_8));
        }

        Path file = plugin.getDataFolder().toPath().resolve(FILE_NAME);
        try {
            if (Files.notExists(file)) plugin.saveResource(FILE_NAME, false);
            YamlConfiguration configured = new YamlConfiguration();
            try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                configured.load(reader);
            }
            for (String key : defaults.getKeys(true)) {
                Object value = configured.get(key);
                if (value == null) continue;
                boolean section = defaults.isConfigurationSection(key);
                if (section ? !(value instanceof ConfigurationSection) : !(value instanceof String)) {
                    throw new InvalidConfigurationException(
                            key + (section ? " must be a section." : " must be text."));
                }
            }
            configured.setDefaults(defaults);
            return new VoteLanguage(configured);
        } catch (IOException | InvalidConfigurationException failure) {
            String reason = "Could not read " + FILE_NAME + ". " + failure.getMessage();
            if (!useDefaultsOnFailure) throw new InvalidConfigurationException(reason, failure);
            plugin.getLogger().warning(reason + "\nUsing bundled language messages.");
            return new VoteLanguage(defaults);
        }
    }

    String text(String key, String... replacements) {
        String message = messages.getString(key);
        if (message == null) return "";
        for (int i = 0; i < replacements.length; i += 2) {
            message = message.replace(replacements[i], replacements[i + 1]);
        }
        return message;
    }

    String message(String key, String... replacements) {
        String body = messageBody(key, replacements);
        if (body.isEmpty()) return body;
        String prefix = ChatColor.translateAlternateColorCodes('&', text("Prefix").trim());
        return prefix.isEmpty() ? body : prefix + " " + ChatColor.RESET + body;
    }

    void send(CommandSender sender, String key, String... replacements) {
        sendFormatted(sender, message(key, replacements));
    }

    void sendUnprefixed(CommandSender sender, String key) {
        sendFormatted(sender, messageBody(key));
    }

    void sendUsage(CommandSender sender, String command) {
        String usage = text("IncorrectUsage", "%usage%", command).trim();
        sendFormatted(sender, ChatColor.translateAlternateColorCodes('&', usage));
    }

    private String messageBody(String key, String... replacements) {
        String body = ChatColor.translateAlternateColorCodes('&', text(key, replacements).trim());
        if (body.isEmpty()) return body;
        if (body.length() > 1 && body.charAt(0) == ChatColor.COLOR_CHAR) {
            ChatColor leading = ChatColor.getByChar(body.charAt(1));
            if (leading != null && leading.isColor()) return body;
        }
        return ChatColor.WHITE + body;
    }

    private static void sendFormatted(CommandSender sender, String formatted) {
        if (sender != null && !formatted.isEmpty()) sender.sendMessage(formatted);
    }
}
