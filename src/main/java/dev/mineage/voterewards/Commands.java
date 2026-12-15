package dev.mineage.voterewards;

import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;

import java.util.Arrays;
import java.util.Locale;
import java.util.Map;

public class Commands implements CommandExecutor {
    private static final String ADMIN = "mineagevoterewards.admin";
    private static final String TOP = "mineagevoterewards.top";
    private static final String ROOT = "/mineagevoterewards";
    private static final String FAKE_USAGE = "/fakevote <player> [service] [lucky-number]";

    private final MineageVoteRewards plugin;

    public Commands(MineageVoteRewards plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        switch (command.getName().toLowerCase(Locale.ROOT)) {
            case "mineagevoterewards":
                return admin(sender, args);
            case "fakevote":
                return fakeVote(sender, args);
            case "vote":
                return showVoteMessage(sender);
            case "rewards":
                return showRewards(sender);
            case "votetop":
                if (!isAdmin(sender) && !sender.hasPermission(TOP)) return denied(sender);
                voteTop(sender, 10);
                return true;
            default:
                return false;
        }
    }

    private boolean admin(CommandSender sender, String[] args) {
        if (!isAdmin(sender)) return denied(sender);
        if (args.length == 0) return usage(sender, plugin.language().text("admin-usage"));

        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "reload":
                if (args.length != 1) return usage(sender, ROOT + " reload");
                plugin.reload(sender);
                break;
            case "cleartotals":
                if (args.length != 1) return usage(sender, ROOT + " cleartotals");
                plugin.resetTotals(sender);
                break;
            case "clearqueue":
                if (args.length != 1) return usage(sender, ROOT + " clearqueue");
                plugin.clearPending(sender, null);
                break;
            case "forcequeue":
                if (args.length != 1) return usage(sender, ROOT + " forcequeue");
                plugin.forcePending(sender);
                break;
            case "pending":
                return pending(sender, args);
            case "resolve":
                return resolve(sender, args);
            case "repair":
                return repair(sender, args);
            case "total":
                return changeTotal(sender, args);
            case "clear":
                return clear(sender, args);
            case "top":
                return top(sender, args);
            case "votes":
                return votes(sender, args);
            case "broadcast":
                if (args.length < 2) return usage(sender, ROOT + " broadcast <message>");
                String message = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
                if (message.trim().isEmpty()) return usage(sender, ROOT + " broadcast <message>");
                plugin.getServer().broadcastMessage(plugin.formatMessage(message));
                break;
            default:
                return usage(sender, plugin.language().text("admin-usage"));
        }
        return true;
    }

    private boolean pending(CommandSender sender, String[] args) {
        if (args.length > 3) return usage(sender, plugin.language().text("pending.usage"));
        String player = null;
        String pageText = null;
        if (args.length == 2 && args[1].matches("[+-]?[0-9]+")) {
            pageText = args[1];
        } else if (args.length > 1) {
            player = MineageVoteRewards.playerName(args[1]);
            if (player == null) return invalidPlayer(sender);
            if (args.length == 3) pageText = args[2];
        }

        Integer page = pageText == null ? Integer.valueOf(1) : integer(pageText, 1);
        if (page == null) return languageMessage(sender, "pending.invalid-page");
        String filter = player;
        if (filter == null) plugin.listPending(sender, page, null);
        else plugin.withKnownPlayer(sender, filter, () -> plugin.listPending(sender, page, filter));
        return true;
    }

    private boolean resolve(CommandSender sender, String[] args) {
        String command = plugin.language().text("resolve.usage");
        if (args.length != 3 || args[1].isEmpty()) return usage(sender, command);

        if (args[2].equalsIgnoreCase("retry")) {
            plugin.resolve(sender, args[1], false);
        } else if (args[2].equalsIgnoreCase("skip")) {
            plugin.resolve(sender, args[1], true);
        } else {
            return usage(sender, command);
        }
        return true;
    }

    private boolean repair(CommandSender sender, String[] args) {
        String commandUsage = plugin.language().text("repair.usage");
        if (args.length < 3 || args[1].isEmpty()) return usage(sender, commandUsage);

        if (args[2].equalsIgnoreCase("skip") && args.length == 3) {
            plugin.repair(sender, args[1], null);
            return true;
        }
        if (!args[2].equalsIgnoreCase("replace") || args.length < 4) return usage(sender, commandUsage);

        String replacement = String.join(" ", Arrays.copyOfRange(args, 3, args.length));
        String trimmed = replacement.trim();
        if (trimmed.startsWith("/")) trimmed = trimmed.substring(1).trim();
        if (trimmed.isEmpty() || replacement.chars().anyMatch(Character::isISOControl)) {
            return languageMessage(sender, "repair.invalid-command");
        }
        plugin.repair(sender, args[1], replacement);
        return true;
    }

    private boolean changeTotal(CommandSender sender, String[] args) {
        if (args.length != 3) return usage(sender, ROOT + " total <player> <total>");

        String player = MineageVoteRewards.playerName(args[1]);
        if (player == null) return invalidPlayer(sender);
        Integer count = integer(args[2], 0);
        if (count == null) return error(sender, "The vote total must be a nonnegative whole number.");

        plugin.setTotal(sender, player, count);
        return true;
    }

    private boolean clear(CommandSender sender, String[] args) {
        if (args.length != 2) return usage(sender, ROOT + " clear <player>");

        String player = MineageVoteRewards.playerName(args[1]);
        if (player == null) return invalidPlayer(sender);
        plugin.clearPending(sender, player);
        return true;
    }

    private boolean votes(CommandSender sender, String[] args) {
        if (args.length != 2) return usage(sender, ROOT + " votes <player>");

        String player = MineageVoteRewards.playerName(args[1]);
        if (player == null) return invalidPlayer(sender);
        plugin.withKnownPlayer(sender, player,
                () -> sender.sendMessage("Player: " + player + " has " + plugin.voteTotal(player) + " votes"));
        return true;
    }

    private boolean top(CommandSender sender, String[] args) {
        if (args.length > 2) return usage(sender, ROOT + " top [count]");
        Integer count = args.length == 2 ? integer(args[1], 1) : Integer.valueOf(10);
        if (count == null) return error(sender, "The leaderboard count must be a positive whole number.");
        voteTop(sender, count);
        return true;
    }

    public void voteTop(CommandSender sender, int count) {
        if (count > 0) plugin.showTop(sender, count);
    }

    private boolean fakeVote(CommandSender sender, String[] args) {
        if (!isAdmin(sender)) return denied(sender);
        if (args.length == 0 || args.length > 3) return usage(sender, FAKE_USAGE);

        String player = MineageVoteRewards.playerName(args[0]);
        if (player == null) return invalidPlayer(sender);
        String service = args.length > 1 ? args[1] : "fakeVote";
        if (!VoteSettings.validServiceName(service)) return error(sender, "Enter a voting service name.");

        int lucky = 0;
        if (args.length == 3) {
            Integer number = integer(args[2], 1);
            if (number == null) return error(sender, "The lucky number must be a positive whole number.");

            VoteSettings settings = plugin.settings();
            if (settings == null) return loading(sender);
            if (!settings.luckyVote || !settings.lucky.containsKey(number)) {
                return error(sender, "The lucky number must match an enabled lucky reward.");
            }
            lucky = number;
        }

        int forcedLucky = lucky;
        plugin.withKnownPlayer(sender, player, () -> plugin.fakeVote(sender, player, service, forcedLucky));
        return true;
    }

    private boolean showVoteMessage(CommandSender sender) {
        VoteSettings settings = plugin.settings();
        if (settings == null) return loading(sender);
        if (!settings.voteCommand) return error(sender, "The vote command is disabled.");

        for (String line : settings.voteMessage) sender.sendMessage(plugin.formatMessage(line, sender));
        return true;
    }

    private boolean showRewards(CommandSender sender) {
        VoteSettings settings = plugin.settings();
        if (settings == null) return loading(sender);
        if (!settings.rewardCommand || !settings.cumulativeVote) {
            return error(sender, "The vote rewards command is disabled.");
        }

        for (String line : settings.rewardHeader) sender.sendMessage(plugin.formatMessage(line, sender));
        for (Map.Entry<Integer, String> entry : settings.rewardMessages.entrySet()) {
            String line = settings.rewardFormat.replace("{TOTAL}", entry.getKey().toString())
                    .replace("{REWARD}", entry.getValue());
            sender.sendMessage(plugin.formatMessage(line, sender));
        }
        for (String line : settings.rewardFooter) sender.sendMessage(plugin.formatMessage(line, sender));
        return true;
    }

    private static Integer integer(String text, int minimum) {
        try {
            int value = Integer.parseInt(text);
            return value >= minimum ? value : null;
        } catch (NumberFormatException error) {
            return null;
        }
    }

    private static boolean isAdmin(CommandSender sender) {
        return sender.isOp() || sender.hasPermission(ADMIN);
    }

    private boolean denied(CommandSender sender) {
        return languageMessage(sender, "no-permission");
    }

    private boolean invalidPlayer(CommandSender sender) {
        plugin.sendInvalidPlayer(sender);
        return true;
    }

    private static boolean loading(CommandSender sender) {
        return error(sender, "MineageVoteRewards is still loading.");
    }

    private boolean usage(CommandSender sender, String command) {
        plugin.language().sendUsage(sender, command);
        return true;
    }

    private boolean languageMessage(CommandSender sender, String key) {
        plugin.language().send(sender, key);
        return true;
    }

    private static boolean error(CommandSender sender, String message) {
        sender.sendMessage(ChatColor.RED + message);
        return true;
    }
}
