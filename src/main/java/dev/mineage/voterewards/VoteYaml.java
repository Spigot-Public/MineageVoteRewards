package dev.mineage.voterewards;

import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;

import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

/** Check for values Bukkit would silently drop or overwrite before loading the configuration. */
final class VoteYaml extends SafeConstructor {
    private final char separator;
    private final String optionalBlank;
    private final Set<Node> active = Collections.newSetFromMap(new IdentityHashMap<Node, Boolean>());
    private final Map<Node, String> visited = new IdentityHashMap<>();
    private final Set<String> shared = new HashSet<>();
    private final Map<String, Boolean> paths = new HashMap<>();

    private VoteYaml(char separator, String optionalBlank) {
        this.separator = separator;
        this.optionalBlank = optionalBlank;
    }

    static YamlConfiguration load(Path file, String filename, char separator, String optionalBlank,
                                  Set<String> configKeys) throws IOException {
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(Files.readAllBytes(file))).toString();
        } catch (CharacterCodingException malformed) {
            throw new IllegalArgumentException("Invalid UTF-8 in " + filename + ".");
        }
        Node root;
        try {
            root = new Yaml().compose(new StringReader(text));
        } catch (RuntimeException error) {
            throw invalidYaml(filename, error);
        }
        if (!(root instanceof MappingNode)) throw invalid(filename, "a YAML mapping");
        VoteYaml check = new VoteYaml(separator, optionalBlank);
        check.validate(root, "", "");
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.options().pathSeparator(separator);
        try {
            yaml.loadFromString(text);
        } catch (InvalidConfigurationException error) {
            throw invalidYaml(filename, error.getCause());
        } catch (RuntimeException error) {
            // Legacy SnakeYAML can throw an unchecked conversion error for malformed typed scalars.
            throw invalidYaml(filename, error);
        }
        if (configKeys != null) {
            boolean recognized = false;
            for (String key : yaml.getKeys(false)) {
                if (configKeys.contains(key)) recognized = true;
                // A separate anchor may supply reusable values to the real config sections.
                else if (!check.shared.contains(key)) throw new IllegalArgumentException("Unknown config key: " + key);
            }
            if (!recognized) throw invalid(filename, "a non-empty configuration mapping");
        }
        return yaml;
    }

    private void validate(Node node, String location, String section) {
        if (Tag.NULL.equals(node.getTag())) {
            if (location.equals(optionalBlank)) return;
            throw invalid(location, "an explicit value");
        }
        // SnakeYAML 1.x resolves a malformed explicit !!bool to null, which Bukkit removes.
        if (Tag.BOOL.equals(node.getTag()) && node instanceof ScalarNode
                && yamlConstructors.get(Tag.BOOL).construct(node) == null) {
            throw invalid(location, "a valid YAML boolean");
        }
        if (active.contains(node)) throw invalid(location, "a non-recursive YAML value");
        String previous = visited.get(node);
        if (previous != null) {
            shared.add(previous);
            // An aliased language section still owns its children at the use site.
            // A later dotted key must not silently overwrite one of those children.
            if (separator != '.' || !(node instanceof MappingNode)) return;
        }
        visited.put(node, section);
        active.add(node);
        if (node instanceof MappingNode) {
            for (NodeTuple tuple : ((MappingNode) node).getValue()) {
                Node key = tuple.getKeyNode();
                if (!(key instanceof ScalarNode) || Tag.NULL.equals(key.getTag())) throw invalid(location, "named YAML keys");
                String name = ((ScalarNode) key).getValue();
                String child = location.isEmpty() ? name : location + separator + name;
                if (name.isEmpty() || (separator == '/' && name.indexOf('/') >= 0)) {
                    throw invalid(child, "a single YAML key");
                }
                String parsed = keyName(key, name, child);
                String path = location.isEmpty() ? parsed : location + separator + parsed;
                if (separator == '.' && parsed.indexOf('.') >= 0) registerParents(path);
                Node value = tuple.getValueNode();
                if (paths.put(path, value instanceof MappingNode) != null) throw invalid(child, "a unique YAML key");
                validate(value, path, location.isEmpty() ? parsed : section);
            }
        } else if (node instanceof SequenceNode) {
            int index = 0;
            for (Node child : ((SequenceNode) node).getValue()) {
                validate(child, location + "[" + index++ + "]", section);
            }
        }
        active.remove(node);
    }

    private void registerParents(String path) {
        // Dotted lang keys create implicit sections. A later section would replace their prior messages.
        if (path.startsWith(".") || path.endsWith(".") || path.contains("..")) {
            throw invalid(path, "a valid message path");
        }
        for (int dot = path.indexOf('.'); dot >= 0; dot = path.indexOf('.', dot + 1)) {
            String parent = path.substring(0, dot);
            if (Boolean.FALSE.equals(paths.putIfAbsent(parent, true))) throw invalid(parent, "a section");
        }
    }

    private String keyName(Node key, String spelling, String location) {
        Tag tag = key.getTag();
        if (Tag.STR.equals(tag) || Tag.MERGE.equals(tag)) return spelling;
        // Bukkit uses the parsed key as text: plain 01 and quoted '1', or yes and true, collide.
        if (Tag.INT.equals(tag) || Tag.BOOL.equals(tag) || Tag.FLOAT.equals(tag) || Tag.TIMESTAMP.equals(tag)) {
            try {
                Object parsed = yamlConstructors.get(tag).construct(key);
                if (parsed != null) return parsed.toString();
            } catch (RuntimeException error) {
                throw invalid(location, "a valid YAML key");
            }
        }
        throw invalid(location, "a text or numeric YAML key");
    }

    private static IllegalArgumentException invalid(String key, String description) {
        return new IllegalArgumentException(key + " must be " + description);
    }

    private static IllegalArgumentException invalidYaml(String filename, Throwable error) {
        // Parser diagnostics can contain the original line, including a database password.
        Mark mark = error instanceof MarkedYAMLException ? ((MarkedYAMLException) error).getProblemMark() : null;
        String location = mark == null ? "" : " at line " + (mark.getLine() + 1)
                + ", column " + (mark.getColumn() + 1);
        return new IllegalArgumentException("Invalid YAML in " + filename + location + ".");
    }
}
