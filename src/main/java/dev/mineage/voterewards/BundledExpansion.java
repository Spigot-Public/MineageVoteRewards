package dev.mineage.voterewards;

import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import java.util.logging.Level;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

final class BundledExpansion {
    private static final String FILE_NAME = "MineageVoteRewards-Expansion.jar";
    private static final String EXPANSION_CLASS =
            "dev/mineage/placeholderapi/MineageVoteRewardsExpansion.class";

    private BundledExpansion() {
    }

    static void install(MineageVoteRewards plugin) {
        Plugin placeholderApi = plugin.getServer().getPluginManager().getPlugin("PlaceholderAPI");
        if (placeholderApi == null) return;

        Path folder = placeholderApi.getDataFolder().toPath().resolve("expansions");
        Path target = folder.resolve(FILE_NAME);
        try {
            Files.createDirectories(folder);
            if (!installCurrent(plugin, target)) return;
            boolean hasGaListener = plugin.getServer().getPluginManager().getPlugin("GAListener") != null;
            try (DirectoryStream<Path> expansions = Files.newDirectoryStream(folder, "*.jar")) {
                for (Path candidate : expansions) {
                    if (!candidate.equals(target) && Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
                        retireCopy(plugin, candidate, hasGaListener);
                    }
                }
            }
        } catch (IOException | SecurityException failure) {
            plugin.getLogger().log(Level.WARNING, "Could not install the bundled PlaceholderAPI expansion.", failure);
        }
    }

    private static boolean installCurrent(MineageVoteRewards plugin, Path target) throws IOException {
        boolean exists = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
        if (exists && !isMineageExpansion(target)) {
            plugin.getLogger().warning(FILE_NAME + " is already in the expansions folder and could not be identified as a MineageVoteRewards expansion.");
            return false;
        }

        try (InputStream resource = plugin.getResource("bundled/" + FILE_NAME)) {
            if (resource == null) throw new IOException("The bundled expansion JAR is missing.");
            Path staged = Files.createTempFile(target.getParent(), "mineage-vote-expansion-", ".tmp");
            try {
                Files.copy(resource, staged, StandardCopyOption.REPLACE_EXISTING);
                if (!isMineageExpansion(staged)) throw new IOException("The bundled expansion JAR is invalid.");
                if (exists && Files.size(target) == Files.size(staged)
                        && Arrays.equals(Files.readAllBytes(target), Files.readAllBytes(staged))) return true;
                try {
                    Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException unavailable) {
                    Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING);
                }
                plugin.getLogger().info((exists ? "Updated " : "Installed ") + FILE_NAME + " for PlaceholderAPI.");
                return true;
            } finally {
                Files.deleteIfExists(staged);
            }
        }
    }

    private static boolean isMineageExpansion(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return false;
        try (ZipFile archive = new ZipFile(file.toFile())) {
            return archive.getEntry(EXPANSION_CLASS) != null && archive.getEntry("plugin.yml") == null;
        } catch (ZipException invalid) {
            return false;
        }
    }

    private static void retireCopy(MineageVoteRewards plugin, Path file, boolean hasGaListener) {
        try {
            if (!isMineageExpansion(file) && (hasGaListener || !isKnownGaListenerExpansion(file))) return;

            Path backups = plugin.getDataFolder().toPath().resolve("expansion-backups");
            Files.createDirectories(backups);
            Path backup = Files.createTempDirectory(backups, "previous-");
            try {
                Files.move(file, backup.resolve(file.getFileName()));
            } catch (IOException failure) {
                Files.deleteIfExists(backup);
                throw failure;
            }
            plugin.getLogger().info("Archived previous PlaceholderAPI expansion " + file.getFileName() + ".");
        } catch (IOException | SecurityException failure) {
            plugin.getLogger().log(Level.WARNING, "Could not move aside expansion " + file.getFileName() + ".", failure);
        }
    }

    private static boolean isKnownGaListenerExpansion(Path file) throws IOException {
        // Recognize only the exact legacy GAListener builds, regardless of their filenames.
        String expected;
        long size = Files.size(file);
        if (size == 1355) {
            expected = "6laws/2xmpAlMIWIaHCd+SGLQcKXEiteRZJ96Vt7CSc=";
        } else if (size == 2032) {
            expected = "vrAoL/7uKNfnpyIJi2WS/aK5ozPCw/88nbLHzd/5LTs=";
        } else {
            return false;
        }

        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file));
            return expected.equals(Base64.getEncoder().encodeToString(hash));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }
}
