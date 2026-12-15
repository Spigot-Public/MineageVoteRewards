package dev.mineage.voterewards;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

final class VoteSettings {
    private static final String SERVICE_CHARACTERS = "A-Za-z0-9._-";
    private static final Pattern SERVICE_CHARACTER = Pattern.compile("[" + SERVICE_CHARACTERS + "]");
    private static final Pattern NON_SERVICE_CHARACTER = Pattern.compile("[^" + SERVICE_CHARACTERS + "]");
    private static final String OPTIONAL_PASSWORD = "settings/dbPass";
    private static final Set<String> CONFIG_KEYS = new HashSet<>(Arrays.asList(
            "settings", "services", "perms", "luckyvotes", "cumulative", "blocked",
            "votemessage", "remindmessage", "joinmessage", "rewardheader", "rewardfooter",
            "rewardformat", "votetopheader", "votetopformat"
    ));
    private static final Set<String> REWARD_KEYS = new HashSet<>(Arrays.asList(
            "playermessage", "broadcast", "commands", "rewardmessage"
    ));
    private static final Set<String> SETTING_NAMES = new HashSet<>(Arrays.asList(
            "onlineonly", "luckyvote", "permvote", "cumulative", "broadcastqueue", "broadcastoffline",
            "broadcastrecent", "votecommand", "rewardcommand", "joinmessage", "voteremind", "logfile",
            "remindseconds", "ratelimit", "dbMode", "dbFile", "dbHost", "dbPort", "dbUser", "dbPass",
            "dbName", "dbPrefix", "getofflineplayers"
    ));

    final boolean onlineOnly;
    final boolean luckyVote;
    final boolean permVote;
    final boolean cumulativeVote;
    final boolean broadcastQueue;
    final boolean broadcastOffline;
    final boolean broadcastRecent;
    final boolean voteCommand;
    final boolean rewardCommand;
    final boolean onJoin;
    final boolean voteRemind;
    final boolean logEnabled;
    final int remindSeconds;
    final int rateLimit;
    final Set<String> blockedWorlds;
    final Map<String, MineageVote> services;
    final Map<String, MineageVote> permissions;
    final Map<Integer, MineageVote> lucky;
    final Map<Integer, MineageVote> cumulative;
    final Map<Integer, String> rewardMessages;
    final List<String> voteMessage;
    final List<String> remindMessage;
    final List<String> joinMessage;
    final List<String> rewardHeader;
    final List<String> voteTopHeader;
    final List<String> rewardFooter;
    final String rewardFormat;
    final String voteTopFormat;

    private final boolean mysql;
    private final String dbFile;
    private final String dbHost;
    private final int dbPort;
    private final String dbUser;
    private final String dbPass;
    private final String dbName;
    private final String dbPrefix;

