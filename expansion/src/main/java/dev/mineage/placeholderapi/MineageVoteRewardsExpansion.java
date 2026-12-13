package dev.mineage.placeholderapi;

import java.lang.reflect.Method;
import java.util.logging.Level;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

public final class MineageVoteRewardsExpansion extends PlaceholderExpansion {
    private volatile VoteAccess access;

    @Override
    public String getIdentifier() {
        return "mineagevoterewards";
    }

    @Override
    public String getAuthor() {
        return "DebuffPvP";
    }

    @Override
    public String getVersion() {
        return "1.0.0";
    }

    @Override
    public String getRequiredPlugin() {
        return "MineageVoteRewards";
    }

    @Override
    public boolean canRegister() {
        access = null;
        Plugin rewards = Bukkit.getPluginManager().getPlugin(getRequiredPlugin());
        if (rewards == null || !rewards.isEnabled()) {
            return false;
        }

        try {
            // PlaceholderAPI loads external expansions separately from server plugins.
            ClassLoader rewardsLoader = rewards.getClass().getClassLoader();
            Class<?> api = Class.forName("dev.mineage.voterewards.VoteAPI", false, rewardsLoader);
            Method byName = optionalMethod(api, "getVoteTotal", String.class);
            Method byPlayer = optionalMethod(api, "getVoteTotal", Player.class);
            if (byName == null && byPlayer == null) {
                throw new NoSuchMethodException("VoteAPI.getVoteTotal");
            }
            // Earlier plugin versions may lack a name lookup or storage readiness check.
            access = new VoteAccess(byName, byPlayer, optionalMethod(api, "isAvailable"));
            return true;
        } catch (ReflectiveOperationException | LinkageError error) {
            log(Level.WARNING, "Could not load the MineageVoteRewards vote API", error);
            return false;
        }
    }

    @Override
    public String onRequest(OfflinePlayer player, String params) {
        VoteAccess binding = access;
        if (!"votes".equals(params) || binding == null) {
            return null;
        }
        if (player == null) {
            return "";
        }

        try {
            if (binding.available != null && !Boolean.TRUE.equals(binding.available.invoke(null))) {
                return "";
            }
            if (binding.byName != null) {
                String name = player.getName();
                return name == null || name.isEmpty() ? "" : binding.byName.invoke(null, name).toString();
            }

            Player online = player instanceof Player ? (Player) player : player.getPlayer();
            return online == null ? "" : binding.byPlayer.invoke(null, online).toString();
        } catch (ReflectiveOperationException error) {
            log(Level.WARNING, "Could not read a MineageVoteRewards vote total", error);
            return null;
        }
    }

    @Override
    public String onPlaceholderRequest(Player player, String params) {
        return onRequest(player, params);
    }

    private static Method optionalMethod(Class<?> api, String name, Class<?>... parameters) {
        try {
            return api.getMethod(name, parameters);
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

    private static final class VoteAccess {
        private final Method byName;
        private final Method byPlayer;
        private final Method available;

        private VoteAccess(Method byName, Method byPlayer, Method available) {
            this.byName = byName;
            this.byPlayer = byPlayer;
            this.available = available;
        }
    }
}
