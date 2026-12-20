package dev.devskipper;

import java.io.IOException;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static java.nio.file.StandardOpenOption.*;

/** Local ownership records live outside the checkout. A Compose file cannot supply these records. */
final class WorkflowStore implements AutoCloseable {
    record State(Map<String,List<String>> workflows, Map<String,Engine.Instance> owned) {
        State() { this(new LinkedHashMap<>(), new LinkedHashMap<>()); }
    }

    private final FileChannel lockChannel;
    private final Path path;
    final State state;

    private static Path home() { return Path.of(System.getProperty("user.home"), ".devskipper", "workflows"); }

    private static String key(ProjectFile source, String name, String endpoint) {
        String scope = endpoint + "\n" + String.join("\n", source.files().stream().map(Path::toString).toList()) + "\n" + name;
        return UUID.nameUUIDFromBytes(scope.getBytes(StandardCharsets.UTF_8)).toString();
    }

    static WorkflowStore open(ProjectFile source, String name, String endpoint) throws IOException {
        return new WorkflowStore(home(), key(source, name, endpoint));
    }

    // Atomic file replacement allows status to read a snapshot during a long startup.
    static State snapshot(ProjectFile source, String name, String endpoint) throws IOException {
        return load(home().resolve(key(source,name,endpoint) + ".json"));
    }

    private static State load(Path path) throws IOException {
        State state = Files.exists(path) ? YamlDocument.JSON.readValue(path.toFile(), State.class) : new State();
        if (state == null || state.owned() == null || state.workflows() == null)
            throw new Problem("Invalid workflow state. Check the files in ~/.devskipper/workflows.");
        return state;
    }

    WorkflowStore(Path home, String id) throws IOException {
        Files.createDirectories(home);
        path = home.resolve(id + ".json");
        lockChannel = FileChannel.open(home.resolve(id + ".lock"), CREATE, WRITE);
        try {
            if (lockChannel.tryLock() == null) throw busy();
            state = load(path);
        } catch (IOException | RuntimeException e) {
            close();
            if (e instanceof OverlappingFileLockException) throw busy();
            throw e;
        }
    }

    private static Problem busy() { return new Problem("Another DevSkipper command is changing this project. Try again shortly."); }

    void save() {
        try {
            Path temp = Files.createTempFile(path.getParent(), "state-", ".tmp");
            try {
                YamlDocument.JSON.writeValue(temp.toFile(), state);
                try { Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
                catch (AtomicMoveNotSupportedException e) { Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING); }
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException e) {
            throw new Problem("Could not save workflow state. Check ~/.devskipper/workflows and inspect running containers.");
        }
    }

    @Override public void close() throws IOException { lockChannel.close(); }
}
