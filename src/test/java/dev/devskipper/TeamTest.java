package dev.devskipper;

import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class TeamTest {
    @TempDir Path root;

    String run(int expected,String... args) {
        var cli=DevSkipper.cli();
        var text=new StringWriter();
        var command=new ArrayList<>(List.of("-C",root.toString()));
        command.addAll(List.of(args));
        cli.setOut(new PrintWriter(text,true)).setErr(new PrintWriter(text,true));
        assertEquals(expected,cli.execute(command.toArray(String[]::new)),text.toString());
        return text.toString();
    }

    void stack() throws IOException {
        Files.writeString(root.resolve("compose.yaml"),"""
            services:
              db: {image: 'postgres:16'}
              migrate:
                image: migrate
                depends_on: [db]
              fixtures:
                image: fixtures
                depends_on: {migrate: {condition: service_completed_successfully}}
              api:
                image: 'node:22'
                depends_on: {fixtures: {condition: service_completed_successfully}}
            """);
    }

    @Test void setupIsScopedReadOnlyAndRejectsUndeclaredJobs() throws Exception {
        stack();
        assertTrue(run(1,"setup","api","--dry-run").contains("service_completed_successfully"));
        var path=Files.writeString(root.resolve("devskipper.yaml"),"""
            version: 1
            target: api
            migrations: [migrate]
            seed: [fixtures]
            requirements: {java: ">=17"}
            links: {app: "http://localhost:8080/"}
            """);
        String output=run(0,"setup","--dry-run");
        assertTrue(output.contains("db -> migrate -> fixtures -> api"));
        assertTrue(output.contains("http://localhost:8080/"));
        assertFalse(Files.exists(root.resolve(".env")));
        var file=ProjectFile.find(root,null);
        var model=ComposeReader.offline(file,null,Map.of());
        var plan=Setup.load(file,model,null);
        assertThrows(Problem.class,()->plan.approve(false,()->false));
        plan.approve(false,()->true);
        plan.approve(true,()->{throw new AssertionError();});
        assertFalse(plan.requirementsFailed(Map.of("java","11")).isEmpty());
        assertTrue(plan.requirementsFailed(Map.of("java","21")).isEmpty());
        assertThrows(Problem.class,()->Setup.load(file,model,"db"));
        String valid=Files.readString(path);
        for (String bad:List.of(valid+"run: arbitrary-command\n",valid.replace("version: 1","version: 2"),
                valid.replace("localhost:8080","invalid.test"),valid.replace("fixtures","wrong"),
                valid.replace(">=17","shell-string"),valid+"timeout: -5\n")) {
            Files.writeString(path,bad);
            assertThrows(Problem.class,()->Setup.load(file,model,null));
        }
    }

    @Test void missingConfigurationIsExplainedWithoutFileWrites() throws Exception {
        Files.writeString(root.resolve("compose.yaml"),"services: {api: {image: app, environment: [DS_TEST_MISSING_050]}, other: {image: app}}");
        assertTrue(run(1,"setup","--dry-run").contains("Choose a service"));
        assertTrue(run(1,"setup","api","--dry-run").contains("# DS_TEST_MISSING_050="));
        assertFalse(Files.exists(root.resolve(".env")));
    }

    @Test void fileComparisonIgnoresOrderingAndAvoidsSecrets() throws Exception {
        stack();
        var sql=Files.createDirectories(root.resolve("src/main/resources/db/migration"));
        Files.writeString(sql.resolve("V9__secret.sql"),"secret");
        Files.writeString(sql.resolve("V12_2__private.sql"),"secret");
        var plain=run(0,"sync","--offline","--dry-run");
        assertFalse(plain.contains("versions"));
        var raw=run(0,"sync","--offline","--with-versions","--dry-run");
        assertFalse(raw.contains("private") || raw.contains("secret"));
        var current=Comparison.parse(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("12.2",current.versions().get("migration"));
        var file=Files.writeString(root.resolve("ref.json"),raw);
        var same=run(0,"compare","--offline","--against","ref.json","--check","--json");
        assertTrue(YamlDocument.JSON.readTree(same).path("differences").isEmpty());
        Files.writeString(file,raw.replace("\"12.2\"","\"15\"").replace("\"16\"","\"15\""));
        var change=run(1,"compare","--against","ref.json","--offline","--check","--json");
        assertTrue(change.contains("Flyway files") && change.contains("Version"));
        assertTrue(run(1,"compare","--against","team","--offline").contains("offline comparison"));
        Files.writeString(file,raw.replace("\"db\"","\"other;unsafe\""));
        assertTrue(run(1,"compare","--offline","--against","ref.json").contains("Invalid baseline"));
    }

    @Test void teamReadUsesSeparateCredentialNoBodyAndNoRedirect() throws Exception {
        stack();
        byte[] body=run(0,"sync","--offline","--dry-run").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String token="dbs_"+"a".repeat(43);
        var calls=new AtomicInteger();
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/api/baseline",ex->{
            try(ex) {
                if (!ex.getRequestMethod().equals("GET") || ex.getRequestBody().read()!=-1 ||
                        !("Bearer "+token).equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                    ex.sendResponseHeaders(400,-1); return;
                }
                if (calls.getAndIncrement()==0) {
                    ex.sendResponseHeaders(200,body.length);
                    ex.getResponseBody().write(body);
                } else {
                    ex.getResponseHeaders().add("Location","/api/baseline");
                    ex.sendResponseHeaders(302,-1);
                }
            }
        });
        server.start();
        try {
            var url="http://127.0.0.1:"+server.getAddress().getPort();
            assertThrows(Problem.class,()->Comparison.fetch(url,"ds_"+"b".repeat(43)));
            assertEquals(4,Comparison.fetch(url,token).services().size());
            assertThrows(Problem.class,()->Comparison.fetch(url,token));
            assertEquals(2,calls.get());
        } finally {server.stop(0);}
    }
}
