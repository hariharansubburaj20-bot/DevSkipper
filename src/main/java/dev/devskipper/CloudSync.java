package dev.devskipper;

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;
import static dev.devskipper.YamlDocument.JSON;

/** Outbound, opt-in metadata sync. Never serialize a Project or an Engine.Instance here. */
final class CloudSync {
    private static final Pattern VERSION = Pattern.compile(":([0-9]{1,5}(?:\\.[0-9]{1,5}){0,3})(?:-|$)");
    private static final Pattern SERVICE = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]{0,99}");
    private static final long HEARTBEAT = Duration.ofMinutes(5).toNanos();

    record Node(String name, String kind, String version, List<String> ports, List<String> deps,
                boolean check, String state, long missing) {}
    record Capture(List<Node> services,
                   @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
                   Map<String,String> versions) {
        Capture(List<Node> services) { this(services,Map.of()); }
        Capture withVersions(Map<String,String> details) { return new Capture(services,details); }
    }
    interface Reader { Capture snapshot() throws IOException; }

    static Capture metadata(Project p, Map<String,Engine.Instance> status) {
        if (p.services().size()>120) throw new Problem("Sync supports up to 120 services.");
        var nodes = new ArrayList<Node>();
        for (var s : p.services().values()) {
            if (!SERVICE.matcher(s.name()).matches() || s.dependencies().size()>100 ||
                    s.dependencies().keySet().stream().anyMatch(d -> !SERVICE.matcher(d).matches()))
                throw new Problem("Check the number, length and format of service and dependency names.");
            var version = VERSION.matcher(s.image());
            List<String> ports = new ArrayList<>();
            for (var port : s.ports()) {
                if (port.published().contains("-") || port.target().contains("-")) continue;
                String host = port.published().isEmpty() || port.published().equals("0") ? "" : port.published()+":";
                ports.add(host + port.target() + (port.protocol().equals("tcp") ? "" : "/"+port.protocol()));
            }
            if (ports.size()>20) throw new Problem("Sync supports up to 20 individual ports per service.");
            long missing = s.issues().stream().filter(i->i.startsWith("Set ") && i.endsWith(" in .env or your shell.")).count();
            nodes.add(new Node(s.name(), s.kind(), version.find() ? version.group(1) : "", List.copyOf(ports),
                    List.copyOf(s.dependencies().keySet()), s.healthcheck(), state(status.get(s.name())), missing));
        }
        return new Capture(List.copyOf(nodes));
    }

    private static String state(Engine.Instance instance) {
        if (instance == null) return "unknown";
        return switch (instance.state()) {
            case "running" -> switch (Objects.toString(instance.health(),"")) {
                case "healthy", "unhealthy", "starting" -> instance.health();
                default -> "running";
            };
            case "restarting" -> "starting";
            case "exited", "dead", "paused" -> "stopped";
            default -> "unknown";
        };
    }

    static URI endpoint(String origin) {
        try {
            var uri = URI.create(origin);
            boolean local = "127.0.0.1".equals(uri.getHost()) || "localhost".equalsIgnoreCase(uri.getHost());
            if (uri.getHost()!=null && uri.getUserInfo()==null && uri.getRawQuery()==null &&
                    uri.getRawFragment()==null && ("".equals(uri.getPath()) || "/".equals(uri.getPath())) &&
                    (uri.getScheme().equalsIgnoreCase("https") || (local && uri.getScheme().equalsIgnoreCase("http"))))
                return uri.resolve("/api/ingest");
        } catch (IllegalArgumentException | NullPointerException ignored) {}
        throw new Problem("Supply an HTTPS origin without credentials, paths or query strings. HTTP is local only.");
    }

    static void run(Reader reader, String origin, boolean preview, boolean watch, boolean yes,
                    PrintWriter out) throws IOException {
        URI uri = endpoint(origin);
        Capture current = reader.snapshot();
        out.println(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(current));
        out.flush();
        if (preview) return;
        var console = System.console();
        if (!yes) {
            if (console==null) throw new Problem("Use --dry-run to review the fields, then --yes to approve sync.");
            String answer = console.readLine("Send this metadata%s to %s? [y/N] ",
                    watch ? " and subsequent changes until stopped" : "", uri);
            if (!"y".equalsIgnoreCase(answer)) return;
        }
        String token = System.getenv("DEVSKIPPER_SYNC_KEY");
        if ((token==null || token.isBlank()) && console!=null && !yes) {
            char[] value = console.readPassword("Project sync key (hidden): ");
            if (value!=null) {
                token = new String(value).strip();
                Arrays.fill(value, '\0');
            }
        }
        if (token==null || !token.matches("ds_[A-Za-z0-9_-]{43}"))
            throw new Problem("Generate a sync key in the workspace. For automation set DEVSKIPPER_SYNC_KEY.");
        try (var client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(8)).build()) {
            Capture previous = null;
            String snapshot = null;
            long last = 0;
            do {
                boolean same = current.equals(previous);
                if (!same || System.nanoTime()-last>=HEARTBEAT) {
                    String ack = send(client, uri, token, current, same ? snapshot : null, watch);
                    out.println((ack.equals(snapshot) ? "Checked in" : "Snapshot saved") + " at " + Instant.now());
                    out.flush();
                    previous = current;
                    snapshot = ack;
                    last = System.nanoTime();
                }
                if (!watch) break;
                Thread.sleep(Duration.ofSeconds(30));
                current = reader.snapshot();
            } while (true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Problem("Sync interrupted.");
        }
    }

    static String send(HttpClient client, URI endpoint, String token, Capture capture, String heartbeat,
                       boolean watch) throws IOException, InterruptedException {
        int attempt=0;
        while (true) {
            byte[] payload = JSON.writeValueAsBytes(heartbeat==null ? capture : Map.of("heartbeat",heartbeat));
            if (payload.length>262144) throw new Problem("Project metadata exceeds 256 KiB.");
            var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(20))
                    .header("Authorization","Bearer "+token).header("Content-Type","application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(payload)).build();
            int code=0;
            try {
                var response = client.send(request,HttpResponse.BodyHandlers.ofInputStream());
                code = response.statusCode();
                try (var in = response.body()) {
                    if (code==200) {
                        var data = JSON.readTree(in.readNBytes(2049));
                        var ack = data==null ? "" : data.path("snapshot").asText("");
                        if (!ack.matches("[0-9a-f-]{36}")) throw new Problem("Invalid snapshot acknowledgement.");
                        return ack;
                    }
                }
            } catch (IOException ignored) {
                if (!watch || attempt>=4) throw new Problem("Sync unavailable. Check the server URL and connection.");
            }
            if (code==409 && heartbeat!=null) { heartbeat=null; continue; }
            if (code==401 || code==403) throw new Problem("Sync denied. Check your key, expiry and workspace permissions.");
            if (!watch || (code!=0 && code!=429 && code<500) || attempt>=4)
                throw new Problem("Sync failed (HTTP "+code+"). Check the project and server version.");
            long delay=code==429 ? 60 : (2L << attempt);
            System.err.println("Sync interrupted. Retrying in "+delay+"s.");
            Thread.sleep(Duration.ofSeconds(delay));
            attempt++;
        }
    }
}
