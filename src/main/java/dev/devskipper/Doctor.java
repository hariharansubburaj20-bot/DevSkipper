package dev.devskipper;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/** Builds a local-only report. Neither requests nor responses are part of Cloud sync. */
final class Doctor {
    record Check(String code, String severity, String service, String title,
                 String detail, String fix, List<String> affected) {}
    record Report(String schema, String target, boolean offline, List<Check> checks, List<String> changes) {
        @JsonIgnore boolean hasErrors() { return checks.stream().anyMatch(c -> c.severity.equals("error")); }
    }
    record Result(Report report, FixPlan plan) {
        boolean apply(BooleanSupplier approve) throws IOException {
            return plan != null && !report.changes().isEmpty() && approve.getAsBoolean() && plan.write();
        }
        void print(ConsoleView out, boolean preview, boolean apply) {
            out.line("\n  DevSkipper  /  " + (preview ? "Guided fixes" : "Environment report")
                    + (report.target == null ? "" : "  /  " + report.target)
                    + (report.offline ? "  /  offline" : ""));
            int errors=0, warnings=0;
            for (var item : report.checks) {
                if (item.severity.equals("error")) errors++;
                if (item.severity.equals("warning")) warnings++;
                if (preview && item.fix.isEmpty()) continue;
                String label = switch(item.severity) {
                    case "ok" -> "OK";
                    case "warning" -> "WARN";
                    case "error" -> "FAIL";
                    default -> "INFO";
                };
                out.line("\n  " + label + "  " + (item.service.isEmpty() ? "" : item.service+"  /  ") + item.title);
                if (!item.detail.isEmpty()) out.line("        " + item.detail);
                if (!item.affected.isEmpty()) out.line("        May affect  " + String.join(", ", item.affected));
                if (!item.fix.isEmpty()) out.line("        Next  " + item.fix);
            }
            out.line("\n  " + errors + " errors  /  " + warnings + " warnings");
            if (preview && !report.changes.isEmpty()) {
                out.line("\n  Proposed new file  .env  /  Compose project directory");
                for (var line : report.changes) out.line("    " + line);
                out.line("  Commented names need values from you. Keep .env private and out of Git.");
            }
            if (preview && !apply) out.line(report.changes.isEmpty() ? "  No automatic edits available. No changes made."
                    : "  Preview only. Use fix --apply with the same project options to confirm.");
            else if (apply && report.changes.isEmpty()) out.line("  No automatic edits available. No changes made.");
            else if (!preview && !report.changes.isEmpty()) out.line("  Run fix --preview with the same project options to review a new .env.");
            else if (!preview && plan!=null && errors+warnings>0) out.line("  Review next steps with devskipper fix --preview using the same project options.");
        }
    }

    private final List<Check> checks = new ArrayList<>();
    private final Map<String,List<String>> downstream = new HashMap<>();

    void add(String code, String severity, String service, String title, String detail, String fix) {
        var affected = new LinkedHashSet<String>();
        if (!service.isEmpty() && (severity.equals("error") || severity.equals("warning"))
                && !code.startsWith("tool.")) {
            var queue = new ArrayDeque<>(downstream.getOrDefault(service, List.of()));
            while (!queue.isEmpty()) {
                String next = queue.removeFirst();
                if (affected.add(next)) queue.addAll(downstream.getOrDefault(next, List.of()));
            }
        }
        checks.add(new Check(code,severity,service,title,detail,fix,List.copyOf(affected)));
    }

    Result result(String target, boolean offline, FixPlan plan) {
        return new Result(new Report("devskipper.doctor.v1", target, offline,
                List.copyOf(checks), plan == null ? List.of() : plan.lines()), plan);
    }

