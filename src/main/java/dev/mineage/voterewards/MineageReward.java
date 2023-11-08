package dev.mineage.voterewards;

import com.vexsoftware.votifier.model.Vote;

public class MineageReward {
    public VoteType type;
    public String key;
    public Vote vote;
    public boolean queued;

    public MineageReward(VoteType t, String k, Vote v, boolean q) {
        this.type = t;
        this.key = k;
        this.vote = v;
        this.queued = q;
    }
}
