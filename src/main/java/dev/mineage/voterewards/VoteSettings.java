package dev.mineage.voterewards;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;

import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

final class VoteSettings {
    private static final String OPTIONAL_PASSWORD = "settings/dbPass";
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
        String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(Files.readAllBytes(file))).toString();
        Node root;
        try {
            root = new Yaml().compose(new StringReader(text));
        } catch (YAMLException error) {
            throw invalidYaml(error);
        }
        if (!(root instanceof MappingNode)) throw invalid("config.yml", "a non-empty YAML mapping");
        Set<Node> visited = Collections.newSetFromMap(new IdentityHashMap<Node, Boolean>());
        Set<Node> active = Collections.newSetFromMap(new IdentityHashMap<Node, Boolean>());
        validate(root, "", visited, active, new IntegerKeyReader());
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.options().pathSeparator('/');
        try {
            yaml.loadFromString(text);
        } catch (InvalidConfigurationException error) {
            throw invalidYaml(error.getCause());
        }
        if (yaml.getKeys(false).isEmpty()) throw invalid("config.yml", "a non-empty YAML mapping");
        return new VoteSettings(yaml);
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
        return name == null ? "" : name.replaceAll("[^A-Za-z0-9._-]", "").toLowerCase(Locale.ROOT);
    }

    private static Map<String, MineageVote> namedRewards(ConfigurationSection root, String key, boolean service) {
        Map<String, MineageVote> rules = new LinkedHashMap<>();
        ConfigurationSection section = mapping(root, key);
        if (section != null) {
            for (String name : section.getKeys(false)) {
                String identity = service ? serviceKey(name) : name.toLowerCase(Locale.ROOT);
                if (identity.isEmpty() || (!service && !identity.matches("[a-z0-9_.-]+"))) {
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

    private static IllegalArgumentException invalidYaml(Throwable error) {
        // A parser diagnostic can include the original line and disclose database credentials.
        Mark mark = error instanceof MarkedYAMLException ? ((MarkedYAMLException) error).getProblemMark() : null;
        String location = mark == null ? "" : " at line " + (mark.getLine() + 1)
                + ", column " + (mark.getColumn() + 1);
        return new IllegalArgumentException("Invalid YAML in config.yml" + location + ".");
    }

    private static void validate(Node node, String location, Set<Node> visited, Set<Node> active,
                                 IntegerKeyReader integerKeys) {
        if (Tag.NULL.equals(node.getTag())) {
            if (OPTIONAL_PASSWORD.equals(location)) return;
            throw invalid(location, "an explicit value");
        }
        if (active.contains(node)) throw invalid(location, "a non-recursive YAML value");
        if (!visited.add(node)) return;
        active.add(node);
        if (node instanceof MappingNode) {
            Set<String> keys = new HashSet<>();
            for (NodeTuple tuple : ((MappingNode) node).getValue()) {
                Node key = tuple.getKeyNode();
                if (!(key instanceof ScalarNode) || Tag.NULL.equals(key.getTag())) throw invalid(location, "named YAML keys");
                String name = ((ScalarNode) key).getValue();
                String child = location.isEmpty() ? name : location + "/" + name;
                if (name.isEmpty() || name.indexOf('/') >= 0) throw invalid(child, "a single YAML key");
                if (!keys.add(integerKeys.name(key, name, child))) throw invalid(child, "a unique YAML key");
                validate(tuple.getValueNode(), child, visited, active, integerKeys);
            }
        } else if (node instanceof SequenceNode) {
            int index = 0;
            for (Node child : ((SequenceNode) node).getValue()) {
                validate(child, location + "[" + index++ + "]", visited, active, integerKeys);
            }
        }
        active.remove(node);
    }

    private static final class IntegerKeyReader extends SafeConstructor {
        String name(Node key, String spelling, String location) {
            if (!Tag.INT.equals(key.getTag())) return spelling;
            try {
                // Bukkit turns parsed map keys into strings, so plain 01 and quoted '1' collide.
                return yamlConstructors.get(Tag.INT).construct(key).toString();
            } catch (IllegalArgumentException | YAMLException error) {
                throw invalid(location, "a valid YAML integer key");
            }
        }
    }
}