    static Result inspect(Path directory, List<Path> files, List<String> profiles, String projectName,
                          String target, boolean offline, boolean toolsOnly, Map<String,String> env) {
        var d = new Doctor();
        try {
            ProjectFile f = null;
            if (!toolsOnly) {
                try { f = ProjectFile.select(directory, files, profiles); }
                catch (Problem e) {
                    if (!e.getMessage().startsWith("No Compose file") || target != null || !profiles.isEmpty()
                            || projectName != null || !Toolchains.hasManifest(directory)) throw e;
                    toolsOnly = true;
                }
            }
            if (toolsOnly) {
                if (!Files.isDirectory(directory)) throw new Problem("Project directory not found. Check -C.");
                new Toolchains(directory.toRealPath(),env,d).inspect(null,List.of());
                d.add("scope.tools","info","","Local toolchains only","Compose and container checks were skipped.","");
                return d.result(null,true,null);
            }
            var tools = new Toolchains(f.root(),env,d);
            JsonNode raw = f.needsCompose() ? ComposeCli.merge(f,projectName) : YamlDocument.read(f.path());
            Project p = ComposeReader.offline(f,projectName,env,raw);
            Project local = p;
            var order = p.plan(target);
            var plan = new FixPlan(f,raw,env);
            tools.inspect(raw,order);
            Map<String,Engine.Instance> instances = null;
            if (offline) d.add("scope.offline","info","","Offline checks",
                    "Docker status and host port availability were not checked.","");
            else {
                try {
                    var cli = new ComposeCli(f,p.name());
                    try {
                        p = cli.resolve().inDeclarationOrder(p);
                        d.add("compose.valid","ok","","Compose configuration validated","","");
                    } catch (Problem e) {
                        d.add("compose.invalid","error","","Compose validation failed",e.getMessage(),
                                "Resolve local configuration errors first. Then run docker compose config --quiet with the same files.");
                    }
                    try (var engine = new DockerEngine(cli,f,p.name())) {
                        instances = engine.snapshot();
                        d.add("docker.ready","ok","","Local Docker Engine reachable","","");
                    }
                } catch (Problem | com.github.dockerjava.api.exception.DockerException e) {
                    d.add("docker.unavailable","error","","Docker status unavailable",
                            e instanceof Problem ? e.getMessage() : "Could not inspect local containers.",
                            "Check docker version and docker context ls. Start the local engine if needed.");
                }
            }
            // Keep local diagnostics from the raw model. Compose resolution can drop its .env and build issues.
            d.analyze(local,p,order,instances,offline,plan);
            return d.result(target,offline,plan);
        } catch (Problem | IOException ex) {
            String msg = ex instanceof Problem ? ex.getMessage() : "Could not read a local project file.";
            String code = msg.startsWith("Circular dependency") ? "compose.cycle"
                    : msg.contains("undefined service") ? "compose.missing_dependency" : "compose.read";
            d.add(code,"error","","Project configuration blocked",msg,
                    switch (code) {
                        case "compose.cycle" -> "Remove one circular depends_on edge and rerun doctor.";
                        case "compose.missing_dependency" -> "Check the dependency name, overlay order and selected profiles.";
                        default -> "Check the project directory, permissions and selected files.";
                    });
            return d.result(target,offline,null);
        }
    }

    private static final Pattern MISSING = Pattern.compile("Set ([A-Za-z_][A-Za-z0-9_.-]*) in \\.env or your shell\\.");

    void analyze(Project local, Project p, List<String> order, Map<String,Engine.Instance> instances,
                 boolean offline, FixPlan plan) {
        var running = new HashSet<String>();
        var jobs = p.jobs(order);
        for (String name : order) {
            for (String dep : p.service(name).dependencies().keySet())
                downstream.computeIfAbsent(dep,k->new ArrayList<>()).add(name);
        }
        for (String name : order) {
            for (String issue : local.service(name).issues()) {
                var key = MISSING.matcher(issue);
                if (key.matches()) {
                    add("env.missing","error",name,"Missing environment variable " + key.group(1),
                        issue,"Obtain the value from your team or secret manager. Keep values out of version control.");
                    plan.placeholder(key.group(1));
                } else {
                    add("compose.service","error",name,"Service configuration",issue,
                            "Correct the service definition and run devskipper doctor " + name + " again.");
                }
            }
            if (instances != null) {
                var item = instances.get(name);
                if (item != null && item.active()) running.add(name);
                runtime(name,item,jobs.contains(name));
            }
        }
        var conflicts = Ports.conflicts(p,order,running,!offline);
        var proposed = new HashSet<Integer>();
        for (var c : conflicts) {
            var port = c.port();
            int next = offline ? 0 : Ports.suggest(p,port,proposed);
            String change = next==0 ? "Choose an unused host port." :
                    "Try host port " + next + " instead. Keep container port " + port.target() + ".";
            if (next!=0 && !running.contains(c.service())) {
                String key = plan.port(c.service(),port,next);
                if (key!=null) change += " Set " + key + "=" + next + " in .env.";
            }
            add(c.owner()==null ? "port.busy" : "port.duplicate","error",c.service(),
                    "Port " + port.published() + "/" + port.protocol() + " conflict",
                    "Host port " + port.published() + " " + c.reason(),change);
        }
        if (conflicts.isEmpty()) add("port.clear","ok","","No conflicting fixed port declarations",
                offline ? "Host listeners were skipped." : "Checked inactive TCP and UDP bindings. Available ports are not reserved.","");
    }

    private void runtime(String name, Engine.Instance item, boolean job) {
        String logs = "Review devskipper logs " + name + " --tail 50 locally.";
        if (item==null || "created".equals(item.state())) {
            add("runtime.inactive","info",name,"Not started","Runtime health is unknown.","");
        } else if ("running".equals(item.state())) {
            String health = Objects.toString(item.health(),"");
            switch(health) {
                case "healthy" -> add("runtime.healthy","ok",name,"Healthy","Container health check passed.","");
                case "unhealthy" -> add("runtime.unhealthy","error",name,"Health check failed",
                        "The container is running but its readiness probe failed.",logs+" Check the probe against the container port.");
                case "starting" -> add("runtime.starting","info",name,"Health check starting","Readiness is pending.","");
                default -> add("runtime.running","info",name,"Running","No verified health result.","");
            }
        } else if (job && "exited".equals(item.state()) && item.exitCode()==0) {
            add("runtime.completed","ok",name,"Job completed","Exit code 0.","");
        } else {
            boolean stopped = "exited".equals(item.state()) && item.exitCode()==0;
            add("runtime.stopped", stopped ? "warning" : "error", name,
                    "Container " + item.state(), "Last exit code " + item.exitCode() + ".",logs);
        }
    }
}
