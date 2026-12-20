package dev.devskipper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class CommandTest {
    @TempDir Path dir;
    String run(int expected, String... args) throws Exception {
        var cli = DevSkipper.cli();
        var text = new StringWriter();
        cli.setOut(new PrintWriter(text, true)).setErr(new PrintWriter(text, true));
        var command = new ArrayList<>(List.of("-C",dir.toString()));
        command.addAll(Arrays.asList(args));
        assertEquals(expected, cli.execute(command.toArray(String[]::new)), text.toString());
        return text.toString();
    }

    @Test void jsonAndTextKeepSecretsOutOfOutput() throws Exception {
        Files.writeString(dir.resolve("compose.yml"), """
            name: demo
            services:
              backend:
                image: app
                environment: {SECRET: do-not-print-this}
                depends_on: [broker]
              broker: {image: apache/kafka}
            """);
        String report = run(0,"init","--details");
        assertTrue(report.contains("SECRET"));
        assertFalse(report.contains("do-not-print-this"));
        String json = run(0,"plan","backend","--json");
        assertFalse(json.contains("do-not-print-this"));
        assertEquals("broker",YamlDocument.JSON.readTree(json).path("order").get(0).asText());
        assertTrue(run(0,"up","--dry-run","backend").contains("Preview only"));
        assertTrue(run(1,"plan","missing").contains("Unknown service"));
        try (var files = Files.list(dir)) { assertEquals(1, files.count()); }
    }

    @Test void usefulCliErrorsWithoutStackTraces() throws Exception {
        assertTrue(run(1,"init","-f","missing").contains("Check -f"));
        assertTrue(run(1,"logs").contains("--all"));
        assertTrue(run(1,"up","api","--timeout","0").contains("timeout"));
        assertTrue(run(2,"up").contains("SERVICE"));
        Files.writeString(dir.resolve("compose.yaml"), "services: [do-not-print-this");
        assertFalse(run(1,"init").contains("do-not-print-this"));
    }

    @Test void fileOrderAndAutomaticOverridesAreIsolated() throws Exception {
        Path base=Files.writeString(dir.resolve("compose.yaml"),"services: {api: {image: nginx}}").toRealPath();
        Path overlay=Files.writeString(dir.resolve("compose.override.yml"),"services: {cache: {image: redis}}").toRealPath();
        var config=ProjectFile.select(dir,List.of(),List.of());
        assertEquals(List.of(base,overlay),config.files());
        assertTrue(config.matchesFiles(base+","+overlay));
        assertFalse(config.matchesFiles(overlay+","+base));
        assertFalse(config.matchesFiles(base.toString()));
        assertEquals(List.of(base),ProjectFile.find(dir,Path.of("compose.yaml")).files());
        assertThrows(Problem.class,()->ProjectFile.select(dir,List.of(base,base),List.of()));
        assertThrows(Problem.class,()->ProjectFile.select(dir,List.of(base),List.of("-unsafe")));
        assertFalse(run(0,"-f","compose.yaml","sync","--offline","--dry-run").contains("cache"));
    }

    @Test void mergeAndSyncUseTheSameDependencyOrderAndProfiles() throws Exception {
        // Compose is optional for the single-file CLI. Linux CI installs it for this test.
        try {
            var probe=new ProcessBuilder("docker","compose","version").start();
            if (probe.waitFor()!=0) throw new IOException();
        } catch (IOException e) {
            org.junit.jupiter.api.Assumptions.assumeTrue("1".equals(System.getenv("DEVSKIPPER_DOCKER_TEST")),
                    "Docker Compose is not installed");
            fail("Compose missing on the integration runner");
        }
        Files.writeString(dir.resolve("compose.yaml"),"""
            services:
              api:
                image: nginx:1.25
                depends_on: [db]
              db: {image: 'postgres:16'}
              inspector: {image: redis, profiles: [debug]}
            """);
        Files.writeString(dir.resolve("compose.override.yaml"),"""
            services:
              api:
                image: nginx:1.27
                depends_on: [cache]
                environment: {TOKEN: never-output-this}
              cache: {image: 'redis:7'}
              tools: {image: node, profiles: [tools]}
            """);
        var text=run(0,"-p","demo","--profile","tools","sync","--dry-run","--offline");
        assertFalse(text.contains("never-output-this"));
        assertFalse(text.contains("inspector"));
        assertTrue(text.contains("tools") && text.contains("1.27"));
        var explicit=run(0,"-p","demo","-f","compose.yaml","-f","compose.override.yaml",
                "--profile","tools","sync","--offline","--dry-run");
        assertEquals(text,explicit);
        var plan=YamlDocument.JSON.readTree(run(0,"-p","demo","plan","api","--json")).get("order");
        assertEquals(3,plan.size());
        assertEquals("api",plan.get(2).asText());
        assertTrue(plan.toString().contains("db") && plan.toString().contains("cache"));
    }
}
