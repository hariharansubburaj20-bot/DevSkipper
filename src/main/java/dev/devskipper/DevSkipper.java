package dev.devskipper;

import picocli.CommandLine;
import picocli.CommandLine.*;
import picocli.CommandLine.Model.CommandSpec;
import java.io.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import static dev.devskipper.YamlDocument.JSON;

@Command(name = "devskipper", mixinStandardHelpOptions = true, versionProvider = DevSkipper.BuildVersion.class,
        description = "Inspect a local Compose project and run just the services you need.",
        synopsisSubcommandLabel = "COMMAND", subcommandsRepeatable = false,
        footer = "%nStart here: devskipper init --details%n            devskipper plan trade-service")
public final class DevSkipper implements Runnable {
    public static final class BuildVersion implements IVersionProvider {
        @Override public String[] getVersion() {
            String version = DevSkipper.class.getPackage().getImplementationVersion();
            return new String[]{"DevSkipper " + Objects.requireNonNullElse(version, "development")};
        }
    }

    @Spec CommandSpec spec;
    @Option(names={"-C","--directory"}, scope=ScopeType.INHERIT, description="Project directory (defaults to here).")
    Path directory = Path.of(".");
    @Option(names={"-f","--file"}, scope=ScopeType.INHERIT, description="Compose file relative to -C. Repeat in merge order.")
    List<Path> files = new ArrayList<>();
    @Option(names="--profile", scope=ScopeType.INHERIT, description="Enable a Compose profile. Repeat to combine profiles. Default: all.")
    List<String> profiles = new ArrayList<>();
    @Option(names={"-p","--project-name"}, scope=ScopeType.INHERIT, description="Override the Compose project name.")
    String projectName;
    @Option(names="--no-color", scope=ScopeType.INHERIT, description="Use plain text.")
    boolean plain;

    public static void main(String[] args) { System.exit(cli().execute(args)); }

    static CommandLine cli() {
        CommandLine cli = new CommandLine(new DevSkipper());
        cli.setExecutionExceptionHandler((e, cmd, parsed) -> {
            String message = switch (e) {
                case Problem p -> p.getMessage();
                case IOException ignored -> "Cannot read the project or local workflow state. Check paths and permissions.";
                case com.github.dockerjava.api.exception.DockerException ignored ->
                        "Docker operation failed. Check docker version, container status and the selected context.";
                default -> "Unexpected " + e.getClass().getSimpleName() + ". Check the project and Docker configuration.";
            };
            cmd.getErr().println("Error  " + ConsoleView.safe(message));
            return 1;
        });
        return cli;
    }

    @Override public void run() { spec.commandLine().usage(spec.commandLine().getOut()); }

    private ConsoleView view() {
        return new ConsoleView(spec.commandLine().getOut(), !plain && System.console() != null
                && System.getenv("NO_COLOR") == null && !"dumb".equals(System.getenv("TERM")));
    }

    private record Source(ProjectFile file, Project model) {
        ComposeCli compose() { return new ComposeCli(file, model.name()); }
        WorkflowStore store(ComposeCli cli) throws IOException { return WorkflowStore.open(file, model.name(), cli.host()); }
        DockerEngine engine(ComposeCli cli) { return new DockerEngine(cli, file, model.name()); }
    }

    private Source source() throws IOException {
        ProjectFile found = ProjectFile.select(directory, files, profiles);
        var env = new HashMap<>(System.getenv());
        env.remove("DEVSKIPPER_SYNC_KEY");
        return new Source(found, ComposeReader.offline(found, projectName, env));
    }

    private void json(Object data) throws IOException {
        spec.commandLine().getOut().println(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(data));
    }

    @Command(name="init", mixinStandardHelpOptions=true, description="Discover services, ports and dependencies offline. Read-only.")
    int init(@Option(names="--details", description="Show image, environment keys, networks and mount targets.") boolean details,
             @Option(names="--json", description="Print a machine-readable report.") boolean machine) throws IOException {
        var src = source();
        Project p = src.model;
        List<String> order = p.plan(null);
        var issues = p.issues(order);
        if (machine) {
            json(Map.of("project",p,"order",order,"issues",issues));
            return issues.isEmpty() ? 0 : 1;
        }
        var v = view();
        v.header(src.file,p,p.services().size() + (p.services().size()==1 ? " service" : " services"));
        v.summary(p,order,details);
        return v.problems(issues);
    }

