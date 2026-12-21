package dev.devskipper;

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import com.fasterxml.jackson.databind.*;
import static dev.devskipper.YamlDocument.JSON;

final class Comparison {
    private static final int MAX=1_000_000;
    private static final String NAME="[A-Za-z0-9_][A-Za-z0-9_.-]{0,99}";
    private static final Set<String> KINDS=Set.of("Spring Boot","PostgreSQL","Kafka","Redis","MongoDB",
            "MySQL","ZooKeeper","RabbitMQ","Application","Container","Nginx","Node.js","Python","Docker","Grafana");
    record Difference(String service,String field,String baseline,String local,String priority,String guidance) {}
    record Result(int comparedServices, List<Difference> differences, List<String> unknown) {
        void print(ConsoleView out) {
            out.line("\n  DevSkipper  /  Compare  /  "+comparedServices+" services");
            if (!differences.isEmpty()) {
                List<List<String>> rows=new ArrayList<>();
                rows.add(List.of("PRIORITY","SERVICE","FIELD","BASELINE","LOCAL"));
                for (var d:differences) rows.add(List.of(d.priority,d.service,d.field,d.baseline,d.local));
                out.table(rows);
                for (var d:differences) out.line("  "+d.service+" / "+d.field+"  "+d.guidance);
            } else out.line("  No differences in comparable fields.");
            if (!unknown.isEmpty()) out.line("  Unverified  "+String.join(", ",unknown));
        }
    }

    static CloudSync.Capture read(Path path) throws IOException {
        if (!Files.isRegularFile(path) || Files.size(path)>MAX)
            throw new Problem("Choose a baseline JSON file under 1 MB. Export it from Compare or use sync --dry-run.");
        try(var in=Files.newInputStream(path)) { return parse(in.readNBytes(MAX+1)); }
    }

