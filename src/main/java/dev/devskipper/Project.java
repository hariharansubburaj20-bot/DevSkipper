package dev.devskipper;

import java.util.*;

record Project(String name, Map<String, Service> services, List<String> notices) {
    record Service(String name, String kind, String image, String container, List<Port> ports,
                   Map<String, String> dependencies, List<String> environment, List<String> networks,
                   List<String> mounts, boolean healthcheck, List<String> profiles, boolean actuator,
                   List<String> issues) {}

    record Port(String address, String published, String target, String protocol) {
        @Override public String toString() {
            String host = address.isEmpty() ? "" : address + ":";
            return host + (published.isEmpty() ? "*" : published) + "->" + target
                    + (protocol.equals("tcp") ? "" : "/" + protocol);
        }
    }

    Service service(String key) {
        Service s = services.get(key);
        if (s == null) throw new Problem("Unknown service '" + key + "'. Choose from " + String.join(", ", services.keySet()) + ".");
        return s;
    }

    // Compose serializes mappings in sorted order. Preserve the user's ordering for independent siblings.
    Project inDeclarationOrder(Project source) {
        Map<String,Service> ordered = new LinkedHashMap<>();
        if (!source.services.keySet().equals(services.keySet()))
            throw new Problem("Compose resolved a different service list. Check the file and its profiles.");
        for (var original : source.services.values()) {
            Service s = service(original.name);
            if (!s.dependencies.keySet().equals(original.dependencies.keySet()))
                throw new Problem("Compose resolved different dependencies for " + s.name + ". Review depends_on.");
            Map<String,String> deps = new LinkedHashMap<>();
            original.dependencies.keySet().forEach(k -> deps.put(k, s.dependencies.get(k)));
            ordered.put(s.name, new Service(s.name, s.kind, s.image, s.container, s.ports,
                    deps, s.environment, s.networks, s.mounts, s.healthcheck, s.profiles, s.actuator, s.issues));
        }
        return new Project(name, ordered, notices);
    }

    /** Postorder gives a stable dependency-first sequence and includes each shared node once. */
    List<String> plan(String target) {
        var done = new LinkedHashSet<String>();
        var path = new LinkedHashSet<String>();
        if (target == null) services.keySet().forEach(key -> visit(key, done, path));
        else visit(target, done, path);
        return List.copyOf(done);
    }

    private void visit(String key, Set<String> done, Set<String> path) {
        if (done.contains(key)) return;
        if (!path.add(key)) throw new Problem("Circular dependency: " + String.join(" -> ", path) + " -> " + key + ".");
        if (path.size() > 256) throw new Problem("Dependency chain exceeds 256 services.");
        for (String dep : service(key).dependencies.keySet()) {
            if (!services.containsKey(dep)) throw new Problem(key + " requires undefined service '" + dep + "'. Check depends_on.");
            visit(dep, done, path);
        }
        path.remove(key);
        done.add(key);
    }

    Set<String> jobs(List<String> plan) {
        Set<String> jobs = new HashSet<>();
        for (String name : plan) {
            service(name).dependencies.forEach((key, condition) -> {
                if (condition.equals("service_completed_successfully")) jobs.add(key);
            });
        }
        return jobs;
    }

    List<String> issues(List<String> plan) {
        var problems = new ArrayList<String>();
        for (String key : plan) {
            for (String issue : service(key).issues) problems.add(key + " • " + issue);
        }
        return problems;
    }
}
