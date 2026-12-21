package dev.devskipper;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

/** Only numeric versions cross the sync boundary. Migration evidence is from the checkout, never a DB query. */
final class Versions {
    static final List<String> FIELDS=List.of("java","node","python","migration");
    static final String NUMBER="[0-9]{1,12}(?:\\.[0-9]{1,8}){0,3}";
    private static final Pattern FLYWAY=Pattern.compile("^V("+NUMBER.replace("\\.","[._]")+")__.+\\.sql$");

    static Map<String,String> read(ProjectFile file, Project project, Map<String,String> env) throws IOException {
        var tools=new Toolchains(file.root(),env,new Doctor());
        var result=new LinkedHashMap<String,String>();
        for (String name : FIELDS) {
            String v=name.equals("migration") ? migration(file,project) : tools.installed(name);
            if (v.matches(NUMBER)) result.put(name,v);
        }
        return Collections.unmodifiableMap(result);
    }

    static String migration(ProjectFile file, Project project) throws IOException {
        var dirs=new LinkedHashSet<Path>();
        var roots=new LinkedHashSet<Path>();
        roots.add(file.root());
        var yaml=file.needsCompose() ? ComposeCli.merge(file,project.name()) : YamlDocument.read(file.path());
        for (String service:project.services().keySet()) {
            var build=yaml.path("services").path(service).path("build");
            String folder=build.isTextual()?build.asText():build.path("context").asText(service);
            if (folder.contains("$") || folder.contains("://") || folder.startsWith("git@")) continue;
            try {
                Path local=file.root().resolve(folder).normalize();
                if (local.startsWith(file.root())) roots.add(local);
            } catch (InvalidPathException ignored) {}
        }
        for (Path root:roots) {
            Path path=root.resolve("src/main/resources/db/migration");
            if (Files.isDirectory(path) && path.toRealPath().startsWith(file.root())) dirs.add(path.toRealPath());
        }
        if (dirs.size()!=1) return "";
        String latest="";
        try(var list=Files.newDirectoryStream(dirs.getFirst(),"V*__*.sql")) {
            for (Path p:list) {
                var match=FLYWAY.matcher(p.getFileName().toString());
                if (!Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS) || !match.matches()) continue;
                String value=match.group(1).replace('_','.');
                if (latest.isEmpty() || newer(value,latest)) latest=value;
            }
        }
        return latest;
    }

    private static boolean newer(String a,String b) {
        var x=a.split("\\.");var y=b.split("\\.");
        for (int i=0;i<Math.max(x.length,y.length);i++) {
            long l=i<x.length?Long.parseLong(x[i]):0, r=i<y.length?Long.parseLong(y[i]):0;
            if (l!=r) return l>r;
        }
        return false;
    }
}
