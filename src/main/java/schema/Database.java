package schema;

import schema.Changelog.*;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.*;

/** Replays the migrations in memory, to know the tables without any database. */
final class Database {
    /** Where something was written, as "changes/001.sql:12". */
    record Place(String file, int line) { @Override public String toString() { return file + ":" + line; } }

    static final class Column {
        String name;
        Type type;
        boolean notNull, filled;
        Place place;

        Column(String name, Type type, boolean notNull, boolean filled, Place place) { this.name = name; this.type = type; this.notNull = notNull; this.filled = filled; this.place = place; }
    }

    /** CHECK (status IN ('A', 'B')) */
    record Check(String column, Set<String> values, Place place) {}

    static final class Table {
        String name;
        Place place;
        /** A view, or CREATE TABLE AS: its columns are not known. */
        boolean opaque;
        final Map<String, Column> columns = new LinkedHashMap<>();
        final Map<String, Check> checks = new LinkedHashMap<>();
        /** Columns changed only under a condition: the result depends on the database. */
        final Set<String> doubtful = new HashSet<>();

        Table(String name, Place place, boolean opaque) { this.name = name; this.place = place; this.opaque = opaque; }
    }

    private static final String NAME = "((?:[\\w$]+\\.)*[\\w$]+)";
    private static final Pattern COLUMN = Pattern.compile("^(.*?)(?= (?:not null|null|default|primary key|unique|references|constraint|check|generated|collate|auto_increment|identity|comment|on update|as|storage|compression)\\b|$)");
    private static final Pattern CHECK = Pattern.compile("(?is)(?:constraint\\s+\"?(\\w+)\"?\\s+)?check\\s*\\(\\s*\\(*\"?(\\w+)\"?\\)*(?:::[\\w ]+?)?\\s*(?:in\\s*\\(|=\\s*any\\s*\\(+\\s*array\\s*\\[)([^)\\]]*)");

    final Map<String, Table> tables = new TreeMap<>();
    final Set<String> dropped = new HashSet<>();
    final List<String> warnings = new ArrayList<>();
    private final Changelog log;
    private boolean conditional;

    Database(Changelog log) {
        this.log = log;
        for (ChangeSet c : log.changeSets) {
            if (!log.mine(c.dbms) || c.context.matches("(?i)\\s*(test|dev|local|demo)s?\\s*")) continue;
            for (Step s : c.steps) if (s.sql() != null) sql(s.sql(), s.file()); else change(s.change(), new Place(log.name(s.file()), s.line()));
        }
    }

    static String id(String raw) { return raw == null ? "" : raw.replaceAll("[\"`\\[\\]]", "").strip().toLowerCase(Locale.ROOT).replaceFirst("^.*\\.", ""); }

    private void create(Table t) { tables.putIfAbsent(t.name, t); dropped.remove(t.name); }

    private void on(String table, java.util.function.Consumer<Table> action) { Table t = tables.get(id(table)); if (t != null) action.accept(t); }

    private void column(String table, String name, java.util.function.Consumer<Column> action) { on(table, t -> { Column c = t.columns.get(id(name)); if (c != null) action.accept(c); }); }

    private void drop(String table) { if (tables.remove(id(table)) != null) dropped.add(id(table)); }

    private void rename(String from, String to) { Table t = tables.remove(id(from)); if (t != null) { t.name = id(to); tables.put(t.name, t); dropped.add(id(from)); } }

    private void renameColumn(String table, String from, String to) {
        on(table, t -> {
            // Rebuilt to keep the order of the columns.
            List<Column> all = new ArrayList<>(t.columns.values());
            t.columns.clear();
            if (conditional) t.doubtful.addAll(List.of(id(from), id(to)));
            for (Column c : all) { if (c.name.equals(id(from))) c.name = id(to); t.columns.put(c.name, c); }
            t.checks.replaceAll((k, v) -> v.column().equals(id(from)) ? new Check(id(to), v.values(), v.place()) : v);
        });
    }

    private void dropColumn(String table, String name) { on(table, t -> { t.columns.remove(id(name)); if (conditional) t.doubtful.add(id(name)); t.checks.values().removeIf(c -> c.column().equals(id(name))); }); }

    // ---- SQL -------------------------------------------------------------------------------

