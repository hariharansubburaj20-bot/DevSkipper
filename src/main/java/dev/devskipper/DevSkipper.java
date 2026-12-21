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

    private static Map<String,String> projectEnvironment() {
        // Windows may enumerate Path with mixed case despite case-insensitive lookups.
        Map<String,String> env = File.separatorChar=='\\' ? new TreeMap<>(String.CASE_INSENSITIVE_ORDER) : new HashMap<>();
        env.putAll(System.getenv());
        env.remove("DEVSKIPPER_SYNC_KEY");
        env.remove("DEVSKIPPER_BASELINE_KEY");
        return env;
    }

    private Source source() throws IOException {
        ProjectFile found = ProjectFile.select(directory, files, profiles);
        var env = projectEnvironment();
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

    @Command(name="setup", mixinStandardHelpOptions=true,
            description="Onboard this checkout from devskipper.yaml and the local Compose graph.")
    int setup(@Parameters(arity="0..1",paramLabel="SERVICE") String target,
              @Option(names={"--dry-run","--preview"},description="Review setup without writing files or starting containers.") boolean preview,
              @Option(names="--approve-jobs",description="Approve the listed migration and development data services.") boolean approveJobs) throws IOException {
        var src=source();
        var setup=Setup.load(src.file,src.model,target);
        var out=view();
        setup.describe(out);
        var env=projectEnvironment();
        var tools=new Toolchains(src.file.root(),env,new Doctor());
        var versions=new LinkedHashMap<String,String>();
        setup.requirements().keySet().forEach(name->versions.put(name,tools.installed(name)));
        var failures=setup.requirementsFailed(versions);
        var diagnosis=Doctor.inspect(directory,files,profiles,projectName,setup.target(),preview,false,env);
        diagnosis.print(out,false,false);
        for (String error:failures) out.line("  Required tool missing or incompatible  "+error);
        boolean blocked=!failures.isEmpty() || diagnosis.report().checks().stream()
                .anyMatch(c->c.severity().equals("error") && !c.code().startsWith("tool.") &&
                        !c.code().equals("runtime.stopped"));
        if (!diagnosis.report().changes().isEmpty()) {
            out.line("  Proposed .env  "+String.join(", ",diagnosis.report().changes()));
            if (!preview && System.console()!=null) {
                out.line("  Destination  "+diagnosis.plan().destination());
                if (diagnosis.apply(()->"yes".equalsIgnoreCase(
                        System.console().readLine("Create this missing .env? Type yes to confirm [no] ")))) {
                    out.line("  Created .env. Fill in any commented names and run setup again.");
                    return 1;
                }
            }
        }
        if (preview) {
            setup.links().forEach((label,url)->out.line("  Planned "+label+"  "+url));
            out.line("  Preview only. No files written or containers changed.");
            return blocked ? 1 : 0;
        }
        if (blocked) throw new Problem("Resolve the setup errors and run setup again. No containers started.");
        setup.approve(approveJobs,()->System.console()!=null && "yes".equalsIgnoreCase(
                System.console().readLine("Allow the listed jobs to change development data? Type yes to confirm [no] ")));
        var refreshed=source();
        if (!setup.equals(Setup.load(refreshed.file,refreshed.model,target)) || !refreshed.file.equals(src.file)
                || !refreshed.model.equals(src.model)) throw new Problem("Setup changed. Review the new preview before starting.");
        var cli=src.compose();
        var resolved=cli.resolve().inDeclarationOrder(src.model);
        setup.verify(resolved);
        try (var engine=src.engine(cli); var store=src.store(cli)) {
            new Workflow(resolved,engine,store,out::line).up(setup.target(),Duration.ofSeconds(setup.timeout()),
                    false,setup.requireHealthy());
        }
        out.line("  Setup complete  "+setup.target());
        setup.links().forEach((label,url)->out.line("  "+label+"  "+url));
        out.line("  Release with devskipper down "+setup.target()+" using the same Compose options.");
        return 0;
    }

    @Command(name="compare", mixinStandardHelpOptions=true,
            description="Compare locally with an exported JSON baseline or a team's pinned snapshot. Nothing is uploaded.")
    int compare(@Option(names="--against", required=true, paramLabel="team|FILE") String against,
                @Option(names="--url",description="Workspace origin for team comparison.") String origin,
                @Option(names="--offline",description="Use a local file and skip Docker state.") boolean offline,
                @Option(names="--check",description="Exit 1 when a difference is found.") boolean check,
                @Option(names="--json",description="Print differences and unknown fields as JSON.") boolean machine) throws IOException {
        var src=source();
        src.model.plan(null);
        CloudSync.Capture baseline;
        if ("team".equals(against)) {
            if (offline) throw new Problem("For offline comparison use --against path/to/baseline.json.");
            String url=origin==null?System.getenv().getOrDefault("DEVSKIPPER_URL","http://127.0.0.1:8787"):origin;
            String key=System.getenv("DEVSKIPPER_BASELINE_KEY");
            if ((key==null || key.isBlank()) && System.console()!=null) {
                var value=System.console().readPassword("Read-only baseline key for %s (hidden): ",CloudSync.endpoint(url).resolve("/api/baseline"));
                if (value!=null) { key=new String(value).strip(); Arrays.fill(value,'\0'); }
            }
            baseline=Comparison.fetch(url,key);
        } else {
            if (origin!=null) throw new Problem("Use --url only with --against team.");
            baseline=Comparison.read(directory.resolve(against));
        }
        Map<String,Engine.Instance> states=Map.of();
        if (!offline) {
            try (var engine=src.engine(src.compose())) { states=engine.snapshot(); }
            catch (Problem | com.github.dockerjava.api.exception.DockerException e) {
                spec.commandLine().getErr().println("Live status unavailable. Runtime health remains unverified.");
            }
        }
        var local=CloudSync.metadata(src.model,states);
        if (!baseline.versions().isEmpty()) local=local.withVersions(Versions.read(src.file,src.model,projectEnvironment()));
        var comparison=Comparison.compare(baseline,local);
        if (machine) json(comparison); else comparison.print(view());
        return check && !comparison.differences().isEmpty()?1:0;
    }

    @Command(name="sync", mixinStandardHelpOptions=true,
            description="Review and send selected stack metadata to your workspace. No commands are received.")
    int sync(@Option(names="--url", description="Cloud origin. Defaults to DEVSKIPPER_URL or http://127.0.0.1:8787.") String origin,
             @Option(names="--dry-run", description="Print only the upload payload and exit. No key or server required.") boolean preview,
             @Option(names="--offline", description="Skip Docker Engine health checks.") boolean offline,
             @Option(names="--with-versions", description="Include numeric local tool and Flyway file versions.") boolean withVersions,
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
            var capture=CloudSync.metadata(src.model, state);
            return withVersions?capture.withVersions(Versions.read(src.file,src.model,projectEnvironment())):capture;
        },url,preview,watch,yes,spec.commandLine().getOut());
        return 0;
    }

    @Command(name="doctor", mixinStandardHelpOptions=true, description="Diagnose local toolchains, Compose dependencies, health and host ports.")
    int doctor(@Parameters(arity="0..1", paramLabel="SERVICE") String target,
               @Option(names="--json", description="Print a local diagnostic report as JSON.") boolean machine,
               @Option(names="--offline", description="Skip live Docker and occupied host port probes.") boolean offline,
               @Option(names="--tools-only", description="Check local build tools in the selected directory without Compose.") boolean tools) throws IOException {
        return diagnose(target, machine, offline, tools, false, false);
    }

    @Command(name="fix", mixinStandardHelpOptions=true, description="Preview guided fixes. File creation requires --apply and interactive approval.")
    int fix(@Parameters(arity="0..1", paramLabel="SERVICE") String target,
            @Option(names="--preview", description="Explain each proposed change without writing (default).") boolean preview,
            @Option(names="--apply", description="Ask before creating a missing .env. Never replace existing files.") boolean apply,
            @Option(names="--json", description="Print the preview as JSON.") boolean machine,
            @Option(names="--offline", description="Skip live Docker and occupied host port probes.") boolean offline) throws IOException {
        if (apply && (preview || machine)) throw new Problem("Use --apply alone after reviewing the preview.");
        return diagnose(target, machine, offline, false, true, apply);
    }

    private int diagnose(String target, boolean machine, boolean offline, boolean tools,
                         boolean fix, boolean apply) throws IOException {
        if (tools && (target!=null || !files.isEmpty() || !profiles.isEmpty() || projectName!=null))
            throw new Problem("--tools-only checks the directory selected by -C. Omit Compose options and service names.");
        var env = projectEnvironment();
        var result = Doctor.inspect(directory, files, profiles, projectName, target, offline, tools, env);
        if (machine) json(result.report());
        else result.print(view(), fix, apply);
        if (apply && !result.report().changes().isEmpty()) {
            var console = System.console();
            if (console == null) throw new Problem("Interactive confirmation required. Use fix --preview in automation.");
            view().line("  Destination  " + result.plan().destination());
            boolean written = result.apply(() -> "yes".equalsIgnoreCase(
                    console.readLine("Create the .env shown above? Type yes to confirm [no] ")));
            view().line(written ? "  Created .env. Review it, fill in any commented keys and run doctor again."
                    : "  Cancelled. No changes made.");
            if (written) return 0;
        }
        return result.report().hasErrors() ? 1 : 0;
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
