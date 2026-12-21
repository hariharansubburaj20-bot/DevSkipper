package dev.devskipper;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="DEVSKIPPER_DOCKER_TEST", matches="1")
class DockerIntegrationTest {
    @TempDir Path dir;

    @org.junit.jupiter.api.Test
    void setupStartsOnlyApprovedJobsWaitsAndReusesSuccess() throws Exception {
        String name="devskipper_jobs_"+UUID.randomUUID().toString().replace("-","");
        var file=Files.writeString(dir.resolve("compose.yaml"),"""
            x-job: &job
              image: postgres:16-alpine
              entrypoint: ["/bin/sh","-c"]
              command: ["exit 0"]
            services:
              migrate: *job
              seed:
                <<: *job
                depends_on: {migrate: {condition: service_completed_successfully}}
              api:
                <<: *job
                command: ["exec sleep 180"]
                healthcheck:
                  test: ["CMD","true"]
                  interval: 1s
                depends_on: {seed: {condition: service_completed_successfully}}
              extra: *job
            """).toRealPath();
        Files.writeString(dir.resolve("devskipper.yaml"),
                "version: 1\ntarget: api\nmigrations: [migrate]\nseed: [seed]\ntimeout: 25\n");
        var source=ProjectFile.find(dir,null);
        var cli=new ComposeCli(source,name);
        var args=new String[]{"-C",dir.toString(),"-p",name,"setup","--approve-jobs"};
        try(var engine=new DockerEngine(cli,source,name)) {
            try {
                assertEquals(0,DevSkipper.cli().execute(args));
                var before=engine.snapshot();
                assertEquals(Set.of("migrate","seed","api"),before.keySet());
                assertEquals("healthy",before.get("api").health());
                assertEquals("exited",before.get("seed").state());
                assertEquals(0,DevSkipper.cli().execute(args));
                var after=engine.snapshot();
                assertTrue(after.get("migrate").sameRun(before.get("migrate")));
                assertTrue(after.get("seed").sameRun(before.get("seed")));
                assertEquals(0,DevSkipper.cli().execute("-C",dir.toString(),"-p",name,"down","api"));
                assertFalse(engine.snapshot().get("api").active());
            } finally {
                var cleanup=new ProcessBuilder("docker","--host",cli.host(),"compose","-f",file.toString(),
                        "-p",name,"down","-v","--timeout","1").inheritIO().start();
                assertTrue(cleanup.waitFor(40,TimeUnit.SECONDS));
                assertEquals(0,cleanup.exitValue());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans={false, true})
    void realComposeAndEngine(boolean layered) throws Exception {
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
        if (layered) Files.writeString(dir.resolve("compose.override.yaml"), """
            services:
              app:
                environment: {DEVSKIPPER_LAYER: "test"}
            """);
        var source = ProjectFile.find(dir, null);
        assertEquals(layered ? 2 : 1, source.files().size());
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
                    var report = Doctor.inspect(dir,List.of(),List.of(),name,"app",false,false,
                            System.getenv()).report();
                    assertFalse(report.hasErrors(),report.toString());
                    assertEquals(2,report.checks().stream().filter(x->x.code().equals("runtime.healthy")).count());
                    assertTrue(report.checks().stream().noneMatch(x->x.service().equals("extra")));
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
