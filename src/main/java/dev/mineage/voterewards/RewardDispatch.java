package dev.mineage.voterewards;

import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;

import java.util.Arrays;
import java.util.Locale;
import java.util.regex.Pattern;

/** Distinguishes a command refusal from an executor that ran without reporting success. */
final class RewardDispatch {
    private static final Pattern SPACE = Pattern.compile(" ", Pattern.LITERAL);

    enum Result {
        EXECUTED,
        NOT_RUN,
        UNCERTAIN
    }

    private RewardDispatch() {
    }

    static Result dispatch(String line) {
        if (!Bukkit.isPrimaryThread()) {
            throw new IllegalStateException("Rewards must be dispatched on the server thread");
        }

        String[] parts = SPACE.split(line);
        if (parts.length == 0 || parts[0].isEmpty()) return Result.NOT_RUN;

        String label = parts[0].toLowerCase(Locale.ROOT);
        CommandSender console = Bukkit.getConsoleSender();
        PluginCommand pluginCommand = Bukkit.getPluginCommand(label);
        if (pluginCommand == null) {
            // Keep native command and server-alias handling on the normal server path.
            return Bukkit.dispatchCommand(console, line) ? Result.EXECUTED : Result.NOT_RUN;
        }
        if (!pluginCommand.getPlugin().isEnabled() || !pluginCommand.testPermissionSilent(console)) {
            return Result.NOT_RUN;
        }

        // SimpleCommandMap discards this return value. PluginCommand.execute still applies
        // Bukkit's ordinary permission checks, executor invocation, and usage handling.
        String[] arguments = Arrays.copyOfRange(parts, 1, parts.length);
        return pluginCommand.execute(console, label, arguments) ? Result.EXECUTED : Result.UNCERTAIN;
    }
}
