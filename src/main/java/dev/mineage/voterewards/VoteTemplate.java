package dev.mineage.voterewards;

import org.bukkit.ChatColor;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Only the template is formatted. A site's name can contain literal braces or ampersands. */
final class VoteTemplate {
    private static final Pattern TOKEN = Pattern.compile(
            "\\{([a-zA-Z_]+)\\}|\\((name|player|username)\\)|<(name|player|username)>|\\[(name|player|username)\\]");

    private VoteTemplate() {}

    static String render(String template, String service, String player, String count) {
        if (template == null || template.isEmpty()) return "";
        String colored = ChatColor.translateAlternateColorCodes('&', template);
        Matcher token = TOKEN.matcher(colored);
        if (!token.find()) return colored;
        StringBuilder output = new StringBuilder(colored.length());
        int last = 0;
        do {
            output.append(colored, last, token.start());
            String key = token.group(1);
            if (key == null || key.equals("name") || key.equals("player") || key.equals("username")) {
                if (player != null) output.append(player);
            } else if (key.equals("service") || key.equals("servicename") || key.equals("SERVICE")) {
                if (service != null) output.append(service);
            } else if (key.equals("votes")) {
                output.append(count);
            } else if (key.equals("STRIKE")) {
                output.append(ChatColor.STRIKETHROUGH);
            } else {
                ChatColor color = COLORS.get(key);
                if (color != null) output.append(color);
                else output.append(token.group());
            }
            last = token.end();
        } while (token.find());
        return output.append(colored, last, colored.length()).toString();
    }

    private static final java.util.Map<String, ChatColor> COLORS = new java.util.HashMap<>();
    static {
        for (ChatColor color : ChatColor.values()) COLORS.put(color.name(), color);
    }
}
