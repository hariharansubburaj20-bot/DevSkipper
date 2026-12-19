package dev.devskipper;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static dev.devskipper.Engine.Instance;

class WorkflowTest {
    @TempDir Path dir;
    private final FakeEngine engine = new FakeEngine();
    private Project project;
    private final List<String> output = new ArrayList<>();
    private static final Duration TIMEOUT = Duration.ofSeconds(1);

    @BeforeEach void setup() throws Exception {
        Path file = Files.writeString(dir.resolve("compose.yml"), """
            services:
              db: {image: postgres}
              app: {image: app, depends_on: [db]}
              worker: {image: worker, depends_on: [db]}
              proxy: {image: proxy, depends_on: [app]}
              other: {image: redis}
              migrate: {image: flyway, depends_on: [db]}
              api:
                image: api
                depends_on:
                  migrate: {condition: service_completed_successfully}
            """);
        project = ComposeReader.offline(new ProjectFile(file), "test", Map.of());
    }

    void change(String action, String target) throws Exception {
        // Reopen state on every invocation as separate CLI processes would.
        try (var store = new WorkflowStore(dir, "demo")) {
            Workflow flow = new Workflow(project,engine,store,output::add);
            if (action.equals("down")) flow.down(target);
            else flow.up(target,TIMEOUT, action.equals("restart"));
        }
    }

    @Test void startsOnlyNeededServicesAndReleasesInReverse() throws Exception {
        change("up", "app");
        change("up", "app");
        change("down", "app");
        change("down", "app");
        assertEquals(List.of("+db", "+app", "-app", "-db"), engine.actions);
    }

    @Test void retainsSharedDependencyUntilLastOwnerLeaves() throws Exception {
        change("up", "app");
        change("up", "worker");
        change("down", "app");
        assertTrue(engine.items.get("db").active());
        change("down", "worker");
        assertEquals(List.of("+db","+app","+worker","-app","-worker","-db"), engine.actions);
    }

    @Test void neverStopsIndependentContainers() throws Exception {
        engine.external("db");
        engine.external("other");
        change("up","app");
        change("down","app");
        assertEquals(List.of("+app","-app"), engine.actions);
    }

    @Test void preservesNewIndependentConsumersAndDependencies() throws Exception {
        change("up","app");
        engine.external("worker");
        change("down","app");
        assertEquals(List.of("+db","+app","-app"), engine.actions);
    }

    @Test void protectsExternallyRestartedTargetAndItsDependencies() throws Exception {
        change("up","app");
        engine.external("app");
        assertThrows(Problem.class, () -> change("restart","app"));
        change("down","app");
        assertEquals(List.of("+db","+app"), engine.actions);
    }

    @Test void restartsOnlyManagedUnsharedTarget() throws Exception {
        change("up","app");
        change("restart","app");
        change("up","proxy");
        assertThrows(Problem.class, () -> change("restart","app"));
        assertEquals(List.of("+db","+app","-app","+app","+proxy"), engine.actions);
    }

    @Test void cleansPartialStartAndNeverStartsChildOfUnhealthyService() throws Exception {
        engine.health = "unhealthy";
        Problem error = assertThrows(Problem.class, () -> change("up","app"));
        assertTrue(error.getMessage().contains("logs db"));
        change("down","app");
        assertEquals(List.of("+db","-db"), engine.actions);
    }

    @Test void completedOneShotDoesNotNeedToStayRunning() throws Exception {
        change("up","api");
        change("down","api");
        assertEquals(List.of("+db","+migrate","+api","-api","-db"), engine.actions);
    }

    @Test void readinessTimeoutAndMissingCheckAreDistinctFailures() throws Exception {
        engine.external("db");
        try (var store = new WorkflowStore(dir, "demo")) {
            var flow = new Workflow(project,engine,store,output::add);
            engine.health = "starting";
            engine.external("db");
            assertTrue(assertThrows(Problem.class, () -> flow.waitFor("db",Duration.ZERO,false,true))
                    .getMessage().contains("timed out"));
            engine.health = "";
            engine.external("db");
            assertTrue(assertThrows(Problem.class, () -> flow.waitFor("db",TIMEOUT,false,true))
                    .getMessage().contains("none is active"));
        }
    }

    @Test void lockRejectsConcurrentMutations() throws Exception {
        try (var ignored = new WorkflowStore(dir, "demo")) {
            assertThrows(Problem.class, () -> new WorkflowStore(dir, "demo"));
        }
    }

    static final class FakeEngine implements Engine {
        final Map<String,Instance> items = new HashMap<>();
        final List<String> actions = new ArrayList<>();
        String health = "healthy";
        int counter;
        public Map<String, Instance> snapshot() { return new HashMap<>(items); }
        public Instance inspect(String id) { return items.get(id); }
        public Instance create(String service) {
            var item = new Instance(service,"created","","",0);
            items.put(service,item);
            return item;
        }
        void external(String id) { items.put(id,new Instance(id,"running",health,"time"+ ++counter,0)); }
        public void start(String id) {
            actions.add("+" + id);
            if (id.equals("migrate")) items.put(id, new Instance(id,"exited","","time"+ ++counter,0));
            else external(id);
        }
        public void stop(String id) {
            actions.add("-" + id);
            items.put(id,new Instance(id,"exited","",items.get(id).startedAt(),0));
        }
    }
}
