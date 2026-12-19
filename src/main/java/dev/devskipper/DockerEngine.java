package dev.devskipper;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.exception.*;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.core.*;
import com.github.dockerjava.httpclient5.ApacheDockerHttpClient;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

final class DockerEngine implements Engine, AutoCloseable {
    private static final String LABEL = "com.docker.compose.";
    private final DockerClient client;
    private final ComposeCli compose;
    private final ProjectFile file;
    private final String project;

    DockerEngine(ComposeCli compose, ProjectFile file, String project) {
        this.compose = compose;
        this.file = file;
        this.project = project;
        try {
            var config = new DefaultDockerClientConfig.Builder().withDockerHost(compose.host())
                    .withApiVersion("1.44").withDockerTlsVerify(false).build();
            var transport = new ApacheDockerHttpClient.Builder()
                    .dockerHost(config.getDockerHost()).connectionTimeout(Duration.ofSeconds(5))
                    .responseTimeout(Duration.ofSeconds(60)).maxConnections(100).build();
            client = DockerClientImpl.getInstance(config, transport);
            try { client.versionCmd().exec(); }
            catch (RuntimeException ex) { close(); throw ex; }
        } catch (RuntimeException e) {
            throw new Problem("Cannot reach the local Docker Engine. Start Docker Desktop and check docker version and docker context ls.");
        }
    }

    @Override public Map<String, Instance> snapshot() {
        Map<String,Instance> instances = new LinkedHashMap<>();
        var containers = client.listContainersCmd().withShowAll(true)
                .withLabelFilter(Map.of(LABEL + "project", project)).exec();
        for (var c : containers) {
            var labels = c.getLabels();
            if ("true".equalsIgnoreCase(labels.get(LABEL + "oneoff"))) continue;
            String service = labels.get(LABEL + "service");
            if (service == null) continue;
            if (!matches(labels.get(LABEL + "project.config_files"), file.path())
                    || !matches(labels.get(LABEL + "project.working_dir"), file.root())) {
                throw new Problem("Project name '" + project + "' is already used by another Compose configuration. Choose a distinct -p name.");
            }
            if (instances.containsKey(service))
                throw new Problem("Multiple containers for " + service + ". Only single-replica services are supported.");
            instances.put(service, inspect(c.getId()));
        }
        return instances;
    }

    private boolean matches(String label, Path expected) {
        if (label == null) return false;
        try { return Path.of(label).toAbsolutePath().normalize().equals(expected); }
        catch (InvalidPathException e) { return false; }
    }

    @Override public Instance inspect(String id) {
        var state = client.inspectContainerCmd(id).exec().getState();
        String health = state.getHealth() == null ? "" : state.getHealth().getStatus();
        return new Instance(id, state.getStatus(), Objects.toString(health,""), state.getStartedAt(),
                Objects.requireNonNullElse(state.getExitCodeLong(), -1L));
    }

    @Override public Instance create(String service) {
        compose.create(service);
        Instance result = snapshot().get(service);
        if (result == null) throw new Problem("Compose did not create " + service + ". Check the service definition.");
        return result;
    }

    @Override public void start(String id) {
        try { client.startContainerCmd(id).exec(); }
        catch (NotModifiedException e) { throw new Problem("Container started elsewhere. Run status and try again."); }
        catch (DockerException e) { throw new Problem("Docker could not start the container. Check ports, mounts and image compatibility."); }
    }

    @Override public void stop(String id) {
        try { client.stopContainerCmd(id).withTimeout(10).exec(); }
        catch (NotModifiedException ignored) { /* Already stopped. */ }
    }

    void logs(Map<String,Instance> selected, int tail, boolean follow, Consumer<String> output) {
        if (selected.isEmpty()) throw new Problem("No matching containers. Run status to see the available services.");
        if (selected.size() > 90) throw new Problem("Select fewer than 91 services for logs.");
        var tasks = new ArrayList<Future<Void>>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (var entry : selected.entrySet()) {
                tasks.add(pool.submit(() -> {
                    try (var cb = new ResultCallback.Adapter<Frame>() {
                        @Override public void onNext(Frame frame) {
                            String body = new String(frame.getPayload(), StandardCharsets.UTF_8);
                            body.lines().forEach(line -> output.accept(entry.getKey() + " | " + line));
                        }
                    }) {
                        client.logContainerCmd(entry.getValue().id()).withStdOut(true).withStdErr(true)
                                .withFollowStream(follow).withTail(tail).exec(cb);
                        cb.awaitCompletion();
                    }
                    return null;
                }));
            }
            try { for (var task : tasks) task.get(); }
            catch (InterruptedException | ExecutionException e) {
                pool.shutdownNow();
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                throw new Problem("Log stream interrupted. Check the Docker logging driver and connection.");
            }
        }
    }

    @Override public void close() {
        try { client.close(); } catch (IOException ignored) {}
    }
}
