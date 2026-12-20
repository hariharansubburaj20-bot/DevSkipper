package dev.devskipper;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

record ProjectFile(List<Path> files, List<String> profiles) {
    private static final List<String> NAMES = List.of(
            "compose.yaml", "compose.yml", "docker-compose.yaml", "docker-compose.yml");

    ProjectFile {
        files = List.copyOf(files);
        profiles = List.copyOf(profiles);
        if (files.isEmpty()) throw new Problem("Choose a Compose file.");
        for (String profile : profiles) {
            if (!profile.matches("[a-zA-Z0-9][a-zA-Z0-9_.-]*"))
                throw new Problem("Invalid profile. Repeat --profile for each name.");
        }
        if (new HashSet<>(files).size() != files.size()) throw new Problem("Duplicate Compose file.");
        for (Path file : files) {
            if (file.toString().contains(",") || file.toString().matches("(?s).*[\\r\\n].*"))
                throw new Problem("Compose file paths cannot contain commas or line breaks.");
        }
    }

    ProjectFile(Path path) { this(List.of(path), List.of()); }
    Path path() { return files.getFirst(); }
    Path root() { return path().getParent(); }
    boolean needsCompose() { return files.size() > 1; }

    static ProjectFile find(Path directory, Path explicit) throws IOException {
        return select(directory, explicit == null ? List.of() : List.of(explicit), List.of());
    }

    static ProjectFile select(Path directory, List<Path> selected, List<String> profiles) throws IOException {
        Path base = directory.toAbsolutePath().normalize();
        if (!Files.isDirectory(base)) throw new Problem("Project directory not found. Check -C.");
        List<Path> paths = new ArrayList<>();
        if (!selected.isEmpty()) {
            for (Path explicit : selected) {
                Path file = base.resolve(explicit);
                if (!Files.isRegularFile(file)) throw new Problem("Compose file not found. Check -f.");
                paths.add(file.toRealPath());
            }
            return new ProjectFile(paths, profiles);
        }
        for (Path dir = base; dir != null; dir = dir.getParent()) {
            for (String name : NAMES) {
                Path file = dir.resolve(name);
                if (!Files.isRegularFile(file)) continue;
                paths.add(file.toRealPath());
                for (String candidate : NAMES) {
                    Path override = dir.resolve(candidate.replace(".", ".override."));
                    if (Files.isRegularFile(override)) {
                        paths.add(override.toRealPath());
                        break;
                    }
                }
                return new ProjectFile(paths, profiles);
            }
        }
        throw new Problem("No Compose file found here or in parent directories. Use -f path/to/compose.yaml.");
    }

    boolean matchesFiles(String label) {
        if (label == null) return false;
        String[] items = label.split(",", -1);
        if (items.length != files.size()) return false;
        try {
            for (int i=0; i<items.length; i++) {
                if (!Path.of(items[i]).toAbsolutePath().normalize().equals(files.get(i))) return false;
            }
        } catch (InvalidPathException ignored) { return false; }
        return true;
    }

    String defaultName() {
        return root().getFileName().toString().toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9_-]", "").replaceFirst("^[-_]+", "");
    }
}
