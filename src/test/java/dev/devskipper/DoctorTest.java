package dev.devskipper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.net.ServerSocket;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class DoctorTest {
    @TempDir Path dir;

    private ProjectFile write(String text) throws IOException {
        return new ProjectFile(Files.writeString(dir.resolve("compose.yaml"),text).toRealPath());
    }
    private Doctor.Result inspect(String target) {
        return Doctor.inspect(dir,List.of(),List.of(),null,target,true,false,Map.of());
    }
    private Doctor.Check item(Doctor.Report report,String code) {
        return report.checks().stream().filter(c->c.code().equals(code)).findFirst().orElseThrow();
    }
    private String output(int expected,String... args) {
        var cli=DevSkipper.cli();
        var output=new StringWriter();
        var command=new ArrayList<>(List.of("-C",dir.toString()));
        command.addAll(List.of(args));
        cli.setOut(new PrintWriter(output,true)).setErr(new PrintWriter(output,true));
        assertEquals(expected,cli.execute(command.toArray(String[]::new)),output.toString());
        return output.toString();
    }

    @Test void scopeRedactionAndTransitiveImpact() throws Exception {
        write("""
            services:
              db:
                image: postgres:16
                environment: {TOKEN: never-print-this, PASSWORD: '${DATABASE_SECRET:?private-message}'}
              api: {image: api, depends_on: [db]}
              ui: {image: ui, depends_on: [api, db]}
              admin: {image: admin, depends_on: [db]}
            """);
        var result=inspect("ui");
        var issue=item(result.report(),"env.missing");
        assertEquals("db",issue.service());
        assertEquals(Set.of("api","ui"),new HashSet<>(issue.affected()));
        assertEquals(List.of("# DATABASE_SECRET="),result.report().changes());
        String json=output(1,"doctor","ui","--json","--offline");
        assertEquals("devskipper.doctor.v1",YamlDocument.JSON.readTree(json).get("schema").asText());
        for (String secret:List.of("private-message","never-print-this","admin",dir.toString()))
            assertFalse(json.contains(secret));
        assertTrue(output(1,"fix","--preview","--offline").contains("Preview only"));
        assertFalse(Files.exists(dir.resolve(".env")));
        assertFalse(result.apply(()->false));
        assertTrue(result.apply(()->true));
        assertEquals(List.of("# DATABASE_SECRET="),Files.readAllLines(dir.resolve(".env")));
        assertNotNull(item(inspect("ui").report(),"env.missing"));
        assertTrue(inspect("ui").report().changes().isEmpty());
    }

    @Test void refusesStaleChangesAndNeverOverwritesEnv() throws Exception {
        write("services: {api: {image: nginx, environment: [MISSING_040]}}");
        var first=inspect(null);
        write("services: {api: {image: redis, environment: [MISSING_040]}}");
        assertThrows(Problem.class,()->first.apply(()->true));
        var second=inspect(null);
        var env=Files.writeString(dir.resolve(".env"),"LIVE=keep-me");
        assertThrows(Problem.class,()->second.apply(()->true));
        assertEquals("LIVE=keep-me",Files.readString(env));
        assertTrue(inspect(null).report().changes().isEmpty());
        assertTrue(output(1,"fix","--preview","--apply").contains("Use --apply alone"));
    }

    @Test void diagnosesToolchainsOutsideComposeWithoutLeakingPaths() throws Exception {
        Files.writeString(dir.resolve("pom.xml"),"<project><properties><java.version>21</java.version></properties></project>");
        var env=Map.of("JAVA_HOME",dir.resolve("private-location").toString(),"PATH",System.getProperty("java.home")+"/bin");
        var result=Doctor.inspect(dir,List.of(),List.of(),null,null,false,false,env);
        assertNotNull(item(result.report(),"tool.java_home"));
        assertEquals("ok",item(result.report(),"tool.version").severity());
        assertFalse(result.report().toString().contains("private-location"));
        Files.writeString(dir.resolve(".java-version"),"17");
        var mismatch=item(Doctor.inspect(dir,List.of(),List.of(),null,null,false,true,env).report(),"tool.mismatch");
        assertTrue(mismatch.detail().contains("Installed Java"));
        assertTrue(mismatch.fix().contains("JAVA_HOME"));
    }

    @Test void versionBoundsAndUnknownRanges() {
        assertTrue(Toolchains.accepts(">=18 <23","20.3.1"));
        assertFalse(Toolchains.accepts(">=21","17"));
        assertTrue(Toolchains.accepts("v20","20.9.0"));
        assertTrue(Toolchains.accepts(">=3.9, <3.13","3.12.8"));
        assertFalse(Toolchains.accepts("3.11","3.10.7"));
        assertNull(Toolchains.accepts("^18 || ^22","20.5"));
        assertNull(Toolchains.accepts("lts/*","24"));
    }

    @Test void selectedBuildContextsAreScoped() throws Exception {
        var folder=Files.createDirectories(dir.resolve("backend"));
        Files.writeString(folder.resolve("build.gradle.kts"),"java { toolchain { languageVersion.set(JavaLanguageVersion.of(21)) } }");
        Files.writeString(folder.resolve("Dockerfile"),"FROM local");
        write("services: {app: {build: ./backend}, other: {image: busybox}}");
        assertEquals("app",item(inspect("app").report(),"tool.java_missing").service());
        assertNotNull(item(inspect("other").report(),"tool.none"));
    }

    @Test void graphAndOfflinePortErrorsAreStructured() throws Exception {
        write("services: {api: {image: api, depends_on: [db]}}");
        assertNotNull(item(inspect(null).report(),"compose.missing_dependency"));
        write("services: {api: {image: api, depends_on: [db]}, db: {image: db, depends_on: [api]}}");
        assertTrue(output(1,"doctor","--json","--offline").contains("compose.cycle"));
        write("services: {api: {image: api, ports: ['7777:80']}, db: {image: db, ports: ['7777:99']}}");
        assertEquals("db",item(inspect(null).report(),"port.duplicate").service());
        assertFalse(inspect("api").report().hasErrors());
    }

    @Test void unhealthyServiceAndSuccessfulJobAreDistinguished() throws Exception {
        var file=write("""
            services:
              db: {image: postgres}
              migrate: {image: migrate}
              api:
                image: api
                depends_on:
                  db: {condition: service_healthy}
                  migrate: {condition: service_completed_successfully}
            """);
        var p=ComposeReader.offline(file,null,Map.of());
        var doctor=new Doctor();
        var plan=new FixPlan(file,YamlDocument.read(file.path()),Map.of());
        doctor.analyze(p,p,p.plan(null),Map.of(
            "db",new Engine.Instance("id","running","unhealthy","",0),
            "migrate",new Engine.Instance("job","exited","","",0)),true,plan);
        var report=doctor.result(null,true,plan).report();
        assertEquals(List.of("api"),item(report,"runtime.unhealthy").affected());
        assertEquals("ok",item(report,"runtime.completed").severity());
        assertEquals(1,report.checks().stream().filter(c->c.severity().equals("error")).count());
    }

    @Test void hostProbeRechecksAvailablePortBeforeSaving() throws Exception {
        try (var socket=new ServerSocket(0)) {
            int busy=socket.getLocalPort();
            var file=write("services: {cache: {image: redis, ports: ['${CACHE_PORT:-"+busy+"}:6379']}}");
            var model=ComposeReader.offline(file,null,Map.of());
            var d=new Doctor();
            var plan=new FixPlan(file,YamlDocument.read(file.path()),Map.of());
            d.analyze(model,model,model.plan(null),Map.of(),false,plan);
            var result=d.result(null,false,plan);
            assertTrue(item(result.report(),"port.busy").fix().contains("CACHE_PORT="));
            int proposed=Integer.parseInt(result.report().changes().getFirst().split("=")[1]);
            assertNotEquals(busy,proposed);
            var port=model.service("cache").ports().getFirst();
            assertTrue(Ports.available(port,proposed));
            try(var taken=new ServerSocket(proposed)) {
                assertThrows(Problem.class,()->result.apply(()->true));
                assertFalse(Files.exists(dir.resolve(".env")));
            }
            assertTrue(result.apply(()->true));
            assertEquals("CACHE_PORT="+proposed,Files.readString(dir.resolve(".env")).strip());
            assertTrue(Ports.check(ComposeReader.offline(file,null,Map.of()),List.of("cache"),Set.of()).isEmpty());
        }
    }
}
