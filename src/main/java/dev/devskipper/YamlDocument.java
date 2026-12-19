package dev.devskipper;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import org.snakeyaml.engine.v2.api.*;
import org.snakeyaml.engine.v2.exceptions.*;
import org.snakeyaml.engine.v2.schema.CoreSchema;
import java.io.*;
import java.nio.file.*;
import java.util.*;

final class YamlDocument {
    static final ObjectMapper JSON = new ObjectMapper();
    private int remaining = 100_000;

    static JsonNode read(Path path) throws IOException {
        var settings = LoadSettings.builder().setSchema(new CoreSchema()).setCodePointLimit(3_000_000)
                .setMaxAliasesForCollections(50).setAllowDuplicateKeys(false).setAllowNonScalarKeys(false).build();
        try (Reader reader = Files.newBufferedReader(path)) {
            Object data = new Load(settings).loadFromReader(reader);
            return new YamlDocument().convert(data, 0);
        } catch (MarkedYamlEngineException e) {
            String where = e.getProblemMark().map(m -> " at line " + (m.getLine()+1)
                    + ", column " + (m.getColumn()+1)).orElse("");
            throw new Problem("Invalid YAML" + where + ". Check indentation, keys and quoting.");
        } catch (YamlEngineException | StackOverflowError e) {
            throw new Problem("Invalid or overly complex YAML. Check file size, nesting and aliases.");
        }
    }

    // Bound expansion of aliases, including cycles. Explicit keys win over YAML merge defaults.
    private JsonNode convert(Object value, int depth) {
        if (depth > 80 || --remaining < 0) throw new Problem("YAML nesting or alias expansion exceeds the project limit.");
        if (value instanceof Map<?,?> map) {
            ObjectNode out = JSON.createObjectNode();
            if (map.containsKey("<<")) {
                JsonNode bases = convert(map.get("<<"), depth + 1);
                for (JsonNode base : bases.isArray() ? bases : List.of(bases)) {
                    if (!base.isObject()) throw new Problem("Expected a mapping for YAML merge key.");
                    base.properties().forEach(e -> { if (!out.has(e.getKey())) out.set(e.getKey(), e.getValue()); });
                }
            }
            map.forEach((k, v) -> {
                if (!"<<".equals(k)) out.set(String.valueOf(k), convert(v, depth + 1));
            });
            return out;
        }
        if (value instanceof List<?> list) {
            ArrayNode out = JSON.createArrayNode();
            list.forEach(v -> out.add(convert(v, depth + 1)));
            return out;
        }
        return JSON.valueToTree(value);
    }
}
