package dev.devskipper;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

/** Allow only creation of a missing .env. Never rewrite an existing user file. */
final class FixPlan {
    private final ProjectFile file;
    private final JsonNode raw;
    private final Map<String,String> shell;
    private final Path destination;
    private final Set<String> placeholders = new TreeSet<>();
    private final Map<String,Binding> ports = new TreeMap<>();
    private record Binding(Project.Port port,int number) {}

    FixPlan(ProjectFile file, JsonNode raw, Map<String,String> shell) {
        this.file=file;
        this.raw=raw;
        this.shell=shell;
        destination=file.root().resolve(".env");
    }

    void placeholder(String key) {
        if (key.matches("[a-zA-Z_][a-zA-Z0-9_]*")) placeholders.add(key);
    }

    Path destination() { return destination; }

    String port(String service, Project.Port port, int available) {
        // Do not turn a general interpolation into an assignment. Only accept a sole
        // reference in the host side of a simple short-form, single-file binding.
        if (file.needsCompose() || !Files.notExists(destination,LinkOption.NOFOLLOW_LINKS)) return null;
        var form = Pattern.compile("^(?:[0-9.]+:)?\\$\\{((?:[A-Z_][A-Z_0-9]*_)?PORT):-"
                + Pattern.quote(port.published()) + "}:" + Pattern.quote(port.target())
                + ("tcp".equals(port.protocol()) ? "(?:/tcp)?" : "/"+Pattern.quote(port.protocol())) + "$");
        for (var value : raw.path("services").path(service).path("ports")) {
            var m = form.matcher(value.asText(""));
            if (!m.matches()) continue;
            var key = m.group(1);
            if (shell.containsKey(key) || ports.containsKey(key) ||
                    Pattern.compile("\\b"+key+"\\b").matcher(raw.toString()).results().limit(2).count()!=1) continue;
            ports.put(key,new Binding(port,available));
            return key;
        }
        return null;
    }

    List<String> lines() {
        if (file.needsCompose() || !Files.notExists(destination,LinkOption.NOFOLLOW_LINKS)) return List.of();
        var lines = new ArrayList<String>();
        ports.forEach((key,b)->lines.add(key+"="+b.number));
        placeholders.forEach(k->lines.add("# "+k+"="));
        return List.copyOf(lines);
    }

    boolean write() throws IOException {
        // Revalidate after the user has considered the preview. CREATE_NEW also
        // rejects dangling symlinks and files created during the final check.
        if (!file.root().equals(file.root().toRealPath()) || !Files.notExists(destination,LinkOption.NOFOLLOW_LINKS))
            throw new Problem("The destination changed. No edits made. Review the preview again.");
        if (file.needsCompose() || !raw.equals(YamlDocument.read(file.path())))
            throw new Problem("The Compose configuration changed. Review a new preview.");
        for (var binding : ports.values()) {
            if (!Ports.available(binding.port,binding.number))
                throw new Problem("A proposed host port is no longer available. Review a new preview.");
        }
        var body = lines();
        if (body.isEmpty()) return false;
        try {
            Files.write(destination,body,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE);
        } catch (FileAlreadyExistsException e) {
            throw new Problem("An .env already exists. Nothing overwritten.");
        }
        return true;
    }
}
