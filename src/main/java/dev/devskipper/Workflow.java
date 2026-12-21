package dev.devskipper;

import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;
import static dev.devskipper.Engine.Instance;

final class Workflow {
    private final Project project;
    private final Engine engine;
    private final WorkflowStore store;
    private final Map<String,List<String>> workflows;
    private final Map<String,Instance> owned;
    private final Consumer<String> report;

    Workflow(Project project, Engine engine, WorkflowStore store, Consumer<String> report) {
        this.project = project;
        this.engine = engine;
        this.store = store;
        this.workflows = store.state.workflows();
        this.owned = store.state.owned();
        this.report = report;
    }

    void up(String target, Duration timeout, boolean restart) {
        up(target,timeout,restart,false);
    }

    void up(String target, Duration timeout, boolean restart, boolean requireTargetHealth) {
        List<String> plan = project.plan(target);
        Map<String,Instance> before = engine.snapshot();
        var running = new HashSet<String>();
        before.forEach((k,v) -> { if (v.active()) running.add(k); });
        List<String> issues = project.issues(plan);
        issues.addAll(Ports.check(project, plan, running));
        if (!issues.isEmpty()) throw new Problem(String.join("\n", issues));
        if (workflows.containsKey(target) && !workflows.get(target).equals(plan))
            throw new Problem("The dependency list changed. Run down " + target + " before starting a new workflow.");
        if (restart) verifyRestart(target, before);
        Set<String> jobs = project.jobs(plan);
        Set<String> needsHealth = new HashSet<>();
        for (String key : plan) {
            project.service(key).dependencies().forEach((dep, condition) -> {
                if ("service_healthy".equals(condition)) needsHealth.add(dep);
            });
        }
        workflows.put(target, plan);
        store.save();
        for (String key : plan) {
            try {
                Instance item = engine.snapshot().get(key);
                boolean job = jobs.contains(key);
                if (restart && key.equals(target)) {
                    verifyRestart(target, engine.snapshot());
                    report.accept("Restarting  " + key);
                    stopOwned(key, item);
                    item = engine.inspect(item.id());
                }
                if (item == null) {
                    report.accept("Creating    " + key);
                    item = engine.create(key);
                }
                if ("paused".equals(item.state())) throw new Problem("Container is paused. Resume it in Docker.");
                if (item.active() || (job && successful(item))) {
                    report.accept("Reusing     " + key);
                } else {
                    report.accept("Starting    " + key);
                    engine.start(item.id());
                    item = engine.inspect(item.id());
                    owned.put(key, item);
                    store.save();
                }
                boolean requireCheck = needsHealth.contains(key) || project.service(key).healthcheck()
                        || (requireTargetHealth && key.equals(target));
                String status = waitFor(item.id(), timeout, job, requireCheck);
                report.accept("  " + key + "  " + status);
            } catch (Problem e) {
                throw new Problem(key + " • " + e.getMessage() + "\nInspect with logs " + key
                        + ". Release this workflow with down " + target + ".");
            }
        }
    }

    private void verifyRestart(String target, Map<String,Instance> current) {
        Instance item = current.get(target);
        if (!workflows.containsKey(target) || item == null || !item.active() || !item.sameRun(owned.get(target)))
            throw new Problem("Restart requires a running target started by this workflow. Check status first.");
        if (protectedServices(target, current).contains(target))
            throw new Problem("Cannot restart " + target + " while another workflow or running service needs it.");
    }

    private static boolean successful(Instance item) { return "exited".equals(item.state()) && item.exitCode() == 0; }

    String waitFor(String id, Duration timeout, boolean job, boolean required) {
        long start = System.nanoTime();
        boolean seenRunning = false;
        while (true) {
            Instance item = engine.inspect(id);
            if (job && successful(item)) return "completed";
            if ("exited".equals(item.state()) || "dead".equals(item.state()))
                throw new Problem("Container " + item.state() + " with exit code " + item.exitCode() + ".");
            if ("unhealthy".equals(item.health())) throw new Problem("Health check failed.");
            if ("running".equals(item.state()) && !job) {
                if ("healthy".equals(item.health())) return "healthy";
                if (item.health().isEmpty() || "none".equals(item.health())) {
                    if (required) throw new Problem("A health check is required but none is active. Check healthcheck.test.");
                    if (seenRunning) return "running (readiness unverified)";
                    seenRunning = true;
                }
            }
            if (System.nanoTime() - start >= timeout.toNanos())
                throw new Problem("Startup timed out. Check the health check or increase --timeout.");
            try { Thread.sleep(350); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new Problem("Startup interrupted.");
            }
        }
    }

    private Set<String> protectedServices(String target, Map<String,Instance> current) {
        Set<String> keep = new HashSet<>();
        workflows.forEach((owner, deps) -> { if (!owner.equals(target)) keep.addAll(deps); });
        // Independent consumers may have appeared since up, including replacements of owned services.
        List<String> releasing = workflows.get(target);
        for (var entry : current.entrySet()) {
            String key = entry.getKey();
            if (!entry.getValue().active()) continue;
            if (releasing.contains(key) && entry.getValue().sameRun(owned.get(key)) && !keep.contains(key)) continue;
            if (!project.services().containsKey(key))
                throw new Problem("An unrecognized service is running in this project. Check the selected file before stopping.");
            keep.addAll(project.plan(key));
        }
        return keep;
    }

    void down(String target) {
        List<String> plan = workflows.get(target);
        if (plan == null) {
            report.accept("No active workflow for " + target + ". Nothing stopped.");
            return;
        }
        Set<String> keep = protectedServices(target, engine.snapshot());
        for (String key : plan.reversed()) {
            if (keep.contains(key)) {
                report.accept("Keeping     " + key + " (shared or external)");
                continue;
            }
            Instance item = engine.snapshot().get(key);
            if (item != null && item.active() && item.sameRun(owned.get(key))) {
                stopOwned(key, item);
                report.accept("Stopped     " + key);
            } else if (item != null && item.active()) {
                throw new Problem(key + " changed during shutdown. Rerun down " + target + " to recheck dependencies.");
            }
            owned.remove(key);
            store.save();
        }
        workflows.remove(target);
        owned.keySet().removeIf(name -> workflows.values().stream().noneMatch(deps -> deps.contains(name)));
        store.save();
        report.accept("Released    " + target);
    }

    private void stopOwned(String key, Instance expected) {
        Instance latest = engine.inspect(expected.id());
        if (!latest.sameRun(expected) || !latest.sameRun(owned.get(key)) || !latest.active())
            throw new Problem(key + " changed outside DevSkipper. No stop requested.");
        engine.stop(latest.id());
    }
}
