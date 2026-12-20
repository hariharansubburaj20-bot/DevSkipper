package dev.devskipper;

import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class CloudSyncTest {
    @TempDir Path dir;

    @Test void onlySelectedFieldsLeaveTheProject() throws Exception {
        var p = Files.writeString(dir.resolve("compose.yaml"), """
            services:
              db:
                image: private.example/secret-name/postgres:16.3-alpine
                container_name: secret-container
                ports: ["127.0.0.1:15432:5432"]
                environment: {TOKEN: secret-value}
                healthcheck: {test: ["CMD", "secret-command"]}
              api:
                image: nginx
                depends_on: [db]
                environment: [MISSING_KEY]
            """);
        var model = ComposeReader.offline(new ProjectFile(p),"demo",Map.of());
        var state = new Engine.Instance("private-id","running","healthy","start",0);
        var capture = CloudSync.metadata(model,Map.of("db",state));
        var node = capture.services().getFirst();
        assertEquals("PostgreSQL",node.kind());
        assertEquals("16.3",node.version());
        assertEquals("healthy",node.state());
        assertEquals(List.of("15432:5432"),node.ports());
        assertTrue(node.check());
        assertEquals(List.of("db"),capture.services().getLast().deps());
        assertEquals(1,capture.services().getLast().missing());
        var json=YamlDocument.JSON.writeValueAsString(capture);
        for(String value : List.of("private","secret","TOKEN","MISSING_KEY","127.0.0.1","compose.yaml"))
            assertFalse(json.contains(value),value);
    }

    @Test void onlySendToAnExplicitOriginWithoutCredentials() {
        for (String url : List.of("http://example.org","https://x:y@host","http://localhost.evil.test",
                "https://example.org/upload","https://example.org?key=secret","ftp://127.0.0.1","not a URL"))
            assertThrows(Problem.class,()->CloudSync.endpoint(url));
        assertEquals("https://example.org/api/ingest",CloudSync.endpoint("https://example.org/").toString());
    }

    @Test void staleHeartbeatResendsAndRevocationStopsWithoutRetry() throws Exception {
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var count=new AtomicInteger();
        var received=new java.util.concurrent.CopyOnWriteArrayList<String>();
        var id=UUID.randomUUID().toString();
        server.createContext("/api/ingest", exchange -> {
            try (exchange) {
                received.add(exchange.getRequestHeaders().getFirst("Authorization")+" "+
                        new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8));
                var code=switch(count.incrementAndGet()) { case 1 -> 409; case 2 -> 200; default -> 401; };
                byte[] bytes=("{\"snapshot\":\""+id+"\"}").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(code,bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        var uri=CloudSync.endpoint("http://127.0.0.1:"+server.getAddress().getPort());
        var data=new CloudSync.Capture(List.of());
        try (var client=HttpClient.newHttpClient()) {
            assertEquals(id,CloudSync.send(client,uri,"test-key",data,"previous",true));
            assertEquals("Bearer test-key {\"heartbeat\":\"previous\"}",received.getFirst());
            assertEquals("Bearer test-key {\"services\":[]}",received.getLast());
            var error=assertThrows(Problem.class,()->CloudSync.send(client,uri,"test-key",data,null,true));
            assertFalse(error.getMessage().contains("test-key"));
            assertEquals(3,count.get());
        } finally { server.stop(0); }
    }
}
