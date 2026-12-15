package dev.mineage.voterewards;

import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryIteratorException;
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
            boolean hasGaListener = plugin.getServer().getPluginManager().getPlugin("GAListener") != null;
            if (!installCurrent(plugin, target, hasGaListener)) return;
            Path activeName = target.toRealPath().getFileName();
            try (DirectoryStream<Path> expansions = Files.newDirectoryStream(folder, "*.jar")) {
                for (Path candidate : expansions) {
                    if (!candidate.getFileName().equals(activeName)) {
                        retireCopy(plugin, candidate, hasGaListener);
                    }
                }
            }
        } catch (IOException | DirectoryIteratorException | SecurityException failure) {
            plugin.getLogger().log(Level.WARNING, "Could not install the bundled PlaceholderAPI expansion.", failure);
        }
    }

    private static boolean installCurrent(MineageVoteRewards plugin, Path target, boolean hasGaListener) throws IOException {
        boolean exists = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
        if (exists) {
            if (!isManagedExpansion(target, hasGaListener)) {
                plugin.getLogger().warning(FILE_NAME + " is occupied by another file. Leaving it unchanged.");
                return false;
            }
            // A case-insensitive filesystem can resolve .JAR, but PlaceholderAPI scans only .jar.
            Path name = target.toRealPath().getFileName();
            if (!FILE_NAME.equals(name.toString())) replace(target.resolveSibling(name), target);
        }

        try (InputStream resource = plugin.getResource("bundled/" + FILE_NAME)) {
            if (resource == null) throw new IOException("The bundled expansion JAR is missing.");
            Path staged = Files.createTempFile(target.getParent(), "mineage-vote-expansion-", ".tmp");
            try {
                Files.copy(resource, staged, StandardCopyOption.REPLACE_EXISTING);
                if (!isMineageExpansion(staged)) throw new IOException("The bundled expansion JAR is invalid.");
                if (exists && Files.size(target) == Files.size(staged)
                        && Arrays.equals(Files.readAllBytes(target), Files.readAllBytes(staged))) return true;
                if (exists) archive(plugin, target, true);
                replace(staged, target);
                plugin.getLogger().info((exists ? "Updated " : "Installed ") + FILE_NAME + " for PlaceholderAPI.");
                return true;
            } finally {
                Files.deleteIfExists(staged);
            }
        }
    }

    private static void replace(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException unavailable) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static boolean isManagedExpansion(Path file, boolean hasGaListener) throws IOException {
        return Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                && (isMineageExpansion(file) || (!hasGaListener && isKnownGaListenerExpansion(file)));
    }

    private static boolean isMineageExpansion(Path file) throws IOException {
        try (ZipFile archive = new ZipFile(file.toFile())) {
            return archive.getEntry(EXPANSION_CLASS) != null && archive.getEntry("plugin.yml") == null;
        } catch (ZipException invalid) {
            return false;
        }
    }

    private static void retireCopy(MineageVoteRewards plugin, Path file, boolean hasGaListener) {
        try {
            if (isManagedExpansion(file, hasGaListener)) archive(plugin, file, false);
        } catch (IOException | SecurityException failure) {
            plugin.getLogger().log(Level.WARNING, "Could not move aside expansion " + file.getFileName() + ".", failure);
        }
    }

    private static void archive(MineageVoteRewards plugin, Path file, boolean keepActive) throws IOException {
        Path backups = plugin.getDataFolder().toPath().resolve("expansion-backups");
        Files.createDirectories(backups);
        Path backup = Files.createTempDirectory(backups, "previous-");
        Path destination = backup.resolve(file.getFileName());
        try {
            // Keep the current JAR in place until its replacement is ready to move into position.
            if (keepActive) Files.copy(file, destination);
            else Files.move(file, destination);
        } catch (IOException failure) {
            Files.deleteIfExists(backup);
            throw failure;
        }
        plugin.getLogger().info("Archived previous PlaceholderAPI expansion " + file.getFileName() + ".");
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
