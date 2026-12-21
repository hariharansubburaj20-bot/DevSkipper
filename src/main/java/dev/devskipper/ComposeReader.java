package dev.devskipper;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.devskipper.Project.Service;

/** A local Compose model. Only the metadata needed by DevSkipper survives parsing. */
final class ComposeReader {
    private final ProjectFile file;
    private final Environment env;
    private final List<String> notices = new ArrayList<>();

    private ComposeReader(ProjectFile file, Environment env) {
        this.file = file;
        this.env = env;
    }

    static Project offline(ProjectFile file, String name, Map<String,String> shell) throws IOException {
        JsonNode yaml = file.needsCompose() ? ComposeCli.merge(file, name) : YamlDocument.read(file.path());
        return offline(file, name, shell, yaml);
    }

    static Project offline(ProjectFile file, String name, Map<String,String> shell, JsonNode yaml) throws IOException {
        var env = new Environment(file.root(), shell);
        var issues = new LinkedHashSet<String>();
        if (name == null) name = env.expand(env.projectName(yaml.path("name").asText(file.defaultName())), issues);
        if (!issues.isEmpty()) throw new Problem(issues.getFirst());
        return new ComposeReader(file, env).read(yaml, name);
    }

    static Project resolved(ProjectFile file, JsonNode json) {
        return new ComposeReader(file, null).read(json, json.path("name").asText(""));
    }

    private Project read(JsonNode root, String name) {
        if (!name.matches("[a-z0-9][a-z0-9_-]*")) throw new Problem("Invalid Compose project name. Set -p to a lowercase name.");
        if (root.has("include")) throw new Problem("Includes are unsupported. Select a self-contained file with -f.");
        JsonNode entries = root.path("services");
        if (!entries.isObject() || entries.isEmpty()) throw new Problem("Expected a non-empty 'services' mapping in the Compose file.");
        Map<String,Service> services = new LinkedHashMap<>();
        entries.properties().forEach(entry -> {
            String key = entry.getKey();
            JsonNode spec = entry.getValue();
            if (!key.matches("[a-zA-Z0-9_][a-zA-Z0-9_.-]*") || !spec.isObject())
                throw new Problem("Invalid service entry. Use a valid service name and a YAML mapping.");
            // Raw Compose config may still include inactive profiles.
            var profiles = names(spec.path("profiles"));
            if (!file.profiles().isEmpty() && !profiles.isEmpty() &&
                    Collections.disjoint(file.profiles(), profiles)) return;
            services.put(key, service(key, spec));
        });
        if (services.isEmpty()) throw new Problem("No services match the selected profiles.");
        return new Project(name, Collections.unmodifiableMap(services), List.copyOf(notices));
    }

    private Service service(String key, JsonNode spec) {
        var issues = new LinkedHashSet<String>();
        if (spec.has("extends") || spec.has("provider") || spec.has("models"))
            throw new Problem("Unsupported service definition for " + key + ". Use a self-contained image or build.");
        if (spec.path("scale").asInt(1) != 1 || spec.path("deploy").path("replicas").asInt(1) != 1)
            issues.add("Only one replica per service is supported.");
        if (spec.has("post_start") || spec.has("pre_stop")) issues.add("Lifecycle hooks require native Compose.");
        if (!spec.hasNonNull("image") && !spec.hasNonNull("build")) issues.add("Define an image or build context.");
        if (env != null) {
            env.check(spec, issues);
            checkFiles(spec.path("env_file"), issues);
            if (spec.hasNonNull("build")) checkBuild(spec.path("build"), issues);
        }
        Map<String,String> deps = dependencies(key, spec, issues);
        var ports = Ports.parse(spec.path("ports"), env, issues);
        List<String> keys = environment(spec.path("environment"), issues);
        List<String> networks = names(spec.path("networks"));
        if (networks.isEmpty() && !spec.has("network_mode")) networks = List.of("default");
        List<String> mounts = new ArrayList<>();
        for (JsonNode volume : spec.path("volumes")) {
            String target = volume.path("target").asText("");
            if (volume.isTextual()) {
                String[] parts = volume.asText().replaceFirst("^[A-Za-z]:[/\\\\]", "/").split(":", -1);
                target = parts.length == 1 ? parts[0] : parts[1];
            }
            if (!target.isBlank()) mounts.add(mask(target));
        }
        String image = mask(spec.path("image").asText(""));
        var probe = SpringProbe.detect(file.root(), key, spec);
        JsonNode health = spec.path("healthcheck");
        boolean checked = health.isObject() && !health.path("disable").asBoolean()
                && !health.path("test").path(0).asText("").equals("NONE");
        return new Service(key, probe.kind(image, key, spec.has("build")), image,
                mask(spec.path("container_name").asText("")), ports, deps, keys, networks,
                mounts, checked, names(spec.path("profiles")), probe.actuator(), List.copyOf(issues));
    }

