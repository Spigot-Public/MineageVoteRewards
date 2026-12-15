package dev.mineage.voterewards;

import org.bukkit.entity.Player;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** A snapshot of post-event commands and notifications that can be recovered after a restart. */
final class DeliveryPlan {
    private static final int FORMAT_VERSION = 1;
    private static final long RECENT_VOTE = TimeUnit.DAYS.toMillis(1);

    final List<String> commands;
    private final List<String> playerMessages;
    private final List<String> broadcasts;

    DeliveryPlan(List<String> commands, List<String> playerMessages, List<String> broadcasts) {
        this.commands = Collections.unmodifiableList(new ArrayList<>(commands));
        this.playerMessages = Collections.unmodifiableList(new ArrayList<>(playerMessages));
        this.broadcasts = Collections.unmodifiableList(new ArrayList<>(broadcasts));
    }

    boolean isMessageOnly() {
        return commands.isEmpty() && !playerMessages.isEmpty();
    }

    DeliveryPlan replaceCommand(int index, String replacement) {
        if (index < 0 || index >= commands.size()) {
            throw new IllegalArgumentException("There is no reward command at the saved checkpoint");
        }
        String command = ProcessReward.normalizeCommand(replacement);
        if (command == null) throw new IllegalArgumentException("Enter a replacement console command");

        List<String> updated = new ArrayList<>(commands);
        updated.set(index, command);
        return new DeliveryPlan(updated, playerMessages, broadcasts);
    }

    String encode() {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            output.writeByte(FORMAT_VERSION);
            writeList(output, commands);
            writeList(output, playerMessages);
            writeList(output, broadcasts);
        } catch (IOException error) {
            throw new IllegalStateException("Could not encode the vote reward plan", error);
        }
        return Base64.getEncoder().encodeToString(bytes.toByteArray());
    }

    static DeliveryPlan decode(String encoded) {
        try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(encoded)))) {
            if (input.readUnsignedByte() != FORMAT_VERSION) throw new IOException("Unsupported plan version");
            List<String> commands = readList(input);
            List<String> playerMessages = readList(input);
            List<String> broadcasts = readList(input);
            if (input.read() != -1) throw new IOException("Unexpected trailing data");
            return new DeliveryPlan(commands, playerMessages, broadcasts);
        } catch (IOException | IllegalArgumentException error) {
            throw new IllegalArgumentException("Invalid stored vote reward plan", error);
        }
    }

    private static void writeList(DataOutputStream output, List<String> values) throws IOException {
        output.writeInt(values.size());
        for (String value : values) {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            output.writeInt(bytes.length);
            output.write(bytes);
        }
    }

    private static List<String> readList(DataInputStream input) throws IOException {
        int count = input.readInt();
        if (count < 0 || count > input.available() / Integer.BYTES) throw new IOException("Invalid list size");
        List<String> values = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            int length = input.readInt();
            if (length < 0 || length > input.available()) throw new IOException("Invalid text length");
            byte[] bytes = new byte[length];
            input.readFully(bytes);
            values.add(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
        }
        return values;
    }

    void announce(MineageVoteRewards plugin, VoteSettings settings, String player) {
        for (String message : broadcasts) broadcast(plugin, settings, player, message);

        Player online = plugin.getServer().getPlayerExact(player);
        if (online == null) return;
        for (String message : playerMessages) sendLines(online, message);
    }

    static void broadcast(MineageVoteRewards plugin, VoteSettings settings, String voter, String message) {
        long cutoff = System.currentTimeMillis() - RECENT_VOTE;
        for (Player recipient : plugin.getServer().getOnlinePlayers()) {
            if (settings.broadcastRecent || recipient.getName().equalsIgnoreCase(voter)
                    || plugin.lastVoted(recipient.getName()) <= cutoff) {
                sendLines(recipient, message);
            }
        }
    }

    private static void sendLines(Player player, String message) {
        for (String line : message.replace("\\n", "\n").split("\\r?\\n")) {
            if (!line.isEmpty()) player.sendMessage(line);
        }
    }
}
