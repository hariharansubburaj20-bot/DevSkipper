package dev.devskipper;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Reads a small set of local manifests. Never runs a build, package script or project wrapper. */
final class Toolchains {
    private static final boolean WINDOWS = File.separatorChar=='\\';
    private static final List<String> FILES = List.of("pom.xml","build.gradle","build.gradle.kts",
            ".java-version","package.json",".nvmrc",".node-version","pyproject.toml",".python-version","requirements.txt");
    private static final String NUMBER = "[0-9]{1,4}(?:\\.[0-9]{1,5}){0,2}";
    private static final Pattern BOUND = Pattern.compile("(>=|<=|==|=|>|<)?\\s*v?("+NUMBER+")");
    private final Path root;
    private final Map<String,String> env;
    private final Doctor report;
    private final Map<String,String> versions = new HashMap<>();
    private final Set<Path> seen = new HashSet<>();

    Toolchains(Path root, Map<String,String> env, Doctor report) {
        this.root=root; this.env=env; this.report=report;
    }

    static boolean hasManifest(Path dir) {
        return FILES.stream().anyMatch(f->Files.isRegularFile(dir.resolve(f), LinkOption.NOFOLLOW_LINKS));
    }

    void inspect(JsonNode raw, List<String> names) {
        scan(root,"");
        for (String name : names) {
            JsonNode build=raw.path("services").path(name).path("build");
            String context=build.isTextual() ? build.asText() : build.path("context").asText(build.isObject() ? "." : name);
            if (context.contains("$") || context.contains("://") || context.startsWith("git@")) continue;
            try { scan(root.resolve(context).normalize(),name); }
            catch (InvalidPathException ignored) { /* ComposeReader reports invalid paths. */ }
        }
        if (seen.isEmpty()) report.add("tool.none","info","","No supported build manifests found",
                "Checked the project root and selected local service folders.","");
    }