    private void sql(Sql.Statement st, Path file) {
        List<Sql.Statement> block = Sql.block(st);
        if (!block.isEmpty()) {
            String whole = Sql.normal(st.text().replace("'", " ")).replaceAll("[^\\w. ]", " ");
            boolean before = conditional, drops = whole.matches(".*\\bexecute\\b.*\\bdrop constraint\\b.*");
            conditional = whole.contains(" if ") && whole.contains(" then ");
            // DROP CONSTRAINT built at run time: the names it works on are written somewhere in the block.
            Set<String> words = new HashSet<>(List.of(whole.split("\\W+")));
            if (drops) for (Table t : tables.values()) t.checks.keySet().removeIf(k -> words.contains(k) || words.contains(t.name));
            if (whole.matches(".*\\bexecute\\b.*\\bset not null\\b.*")) for (Table t : tables.values()) if (words.contains(t.name)) t.columns.values().stream().filter(c -> words.contains(c.name)).forEach(c -> c.notNull = true);
            block.stream().filter(b -> !drops || !Sql.normal(b.text()).startsWith("execute")).forEach(b -> sql(b, file));
            conditional = before;
            return;
        }
        String s = Sql.normal(st.text());
        Place at = new Place(log.name(file), st.line());
        Matcher m;
        if ((m = match(s, "^create (?:global |local )?(temp(?:orary)? |unlogged )?table (?:if not exists )?" + NAME + "(.*)$")) != null) {
            if (m.group(1) != null && m.group(1).startsWith("temp")) return;
            String rest = m.group(3).strip();
            if (rest.startsWith("partition of")) return;
            int end = close(rest);
            Table t = new Table(id(m.group(2)), at, !rest.startsWith("(") || rest.substring(end).matches(".*\\binherits\\b.*") || rest.matches("\\(select\\b.*"));
            if (!t.opaque) for (String item : Sql.list(rest.substring(1, end))) item(t, item, st, at);
            if (!tables.containsKey(t.name)) checks(t, st.text(), at);
            create(t);
        } else if ((m = match(s, "^create (?:or replace )?(?:temp(?:orary)? )?(?:recursive )?(?:materialized )?view (?:if not exists )?" + NAME)) != null) create(new Table(id(m.group(1)), at, true));
        else if ((m = match(s, "^drop (?:table|view|materialized view) (?:if exists )?([\\w$., ]+?)(?: cascade| restrict)?$")) != null) for (String t : m.group(1).split(",")) drop(t);
        else if ((m = match(s, "^alter (?:table|view|materialized view) (?:if exists )?(?:only )?" + NAME + " (.*)$")) != null) {
            for (String a : Sql.list(m.group(2))) alter(m.group(1), a, at, st);
            String table = m.group(1);
            on(table, t -> checks(t, st.text(), at));
        } else if (s.startsWith("execute format") && s.contains("''")) { String w = "SQL construit pendant l'exécution, non lu : " + at.file(); if (!warnings.contains(w)) warnings.add(w); }
    }

    private static int close(String s) { int d = 0; for (int i = 0; i < s.length(); i++) { if (s.charAt(i) == '(') d++; if (s.charAt(i) == ')' && --d == 0) return i; } return s.length(); }

    /** One line of CREATE TABLE: a column or a constraint. */
    private void item(Table t, String item, Sql.Statement st, Place at) {
        Matcher m;
        if ((m = match(item, "^(?:constraint \\S+ )?primary key ?\\(([^)]*)\\)")) != null) { for (String k : m.group(1).split(",")) { Column c = t.columns.get(id(k)); if (c != null) c.notNull = true; } return; }
        if ((m = match(item, "^like " + NAME)) != null) { Table from = tables.get(id(m.group(1))); if (from == null) t.opaque = true; else from.columns.values().forEach(c -> t.columns.put(c.name, new Column(c.name, c.type, c.notNull, c.filled, at))); return; }
        if (item.isBlank() || item.matches("^(constraint|foreign key|unique ?\\(|unique key|check ?\\(|exclude|key|index|fulltext)\\b.*|^(unique|check) ?\\(.*")) return;
        m = match(item, "^" + NAME + " (.*)$");
        if (m != null) { Column c = define(m.group(1), m.group(2), new Place(at.file(), at.line() + offset(st.text(), m.group(1)))); t.columns.put(c.name, c); }
    }

    /** Lines between the start of the statement and the column, so that the report points at the right one. */
    private static int offset(String sql, String name) {
        Matcher m = Pattern.compile("(?im)(?:^|[(,])\\s*\"?\\Q" + name + "\\E\"?\\s").matcher(sql);
        return m.find(Math.max(0, sql.indexOf('('))) ? (int) sql.substring(0, m.end() - 1).chars().filter(c -> c == '\n').count() : 0;
    }

    private static Column define(String name, String def, Place at) {
        Matcher m = COLUMN.matcher(def);
        String type = m.find() ? m.group(1).strip() : def;
        boolean generated = type.matches("\\w*serial\\d?.*") || def.matches(".*\\b(generated|auto_increment|identity)\\b.*");
        return new Column(id(name), Type.sql(type), def.contains("not null") || def.contains("primary key") || type.matches("\\w*serial\\d?.*"), generated || def.contains(" default "), at);
    }

