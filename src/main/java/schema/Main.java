package schema;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Collectors;

public final class Main {
    private static final String HELP = """
        Entity Schema Comparator : compare les entités Hibernate aux migrations Liquibase, sans base de données.

          java -jar entity-schema-comparator.jar [PROJET] [options]

        --format F       text (par défaut), html, json, sql ou github
        --output FICHIER écrit le rapport dans un fichier
        --migrations D   dossier ou changelog principal, s'il n'est pas dans le projet
        --dbms NOM       base visée par les changesets : postgresql (par défaut), mysql, oracle…
        --param NOM=V    valeur d'un paramètre ${NOM} des migrations, à répéter si besoin
        --naming N       spring (orderLine devient order_line) ou jpa (noms gardés), deviné par défaut
        --since REF      n'affiche que les entités modifiées depuis cette branche ou ce commit Git
        --fail-on N      code de sortie 1 à partir de high (par défaut), medium, low, ou never
        --ignore REGLES  règles à ignorer, séparées par des virgules

        sql propose une migration Liquibase pour les différences qui peuvent être corrigées ainsi.
        Pour ignorer une règle sur un champ, ajoute un commentaire : schema-ignore ES003
        """;

    public static void main(String[] args) {
        System.exit(run(args, new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8), new PrintStream(new FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8)));
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        try {
            String path = ".", format = "text", output = null, since = null, migrations = null, dbms = "postgresql", naming = null, failOn = "high";
            Set<String> ignore = Set.of();
            Map<String, String> parameters = new HashMap<>();
            for (int i = 0; i < args.length; i++) {
                if (args[i].matches("-h|--help")) { out.print(HELP); return 0; }
                if (!args[i].startsWith("--")) { path = args[i]; continue; }
                if (i + 1 == args.length) throw new IllegalArgumentException("Valeur manquante après " + args[i]);
                String v = args[++i];
                switch (args[i - 1]) {
                    case "--format" -> format = v;
                    case "--output" -> output = v;
                    case "--since" -> since = v;
                    case "--migrations" -> migrations = v;
                    case "--dbms" -> dbms = v.toLowerCase(Locale.ROOT);
                    case "--naming" -> { if (!v.matches("spring|jpa")) throw new IllegalArgumentException("--naming attend spring ou jpa"); naming = v; }
                    case "--param" -> { int at = v.indexOf('='); if (at < 1) throw new IllegalArgumentException("--param attend NOM=VALEUR"); parameters.put(v.substring(0, at), v.substring(at + 1)); }
                    case "--fail-on" -> failOn = v.toLowerCase(Locale.ROOT);
                    case "--ignore" -> ignore = Set.of(v.split("\\s*,\\s*"));
                    default -> throw new IllegalArgumentException("Option inconnue : " + args[i - 1]);
                }
            }
            if (!failOn.matches("high|medium|low|never")) throw new IllegalArgumentException("--fail-on attend high, medium, low ou never");
            Entities entities = new Entities(Path.of(path), naming);
            if (entities.mappings.isEmpty()) throw new IllegalArgumentException("Aucune entité JPA trouvée dans " + path);
            Changelog log = new Changelog(Path.of(migrations == null ? path : migrations), dbms, parameters);
            if (log.files == 0) throw new IllegalArgumentException("Aucune migration Liquibase ou Flyway trouvée dans " + (migrations == null ? path : migrations));
            Database database = new Database(log);
            Set<String> skipped = ignore;
            Comparator comparator = new Comparator(entities, database);
            List<Finding> findings = comparator.run().stream().filter(f -> !skipped.contains(f.rule())).toList();
            if (since != null) { Set<String> changed = changed(Path.of(path), since); findings = findings.stream().filter(f -> changed.stream().anyMatch(c -> c.equals(f.file()) || c.endsWith("/" + f.file()))).toList(); }
            List<String> warnings = new ArrayList<>(entities.warnings);
            warnings.addAll(log.warnings);
            warnings.addAll(database.warnings);
            warnings.forEach(w -> err.println("Attention : " + w));
            String report = format.equals("sql") ? sql(findings) : Report.render(format, summary(comparator) + (since == null ? "" : ", entités modifiées depuis " + since), overview(comparator, since, warnings), findings);
            if (output == null) out.print(report);
            else { Files.writeString(Path.of(output), report); out.println("Rapport : " + output + "\n" + Report.counts(findings)); }
            if (failOn.equals("never")) return 0;
            int limit = Finding.Severity.valueOf(failOn.toUpperCase(Locale.ROOT)).ordinal();
            return findings.stream().anyMatch(f -> f.severity().ordinal() <= limit) ? 1 : 0;
        } catch (IOException | RuntimeException e) {
            err.println("Erreur : " + (e instanceof NoSuchFileException ? "introuvable : " : "") + e.getMessage());
            return 2;
        }
    }

    private static String summary(Comparator c) {
        return Report.count(c.entities.mappings.stream().filter(m -> !m.link()).count(), "entité", "entités") + ", " + Report.count(c.database.tables.size(), "table", "tables") + ", " + Report.count(c.rows.values().stream().mapToLong(List::size).sum(), "colonne comparée", "colonnes comparées");
    }

    /** A changelog in SQL, to read again before use. */
    private static String sql(List<Finding> findings) {
        List<String> all = findings.stream().map(Finding::sql).filter(s -> !s.isEmpty()).distinct().toList();
        if (all.isEmpty()) return "-- Aucune migration à proposer.\n";
        StringBuilder out = new StringBuilder("--liquibase formatted sql\n-- Proposition à relire : vérifie chaque type et les données déjà présentes.\n");
        for (int i = 0; i < all.size(); i++) out.append("\n--changeset schema:aligner-").append(i + 1).append('\n').append(all.get(i)).append('\n');
        return out.toString();
    }

    private static String overview(Comparator c, String since, List<String> warnings) {
        String name = c.entities.base.getFileName() == null ? "" : c.entities.base.getFileName().toString();
        return "\"project\":" + Report.quote(name) + ",\"since\":" + Report.quote(since == null ? "" : since) + ",\"warnings\":" + warnings.stream().map(Report::quote).collect(Collectors.joining(",", "[", "]"))
            + ",\"migration\":" + Report.quote(sql(c.findings))
            + ",\"tables\":" + c.rows.entrySet().stream().map(t -> "{\"name\":" + Report.quote(t.getKey()) + ",\"place\":" + Report.quote(c.database.tables.containsKey(t.getKey()) ? c.database.tables.get(t.getKey()).place.toString() : "")
                + ",\"entities\":" + c.entities.mappings.stream().filter(m -> m.table().equals(t.getKey())).map(Entities.Mapping::entity).distinct().map(Report::quote).collect(Collectors.joining(",", "[", "]"))
                + ",\"opaque\":" + (c.database.tables.containsKey(t.getKey()) && c.database.tables.get(t.getKey()).opaque)
                + ",\"rows\":" + t.getValue().stream().map(r -> "[" + String.join(",", Report.quote(r.field()), Report.quote(r.java()), Report.quote(r.column()), Report.quote(r.type()), Report.quote(r.state()), r.finding() == null ? "-1" : String.valueOf(c.findings.indexOf(r.finding()))) + "]").collect(Collectors.joining(",", "[", "]")) + "}").collect(Collectors.joining(",", "[", "]"));
    }

    private static Set<String> changed(Path path, String ref) throws IOException {
        if (ref.startsWith("-")) throw new IllegalArgumentException("Référence Git invalide : " + ref);
        File dir = (Files.isDirectory(path) ? path : path.toAbsolutePath().getParent()).toFile();
        Set<String> all = new HashSet<>(git(dir, "diff", "--name-only", "--diff-filter=d", ref, "--"));
        all.addAll(git(dir, "ls-files", "--others", "--exclude-standard", "--full-name"));
        return all;
    }

    private static Set<String> git(File dir, String... args) throws IOException {
        List<String> cmd = new ArrayList<>(List.of("git", "-c", "core.quotePath=false"));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(dir).redirectErrorStream(true).start();
        String s = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        try { if (p.waitFor() != 0) throw new IOException("git : " + s.strip()); } catch (InterruptedException e) { throw new IOException(e); }
        return s.lines().filter(l -> !l.isBlank()).collect(Collectors.toSet());
    }
}
