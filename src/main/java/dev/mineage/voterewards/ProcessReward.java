package dev.mineage.voterewards;

import com.vexsoftware.votifier.model.Vote;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.entity.Player;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Selects and formats a vote's rewards on the server thread before they are stored for delivery. */
final class ProcessReward {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern SERVICE_TOKEN = Pattern.compile("[^A-Za-z0-9._-]");

    private ProcessReward() {
    }

    static DeliveryPlan plan(MineageVoteRewards plugin, VoteSettings settings, Vote vote, Player online,
                             int acceptedTotal, int forcedLucky, boolean queued) {
        return plan(plugin, settings, vote, online, acceptedTotal, forcedLucky, queued, true);
    }

    static DeliveryPlan plan(MineageVoteRewards plugin, VoteSettings settings, Vote vote, Player online,
                             int acceptedTotal, int forcedLucky, boolean queued, boolean milestoneEligible) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("Rewards must be planned on the server thread");

        List<String> commands = new ArrayList<>();
        List<String> playerMessages = new ArrayList<>();
        List<String> broadcasts = new ArrayList<>();
        boolean broadcast = !queued || (settings.broadcastQueue && !settings.broadcastOffline);

        MineageVote reward = settings.services.get(VoteSettings.serviceKey(vote.getServiceName()));
        if (reward == null) reward = settings.services.get("default");
        VoteType type = VoteType.NORMAL;
        String eventKey = vote.getServiceName();
        if (settings.permVote && online != null) {
            for (Map.Entry<String, MineageVote> entry : settings.permissions.entrySet()) {
                if (online.hasPermission("mineagevoterewards." + entry.getKey())) {
                    reward = entry.getValue();
                    type = VoteType.PERMISSION;
                    eventKey = entry.getKey();
                    break;
                }
            }
        }
        if (reward == null) {
            throw new IllegalArgumentException("No reward configured for voting service " + vote.getServiceName()
                    + " and no default service");
        }

        addReward(plugin, vote, acceptedTotal, type, eventKey, reward, broadcast, commands, playerMessages, broadcasts);

        if (settings.luckyVote) {
            int denominator = forcedLucky == 0 ? rollLucky(settings.lucky) : forcedLucky;
            MineageVote lucky = settings.lucky.get(denominator);
            if (lucky != null) {
                addReward(plugin, vote, acceptedTotal, VoteType.LUCKY, lucky.key, lucky, broadcast, commands,
                        playerMessages, broadcasts);
            }
        }

        if (settings.cumulativeVote && milestoneEligible) {
            MineageVote milestone = settings.cumulative.get(acceptedTotal);
            if (milestone != null) {
                addReward(plugin, vote, acceptedTotal, VoteType.CUMULATIVE, milestone.key, milestone, broadcast,
                        commands, playerMessages, broadcasts);
            }
        }
        return new DeliveryPlan(commands, playerMessages, broadcasts);
    }

    private static int rollLucky(Map<Integer, MineageVote> rules) {
        int luckiest = 0;
        for (int denominator : rules.keySet()) {
            if (denominator > 0 && RANDOM.nextInt(denominator) == 0) {
                luckiest = Math.max(luckiest, denominator);
            }
        }
        return luckiest;
    }

    private static void addReward(MineageVoteRewards plugin, Vote vote, int total, VoteType type, String eventKey,
                                  MineageVote reward, boolean broadcast, List<String> commands,
                                  List<String> playerMessages, List<String> broadcasts) {
        List<String> formattedCommands = new ArrayList<>();
        if (reward.commands != null) {
            String service = vote.getServiceName();
            String serviceToken = SERVICE_TOKEN.matcher(service == null ? "" : service).replaceAll("");
            for (String command : reward.commands) {
                String commandTemplate = command == null ? null : command.replace("{service}", serviceToken)
                        .replace("{servicename}", serviceToken).replace("{SERVICE}", serviceToken);
                addCommand(formattedCommands, plugin.formatVoteMessage(commandTemplate, vote, total));
            }
        }
        RewardEvent event = new RewardEvent(type, new MineageVote(eventKey,
                plugin.formatVoteMessage(reward.message, vote, total),
                plugin.formatVoteMessage(reward.broadcast, vote, total), new ArrayList<>(formattedCommands)));
        plugin.getServer().getPluginManager().callEvent(event);
        if (event.isCancelled()) return;

        List<String> eventCommands = event.getCommandList();
        if (eventCommands != null) {
            for (String command : eventCommands) {
                // Keep existing command labels verbatim, including aliases that retain a leading slash.
                if (formattedCommands.contains(command)) commands.add(command);
                else addCommand(commands, command);
            }
        }
        String message = event.getPlayerMessage();
        if (message != null && !message.isEmpty()) playerMessages.add(message);

        String announcement = event.getBroadcastMessage();
        if (broadcast && announcement != null && !announcement.isEmpty()) broadcasts.add(announcement);
    }

    private static void addCommand(List<String> commands, String value) {
        String command = normalizeCommand(value);
        if (command != null) commands.add(command);
    }

    static String normalizeCommand(String value) {
        if (value == null) return null;
        for (int index = 0; index < value.length(); index++) {
            if (Character.isISOControl(value.charAt(index))) {
                throw new IllegalArgumentException("A vote reward command contains a control character");
            }
        }
        String command = value.trim();
        if (command.isEmpty()) return null;
        if (command.startsWith("/")) command = command.substring(1).trim();
        if (command.isEmpty()) throw new IllegalArgumentException("A vote reward command contains no command label");
        return command;
    }

    static void announceQueued(MineageVoteRewards plugin, VoteSettings settings, Vote vote) {
        if (!settings.broadcastOffline) return;

        String name = vote.getUsername();
        DeliveryPlan.broadcast(plugin, settings, name,
                ChatColor.GOLD + name + "'s vote was queued for reward delivery.");
    }
}