    private void scan(Path path,String service) {
        if (!path.startsWith(root) || !Files.isDirectory(path)) return;
        try {
            path=path.toRealPath();
            if (!path.startsWith(root) || !hasManifest(path) || !seen.add(path)) return;
            var m = new HashMap<String,String>();
            for (String file: FILES) {
                Path p=path.resolve(file);
                if (!Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)) continue;
                if (Files.size(p)>500_000) {
                    report.add("tool.manifest","warning",service,"Large " + file,
                            "Skipped a manifest over 500 KB.","Review its version constraints manually.");
                    continue;
                }
                m.put(file,Files.readString(p).strip());
            }
            boolean maven=m.containsKey("pom.xml");
            boolean gradle=m.containsKey("build.gradle") || m.containsKey("build.gradle.kts");
            if (maven || gradle || m.containsKey(".java-version")) {
                var pom=m.getOrDefault("pom.xml","").replaceAll("(?s)<!--.*?-->","");
                var gradleFile=m.getOrDefault("build.gradle",m.getOrDefault("build.gradle.kts",""))
                        .replaceAll("(?m)//.*$","").replaceAll("(?s)/\\*.*?\\*/","");
                String minimum=first(pom,"<(?:maven\\.compiler\\.release|java\\.version|maven\\.compiler\\.source|release)>\\s*(?:1\\.)?(\\d{1,3})\\s*</");
                String pin=first(gradleFile,"JavaLanguageVersion\\.of\\(\\s*(\\d{1,3})\\s*\\)");
                if (minimum.isEmpty()) minimum=first(gradleFile,
                        "(?:sourceCompatibility|targetCompatibility)\\s*=?\\s*(?:JavaVersion\\.VERSION_|[\"']?)(?:1[_.])?(\\d{1,3})");
                if (m.containsKey(".java-version")) {
                    pin=first(m.get(".java-version"),"^(?:1\\.)?(\\d{1,3})(?:\\.[0-9.]+)?$");
                    if (pin.isEmpty()) unsupported(service,".java-version");
                }
                java(service,pin,minimum);
                if (maven) builder(path,service,"Maven","mvn","mvnw");
                if (gradle) builder(path,service,"Gradle","gradle","gradlew");
            }
            if (m.containsKey("package.json") || m.containsKey(".node-version") || m.containsKey(".nvmrc")) {
                String constraint="";
                if (m.containsKey("package.json")) {
                    try {constraint=YamlDocument.JSON.readTree(m.get("package.json")).path("engines").path("node").asText("");}
                    catch (IOException e) {unsupported(service,"package.json");}
                }
                runtime(service,"Node.js","node",m.getOrDefault(".node-version",m.getOrDefault(".nvmrc","")),constraint);
            }
            if (m.containsKey("pyproject.toml") || m.containsKey(".python-version") || m.containsKey("requirements.txt")) {
                String req=first(m.getOrDefault("pyproject.toml",""),"(?m)^\\s*requires-python\\s*=\\s*[\"']([^\"']+)[\"']");
                runtime(service,"Python","python",m.getOrDefault(".python-version",""),req);
            }
        } catch (IOException e) {
            report.add("tool.manifest","warning",service,"Unreadable build manifest",
                    "Some toolchain checks were skipped.","Check local file permissions and UTF-8 encoding.");
        }
    }

    private void builder(Path dir,String service,String title,String command,String wrapper) {
        boolean projectWrapper=Files.isRegularFile(dir.resolve(wrapper+(WINDOWS ? ".cmd" : "")))
                || (WINDOWS && Files.isRegularFile(dir.resolve(wrapper+".bat")));
        boolean available=projectWrapper || program(command)!=null;
        report.add("tool.builder",available?"ok":"warning",service,title+(available?" detected":" unavailable"),
                projectWrapper ? "Project wrapper found. It was not executed." :
                        available ? "Found on PATH." : "No local wrapper or PATH executable found.",
                available ? "" : "For builds outside Docker, install " + title + " or restore the project wrapper.");
    }

    private void java(String service,String pin,String minimum) {
        String home=env.getOrDefault("JAVA_HOME","");
        Path envDir=null;
        if (!home.isBlank()) {
            try {
                Path dir=Path.of(home);
                if (dir.isAbsolute() && Files.isRegularFile(dir.resolve("bin").resolve(executable("java"))))
                    envDir=dir.toRealPath();
            } catch (IOException | InvalidPathException ignored) {}
            if (envDir==null) report.add("tool.java_home","error",service,"JAVA_HOME is invalid",
                    "The current shell cannot find bin/java in JAVA_HOME. Maven may fail even when java is on PATH.",
                    "Set JAVA_HOME to the JDK root without bin or quotes. Open a new terminal, then run java -version and javac -version.");
        }
        Path binary=program("java");
        Path pathDir=binary!=null && binary.getParent()!=null ? binary.getParent().getParent() : null;
        Path selected=envDir!=null ? envDir : pathDir;
        if (selected==null) {
            report.add("tool.java_missing","error",service,"Local JDK not found",
                    "The CLI runtime does not provide a project compiler.",
                    "Install a JDK"+(!pin.isEmpty()?" "+pin:!minimum.isEmpty()?" "+minimum+" or newer":"")+
                            " and set JAVA_HOME to its root. Add its bin directory to PATH.");
            return;
        }
        String version=release(selected), pathVersion=release(pathDir);
        String source=envDir!=null ? "JAVA_HOME" : "PATH";
        if (!Files.isRegularFile(selected.resolve("bin").resolve(executable("javac"))))
            report.add("tool.javac","error",service,"JDK compiler missing","No javac beside java in "+source+".",
                    "Select a full JDK, then verify javac -version in a new terminal.");
        if (envDir!=null && !pathVersion.isEmpty() && !version.isEmpty() && !pathVersion.equals(version))
            report.add("tool.java_path","warning",service,"Java versions differ",
                    "JAVA_HOME uses Java "+version+". PATH uses Java "+pathVersion+".",
                    "Put the chosen JDK bin directory first on PATH, then restart your terminal and IDE.");
        if (envDir!=null && binary==null)
            report.add("tool.java_path","warning",service,"Java missing on PATH","JAVA_HOME is set.",
                    "Add the JDK bin directory to PATH, then reopen this terminal.");
        String req=pin.isEmpty() ? "" : pin;
        if (!minimum.isEmpty()) req=(req+" >="+minimum).strip();
        check(service,"Java",version,req,"Selected by "+source+".",
                "Select a compatible JDK in JAVA_HOME and PATH. Verify java -version and javac -version.");
    }

    String installed(String tool) {
        if (!tool.equals("java")) return versions.computeIfAbsent(tool, this::probe);
        try {
            String home=env.getOrDefault("JAVA_HOME","");
            if (!home.isBlank()) {
                Path path=Path.of(home);
                if (path.isAbsolute() && Files.isRegularFile(path.resolve("bin").resolve(executable("java"))))
                    return release(path);
                return "";
            }
            Path binary=program("java");
            return binary==null || binary.getParent()==null ? "" : release(binary.getParent().getParent());
        } catch (InvalidPathException e) { return ""; }
    }

    private String release(Path dir) {
        if (dir==null) return "";
        try {
            Path file=dir.resolve("release");
            if (Files.isRegularFile(file) && Files.size(file)<100_000)
                return first(Files.readString(file),"(?m)^JAVA_VERSION=\"(?:1\\.)?(\\d{1,3})(?:[.\"+-])");
        } catch (IOException ignored) {}
        return "";
    }

    private void runtime(String service,String name,String command,String pin,String constraint) {
        String version=versions.computeIfAbsent(command, k->probe(command));
        String fix="Select a compatible "+name+" installation on PATH and verify "+command+" --version.";
        if (version.isEmpty()) {
            report.add("tool.unavailable","warning",service,name+" version unavailable",
                    "No usable local version was detected for this project.",fix);
            return;
        }
        check(service,name,version,(pin+" "+constraint).strip(),"Found on PATH.",fix);
    }

    private void unsupported(String service,String name) {
        report.add("tool.constraint","warning",service,"Review "+name,
                "Could not interpret the version requirement safely.","Check the manifest or version manager manually.");
    }

    private void check(String service,String name,String actual,String req,String source,String fix) {
        if (actual.isEmpty()) {
            report.add("tool.unknown","warning",service,name+" version unverified",source,fix);
            return;
        }
        Boolean match=accepts(req,actual);
        if (match==null) {
            report.add("tool.constraint","warning",service,name+" "+actual+" detected",
                    "The version constraint needs manual review.","Check the manifest before changing "+name+".");
            return;
        }
        report.add(match ? "tool.version" : "tool.mismatch",match?"ok":"error",service,
                match ? name+" "+actual+" detected" : name+" version mismatch",
                (req.isBlank() ? "" : "Required "+name+" "+req+". ")+"Installed "+name+" "+actual+". "+source,
                match ? "" : fix);
    }

    // Bare versions pin the specified components. Comparison bounds use zero-filled numeric versions.
    static Boolean accepts(String requirement,String actual) {
        if (requirement.isBlank()) return true;
        if (requirement.length()>96 || !actual.matches(NUMBER)) return null;
        boolean ok=true;
        for (String part:requirement.replaceAll("(?<=[<>=]) +(?=[v0-9])","").split("[ ,]+",-1)) {
            var m=BOUND.matcher(part);
            if (!m.matches()) return null;
            String[] have=actual.split("\\."), need=m.group(2).split("\\.");
            String op=Objects.toString(m.group(1),"");
            int cmp=0;
            for (int i=0; i<(op.isEmpty()?need.length:3) && cmp==0;i++)
                cmp=Integer.compare(i<have.length?Integer.parseInt(have[i]):0,
                        i<need.length?Integer.parseInt(need[i]):0);
            ok &= switch(op) {
                case ">=" -> cmp>=0;
                case ">" -> cmp>0;
                case "<=" -> cmp<=0;
                case "<" -> cmp<0;
                default -> cmp==0;
            };
        }
        return ok;
    }

    private String probe(String command) {
        boolean python=command.equals("python");
        Path binary=python && !WINDOWS ? program("python3") : null;
        if (binary==null) binary=program(command);
        if (binary==null && python && WINDOWS) binary=program("python3");
        if (binary==null) return "";
        Process child=null;
        try {
            var args=new ArrayList<>(List.of(binary.toString()));
            if (python) args.addAll(List.of("-I","-S"));
            args.add("--version");
            var pb=new ProcessBuilder(args).directory(binary.getParent().toFile()).redirectErrorStream(true);
            // In particular, don't inherit NODE_OPTIONS, PYTHONPATH, or sync credentials.
            pb.environment().clear();
            for (String key:List.of("SystemRoot","WINDIR","PATH","HOME","TEMP","TMP"))
                if (env.containsKey(key)) pb.environment().put(key,env.get(key));
            child=pb.start();
            child.getOutputStream().close();
            if (!child.waitFor(3,TimeUnit.SECONDS) || child.exitValue()!=0) return "";
            String output=new String(child.getInputStream().readNBytes(256),StandardCharsets.UTF_8).strip();
            return first(output,"^(?:v|Python )?("+NUMBER+")$");
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        catch (IOException ignored) {}
        finally { if (child!=null) child.destroyForcibly(); }
        return "";
    }

    private String executable(String cmd) { return WINDOWS ? cmd+".exe" : cmd; }

    private Path program(String name) {
        List<String> choices=WINDOWS && Set.of("mvn","gradle").contains(name)
                ? List.of(name+".cmd",name+".bat",name+".exe") : List.of(executable(name));
        for (String value:env.getOrDefault("PATH","").split(Pattern.quote(File.pathSeparator))) {
            try {
                Path dir=Path.of(value.replace("\"",""));
                if (!dir.isAbsolute() || dir.normalize().startsWith(root)) continue;
                if (WINDOWS && dir.toString().toLowerCase(Locale.ROOT).contains("\\microsoft\\windowsapps")) continue;
                for (String filename:choices) {
                    Path candidate=dir.resolve(filename);
                    if (!Files.isRegularFile(candidate) || !Files.isExecutable(candidate)) continue;
                    Path real=candidate.toRealPath();
                    if (!real.startsWith(root)) return real;
                }
            } catch (IOException | InvalidPathException ignored) {}
        }
        return null;
    }

    private static String first(String text,String pattern) {
        var m=Pattern.compile(pattern).matcher(text);
        return m.find() ? m.group(1) : "";
    }
}
