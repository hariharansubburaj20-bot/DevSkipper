package dev.devskipper;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.*;
import java.net.URI;
import java.nio.file.*;
import java.util.*;

/** Declarative onboarding. All executable work belongs to the existing Compose graph. */
record Setup(String target, int timeout, boolean requireHealthy, List<String> order,
             List<String> migrations, List<String> seed, Map<String,String> requirements,
             Map<String,String> links) {
    private static final Set<String> KEYS=Set.of("version","target","timeout","requireHealthy",
            "migrations","seed","requirements","links");

    static Setup load(ProjectFile file, Project project, String explicit) throws IOException {
        Path path=file.root().resolve("devskipper.yaml");
        boolean configured=!Files.notExists(path,LinkOption.NOFOLLOW_LINKS);
        if (configured && (!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS) || Files.size(path)>64_000))
            throw new Problem("Use a regular devskipper.yaml under 64 KB in the Compose directory.");
        JsonNode spec=configured ? YamlDocument.read(path) : YamlDocument.JSON.createObjectNode();
        if (!spec.isObject() || spec.properties().stream().anyMatch(e->!KEYS.contains(e.getKey())))
            throw new Problem("Unknown setup field. Use only version, target, timeout, requireHealthy, requirements, migrations, seed and links.");
        if (configured && (!spec.path("version").isInt() || spec.path("version").intValue()!=1))
            throw new Problem("Set version to 1 in devskipper.yaml.");
        String target=spec.path("target").textValue();
        if (configured && (target==null || target.isBlank()))
            throw new Problem("Set target in devskipper.yaml to the application service.");
        if (explicit!=null && configured && !explicit.equals(target))
            throw new Problem("The service must match the target in devskipper.yaml. Use up for a different workflow.");
        if (target==null) target=explicit;
        if (target==null) {
            var roots=new LinkedHashSet<>(project.services().keySet());
            project.services().values().forEach(s->roots.removeAll(s.dependencies().keySet()));
            if (roots.size()!=1) throw new Problem("Choose a service with setup SERVICE or set target in devskipper.yaml.");
            target=roots.getFirst();
        }
        var order=project.plan(target);
        int timeout=spec.path("timeout").asInt(120);
        if ((spec.has("timeout") && !spec.get("timeout").isInt()) || timeout<1 || timeout>3600)
            throw new Problem("Use an integer timeout between 1 and 3600 seconds.");
        if (spec.has("requireHealthy") && !spec.get("requireHealthy").isBoolean())
            throw new Problem("requireHealthy must be true or false.");
        var migrations=jobs(spec,"migrations");
        var seed=jobs(spec,"seed");
        List<String> declared=new ArrayList<>(migrations);
        declared.addAll(seed);
        var actual=project.jobs(order);
        List<String> orderedJobs=order.stream().filter(actual::contains).toList();
        if (!declared.equals(orderedJobs))
            throw new Problem("List every service_completed_successfully job in devskipper.yaml under migrations then seed, in plan order. Expected " + orderedJobs + ".");
        var requirements=fields(spec,"requirements",Set.of("java","node","python"));
        requirements.forEach((name,req)->{
            if (req.isBlank() || Toolchains.accepts(req,"1.0.0")==null)
                throw new Problem("Use a numeric version or simple comparison bounds for "+name+".");
        });
        var links=fields(spec,"links",Set.of("app","docs"));
        links.forEach((key,url)->{
            try {
                URI u=URI.create(url);
                boolean local="localhost".equalsIgnoreCase(u.getHost()) || "127.0.0.1".equals(u.getHost()) ||
                        "[::1]".equals(u.getHost());
                if (u.getHost()!=null && u.getRawUserInfo()==null && u.getRawQuery()==null && u.getRawFragment()==null
                        && u.getPort()!=0 && u.getPort()<=65535 && ("https".equals(u.getScheme()) ||
                        ("http".equals(u.getScheme()) && local))) return;
            } catch (IllegalArgumentException ignored) {}
            throw new Problem("Use local HTTP or HTTPS links without credentials, query strings or fragments.");
        });
        return new Setup(target,timeout,spec.path("requireHealthy").asBoolean(true),order,
                migrations,seed,requirements,links);
    }

    private static List<String> jobs(JsonNode spec,String key) {
        if (!spec.has(key)) return List.of();
        var items=spec.get(key);
        if (!items.isArray()) throw new Problem("Use a list of Compose service names for "+key+".");
        var names=new ArrayList<String>();
        for (JsonNode n:items) {
            if (!n.isTextual() || !n.asText().matches("[A-Za-z0-9_][A-Za-z0-9_.-]*"))
                throw new Problem("Use a Compose service name for each setup job.");
            names.add(n.asText());
        }
        return List.copyOf(names);
    }

    private static Map<String,String> fields(JsonNode spec,String key,Set<String> allowed) {
        if (!spec.has(key)) return Map.of();
        if (!spec.get(key).isObject()) throw new Problem("Use a mapping for "+key+".");
        var map=new LinkedHashMap<String,String>();
        for (var entry:spec.get(key).properties()) {
            if (!allowed.contains(entry.getKey()) || !entry.getValue().isTextual())
                throw new Problem("Check "+key+" names and quote their values.");
            map.put(entry.getKey(),entry.getValue().textValue());
        }
        return Collections.unmodifiableMap(map);
    }

    List<String> requirementsFailed(Map<String,String> installed) {
        List<String> failures=new ArrayList<>();
        requirements.forEach((name,req)->{
            String version=installed.getOrDefault(name,"");
            if (version.isEmpty() || !Boolean.TRUE.equals(Toolchains.accepts(req,version)))
                failures.add(name+" requires "+req+". Detected "+(version.isEmpty()?"no local version":version)+".");
        });
        return failures;
    }

    void verify(Project resolved) {
        if (!resolved.plan(target).equals(order) ||
                !resolved.jobs(order).equals(new HashSet<>(java.util.stream.Stream.concat(migrations.stream(),seed.stream()).toList())))
            throw new Problem("Compose resolved different setup jobs. Review the project and preview again.");
    }

    void approve(boolean approved, java.util.function.BooleanSupplier prompt) {
        if ((!migrations.isEmpty() || !seed.isEmpty()) && !approved && !prompt.getAsBoolean())
            throw new Problem("Setup cancelled before startup. Review the jobs, then approve interactively or use --approve-jobs.");
    }

    void describe(ConsoleView out) {
        out.line("\n  DevSkipper  /  Setup  /  "+target);
        out.line("  Startup order  "+String.join(" -> ",order));
        out.line("  Readiness  "+(requireHealthy?"target must be healthy":"allow a running target without a health check")
                +"  /  "+timeout+"s per service");
        if (!migrations.isEmpty()) out.line("  Migration jobs  "+String.join(", ",migrations));
        if (!seed.isEmpty()) out.line("  Development data jobs  "+String.join(", ",seed));
        requirements.forEach((k,v)->out.line("  Required  "+k+" "+v));
    }
}
