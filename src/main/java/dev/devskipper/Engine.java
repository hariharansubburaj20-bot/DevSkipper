package dev.devskipper;

import java.util.*;

interface Engine {
    record Instance(String id, String state, String health, String startedAt, long exitCode) {
        boolean active() { return Set.of("running","restarting","paused").contains(state); }
        boolean sameRun(Instance other) {
            return other != null && id.equals(other.id) && startedAt != null && startedAt.equals(other.startedAt);
        }
    }

    Map<String,Instance> snapshot();
    Instance inspect(String id);
    Instance create(String service);
    void start(String id);
    void stop(String id);
}
