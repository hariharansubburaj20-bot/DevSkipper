package dev.devskipper;

import java.io.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

/** Use Compose's own model and creation semantics. Never forward its output (it can contain secrets). */
final class ComposeCli {
    private final ProjectFile file;
    private final String name;
    private final String executable;
    private final String host;

    ComposeCli(ProjectFile file, String name) {
        this.file = file;
        this.name = name;
        executable = findDocker();
        String endpoint = System.getenv("DOCKER_HOST");
        if (endpoint == null || endpoint.isBlank() || System.getenv("DOCKER_CONTEXT") != null) {
            byte[] json = run(List.of(executable, "context", "inspect"), 12, "Cannot inspect the Docker context. Check docker context ls.");
            try {
                endpoint = YamlDocument.JSON.readTree(json).path(0).path("Endpoints").path("docker").path("Host").asText("");
            } catch (IOException ex) { throw new Problem("Cannot read the active Docker context."); }
        }
        if (!endpoint.startsWith("unix:///") && !endpoint.startsWith("npipe:////./pipe/"))
            throw new Problem("Select a local Docker socket or named pipe. Remote Docker endpoints are unsupported.");
        host = endpoint;
    }

    String host() { return host; }

    private static String findDocker() {
        String binary = File.separatorChar == '\\' ? "docker.exe" : "docker";
        for (String dir : Objects.toString(System.getenv("PATH"), "").split(Pattern.quote(File.pathSeparator))) {
            try {
                Path path = Path.of(dir.replace("\"", ""), binary);
                if (path.isAbsolute() && Files.isRegularFile(path) && Files.isExecutable(path)) return path.toString();
            } catch (InvalidPathException ignored) {}
        }
        throw new Problem("Docker CLI not found. Install Docker with Compose, or use init and plan offline.");
    }

    Project resolve() {
        byte[] data = compose(30, "Compose validation failed. Check required variables, paths and syntax with docker compose config -q.",
                "config", "--format", "json");
        try {
            Project p = ComposeReader.resolved(file, YamlDocument.JSON.readTree(data));
            if (!name.equals(p.name())) throw new Problem("Docker reported a different project name. Check -p.");
            return p;
        } catch (IOException e) { throw new Problem("Cannot read Compose JSON. Check docker compose version."); }
    }

    void create(String service) {
        compose(900, "Could not create " + service + ". Check the image, build context, mounts and available disk space.",
                "up", "--no-start", "--no-deps", "--no-recreate", service);
    }

    private byte[] compose(int seconds, String failure, String... args) {
        List<String> cmd = new ArrayList<>(List.of(executable, "--host", host, "compose",
                "-p", name, "-f", file.path().toString(), "--profile", "*"));
        cmd.addAll(List.of(args));
        return run(cmd, seconds, failure);
    }

    private byte[] run(List<String> command, int seconds, String failure) {
        var pb = new ProcessBuilder(command).directory(file.root().toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
        // Never inherit destructive Compose defaults, even when set in the project's .env.
        pb.environment().put("COMPOSE_REMOVE_ORPHANS", "false");
        pb.environment().put("COMPOSE_IGNORE_ORPHANS", "false");
        if (host != null) {
            pb.environment().remove("DOCKER_CONTEXT");
            pb.environment().put("DOCKER_HOST", host);
        }
        final int limit = 16 * 1024 * 1024;
        try {
            Process p = pb.start();
            try {
                p.getOutputStream().close();
                var output = new FutureTask<>(() -> {
                    try (var in = p.getInputStream()) {
                        byte[] bytes = in.readNBytes(limit + 1);
                        in.transferTo(OutputStream.nullOutputStream());
                        return bytes;
                    }
                });
                Thread.startVirtualThread(output);
                if (!p.waitFor(Duration.ofSeconds(seconds).toMillis(), TimeUnit.MILLISECONDS))
                    throw new Problem("Docker timed out. Check Docker Desktop and image availability.");
                if (p.exitValue() != 0) throw new Problem(failure);
                byte[] data = output.get(5, TimeUnit.SECONDS);
                if (data.length > limit) throw new Problem("Docker output exceeded 16 MiB.");
                return data;
            } finally {
                if (p.isAlive()) {
                    p.descendants().forEach(ProcessHandle::destroyForcibly);
                    p.destroyForcibly();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Problem("Interrupted while waiting for Docker.");
        } catch (IOException | ExecutionException | TimeoutException e) { throw new Problem(failure); }
    }
}
