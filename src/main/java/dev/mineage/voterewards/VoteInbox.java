package dev.mineage.voterewards;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Journal for votes between Bukkit reception and a commit to the configured database. */
final class VoteInbox {
    private static final int VERSION = 1;
    private static final int MAX_RECORD_BYTES = 4096;
    private final Path folder;
    private final Logger logger;

    VoteInbox(Path folder, Logger logger) throws IOException {
        this.folder = folder;
        this.logger = logger;
        Files.createDirectories(folder);
    }

    static String storeKey(DB database, Path dataFolder) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(digest.digest(database.journalIdentity(dataFolder).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    void write(Entry entry) throws IOException {
        Path temporary = Files.createTempFile(folder, "vote-", ".tmp");
        try {
            try (FileOutputStream file = new FileOutputStream(temporary.toFile());
                 DataOutputStream stream = new DataOutputStream(file)) {
                stream.writeInt(VERSION);
                stream.writeUTF(entry.store);
                stream.writeLong(entry.sequence);
                stream.writeUTF(entry.player);
                stream.writeUTF(entry.service);
                stream.writeUTF(entry.provider);
                stream.writeUTF(entry.timestamp);
                stream.writeUTF(entry.address);
                stream.writeLong(entry.acceptedAt);
                stream.writeInt(entry.rateLimit);
                stream.writeBoolean(entry.worldRestricted);
                stream.writeBoolean(entry.log);
                stream.flush();
                file.getFD().sync();
            }
            move(temporary, path(entry.id));
            syncDirectory();
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    void remove(String id) throws IOException {
        if (Files.deleteIfExists(path(id))) syncDirectory();
    }

    void quarantine(String id) throws IOException {
        move(path(id), folder.resolve(id + ".rejected"));
        syncDirectory();
    }

    List<Entry> readAll() throws IOException {
        List<Entry> entries = new ArrayList<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(folder, "*.vote")) {
            for (Path file : files) {
                try {
                    entries.add(read(file));
                } catch (IOException | IllegalArgumentException failure) {
                    logger.log(Level.WARNING, "Could not read a vote inbox entry. The file is preserved: "
                            + file.getFileName(), failure);
                }
            }
        }
        entries.sort(Comparator.comparingLong(entry -> entry.sequence));
        return entries;
    }

    private Entry read(Path file) throws IOException {
        String name = file.getFileName().toString();
        String id = name.substring(0, name.length() - ".vote".length());
        if (!id.equals(UUID.fromString(id).toString()) || Files.size(file) > MAX_RECORD_BYTES) {
            throw new IOException("Invalid vote inbox record");
        }
        try (DataInputStream stream = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            if (stream.readInt() != VERSION) throw new IOException("Unsupported vote inbox format");
            Entry entry = new Entry(id, stream.readUTF(), stream.readLong(), stream.readUTF(), stream.readUTF(),
                    stream.readUTF(), stream.readUTF(), stream.readUTF(), stream.readLong(), stream.readInt(),
                    stream.readBoolean(), stream.readBoolean());
            if (stream.read() != -1 || entry.sequence <= 0 || entry.acceptedAt < 0 || entry.rateLimit < 0
                    || !entry.store.matches("[A-Za-z0-9_-]{43}") || !entry.player.matches("[A-Za-z0-9_-]{1,16}")
                    || !entry.provider.matches("[a-z0-9._-]+")) {
                throw new IOException("Invalid vote inbox contents");
            }
            return entry;
        }
    }

    private Path path(String id) {
        return folder.resolve(id + ".vote");
    }

    private static void move(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException unavailable) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void syncDirectory() {
        // Opening a directory as a channel is supported on common Unix filesystems.
        try (FileChannel channel = FileChannel.open(folder, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException | UnsupportedOperationException unavailable) {
            logger.log(Level.FINE, "Directory sync is unavailable for the vote inbox", unavailable);
        }
    }

    static final class Entry {
        final String id;
        final String store;
        final long sequence;
        final String player;
        final String service;
        final String provider;
        final String timestamp;
        final String address;
        final long acceptedAt;
        final int rateLimit;
        final boolean worldRestricted;
        final boolean log;

        Entry(String id, String store, long sequence, String player, String service, String provider,
              String timestamp, String address, long acceptedAt, int rateLimit, boolean worldRestricted, boolean log) {
            this.id = id;
            this.store = store;
            this.sequence = sequence;
            this.player = player;
            this.service = service;
            this.provider = provider;
            this.timestamp = timestamp;
            this.address = address;
            this.acceptedAt = acceptedAt;
            this.rateLimit = rateLimit;
            this.worldRestricted = worldRestricted;
            this.log = log;
        }

        Entry restrictWorld() {
            return new Entry(id, store, sequence, player, service, provider, timestamp, address, acceptedAt, rateLimit, true, log);
        }
    }
}