    static CloudSync.Capture fetch(String origin,String token) {
        URI url=CloudSync.endpoint(origin).resolve("/api/baseline");
        if (token==null || !token.matches("dbs_[A-Za-z0-9_-]{43}"))
            throw new Problem("Generate a read-only baseline key in Compare. Use DEVSKIPPER_BASELINE_KEY for automation.");
        try(var http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8))
                .followRedirects(HttpClient.Redirect.NEVER).build()) {
            var req=HttpRequest.newBuilder(url).GET().timeout(Duration.ofSeconds(20))
                    .header("Authorization","Bearer "+token).build();
            var response=http.send(req,HttpResponse.BodyHandlers.ofInputStream());
            try(var in=response.body()) {
                if (response.statusCode()!=200)
                    throw new Problem("Baseline unavailable (HTTP "+response.statusCode()+"). Check the pin, key and workspace access.");
                return parse(in.readNBytes(MAX+1));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); throw new Problem("Comparison interrupted.");
        } catch (IOException e) { throw new Problem("Could not read the team baseline. Check the server URL and connection."); }
    }

    static CloudSync.Capture parse(byte[] input) {
        try {
            if (input.length>MAX) throw invalid();
            var root=JSON.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(input);
            if (root==null || !root.isObject() || !root.path("services").isArray() ||
                    root.path("services").isEmpty() || root.path("services").size()>120) throw invalid();
            var versions=new LinkedHashMap<String,String>();
            if (root.has("versions")) {
                if (!root.get("versions").isObject()) throw invalid();
                for (var pair:root.get("versions").properties()) {
                    if (!Versions.FIELDS.contains(pair.getKey()) || !pair.getValue().isTextual() ||
                            !pair.getValue().asText().matches(Versions.NUMBER)) throw invalid();
                    versions.put(pair.getKey(),pair.getValue().asText());
                }
            }
            var nodes=new ArrayList<CloudSync.Node>();
            var names=new HashSet<String>();
            for (var n:root.get("services")) {
                if (!n.path("missing").isIntegralNumber() || !n.path("check").isBoolean()) throw invalid();
                var node=JSON.treeToValue(n,CloudSync.Node.class);
                if (node==null || !node.name().matches(NAME) || !names.add(node.name()) ||
                        !KINDS.contains(node.kind()) || !node.version().matches("(?:"+Versions.NUMBER+")?") ||
                        !Set.of("healthy","unhealthy","stopped","running","unknown","starting").contains(node.state()) ||
                        node.missing()<0 || node.missing()>1000 || node.deps().size()>100 ||
                        node.deps().stream().anyMatch(d->!d.matches(NAME)) || node.ports().size()>20 ||
                        node.ports().stream().anyMatch(p->!p.matches("(?:[0-9]{1,5}:)?[0-9]{1,5}(?:/udp|/sctp)?"))) throw invalid();
                nodes.add(node);
            }
            return new CloudSync.Capture(nodes,versions);
        } catch (IOException | NullPointerException | IllegalArgumentException e) {throw invalid();}
    }

    private static Problem invalid() {return new Problem("Invalid baseline. Use an exported DevSkipper snapshot or sync preview.");}

    private final List<Difference> changes=new ArrayList<>();
    private final List<String> unknown=new ArrayList<>();
    private void add(String name,String field,Object before,Object after,boolean urgent,String advice) {
        if (!before.equals(after)) changes.add(new Difference(name,field,
                before.toString().isEmpty()?"—":before.toString(),after.toString().isEmpty()?"—":after.toString(),
                urgent?"high":"review",advice));
    }
    private static String sorted(List<String> values) {return String.join(", ",values.stream().sorted().toList());}

    static Result compare(CloudSync.Capture baseline,CloudSync.Capture current) {
        var result=new Comparison();
        Map<String,CloudSync.Node> local=new TreeMap<>();
        current.services().forEach(n->local.put(n.name(),n));
        for (String field:Versions.FIELDS) {
            String ref=baseline.versions().get(field), here=current.versions().get(field);
            if (ref==null) continue;
            if (here==null) {result.unknown.add(field);continue;}
            boolean migration=field.equals("migration");
            result.add("project",migration?"Flyway files":field,ref,here,true,migration?
                    "Compare versioned SQL files in the checkout. Verify applied migrations separately.":
                    "Select the baseline toolchain, then run devskipper doctor --tools-only.");
        }
        int compared=0;
        for (var a:baseline.services()) {
            String name=a.name();
            var b=local.remove(name);
            if (b==null) {
                result.add(name,"Service","present","absent",true,"Check your branch, overlays and enabled profiles.");
                continue;
            }
            compared++;
            result.add(name,"Runtime",a.kind(),b.kind(),true,"Check the selected image or build context.");
            result.add(name,"Version",a.version(),b.version(),false,"Compare image tags and compatibility before changing the version.");
            result.add(name,"Ports",sorted(a.ports()),sorted(b.ports()),false,"Check client URLs and run devskipper doctor "+name+".");
            result.add(name,"Dependencies",sorted(a.deps()),sorted(b.deps()),true,"Review depends_on and run devskipper plan "+name+".");
            result.add(name,"Health check",a.check(),b.check(),a.check(),"Check the health probe and readiness conditions.");
            result.add(name,"Missing variables",a.missing(),b.missing(),b.missing()>a.missing(),
                    "Run devskipper doctor "+name+" locally to see variable names.");
            if (a.state().equals("unknown") || b.state().equals("unknown")) result.unknown.add(name+" health");
            else result.add(name,"State",a.state(),b.state(),Set.of("unhealthy","stopped").contains(b.state()),
                    "Review devskipper logs "+name+" --tail 50 before restarting.");
        }
        for (String name:local.keySet()) result.add(name,"Service","absent","present",false,"Review profiles and Compose overrides.");
        result.changes.sort(Comparator.comparing(Difference::priority).thenComparing(Difference::service));
        return new Result(compared,List.copyOf(result.changes),List.copyOf(result.unknown));
    }
}