    private VoteSettings(YamlConfiguration yaml) {
        ConfigurationSection section = mapping(yaml, "settings");
        if (section != null) {
            for (String key : section.getKeys(false)) {
                if (!SETTING_NAMES.contains(key)) {
                    throw new IllegalArgumentException("Unknown setting: settings/" + key);
                }
            }
        }
        onlineOnly = flag(yaml, "settings/onlineonly", true);
        luckyVote = flag(yaml, "settings/luckyvote", false);
        permVote = flag(yaml, "settings/permvote", false);
        cumulativeVote = flag(yaml, "settings/cumulative", false);
        broadcastQueue = flag(yaml, "settings/broadcastqueue", true);
        broadcastOffline = flag(yaml, "settings/broadcastoffline", false);
        broadcastRecent = flag(yaml, "settings/broadcastrecent", true);
        voteCommand = flag(yaml, "settings/votecommand", true);
        rewardCommand = flag(yaml, "settings/rewardcommand", true);
        onJoin = flag(yaml, "settings/joinmessage", true);
        voteRemind = flag(yaml, "settings/voteremind", true);
        logEnabled = flag(yaml, "settings/logfile", false);
        remindSeconds = integer(yaml, "settings/remindseconds", 300, 1, Integer.MAX_VALUE);
        rateLimit = integer(yaml, "settings/ratelimit", 10, 0, Integer.MAX_VALUE);
        blockedWorlds = Collections.unmodifiableSet(new HashSet<>(textList(yaml, "blocked")));
        voteMessage = textList(yaml, "votemessage");
        remindMessage = textList(yaml, "remindmessage");
        joinMessage = textList(yaml, "joinmessage");
        rewardHeader = textList(yaml, "rewardheader");
        voteTopHeader = textList(yaml, "votetopheader");
        rewardFooter = textList(yaml, "rewardfooter");
        rewardFormat = text(yaml, "rewardformat", "{GREEN}{TOTAL} Votes {GRAY}- {AQUA}{REWARD}");
        voteTopFormat = text(yaml, "votetopformat", "{POSITION}. {GREEN}{username} - {WHITE}{TOTAL}");

        services = namedRewards(yaml, "services", true);
        permissions = namedRewards(yaml, "perms", false);
        lucky = numberedRewards(yaml, "luckyvotes", null);
        Map<Integer, String> descriptions = new TreeMap<>();
        cumulative = numberedRewards(yaml, "cumulative", descriptions);
        rewardMessages = Collections.unmodifiableMap(descriptions);

        String mode = text(yaml, "settings/dbMode", "sqlite").trim().toLowerCase(Locale.ROOT);
        if (!mode.equals("mysql") && !mode.equals("sqlite")) throw invalid("settings/dbMode", "sqlite or mysql");
        mysql = mode.equals("mysql");
        dbFile = text(yaml, "settings/dbFile", "GAL.db");
        dbHost = text(yaml, "settings/dbHost", "localhost").trim();
        dbPort = integer(yaml, "settings/dbPort", 3306, 1, 65535);
        dbUser = text(yaml, "settings/dbUser", "root");
        dbPass = text(yaml, OPTIONAL_PASSWORD, "");
        dbName = text(yaml, "settings/dbName", "GAL");
        dbPrefix = text(yaml, "settings/dbPrefix", "");
        if (!dbPrefix.matches("[A-Za-z0-9_-]{0,55}")) throw invalid("settings/dbPrefix", "an identifier prefix");
        if (mysql && !dbHost.matches("(?:[A-Za-z0-9._-]+|\\[[0-9A-Fa-f:.]+\\]|[0-9A-Fa-f:.]+)")) {
            throw invalid("settings/dbHost", "a host or IP address");
        }
        if (mysql && !dbName.matches("[A-Za-z0-9_-]{1,64}")) throw invalid("settings/dbName", "a database name");
    }

    static VoteSettings load(Path file) throws IOException, InvalidConfigurationException {
        return new VoteSettings(VoteYaml.load(file, "config.yml", '/', OPTIONAL_PASSWORD, CONFIG_KEYS));
    }

    DB open(Path dataFolder) {
        if (!mysql) {
            Path file = dataFolder.resolve(dbFile).normalize();
            if (dbFile.trim().isEmpty() || file.equals(dataFolder) || !file.startsWith(dataFolder)) {
                throw invalid("settings/dbFile", "a database file inside the plugin folder");
            }
        }
        return new DB(dataFolder, mysql, dbFile, dbHost, dbPort, dbUser, dbPass, dbName, dbPrefix);
    }

    static String serviceKey(String name) {
        return name == null ? "" : NON_SERVICE_CHARACTER.matcher(name).replaceAll("").toLowerCase(Locale.ROOT);
    }

    static boolean validServiceName(String name) {
        return name != null && name.length() <= 128 && name.indexOf('|') < 0
                && SERVICE_CHARACTER.matcher(name).find() && name.chars().noneMatch(Character::isISOControl);
    }

