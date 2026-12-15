package dev.mineage.voterewards;

import org.bukkit.entity.Player;

public final class VoteAPI {
    public VoteAPI() {
    }

    public static boolean isAvailable() {
        MineageVoteRewards plugin = MineageVoteRewards.p;
        return plugin != null && plugin.isVoteStoreReady();
    }

    public static int getVoteTotal(String name) {
        MineageVoteRewards plugin = MineageVoteRewards.p;
        return plugin == null || !plugin.isVoteStoreReady() ? 0 : plugin.voteTotal(name);
    }

    public static int getVoteTotal(Player player) {
        return player == null ? 0 : getVoteTotal(player.getName());
    }

    public static long getLastVoteTime(String name) {
        MineageVoteRewards plugin = MineageVoteRewards.p;
        return plugin == null || !plugin.isVoteStoreReady() ? 0L : plugin.lastVoted(name);
    }

    public static long getLastVoteTime(Player player) {
        return player == null ? 0L : getLastVoteTime(player.getName());
    }

    public static void nameChange(String from, String to) {
        MineageVoteRewards plugin = MineageVoteRewards.p;
        if (plugin != null) plugin.renamePlayer(from, to);
    }
}