    private static String mask(String value) {
        return value.contains("$") ? "<variable>" : value;
    }

    private Map<String,String> dependencies(String key, JsonNode spec, Set<String> issues) {
        Map<String,String> deps = new LinkedHashMap<>();
        JsonNode entries = spec.path("depends_on");
        if (entries.isObject()) {
            entries.properties().forEach(entry -> {
                JsonNode d = entry.getValue();
                if (!d.isObject() && !d.isNull()) issues.add("Use a mapping for each depends_on condition.");
                if (!d.path("required").asBoolean(true)) {
                    notices.add(key + " • Optional dependency " + entry.getKey() + " is skipped.");
                    return;
                }
                String condition = d.path("condition").asText("service_started");
                if (!Set.of("service_started","service_healthy","service_completed_successfully").contains(condition))
                    issues.add("Invalid depends_on condition for " + entry.getKey() + ".");
                deps.put(entry.getKey(), condition);
            });
        } else if (entries.isArray()) {
            entries.forEach(dep -> deps.put(dep.asText(), "service_started"));
        } else if (!entries.isMissingNode() && !entries.isNull()) issues.add("Use a list or mapping for depends_on.");
        for (String field : List.of("network_mode", "ipc", "pid")) {
            String mode = spec.path(field).asText("");
            if (mode.startsWith("service:")) deps.putIfAbsent(mode.substring(8), "service_started");
        }
        for (String field : List.of("links", "volumes_from")) {
            for (JsonNode node : spec.path(field)) {
                String ref = node.asText("");
                if (!ref.startsWith("container:")) deps.putIfAbsent(ref.split(":", 2)[0], "service_started");
            }
        }
        return Collections.unmodifiableMap(deps);
    }

    private List<String> environment(JsonNode entries, Set<String> issues) {
        List<String> keys = new ArrayList<>();
        if (entries.isObject()) {
            entries.properties().forEach(e -> addKey(keys, e.getKey(), e.getValue().isNull(), issues));
        } else if (entries.isArray()) {
            for (JsonNode item : entries) {
                String[] pair = item.asText().split("=", 2);
                addKey(keys, pair[0], pair.length == 1, issues);
            }
        } else if (!entries.isMissingNode() && !entries.isNull()) issues.add("Use a list or mapping for environment.");
        return keys;
    }

    private void addKey(List<String> keys, String key, boolean inherited, Set<String> issues) {
        if (!key.matches("[a-zA-Z_][a-zA-Z_0-9.-]*")) { issues.add("Check environment variable names."); return; }
        keys.add(key);
        if (inherited && env != null && !env.contains(key)) issues.add("Set " + key + " in .env or your shell.");
    }

    private void checkFiles(JsonNode files, Set<String> issues) {
        if (files.isMissingNode() || files.isNull()) return;
        for (JsonNode item : files.isArray() ? files : List.of(files)) {
            if (!item.path("required").asBoolean(true)) continue;
            String raw = item.isObject() ? item.path("path").asText("") : item.asText();
            try {
                if (Files.isRegularFile(file.root().resolve(env.expand(raw, issues)))) continue;
            } catch (InvalidPathException ignored) {}
            issues.add("Missing or invalid env_file. Check the path relative to the Compose file.");
        }
    }

    private void checkBuild(JsonNode build, Set<String> issues) {
        String raw = build.isTextual() ? build.asText() : build.path("context").asText(".");
        String context = env.expand(raw, issues);
        if (context.contains("://") || context.startsWith("git@")) {
            issues.add("Use a local build context.");
            return;
        }
        try {
            Path directory = file.root().resolve(context);
            if (!Files.isDirectory(directory)) issues.add("Build folder missing. Check build.context.");
            else if (!build.has("dockerfile_inline")) {
                String dockerfile = env.expand(build.path("dockerfile").asText("Dockerfile"), issues);
                if (!Files.isRegularFile(directory.resolve(dockerfile))) issues.add("Check the Dockerfile path in the build context.");
            }
        } catch (InvalidPathException e) { issues.add("Invalid build or Dockerfile path."); }
    }

    private static List<String> names(JsonNode node) {
        List<String> values = new ArrayList<>();
        if (node.isArray()) node.forEach(item -> values.add(mask(item.asText())));
        else if (node.isObject()) node.fieldNames().forEachRemaining(values::add);
        return values;
    }
}
