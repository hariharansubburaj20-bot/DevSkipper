package dev.devskipper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class DiscoveryTest {
    @TempDir Path dir;
    Project read(String yaml) throws Exception {
        Path file = Files.writeString(dir.resolve("compose.yaml"), yaml);
        return ComposeReader.offline(new ProjectFile(file), "demo", Map.of());
    }

    @Test void resolvesProjectPathBeforeComparingItWithTheRealManifest() throws Exception {
        Files.createDirectories(dir.resolve("app"));
        Files.writeString(dir.resolve("app/pom.xml"), "spring-boot-starter-actuator");
        Path alias = dir.resolve("app").resolve("..");
        var service = YamlDocument.JSON.createObjectNode().put("build", "./app");
        assertTrue(SpringProbe.detect(alias, "app", service).boot());
        assertFalse(SpringProbe.detect(dir.resolve("app"), "other",
                YamlDocument.JSON.createObjectNode().put("build", "..")).boot());
    }

    @Test void findsNearestParentAndSupportsAnExplicitFile() throws Exception {
        Path sub = Files.createDirectories(dir.resolve("app/src"));
        Path parent = Files.createFile(dir.resolve("docker-compose.yml")).toRealPath();
        assertEquals(parent, ProjectFile.find(sub, null).path());
        Path child = Files.createFile(dir.resolve("app/compose.yaml")).toRealPath();
        assertEquals(child, ProjectFile.find(sub, null).path());
        assertEquals(parent, ProjectFile.find(sub, Path.of("../../docker-compose.yml")).path());
        assertThrows(Problem.class, () -> ProjectFile.find(sub, Path.of("missing.yml")));
    }

    @Test void explainsSharedDependenciesHealthPortsAndFrameworkWithoutValues() throws Exception {
        Files.createDirectory(dir.resolve("app"));
        Files.createFile(dir.resolve("app/Dockerfile"));
        Files.writeString(dir.resolve("app/pom.xml"), "spring-boot-starter-actuator");
        Files.writeString(dir.resolve(".env"), "PORT=9000\nSECRET=private-data\n");
        var p = read("""
            x-base: &base
              image: postgres:16
              healthcheck: {test: [CMD, pg_isready]}
            services:
              app:
                build: ./app
                depends_on:
                  db: {condition: service_healthy}
                  worker: {condition: service_started}
                ports: ["127.0.0.1:${PORT:-8080}:8080", {target: 9090, published: 9091, protocol: udp}]
                environment: [TOKEN=private-data, SECRET, "PASSWORD=${SECRET}", "X=$$ESCAPED"]
                volumes: [data:/var/lib/data:ro]
              worker:
                image: apache/kafka:3.9.0
                depends_on: [db]
              db:
                <<: *base
                environment: {PGPASSWORD: private-data}
              other: {image: nginx}
            """);
        assertEquals(List.of("db","worker","app"), p.plan("app"));
        assertEquals("Spring Boot", p.service("app").kind());
        assertTrue(p.service("app").actuator());
        assertEquals("Kafka",p.service("worker").kind());
        assertTrue(p.service("db").healthcheck());
        assertEquals("PostgreSQL", p.service("db").kind());
        assertEquals("127.0.0.1:9000->8080", p.service("app").ports().getFirst().toString());
        assertEquals("9091->9090/udp", p.service("app").ports().getLast().toString());
        assertEquals(List.of("/var/lib/data"), p.service("app").mounts());
        assertTrue(p.issues(p.plan(null)).isEmpty());
        assertFalse(YamlDocument.JSON.writeValueAsString(p).contains("private-data"));
    }

    @Test void validatesEnvironmentWithoutExposingInputs() throws Exception {
        Project p = read("""
            services:
              api:
                image: app
                ports: ['99999:5000']
                environment: {A: '${TOKEN:?private-data}', B: '${USER:-anonymous}', C: null}
                env_file: [missing.env]
            """);
        String report = String.join(" ", p.issues(p.plan("api")));
        for (String text : List.of("TOKEN", "Set C", "env_file", "Invalid port")) assertTrue(report.contains(text));
        assertFalse(report.contains("private-data"));
        assertFalse(report.contains("USER"));
    }

    @Test void catchesCyclesMissingServicesAndIgnoresUnselectedBranches() throws Exception {
        var p = read("""
            services:
              a: {image: a, depends_on: [b]}
              b: {image: b, depends_on: [a]}
              c: {image: c, depends_on: [absent]}
              d: {image: d, depends_on: {optional: {required: false}}}
            """);
        assertTrue(assertThrows(Problem.class, () -> p.plan("a")).getMessage().contains("a -> b -> a"));
        assertTrue(assertThrows(Problem.class, () -> p.plan("c")).getMessage().contains("absent"));
        assertEquals(List.of("d"), p.plan("d"));
        assertThrows(Problem.class, () -> p.plan("bad"));
    }

    @Test void rejectsDuplicateKeysMalformedYamlAndRecursiveAliasesSafely() {
        for (String yaml : List.of("services: [private-data", "services: {a: {}, a: {image: private-data}}",
                "services: &x {a: *x}", "services: !!java.net.URL ['private-data']", "services: {}")) {
            var e = assertThrows(Problem.class, () -> read(yaml));
            assertFalse(e.getMessage().contains("private-data"));
        }
    }

    @Test void testsHostPortsWithoutFlaggingRunningContainers() throws Exception {
        try (var listener = new java.net.ServerSocket(0)) {
            var p = read("services: {a: {image: a, ports: ['" + listener.getLocalPort() + ":80']}}");
            assertEquals(1, Ports.check(p, p.plan(null), Set.of()).size());
            assertTrue(Ports.check(p, p.plan(null), Set.of("a")).isEmpty());
        }
    }
}
