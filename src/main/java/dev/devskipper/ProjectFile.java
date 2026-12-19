package dev.devskipper;

import java.io.IOException;
import java.nio.file.*;
import java.util.List;

record ProjectFile(Path path) {
    private static final List<String> NAMES = List.of(
            "compose.yaml", "compose.yml", "docker-compose.yaml", "docker-compose.yml");

    static ProjectFile find(Path directory, Path explicit) throws IOException {
        Path base = directory.toAbsolutePath().normalize();
        if (!Files.isDirectory(base)) throw new Problem("Project directory not found. Check -C.");
        if (explicit != null) {
            Path file = base.resolve(explicit);
            if (!Files.isRegularFile(file)) throw new Problem("Compose file not found. Check -f.");
            return new ProjectFile(file.toRealPath());
        }
        for (Path dir = base; dir != null; dir = dir.getParent()) {
            for (String name : NAMES) {
                Path file = dir.resolve(name);
                if (Files.isRegularFile(file)) return new ProjectFile(file.toRealPath());
            }
        }
        throw new Problem("No Compose file found here or in parent directories. Use -f path/to/compose.yaml.");
    }

    Path root() { return path.getParent(); }

    boolean hasOverride() {
        return NAMES.stream().anyMatch(name -> Files.exists(root().resolve(name.replace(".", ".override."))));
    }

    String defaultName() {
        return root().getFileName().toString().toLowerCase(java.util.Locale.ROOT)
                .replaceAll("[^a-z0-9_-]", "").replaceFirst("^[-_]+", "");
    }
}
