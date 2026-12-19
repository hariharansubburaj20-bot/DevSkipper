package dev.devskipper;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.*;
import java.util.*;
import static dev.devskipper.Project.Port;

final class Ports {
    private Ports() {}

    static List<Port> parse(JsonNode entries, Environment env, Set<String> issues) {
        List<Port> result = new ArrayList<>();
        if (!entries.isMissingNode() && !entries.isArray()) issues.add("Use a list for ports.");
        for (JsonNode item : entries) {
            String address = "", published = "", target, protocol;
            if (item.isObject()) {
                address = value(item.path("host_ip").asText(""), env, issues);
                published = value(item.path("published").asText(""), env, issues);
                target = value(item.path("target").asText(""), env, issues);
                protocol = item.path("protocol").asText("tcp");
            } else {
                String[] split = value(item.asText(), env, issues).split("/", 2);
                protocol = split.length > 1 ? split[1] : "tcp";
                String[] parts = split[0].split(":(?![^\\[]*\\])", -1);
                if (parts.length > 3) { issues.add("Use [host_ip:]published:target for ports."); continue; }
                target = parts[parts.length-1];
                if (parts.length >= 2) published = parts[parts.length-2];
                if (parts.length == 3) address = parts[0];
            }
            if (!range(target) || !(published.isEmpty() || published.equals("0") || range(published))
                    || !Set.of("tcp", "udp", "sctp").contains(protocol)
                    || !validAddress(address)) {
                issues.add("Invalid port. Use a numeric port from 1 to 65535 and a valid host IP.");
                continue;
            }
            result.add(new Port(address, published, target, protocol));
        }
        return List.copyOf(result);
    }

    private static String value(String value, Environment env, Set<String> issues) {
        return env == null ? value : env.expand(value, issues);
    }

    private static boolean range(String value) {
        if (!value.matches("\\d{1,5}(-\\d{1,5})?")) return false;
        String[] bounds = value.split("-");
        int first = Integer.parseInt(bounds[0]), last = Integer.parseInt(bounds[bounds.length-1]);
        return first > 0 && last <= 65535 && first <= last;
    }

    private static boolean validAddress(String address) {
        if (address.isEmpty()) return true;
        if (!address.matches("(?:\\d{1,3}\\.){3}\\d{1,3}") &&
                !(address.contains(":") && address.matches("[0-9a-fA-F.:\\[\\]]+"))) return false;
        try { InetAddress.getByName(address); return true; }
        catch (UnknownHostException e) { return false; }
    }

    static List<String> check(Project project, List<String> plan, Set<String> running) {
        List<String> issues = new ArrayList<>();
        Map<Port, String> planned = new LinkedHashMap<>();
        for (String name : plan) {
            for (Port p : project.service(name).ports()) {
                if (p.published().isEmpty() || p.published().equals("0") || p.published().contains("-")) continue;
                String label = name + " • Port " + p.published() + "/" + p.protocol();
                for (var entry : planned.entrySet()) {
                    Port other = entry.getKey();
                    if (other.published().equals(p.published()) && other.protocol().equals(p.protocol())
                            && (wildcard(p) || wildcard(other) || p.address().equals(other.address()))) {
                        issues.add(label + " also published by " + entry.getValue() + ". Change one host port.");
                    }
                }
                planned.put(p, name);
                if (running.contains(name) || p.protocol().equals("sctp")) continue;
                try {
                    int port = Integer.parseInt(p.published());
                    InetSocketAddress socket = wildcard(p) ? new InetSocketAddress(port)
                            : new InetSocketAddress(InetAddress.getByName(p.address()), port);
                    if ("udp".equals(p.protocol())) {
                        try (var udp = new DatagramSocket(null)) { udp.setReuseAddress(false); udp.bind(socket); }
                    } else {
                        try (var tcp = new ServerSocket()) { tcp.setReuseAddress(false); tcp.bind(socket); }
                    }
                } catch (IOException ex) {
                    issues.add(label + " is in use or unavailable. Check the listener or change the host binding.");
                }
            }
        }
        return issues;
    }

    private static boolean wildcard(Port p) {
        return Set.of("", "0.0.0.0", "::", "[::]").contains(p.address());
    }
}
