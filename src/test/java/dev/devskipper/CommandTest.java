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
}