    private void alter(String table, String a, Place at, Sql.Statement st) {
        Matcher m;
        if ((m = match(a, "^rename to " + NAME)) != null) rename(table, m.group(1));
        else if ((m = match(a, "^rename (?:column )?(?!constraint)" + NAME + " to " + NAME)) != null) renameColumn(table, m.group(1), m.group(2));
        else if ((m = match(a, "^drop constraint (?:if exists )?" + NAME)) != null) { String k = id(m.group(1)); on(table, t -> t.checks.remove(k)); }
        else if ((m = match(a, "^drop (?:column )?(?:if exists )?" + NAME)) != null) dropColumn(table, m.group(1));
        else if ((m = match(a, "^(?:alter|modify|change) (?:column )?" + NAME + " (?:set data )?type (.*?)(?: using .*)?$")) != null) { Type t = Type.sql(COLUMN.matcher(m.group(2)).results().findFirst().map(x -> x.group(1)).orElse(m.group(2))); String k = id(m.group(1)); column(table, k, c -> { c.type = t; c.place = at; }); if (conditional) on(table, x -> x.doubtful.add(k)); }
        else if ((m = match(a, "^alter (?:column )?" + NAME + " (set|drop) (not null|default)")) != null) {
            boolean set = m.group(2).equals("set"), nulls = m.group(3).equals("not null");
            column(table, m.group(1), c -> { if (nulls) c.notNull = set; else c.filled = set; });
        } else if ((m = match(a, "^alter (?:column )?" + NAME + " add generated")) != null) column(table, m.group(1), c -> c.filled = true);
        else if ((m = match(a, "^modify (?:column )?" + NAME + " (.*)$")) != null) { Column n = define(m.group(1), m.group(2), at); on(table, t -> t.columns.put(n.name, n)); }
        else if ((m = match(a, "^add (?:constraint \\S+ )?primary key ?\\(([^)]*)\\)")) != null) for (String k : m.group(1).split(",")) column(table, k, c -> c.notNull = true);
        else if (a.matches("^add (constraint|foreign key|unique|check|index|key|exclude)\\b.*")) { }
        else if ((m = match(a, "^add (?:column )?(?:if not exists )?" + NAME + " (.*)$")) != null) { Column n = define(m.group(1), m.group(2), new Place(at.file(), at.line() + offset(st.text().replaceFirst("(?is)^.*?\\badd\\b", "("), ""))); n.place = at; on(table, t -> t.columns.putIfAbsent(n.name, n)); }
    }

    private static void checks(Table t, String sql, Place at) {
        for (Matcher m = CHECK.matcher(sql); m.find(); ) {
            Set<String> values = new LinkedHashSet<>();
            for (Matcher v = Pattern.compile("'((?:[^']|'')*)'").matcher(m.group(3)); v.find(); ) values.add(v.group(1));
            if (!values.isEmpty()) t.checks.put(m.group(1) == null ? t.name + "_" + id(m.group(2)) + "_check" : id(m.group(1)), new Check(id(m.group(2)), values, at));
        }
    }

    private static Matcher match(String s, String regex) { Matcher m = Pattern.compile(regex).matcher(s); return m.find() ? m : null; }

    // ---- Liquibase changes -----------------------------------------------------------------

    private void change(Node c, Place at) {
        String table = id(c.get("tableName"));
        switch (c.name) {
            case "createTable" -> { Table t = new Table(table, at, false); for (Node x : c.all("column")) { Column k = define(x, at.file()); t.columns.put(k.name, k); } create(t); }
            case "addColumn" -> on(table, t -> { for (Node x : c.all("column")) { Column k = define(x, at.file()); t.columns.putIfAbsent(k.name, k); } });
            case "dropTable" -> drop(table);
            case "renameTable" -> rename(c.get("oldTableName"), c.get("newTableName"));
            case "renameColumn" -> renameColumn(table, c.get("oldColumnName"), c.get("newColumnName"));
            case "dropColumn" -> { if (c.get("columnName") != null) dropColumn(table, c.get("columnName")); for (Node x : c.all("column")) dropColumn(table, x.get("name")); }
            case "modifyDataType" -> column(table, c.get("columnName"), k -> { k.type = Type.sql(Objects.toString(c.get("newDataType"), "")); k.place = at; });
            case "addNotNullConstraint" -> column(table, c.get("columnName"), k -> k.notNull = true);
            case "dropNotNullConstraint" -> column(table, c.get("columnName"), k -> k.notNull = false);
            case "addDefaultValue", "addAutoIncrement" -> column(table, c.get("columnName"), k -> k.filled = true);
            case "dropDefaultValue" -> column(table, c.get("columnName"), k -> k.filled = false);
            case "addPrimaryKey" -> { for (String k : Objects.toString(c.get("columnNames"), "").split(",")) column(table, k, x -> x.notNull = true); }
            case "createView" -> create(new Table(id(c.get("viewName")), at, true));
            case "dropView" -> drop(c.get("viewName"));
            default -> { }
        }
    }

    private static Column define(Node x, String file) {
        Node k = x.first("constraints");
        boolean auto = x.is("autoIncrement") || Objects.toString(x.get("type"), "").toLowerCase(Locale.ROOT).contains("serial");
        return new Column(id(x.get("name")), Type.sql(Objects.toString(x.get("type"), "")), k != null && ("false".equalsIgnoreCase(k.get("nullable")) || k.is("primaryKey")), auto || x.attrs.keySet().stream().anyMatch(a -> a.startsWith("defaultValue")), new Place(file, x.line));
    }
}
