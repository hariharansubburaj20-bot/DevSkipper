package dev.devskipper;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/** Lightweight checks for offline use. Compose performs authoritative expansion for live commands. */
final class Environment {
    private static final Pattern VARIABLE = Pattern.compile(
            "\\$\\$|\\$\\{([a-zA-Z_][a-zA-Z0-9_]*)(:?[-+?])?([^{}]*)}|\\$([a-zA-Z_][a-zA-Z0-9_]*)");
    private final Map<String,String> values = new HashMap<>();

    Environment(Path root, Map<String,String> shell) throws IOException {
        Path file = root.resolve(".env");
        if (Files.isRegularFile(file)) {
            if (Files.size(file) > 1_000_000) throw new Problem(".env is too large for offline checks.");
            for (String line : Files.readAllLines(file)) {
                String[] parts = line.strip().replaceFirst("^export\\s+", "").split("=", 2);
                if (parts.length != 2 || !parts[0].strip().matches("[A-Za-z_][A-Za-z_0-9]*")) continue;
                String value = parts[1].strip().replaceFirst("\\s+#.*$", "").strip();
                if (value.length() >= 2 && ((value.startsWith("\"") && value.endsWith("\""))
                        || (value.startsWith("'") && value.endsWith("'")))) {
                    value = value.substring(1, value.length()-1);
                }
                values.put(parts[0].strip(), value);
            }
        }
        values.putAll(shell);
    }

    boolean contains(String name) { return values.containsKey(name); }
    String projectName(String fallback) { return values.getOrDefault("COMPOSE_PROJECT_NAME", fallback); }

    void check(JsonNode node, Set<String> issues) {
        if (node.isTextual()) expand(node.asText(), issues);
        else node.forEach(child -> check(child, issues));
    }

    String expand(String input, Set<String> issues) {
        if (!input.contains("$")) return input;
        Matcher m = VARIABLE.matcher(input);
        StringBuilder result = new StringBuilder();
        while (m.find()) {
            String replacement = "$";
            if (!m.group().equals("$$")) {
                String key = m.group(1) != null ? m.group(1) : m.group(4);
                String op = Objects.toString(m.group(2), "");
                String value = values.get(key);
                boolean absent = value == null || (op.startsWith(":") && value.isEmpty());
                if (op.endsWith("+")) replacement = absent ? "" : m.group(3);
                else if (absent && op.endsWith("-")) replacement = m.group(3);
                else if (absent) {
                    issues.add("Set " + key + " in .env or your shell.");
                    replacement = "";
                } else replacement = value;
            }
            if (result.length() + replacement.length() > 3_000_000) throw new Problem("Variable expansion is too large.");
            m.appendReplacement(result, Matcher.quoteReplacement(replacement));
        }
        return m.appendTail(result).toString();
    }
}
