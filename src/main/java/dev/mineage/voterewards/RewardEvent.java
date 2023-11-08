package dev.mineage.voterewards;

import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

import java.util.List;

public class RewardEvent extends Event implements Cancellable {
    private static final HandlerList handlers = new HandlerList();
    private boolean cancelled;
    private final VoteType type;
    private String message;
    private String broadcast;
    private List<String> commands;
    private final String key;

    public RewardEvent(VoteType type, MineageVote vote) {
        this.type = type;
        this.message = vote.message;
        this.broadcast = vote.broadcast;
        this.commands = vote.commands;
        this.key = vote.key;
    }

    public static HandlerList getHandlerList() {
        return handlers;
    }

    public VoteType getType() {
        return this.type;
    }

    public String getKey() {
        return this.key;
    }

    public List<String> getCommandList() {
        return this.commands;
    }

    public void setCommandList(List<String> commands) {
        this.commands = commands;
    }

    public String getBroadcastMessage() {
        return this.broadcast;
    }

    public void setBroadcastMessage(String broadcast) {
        this.broadcast = broadcast;
    }

    public String getPlayerMessage() {
        return this.message;
    }

    public void setPlayerMessage(String message) {
        this.message = message;
    }

    public boolean isCancelled() {
        return this.cancelled;
    }

    public void setCancelled(boolean cancel) {
        this.cancelled = cancel;
    }

    public HandlerList getHandlers() {
        return handlers;
    }

    public MineageVote getVote() {
        return new MineageVote(this.key, this.message, this.broadcast, this.commands);
    }
}

