package dev.devskipper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="DEVSKIPPER_DOCKER_TEST", matches="1")
class DockerIntegrationTest {
    @TempDir Path dir;

    @Test void realComposeAndEngine() throws Exception {
        String name = "devskipper_it_" + UUID.randomUUID().toString().replace("-", "");
        Path file = Files.writeString(dir.resolve("compose.yaml"), """
            x-sleeper: &sleeper
              image: postgres:16-alpine
              entrypoint: ["/bin/sh", "-c"]
              command: ["echo ready-for-test; exec sleep 180"]
              healthcheck:
                test: ["CMD", "true"]
                interval: 1s
                timeout: 2s
                retries: 5
              stop_signal: SIGKILL
            services:
              db:
                <<: *sleeper
              app:
                <<: *sleeper
                depends_on:
                  db: {condition: service_healthy}
              extra:
                <<: *sleeper
            """).toRealPath();
        var source = new ProjectFile(file);
        var cli = new ComposeCli(source, name);
        Project model = cli.resolve().inDeclarationOrder(ComposeReader.offline(source, name, Map.of()));
        assertEquals(List.of("db", "app"), model.plan("app"));
        try (var engine = new DockerEngine(cli, source, name)) {
            assertTrue(engine.snapshot().isEmpty());
            try {
                var db = engine.create("db");
                assertFalse(db.active());
                engine.start(db.id());
                assertTrue(engine.inspect(db.id()).active());
                var lines = new ArrayList<String>();
                engine.logs(engine.snapshot(), 10, false, lines::add);
                assertTrue(lines.contains("db | ready-for-test"), lines.toString());
                // Starting the workflow must reuse the externally started DB and leave extra absent.
                try (var store = new WorkflowStore(dir,"workflow")) {
                    var flow = new Workflow(model,engine,store,ignored -> {});
                    var timeout = java.time.Duration.ofSeconds(25);
                    flow.up("app",timeout,false);
                    var before = engine.snapshot();
                    assertEquals(Set.of("db","app"),before.keySet());
                    assertEquals("healthy",before.get("app").health());
                    flow.up("app",timeout,true);
                    assertFalse(engine.snapshot().get("app").sameRun(before.get("app")));
                    flow.down("app");
                    assertFalse(engine.snapshot().get("app").active());
                    assertTrue(engine.inspect(db.id()).active());
                }
                engine.stop(db.id());
                assertFalse(engine.inspect(db.id()).active());
            } finally {
                var cleanup = new ProcessBuilder("docker", "--host", cli.host(), "compose", "-f", file.toString(),
                        "-p", name, "down", "-v", "--timeout", "1").inheritIO().start();
                assertTrue(cleanup.waitFor(40, TimeUnit.SECONDS));
                assertEquals(0, cleanup.exitValue());
            }
        }
    }
}
