package dev.devskipper;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.*;
import java.util.List;

record SpringProbe(boolean boot, boolean actuator) {
    private static final SpringProbe NONE = new SpringProbe(false, false);

    static SpringProbe detect(Path root, String name, JsonNode service) {
        JsonNode build = service.path("build");
        String context = build.isTextual() ? build.asText() : build.path("context").asText(name);
        try {
            // Windows temporary directories can use a short alias. Compare both paths in real form.
            root = root.toRealPath();
            Path dir = root.resolve(context).normalize();
            if (!dir.startsWith(root) || !Files.isDirectory(dir)) return NONE;
            for (String file : List.of("pom.xml", "build.gradle", "build.gradle.kts")) {
                Path manifest = dir.resolve(file);
                if (!Files.isRegularFile(manifest) || !manifest.toRealPath().startsWith(root)
                        || Files.size(manifest) > 500_000) continue;
                String text = Files.readString(manifest);
                if (text.contains("org.springframework.boot") || text.contains("spring-boot-starter")) {
                    return new SpringProbe(true, text.contains("spring-boot-starter-actuator"));
                }
            }
        } catch (IOException | InvalidPathException ignored) {
            // Framework hints never prevent inspection of a Compose service.
        }
        return NONE;
    }

    String kind(String image, String name, boolean built) {
        if (boot) return "Spring Boot";
        String family = image.substring(image.lastIndexOf('/') + 1).split("[:@]", 2)[0].toLowerCase(java.util.Locale.ROOT);
        if (family.isEmpty()) family = name;
        if (family.matches("(cp-)?kafka(-native|-k[0-9]+)?")) return "Kafka";
        return switch (family) {
            case "postgres", "postgresql", "postgis" -> "PostgreSQL";
            case "redis", "valkey", "redis-stack" -> "Redis";
            case "mongo", "mongodb" -> "MongoDB";
            case "mysql", "mariadb" -> "MySQL";
            case "zookeeper", "cp-zookeeper" -> "ZooKeeper";
            case "node" -> "Node.js";
            case "nginx" -> "Nginx";
            case "python" -> "Python";
            case "grafana" -> "Grafana";
            case "rabbitmq" -> "RabbitMQ";
            default -> built ? "Application" : "Container";
        };
    }
}
