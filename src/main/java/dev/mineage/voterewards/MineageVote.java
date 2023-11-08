package dev.mineage.voterewards;

import java.util.List;

public class MineageVote {
    public String key;
    public String message;
    public String broadcast;
    public List<String> commands;

    public MineageVote(String k, String m, String b, List<String> c) {
        this.key = k;
        this.message = m;
        this.broadcast = b;
        this.commands = c;
    }
}
