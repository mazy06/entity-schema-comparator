package schema;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import java.util.stream.Stream;

/** Reads every changelog of a project, in execution order, following include and includeAll. */
final class Changelog {
    /** One thing to apply: a Liquibase change or an SQL statement. */
    record Step(Node change, Sql.Statement sql, Path file, int line) {}

    static final class ChangeSet {
        String id, author, dbms = "", context = "";
        Path file;
        int line;
                final List<Step> steps = new ArrayList<>();
    }

    private static final Pattern ATTRIBUTE = Pattern.compile("(\\w+):(\"[^\"]*\"|\\S+)");

    final List<ChangeSet> changeSets = new ArrayList<>();
    final List<String> warnings = new ArrayList<>();
    int files;
    /** Values of the ${…} parameters: given by the user, then defined by the changelogs in execution order. */
    private final Map<String, String> given = new HashMap<>(), defined = new HashMap<>(), anywhere = new HashMap<>();
    private final Map<Path, Map<String, String>> local = new HashMap<>();
    private static final Pattern PARAMETER = Pattern.compile("\\$\\{([^{}$\\s]+)}");

    private final Path base;
    /** Nothing outside this folder is read: a changelog may come from someone else's pull request. */
    private final Path limit;
    private final List<Path> roots = new ArrayList<>();
    private final Set<Path> read = new HashSet<>();

    private final String database;

    Changelog(Path start, String database, Map<String, String> parameters) throws IOException {
        this.database = database;
        given.putAll(parameters);
        Path p = start.toRealPath();
        if (Files.isRegularFile(p)) {
            base = p.getParent();
            limit = project(base);
            for (Path d = base; d != null && d.startsWith(limit); d = d.getParent()) roots.add(d);
            read(p);
            return;
        }
        base = p;
        limit = p;
        List<Path> logs = new ArrayList<>(), sql = new ArrayList<>();
        try (Stream<Path> all = Files.walk(p)) {
            for (Path f : (Iterable<Path>) all.filter(Files::isRegularFile).filter(f -> !skip(p.relativize(f))).filter(this::inside).sorted()::iterator) {
                String n = f.getFileName().toString().toLowerCase(Locale.ROOT);
                if (n.equals("liquibase.properties")) { Properties q = new Properties(); try (var in = Files.newBufferedReader(f)) { q.load(in); } catch (IllegalArgumentException e) { warnings.add("Fichier illisible, ignoré : " + name(f)); } q.forEach((k, v) -> { if (k.toString().startsWith("parameter.")) given.putIfAbsent(k.toString().substring(10), v.toString()); }); }
                else if (n.endsWith(".sql")) { if (text(f).stripLeading().toLowerCase(Locale.ROOT).matches("(?s)--\\s*liquibase formatted sql.*")) sql.add(f); }
                else if (n.matches(".*\\.(xml|ya?ml|json)") && text(f).contains("databaseChangeLog")) logs.add(f);
            }
        }
        for (Path f : Stream.concat(logs.stream(), sql.stream()).toList()) for (Path d = f.getParent(); d != null && d.startsWith(p); d = d.getParent()) if (!roots.contains(d)) roots.add(d);
        // Anything included by another changelog is not a starting point.
        Set<Path> included = new HashSet<>();
        Map<Path, Node> trees = new LinkedHashMap<>();
        for (Path f : logs) { Node n = parse(f); if (n != null) trees.put(f, n); }
        trees.forEach((f, n) -> n.all("property").forEach(x -> { if (x.get("name") != null && x.get("value") != null && mine(x.get("dbms"))) anywhere.putIfAbsent(x.get("name"), x.get("value")); }));
        for (Path f : trees.keySet()) { Node n = trees.get(f); for (Node i : n.children) included.addAll(targets(i, f, false)); }
        for (Path f : logs) if (!included.contains(f)) read(f);
        for (Path f : logs) read(f);
        for (Path f : sql) read(f);
        if (files == 0) flyway();
    }

    /** Without Liquibase, Flyway files are read: V2__orders.sql, in the order of their versions. */
    private void flyway() throws IOException {
        Pattern name = Pattern.compile("V([\\d._]+?)__.*\\.sql");
        Map<List<Integer>, Path> versions = new TreeMap<>((a, b) -> { for (int i = 0; i < Math.max(a.size(), b.size()); i++) { int c = Integer.compare(i < a.size() ? a.get(i) : 0, i < b.size() ? b.get(i) : 0); if (c != 0) return c; } return 0; });
        try (Stream<Path> all = Files.walk(base)) {
            all.filter(Files::isRegularFile).filter(f -> !skip(base.relativize(f))).sorted().forEach(f -> { Matcher m = name.matcher(f.getFileName().toString()); if (m.matches()) versions.put(Arrays.stream(m.group(1).split("[._]")).map(x -> (int) Long.parseLong(x)).toList(), f); });
        }
        for (Path f : versions.values()) { files++; sqlFile(f); }
    }

