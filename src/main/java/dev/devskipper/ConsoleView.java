package dev.devskipper;

import java.io.PrintWriter;
import java.util.*;
import java.util.stream.Collectors;
import static dev.devskipper.Project.Service;

final class ConsoleView {
    private final PrintWriter out;
    private final boolean color;

    ConsoleView(PrintWriter out, boolean color) {
        this.out = out;
        this.color = color;
    }

    private String style(String code, String value) {
        return color ? "\033[" + code + "m" + value + "\033[0m" : value;
    }

    static String safe(String s) { return s.replaceAll("[\\p{Cc}\\p{Cf}&&[^\\n]]", ""); }
    void line(String text) { out.println(safe(text)); out.flush(); }

    void header(ProjectFile file, Project project, String label) {
        out.println();
        out.println("  " + style("1;36", "DevSkipper") + "  " + style("1", safe(project.name()))
                + "  /  " + safe(String.join(" + ", file.files().stream().map(p -> p.getFileName().toString()).toList())) + "  /  " + label);
        out.println();
        for (String notice : project.notices()) line("  Note  " + notice);
    }

    void table(List<List<String>> rows) {
        int[] widths = new int[rows.getFirst().size()];
        for (var row : rows) {
            for (int i = 0; i < row.size(); i++) widths[i] = Math.max(widths[i], row.get(i).length());
        }
        for (int r = 0; r < rows.size(); r++) {
            var row = rows.get(r);
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < row.size(); i++) {
                String value = safe(row.get(i));
                String tone = r == 0 ? "1;36" : switch(value) {
                    case "healthy", "running" -> "32";
                    case "unhealthy", "dead", "exited" -> "31";
                    case "starting", "restarting", "paused" -> "33";
                    default -> i == 0 ? "1" : "";
                };
                text.append("  ").append(tone.isEmpty() ? value : style(tone, value));
                if (i < row.size()-1) text.append(" ".repeat(Math.max(0, widths[i] - value.length())));
            }
            out.println(text);
        }
        out.println();
    }

    private String join(Collection<?> values) {
        return values.isEmpty() ? "-" : values.stream().map(Object::toString).collect(Collectors.joining(", "));
    }

    void summary(Project p, List<String> order, boolean detailed) {
        var rows = new ArrayList<List<String>>();
        rows.add(List.of("SERVICE", "TYPE", "HOST->CONTAINER", "DEPENDS ON", "CHECK"));
        for (Service s : p.services().values()) {
            rows.add(List.of(s.name(), s.kind(), join(s.ports()), join(s.dependencies().keySet()), s.healthcheck() ? "yes" : "-"));
        }
        table(rows);
        line("  Start order   " + String.join(" -> ", order));
        if (detailed) {
            for (Service s : p.services().values()) {
                line("\n  " + s.name() + "  /  " + (s.image().isBlank() ? "local build" : s.image()));
                if (!s.container().isBlank()) line("    Container    " + s.container());
                keys(s.environment());
                line("    Networks     " + join(s.networks()));
                line("    Mounts       " + join(s.mounts()));
                if (!s.profiles().isEmpty()) line("    Profiles     " + join(s.profiles()));
                if (s.actuator()) line("    Actuator     dependency found, check /actuator/health");
            }
        }
        line("\n  Next  devskipper plan " + order.getLast());
    }

    private void keys(List<String> values) {
        String prefix = "    Env keys     ";
        StringBuilder row = new StringBuilder(prefix);
        for (String value : values) {
            if (row.length() > prefix.length() && row.length() + value.length() > 90) {
                line(row.toString());
                row = new StringBuilder(" ".repeat(prefix.length()));
            }
            if (row.length() > prefix.length()) row.append(", ");
            row.append(value);
        }
        line(values.isEmpty() ? prefix + "-" : row.toString());
    }

    void plan(Project project, List<String> order) {
        var jobs = project.jobs(order);
        var rows = new ArrayList<List<String>>();
        rows.add(List.of("STEP", "SERVICE", "WAIT FOR", "NEEDS"));
        for (String name : order) {
            Service s = project.service(name);
            boolean required = order.stream().anyMatch(k -> "service_healthy".equals(project.service(k).dependencies().get(name)));
            String wait = jobs.contains(name) ? "exit code 0" : s.healthcheck() || required ? "healthy" : "running*";
            rows.add(List.of(String.valueOf(rows.size()), name, wait, join(s.dependencies().keySet())));
        }
        table(rows);
        if (rows.stream().anyMatch(r -> r.contains("running*")))
            line("  * Image health checks are used when available. Running alone cannot confirm readiness.");
        line("  Preview only. No Docker changes.");
    }

    void status(Project p, Map<String,Engine.Instance> current, Map<String,Engine.Instance> owned, List<String> keys) {
        var rows = new ArrayList<List<String>>();
        rows.add(List.of("SERVICE", "STATE", "HEALTH", "EXIT", "OWNER", "HOST->CONTAINER"));
        for (String name : keys) {
            var item = current.get(name);
            String state = item == null ? "absent" : item.state();
            String health = item == null || !item.active() || item.health().isBlank() ? "-" : item.health();
            String owner = item == null || !item.active() ? "-" : item.sameRun(owned.get(name)) ? "DevSkipper" : "external";
            rows.add(List.of(name, state, health, state.equals("exited") ? String.valueOf(item.exitCode()) : "-",
                    owner, join(p.service(name).ports())));
        }
        table(rows);
    }

    int problems(List<String> issues) {
        if (issues.isEmpty()) return 0;
        out.println();
        for (String issue : issues) out.println("  " + style("1;33","!") + "  " + safe(issue));
        return 1;
    }
}