    @Command(name="plan", mixinStandardHelpOptions=true, description="Preview dependency order and readiness checks offline.")
    int plan(@Parameters(paramLabel="SERVICE") String target,
             @Option(names="--json", description="Print a machine-readable plan.") boolean machine) throws IOException {
        var src = source();
        Project p = src.model;
        List<String> order = p.plan(target);
        var issues = p.issues(order);
        if (machine) {
            json(Map.of("target",target,"order",order,"services",order.stream().map(p::service).toList(),"issues",issues));
            return issues.isEmpty() ? 0 : 1;
        }
        var v = view();
        v.header(src.file,p,"plan for " + target);
        v.plan(p,order);
        return v.problems(issues);
    }

    @Command(name="sync", mixinStandardHelpOptions=true,
            description="Review and send selected stack metadata to your workspace. No commands are received.")
    int sync(@Option(names="--url", description="Cloud origin. Defaults to DEVSKIPPER_URL or http://127.0.0.1:8787.") String origin,
             @Option(names="--dry-run", description="Print only the upload payload and exit. No key or server required.") boolean preview,
             @Option(names="--offline", description="Skip Docker Engine health checks.") boolean offline,
             @Option(names="--watch", description="Send changes every 30s and check in every five minutes.") boolean watch,
             @Option(names="--yes", description="Approve upload without prompting. Requires DEVSKIPPER_SYNC_KEY.") boolean yes) throws IOException {
        String url = origin == null ? System.getenv().getOrDefault("DEVSKIPPER_URL", "http://127.0.0.1:8787") : origin;
        CloudSync.run(() -> {
            var src = source();
            src.model.plan(null);
            Map<String,Engine.Instance> state = Map.of();
            if (!offline) {
                try (var engine = src.engine(src.compose())) {
                    state = engine.snapshot();
                } catch (Problem | com.github.dockerjava.api.exception.DockerException e) {
                    spec.commandLine().getErr().println("Docker unavailable or project mismatch. Health is unknown.");
                }
            }
            return CloudSync.metadata(src.model, state);
        },url,preview,watch,yes,spec.commandLine().getOut());
        return 0;
    }

    @Command(name="doctor", mixinStandardHelpOptions=true, description="Check configuration, Docker, dependency health and host ports.")
    int doctor(@Parameters(arity="0..1", paramLabel="SERVICE") String target) throws IOException {
        var src = source();
        var v = view();
        var order = src.model.plan(target);
        v.header(src.file,src.model,"diagnostics");
        var issues = src.model.issues(order);
        Set<String> running = new HashSet<>();
        Project p = src.model;
        try {
            var cli = src.compose();
            try (var engine = src.engine(cli)) {
                v.line("  OK  Local Docker Engine");
                engine.snapshot().forEach((key, item) -> {
                    if (item.active()) running.add(key);
                    if (order.contains(key) && Set.of("paused","restarting","dead").contains(item.state()))
                        issues.add(key + " • Container is " + item.state() + ". Check status and logs.");
                    if (order.contains(key) && item.active() && "unhealthy".equals(item.health()))
                        issues.add(key + " • Unhealthy. Inspect logs " + key + ".");
                });
                p = cli.resolve().inDeclarationOrder(src.model);
                v.line("  OK  Compose configuration");
            }
        } catch (Problem e) { issues.add(e.getMessage()); }
        issues.addAll(Ports.check(p, p.plan(target), running));
        if (issues.isEmpty()) v.line("  OK  No configuration or fixed host port conflicts detected.");
        return v.problems(issues);
    }