    private static boolean skip(Path rel) {
        for (Path part : rel) if (part.toString().matches("target|build|out|node_modules|\\.git|\\.idea|\\.gradle|test")) return true;
        return false;
    }

    String name(Path f) { return (f.startsWith(base) ? base.relativize(f) : f).toString().replace('\\', '/'); }

    private static String text(Path f) throws IOException { return new String(Files.readAllBytes(f), StandardCharsets.UTF_8); }

    private Node parse(Path f) {
        try { return f.toString().endsWith(".xml") ? Node.xml(text(f)) : Node.yaml(text(f)); }
        catch (Exception e) { warnings.add("Fichier illisible, ignoré : " + name(f) + " (" + String.valueOf(e.getMessage()).lines().findFirst().orElse("") + ")"); return null; }
    }

    private void read(Path f) throws IOException {
        if (!read.add(f)) return;
        files++;
        if (f.toString().toLowerCase(Locale.ROOT).endsWith(".sql")) { sqlFile(f); return; }
        Node log = parse(f);
        if (log == null) return;
        for (Node n : log.children) {
            if (n.name.equals("property")) { define(f, n.get("name"), n.get("value"), n.get("dbms"), n.get("global")); property(n, f); }
            else if (n.name.equals("changeSet")) changeSet(n, f);
            else for (Path t : targets(n, f, true)) read(t);
        }
    }

    private List<Path> targets(Node n, Path from, boolean warn) throws IOException {
        String target = n.name.equals("include") ? n.get("file") : n.name.equals("includeAll") ? n.get("path") : null;
        if (target == null) return List.of();
        target = resolve(target, from, warn);
        Path p = locate(target, from, n.is("relativeToChangelogFile"));
        if (p == null) { if (warn && !"false".equals(n.get("errorIfMissing"))) warnings.add("Introuvable : " + target + " (inclus par " + name(from) + ":" + n.line + ")"); return List.of(); }
        if (!Files.isDirectory(p)) return List.of(p);
        try (Stream<Path> all = Files.walk(p)) { return all.filter(Files::isRegularFile).filter(x -> x.toString().toLowerCase(Locale.ROOT).matches(".*\\.(sql|xml|ya?ml|json)")).sorted().toList(); }
    }

    /** The Git repository around a changelog, or its Maven or Gradle project, or else its own folder. */
    private static Path project(Path folder) {
        Path found = folder;
        for (Path d = folder; d != null; d = d.getParent()) {
            if (Files.exists(d.resolve(".git"))) return d;
            if (Files.exists(d.resolve("pom.xml")) || Files.exists(d.resolve("build.gradle")) || Files.exists(d.resolve("build.gradle.kts"))) found = d;
        }
        return found;
    }

    /** Symbolic links are followed before the check. */
    private boolean inside(Path p) {
        try { return p.toRealPath().startsWith(limit); } catch (IOException e) { return false; }
    }

    private Path locate(String target, Path from, boolean relative) {
        String t = target.replaceFirst("^classpath:", "").replace('\\', '/').replaceFirst("^/+", "");
        List<Path> places = new ArrayList<>(relative ? List.of(from.getParent()) : roots);
        places.add(from.getParent());
        for (Path r : places) { Path p = r.resolve(t).normalize(); if (Files.exists(p) && inside(p)) return p; }
        return null;
    }

    boolean mine(String dbms) {
        if (dbms == null || dbms.isBlank()) return true;
        List<String> names = Arrays.stream(dbms.toLowerCase(Locale.ROOT).split(",")).map(String::strip).toList();
        return names.contains("all") || names.contains(database) || names.stream().allMatch(n -> n.startsWith("!")) && !names.contains("!" + database);
    }

    /** As in Liquibase, the first value given to a parameter wins. */
    private void define(Path f, String name, String value, String dbms, String global) {
        if (name == null || value == null || !mine(dbms)) return;
        ("false".equals(global) ? local.computeIfAbsent(f, k -> new HashMap<>()) : defined).putIfAbsent(name, resolve(value, f, false));
    }