    private static Map<String, MineageVote> namedRewards(ConfigurationSection root, String key, boolean service) {
        Map<String, MineageVote> rules = new LinkedHashMap<>();
        ConfigurationSection section = mapping(root, key);
        if (section != null) {
            for (String name : section.getKeys(false)) {
                String identity = service ? serviceKey(name) : name.toLowerCase(Locale.ROOT);
                if (service ? !validServiceName(name) : !identity.matches("[a-z0-9_.-]+")) {
                    throw invalid(key + "/" + name, "a valid rule name");
                }
                if (rules.containsKey(identity)) throw invalid(key + "/" + name, "a unique rule name");
                rules.put(identity, reward(section, name));
            }
        }
        return Collections.unmodifiableMap(rules);
    }

    private static Map<Integer, MineageVote> numberedRewards(ConfigurationSection root, String key,
                                                            Map<Integer, String> descriptions) {
        Map<Integer, MineageVote> rules = new TreeMap<>();
        ConfigurationSection section = mapping(root, key);
        if (section != null) {
            for (String name : section.getKeys(false)) {
                int number;
                try {
                    number = Integer.parseInt(name);
                } catch (NumberFormatException failure) {
                    throw invalid(key + "/" + name, "a positive integer rule name");
                }
                if (number < 1 || rules.containsKey(number)) throw invalid(key + "/" + name, "a unique positive integer");
                rules.put(number, reward(section, name));
                if (descriptions != null) {
                    descriptions.put(number, text(section.getConfigurationSection(name), "rewardmessage", ""));
                }
            }
        }
        return Collections.unmodifiableMap(rules);
    }

    private static MineageVote reward(ConfigurationSection section, String key) {
        ConfigurationSection rule = mapping(section, key);
        for (String field : rule.getKeys(false)) {
            if (!REWARD_KEYS.contains(field)) {
                throw new IllegalArgumentException("Unknown reward field: " + label(rule, field));
            }
        }
        List<String> commands = textList(rule, "commands");
        for (int index = 0; index < commands.size(); index++) {
            String command = commands.get(index);
            String trimmed = command.trim();
            if (trimmed.startsWith("/")) trimmed = trimmed.substring(1).trim();
            if (trimmed.isEmpty() || command.chars().anyMatch(Character::isISOControl)) {
                throw invalid(rule.getCurrentPath() + "/commands[" + index + "]", "a single non-empty command");
            }
        }
        return new MineageVote(key, text(rule, "playermessage", ""), text(rule, "broadcast", ""), commands);
    }

    private static ConfigurationSection mapping(ConfigurationSection section, String key) {
        Object value = section.get(key);
        if (value == null) return null;
        if (!(value instanceof ConfigurationSection)) throw invalid(key, "a mapping");
        return (ConfigurationSection) value;
    }

    private static boolean flag(ConfigurationSection section, String key, boolean fallback) {
        Object value = section.get(key);
        if (value == null) return fallback;
        if (!(value instanceof Boolean)) throw invalid(key, "true or false");
        return (Boolean) value;
    }

    private static int integer(ConfigurationSection section, String key, int fallback, int min, int max) {
        Object value = section.get(key);
        if (value == null) return fallback;
        if (!(value instanceof Integer) || (Integer) value < min || (Integer) value > max) {
            throw invalid(key, "an integer from " + min + " to " + max);
        }
        return (Integer) value;
    }

    private static String text(ConfigurationSection section, String key, String fallback) {
        Object value = section.get(key);
        if (value == null) return fallback;
        if (!(value instanceof String)) throw invalid(label(section, key), "text");
        return (String) value;
    }

    private static List<String> textList(ConfigurationSection section, String key) {
        Object value = section.get(key);
        if (value == null) return Collections.emptyList();
        if (!(value instanceof List<?>)) throw invalid(label(section, key), "a list of text entries");
        List<String> result = new ArrayList<>();
        for (Object entry : (List<?>) value) {
            if (!(entry instanceof String)) throw invalid(label(section, key), "a list of text entries");
            result.add((String) entry);
        }
        return Collections.unmodifiableList(result);
    }

    private static String label(ConfigurationSection section, String key) {
        return section.getCurrentPath().isEmpty() ? key : section.getCurrentPath() + "/" + key;
    }

    private static IllegalArgumentException invalid(String key, String description) {
        return new IllegalArgumentException(key + " must be " + description);
    }
}