    @Command(name="status", aliases="health", mixinStandardHelpOptions=true, description="Show container state, health and ownership.")
    int status(@Parameters(arity="0..1",paramLabel="SERVICE") String target,
               @Option(names="--json", description="Print a machine-readable snapshot.") boolean machine) throws IOException {
        var src = source();
        List<String> keys = target == null ? List.copyOf(src.model.services().keySet()) : src.model.plan(target);
        var cli = src.compose();
        try (var engine = src.engine(cli)) {
            var state = WorkflowStore.snapshot(src.file,src.model.name(),cli.host());
            var current = engine.snapshot();
            if (machine) {
                var result = new LinkedHashMap<String,Object>();
                for (String name : keys) {
                    var item = current.get(name);
                    result.put(name, item == null ? Map.of("state","absent") :
                            Map.of("state",item.state(), "health",item.active() ? item.health() : "","exitCode",item.exitCode(),
                                    "managed",item.active() && item.sameRun(state.owned().get(name))));
                }
                json(result);
            } else {
                var v = view();
                v.header(src.file,src.model,"status");
                v.status(src.model,current,state.owned(),keys);
                if (!state.workflows().isEmpty()) v.line("  Workflows  " + String.join(", ",state.workflows().keySet()));
            }
        }
        return 0;
    }

    @Command(name="up", mixinStandardHelpOptions=true, description="Start a service and its required dependencies.")
    int up(@Parameters(paramLabel="SERVICE") String target,
           @Option(names="--timeout", defaultValue="120", description="Readiness timeout in seconds per service (default 120).") int timeout,
           @Option(names="--dry-run", description="Preview this workflow offline.") boolean preview) throws IOException {
        if (preview) return plan(target,false);
        return launch(target, timeout, false);
    }

    @Command(name="restart", mixinStandardHelpOptions=true, description="Restart an unshared managed target, preserving its dependencies.")
    int restart(@Parameters(paramLabel="SERVICE") String target,
                @Option(names="--timeout", defaultValue="120", description="Readiness timeout in seconds per service (default 120).") int timeout) throws IOException {
        return launch(target, timeout, true);
    }

    private int launch(String target, int timeout, boolean restart) throws IOException {
        if (timeout < 1 || timeout > 86400) throw new Problem("Use --timeout between 1 and 86400 seconds.");
        var src = source();
        var issues = src.model.issues(src.model.plan(target));
        if (!issues.isEmpty()) return view().problems(issues);
        var cli = src.compose();
        var v = view();
        Project p = cli.resolve().inDeclarationOrder(src.model);
        try (var engine = src.engine(cli); var store = src.store(cli)) {
            v.header(src.file,p,(restart ? "restart " : "up ") + target);
            new Workflow(p,engine,store,v::line).up(target,Duration.ofSeconds(timeout),restart);
            v.line("\n  Logs  devskipper logs " + target + " --follow");
        }
        return 0;
    }

    @Command(name="down", mixinStandardHelpOptions=true, description="Release a workflow and stop only its unshared managed containers.")
    int down(@Parameters(paramLabel="SERVICE") String target) throws IOException {
        var src = source();
        var cli = src.compose();
        var v = view();
        try (var engine = src.engine(cli); var store = src.store(cli)) {
            v.header(src.file,src.model,"down " + target);
            new Workflow(src.model,engine,store,v::line).down(target);
        }
        return 0;
    }

    @Command(name="logs", mixinStandardHelpOptions=true, description="Read service logs. Application output may contain secrets.")
    int logs(@Parameters(arity="0..1",paramLabel="SERVICE") String target,
             @Option(names="--all",description="Include all discovered services.") boolean all,
             @Option(names="--follow",description="Stream until interrupted.") boolean follow,
             @Option(names="--tail",defaultValue="100",description="Lines per container (default 100).") int tail) throws IOException {
        if (all == (target != null)) throw new Problem("Choose one service or --all.");
        if (tail < 0 || tail > 100000) throw new Problem("Use --tail between 0 and 100000.");
        var src = source();
        if (!all) src.model.service(target);
        var cli = src.compose();
        try (var engine = src.engine(cli)) {
            var selected = engine.snapshot();
            selected.keySet().removeIf(k -> !src.model.services().containsKey(k) || (!all && !k.equals(target)));
            engine.logs(selected,tail,follow,view()::line);
        }
        return 0;
    }
}