    /** <property file="…"/> reads the parameters from a .properties file. */
    private void property(Node n, Path f) throws IOException {
        if (n.get("file") == null) return;
        Path p = locate(n.get("file"), f, n.is("relativeToChangelogFile"));
        if (p == null || !Files.isRegularFile(p)) { warnings.add("Introuvable : " + n.get("file") + " (property de " + name(f) + ":" + n.line + ")"); return; }
        Properties q = new Properties();
        try (var in = Files.newBufferedReader(p)) { q.load(in); }
        q.forEach((k, v) -> define(f, k.toString(), v.toString(), n.get("dbms"), n.get("global")));
    }

    /** An unknown parameter is replaced by its own name, so that the rules still understand the SQL around it. */
    private String resolve(String s, Path f, boolean warn) {
        if (s == null || !s.contains("${")) return s;
        return PARAMETER.matcher(s).replaceAll(m -> {
            String k = m.group(1);
            for (Map<String, String> from : List.of(given, local.getOrDefault(f, Map.of()), defined, anywhere)) if (from.containsKey(k)) return Matcher.quoteReplacement(from.get(k));
            String w = "Paramètre sans valeur : ${" + k + "}. Indique-la avec --param " + k + "=VALEUR";
            if (warn && !warnings.contains(w)) warnings.add(w);
            return k.replaceAll("\\W", "_");
        });
    }

    private void resolve(Node n, Path f) {
        n.attrs.replaceAll((k, v) -> resolve(v, f, true));
        n.text = resolve(n.text, f, true);
        n.children.forEach(c -> resolve(c, f));
    }

    private void changeSet(Node n, Path f) throws IOException {
        resolve(n, f);
        ChangeSet c = new ChangeSet();
        c.id = n.get("id");
        c.author = n.get("author");
        c.file = f;
        c.line = n.line;
        c.dbms = Objects.toString(n.get("dbms"), "");
        c.context = Objects.toString(n.get("context") != null ? n.get("context") : n.get("contextFilter"), "");
        for (Node x : n.children) {
            switch (x.name) {
                case "rollback", "comment", "validCheckSum", "preConditions" -> { }
                case "sql" -> sql(x.get("sql") != null ? x.get("sql") : x.text, x.line, c);
                case "sqlFile" -> {
                    Path p = x.get("path") == null ? null : locate(x.get("path"), f, x.is("relativeToChangelogFile"));
                    if (p == null) warnings.add("Introuvable : " + x.get("path") + " (sqlFile de " + name(f) + ":" + x.line + ")");
                    else { c.file = p; c.line = 1; read.add(p); sql(resolve(text(p), f, true), 1, c); }
                }
                default -> c.steps.add(new Step(x, null, f, x.line));
            }
        }
        changeSets.add(c);
    }

    private static void sql(String text, int line, ChangeSet c) {
        for (Sql.Statement s : Sql.split(text, line)) c.steps.add(new Step(null, s, c.file, s.line()));
    }

    private void sqlFile(Path f) throws IOException {
        ChangeSet c = null;
        StringBuilder body = new StringBuilder();
        int line = 0, start = 1;
        for (String l : text(f).split("\n", -1)) {
            line++;
            Matcher property = Pattern.compile("^\\s*--\\s*property\\s+(.*)$", Pattern.CASE_INSENSITIVE).matcher(l.stripTrailing());
            if (property.matches()) {
                Map<String, String> a = new HashMap<>();
                for (Matcher x = ATTRIBUTE.matcher(property.group(1)); x.find(); ) a.put(x.group(1), x.group(2).replace("\"", ""));
                define(f, a.get("name"), a.get("value"), a.get("dbms"), a.get("global"));
            }
            l = resolve(l, f, true);
            Matcher m = Pattern.compile("^\\s*--\\s*changeset\\s+([^:]+):(\\S+)(.*)$", Pattern.CASE_INSENSITIVE).matcher(l.stripTrailing());
            if (m.matches()) {
                finish(c, body, start);
                c = new ChangeSet();
                c.author = m.group(1);
                c.id = m.group(2);
                c.file = f;
                c.line = line;
                for (Matcher a = ATTRIBUTE.matcher(m.group(3)); a.find(); ) {
                    String v = a.group(2).replace("\"", "");
                    if (a.group(1).equalsIgnoreCase("dbms")) c.dbms = v;
                    if (a.group(1).toLowerCase(Locale.ROOT).startsWith("context")) c.context = v;
                }
                start = line + 1;
                body.setLength(0);
            } else {
                body.append(l).append('\n');
            }
        }
        if (c == null) { c = new ChangeSet(); c.id = "raw"; c.author = "includeAll"; c.file = f; c.line = 1; start = 1; }
        finish(c, body, start);
    }

    private void finish(ChangeSet c, StringBuilder body, int start) {
        if (c == null) return;
        sql(body.toString(), start, c);
        changeSets.add(c);
    }
}
