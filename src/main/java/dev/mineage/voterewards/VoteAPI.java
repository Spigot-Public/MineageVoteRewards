package dev.mineage.voterewards;

import com.google.common.collect.ListMultimap;
import com.vexsoftware.votifier.model.Vote;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map.Entry;

public class VoteAPI {
    public VoteAPI() {
    }

    public static int getVoteTotal(String name) {
        return MineageVoteRewards.p.voteTotals.containsKey(name.toLowerCase()) ? MineageVoteRewards.p.voteTotals.get(name.toLowerCase()) : 0;
    }

    public static int getVoteTotal(Player player) {
        return getVoteTotal(player.getName());
    }

    public static long getLastVoteTime(String name) {
        return MineageVoteRewards.p.lastVoted.containsKey(name.toLowerCase()) ? MineageVoteRewards.p.lastVoted.get(name.toLowerCase()) : 0L;
    }

    public static long getLastVoteTime(Player player) {
        return getLastVoteTime(player.getName());
    }

    public static void nameChange(String from, String to) {
        from = from.replaceAll("[^a-zA-Z0-9_\\-]", "");
        to = to.replaceAll("[^a-zA-Z0-9_\\-]", "");
        final String oldUser = from.substring(0, Math.min(from.length(), 16));
        final String newUser = to.substring(0, Math.min(to.length(), 16));
        MineageVoteRewards.p.getServer().getScheduler().runTaskAsynchronously(MineageVoteRewards.p, new Runnable() {
            public void run() {
                List<MineageReward> playerQueue = new ArrayList();
                ListMultimap var2 = MineageVoteRewards.p.queuedVotes;
                Iterator i;
                synchronized (MineageVoteRewards.p.queuedVotes) {
                    i = MineageVoteRewards.p.queuedVotes.entries().iterator();

                    while (i.hasNext()) {
                        Entry<VoteType, MineageReward> entry = (Entry) i.next();
                        if (entry.getValue().vote.getUsername().equalsIgnoreCase(oldUser)) {
                            playerQueue.add(entry.getValue());
                            i.remove();
                        }
                    }
                }

                MineageVoteRewards.p.db.modifyQuery("DELETE FROM `" + MineageVoteRewards.p.dbPrefix + "GALQueue` WHERE LOWER(`IGN`) = '" + oldUser.toLowerCase() + "'");
                i = playerQueue.iterator();

                while (i.hasNext()) {
                    MineageReward reward = (MineageReward) i.next();
                    Vote vote = reward.vote;
                    vote.setUsername(newUser);
                    MineageReward newReward = new MineageReward(reward.type, vote.getServiceName(), vote, true);
                    MineageVoteRewards.p.db.modifyQuery("INSERT INTO `" + MineageVoteRewards.p.dbPrefix + "GALQueue` (`IGN`,`service`,`timestamp`,`ip`) VALUES ('" + newUser.toLowerCase() + "','" + vote.getServiceName() + "','" + vote.getTimeStamp() + "','" + vote.getAddress() + "');");
                    MineageVoteRewards.p.queuedVotes.put(newReward.type, newReward);
                }

                int votes = 0;
                if (MineageVoteRewards.p.voteTotals.containsKey(oldUser.toLowerCase())) {
                    votes = MineageVoteRewards.p.voteTotals.get(oldUser.toLowerCase());
                }

                if (votes > 0) {
                    MineageVoteRewards.p.db.setVotes(oldUser, 0, false);
                    MineageVoteRewards.p.voteTotals.put(oldUser.toLowerCase(), 0);
                    MineageVoteRewards.p.db.setVotes(newUser, 0, false);
                    MineageVoteRewards.p.voteTotals.put(newUser.toLowerCase(), votes);
                }

            }
        });
    }
}

