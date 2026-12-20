package schema;

import static org.junit.jupiter.api.Assertions.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import schema.Type.Family;

class ComparatorTest {
    @TempDir Path dir;

    private Database database(String sql) throws IOException {
        Path f = Files.createTempDirectory(dir, "s").resolve("a.sql");
        Files.writeString(f, "--liquibase formatted sql\n--changeset a:1\n" + sql);
        return new Database(new Changelog(f, "postgresql", Map.of()));
    }

    private Comparator compare(String sql, String... classes) throws IOException {
        Path f = Files.createTempDirectory(dir, "j");
        for (int i = 0; i < classes.length; i++) Files.writeString(f.resolve(classes[i].startsWith("spring") ? "application.yml" : "C" + i + ".java"), classes[i]);
        Comparator c = new Comparator(new Entities(f, null), database(sql));
        c.run();
        return c;
    }

    private List<String> rules(String sql, String... classes) throws IOException { return compare(sql, classes).findings.stream().map(Finding::rule).sorted().toList(); }

    private static String entity(String fields) { return "@Entity @Table(name = \"t\") class T { @Id Long id; " + fields + " }"; }

    private void field(String rule, String column, String field) throws IOException { assertEquals(rule == null ? List.of() : List.of(rule), rules("create table t (id bigint primary key, " + column + ");", entity(field)), column + " / " + field); }

    @Test void types() {
        assertEquals(Family.STRING, Type.sql("character varying (50)").family());
        assertEquals(50, Type.sql("character varying (50)").size());
        assertTrue(Type.sql("timestamp (6) with time zone").zone());
        assertFalse(Type.sql("timestamp without time zone").zone());
        assertEquals(Family.ARRAY, Type.sql("text[]").family());
        assertEquals(Family.BOOLEAN, Type.sql("tinyint (1)").family());
        assertEquals(new Type(Family.DECIMAL, 10, 2, false, "numeric(10,2)"), Type.sql("numeric (10,2)"));
        assertEquals(255, Type.sql("java.sql.Types.VARCHAR(255)").size());
        assertEquals(Family.OTHER, Type.sql("order_status").family());
    }

    @Test void replaysSql() throws IOException {
        Database d = database("""
            CREATE TABLE IF NOT EXISTS public.users (id serial, "name" varchar(20) default 'a,b' not null, total numeric(10, 2), CONSTRAINT pk PRIMARY KEY (id), UNIQUE (name));
            ALTER TABLE users ADD COLUMN age int, ADD old text;
            ALTER TABLE users RENAME COLUMN name TO full_name;
            ALTER TABLE users ALTER COLUMN age TYPE bigint USING age::bigint, ALTER age SET NOT NULL, DROP COLUMN old;
            CREATE TABLE gone (id int); DROP TABLE gone CASCADE;
            CREATE TABLE a (id int); ALTER TABLE a RENAME TO b;
            CREATE VIEW v AS SELECT 1;
            DO $$ BEGIN IF NOT EXISTS (SELECT 1) THEN ALTER TABLE users ADD COLUMN extra uuid; END IF; END $$;
            """);
        assertEquals(Set.of("users", "b", "v"), d.tables.keySet());
        Database.Table u = d.tables.get("users");
        assertEquals(List.of("id", "full_name", "total", "age", "extra"), List.copyOf(u.columns.keySet()));
        assertEquals("bigint", u.columns.get("age").type.text());
        assertTrue(u.columns.get("age").notNull && u.columns.get("full_name").notNull && u.columns.get("full_name").filled && u.columns.get("id").filled);
        assertTrue(d.tables.get("v").opaque);
    }

    @Test void replaysLiquibaseChanges() throws IOException {
        Path f = dir.resolve("log.yaml");
        Files.writeString(f, """
            databaseChangeLog:
              - changeSet:
                  id: 1
                  author: a
                  changes:
                    - createTable:
                        tableName: T
                        columns:
                          - column: {name: ID, type: "${number}", autoIncrement: true, constraints: {primaryKey: true, nullable: false}}
                          - column: {name: label, type: varchar(10)}
                    - addColumn: {tableName: t, columns: [{column: {name: day, type: date, defaultValueDate: now()}}]}
                    - renameColumn: {tableName: t, oldColumnName: label, newColumnName: title}
                    - addNotNullConstraint: {tableName: t, columnName: title}
                    - modifyDataType: {tableName: t, columnName: title, newDataType: varchar(30)}
              - changeSet:
                  id: 2
                  author: a
                  dbms: mysql
                  changes:
                    - dropTable: {tableName: t}
              - changeSet:
                  id: 3
                  author: a
                  context: test
                  changes:
                    - dropTable: {tableName: t}
            """);
        Database.Table t = new Database(new Changelog(f, "postgresql", Map.of("number", "bigint"))).tables.get("t");
        assertEquals(List.of("id", "title", "day"), List.copyOf(t.columns.keySet()));
        assertEquals(Family.INTEGER, t.columns.get("id").type.family());
        assertEquals(30, t.columns.get("title").type.size());
        assertTrue(t.columns.get("title").notNull && t.columns.get("id").filled);
        assertTrue(new Database(new Changelog(f, "mysql", Map.of())).tables.isEmpty());
    }

    @Test void flyway() throws IOException {
        Path p = Files.createDirectories(dir.resolve("fly/db/migration"));
        Files.writeString(p.resolve("V10__b.sql"), "alter table t add column b int;");
        Files.writeString(p.resolve("V2__a.sql"), "create table t (a int);");
        assertEquals(Set.of("a", "b"), new Database(new Changelog(dir.resolve("fly"), "postgresql", Map.of())).tables.get("t").columns.keySet());
    }

    @Test void nothingIsReadOutsideTheProject() throws IOException {
        Path p = Files.createDirectories(dir.resolve("out/project"));
        Files.writeString(dir.resolve("out/secret.sql"), "create table secret (id int);");
        Files.writeString(p.resolve("log.xml"), "<databaseChangeLog><include file=\"../secret.sql\" relativeToChangelogFile=\"true\"/></databaseChangeLog>");
        assertTrue(new Database(new Changelog(p, "postgresql", Map.of())).tables.isEmpty());
    }

    @Test void names() throws IOException {
        Entities e = new Entities(Files.createDirectories(dir.resolve("empty")), null);
        assertEquals("order_line", e.physical("orderLine"));
        assertEquals("order_line", e.physical("OrderLine"));
        assertEquals("order_line", e.physical("`order_line`"));
        e.underscores = false;
        assertEquals("orderline", e.physical("orderLine"));
    }

    @Test void differences() throws IOException {
        field(null, "name varchar(255)", "String name;");
        field(null, "name text", "String name;");
        field("ES002", "x int", "Integer x; String orderNumber;");
        field("ES003", "x int", "String x;");
        field("ES003", "x varchar(36)", "UUID x;");
        field(null, "x order_status", "String x;");
        field("ES004", "x int", "Long x;");
        field("ES004", "x bigint", "Integer x;");
        field("ES005", "x varchar(20)", "@Column(length = 50) String x;");
        field(null, "x varchar(20)", "String x;");
        field("ES006", "x int not null", "");
        field(null, "x int not null default 0", "");
        field("ES007", "x int", "int x;");
        field("ES008", "x int", "@Column(nullable = false) Integer x;");
        field(null, "x int", "@Column(nullable = false) Integer x; // schema-ignore ES008\n");
        field("ES009", "x numeric(10,2)", "@Column(precision = 10, scale = 4) BigDecimal x;");
        field(null, "x numeric(12,4)", "@Column(precision = 10, scale = 2) BigDecimal x;");
        field("ES011", "x timestamp", "Instant x;");
        field(null, "x timestamptz", "Instant x;");
        field(null, "x jsonb", "@JdbcTypeCode(SqlTypes.JSON) Map<String, Object> x;");
        field(null, "x text[]", "String[] x;");
        field(null, "x int", "Integer x; @Transient String y; static int z; @Formula(\"1\") int w;");
        assertEquals(List.of(), rules("create table t (id bigint, x timestamp);", entity("Instant x;"), "spring:\n  jpa:\n    properties:\n      hibernate.jdbc.time_zone: UTC\n"));
    }

    @Test void missingTable() throws IOException {
        Comparator c = compare("create table customers (id bigint);", "@Entity class Order { @Id @GeneratedValue(strategy = GenerationType.IDENTITY) Long id; @Column(nullable = false) String label; }");
        assertEquals("CREATE TABLE order (\n    id bigint GENERATED BY DEFAULT AS IDENTITY,\n    label varchar(255) NOT NULL,\n    PRIMARY KEY (id)\n);", c.findings.get(0).sql());
        assertTrue(compare("create table customers (id bigint);", "@Entity class Customer { @Id Long id; }").findings.get(0).why().contains("customers"));
    }

    @Test void enums() throws IOException {
        String sql = "create table t (id bigint, s varchar(20) check (s in ('A', 'B')));", field = entity("enum S { A, B, C } @Enumerated(EnumType.STRING) S s;");
        Finding f = compare(sql, field).findings.get(0);
        assertEquals("ES010", f.rule());
        assertTrue(f.why().startsWith("C existe"));
        assertEquals(List.of(), rules(sql + " alter table t drop constraint t_s_check;", field));
        assertEquals(List.of(), rules(sql + " do $$ begin execute format('alter table %I drop constraint %I', 't', 't_s_check'); end $$;", field));
        assertEquals(List.of(), rules("create table t (id bigint, s smallint);", entity("enum S { A } S s;")));
        // Another enum with the same name, elsewhere.
        assertEquals(List.of(), rules(sql, "class Other { enum S { X } }", entity("enum S { A, B } @Enumerated(EnumType.STRING) S s;")));
        assertEquals(List.of("ES010"), rules("create table t (id bigint, s varchar(9), constraint k check (((s)::text = any ((array['A'::character varying, 'B'::character varying])::text[]))));", field));
    }

    @Test void relations() throws IOException {
        String parent = "@Entity class Parent { @Id UUID id; @OneToMany(mappedBy = \"parent\") List<Child> children; @ManyToMany @JoinTable(name = \"links\", joinColumns = @JoinColumn(name = \"parent_id\"), inverseJoinColumns = @JoinColumn(name = \"child_id\")) Set<Child> others; @ElementCollection @CollectionTable(name = \"tags\", joinColumns = @JoinColumn(name = \"parent_id\")) @Column(name = \"tag\") Set<String> tags; }";
        String child = "@Entity class Child { @Id Long id; @ManyToOne Parent parent; }";
        String sql = "create table parent (id uuid); create table child (id bigint, parent_id uuid); create table links (parent_id uuid, child_id bigint); create table tags (parent_id uuid, tag varchar(255));";
        assertEquals(List.of(), rules(sql, parent, child));
        assertEquals(List.of("ES003"), rules(sql.replace("id bigint, parent_id uuid", "id bigint, parent_id bigint"), parent, child));
        assertEquals(List.of("ES001"), rules(sql.replace("create table links (parent_id uuid, child_id bigint);", ""), parent, child));
        assertEquals(List.of("ES002"), rules(sql.replace("tag varchar(255)", "word varchar(255)"), parent, child));
    }

    @Test void embeddedAndInheritance() throws IOException {
        String money = "@Embeddable class Money { BigDecimal amount; String currency; }";
        assertEquals(List.of(), rules("create table t (id bigint, amount numeric, vat numeric, currency varchar(3));", money, entity("@Embedded Money price; @Embedded @AttributeOverrides({@AttributeOverride(name = \"amount\", column = @Column(name = \"vat\")), @AttributeOverride(name = \"currency\", column = @Column(name = \"currency\"))}) Money tax;")));
        String base = "@MappedSuperclass class Base { @Id Long id; Instant createdAt; }";
        assertEquals(List.of("ES002"), rules("create table a (id bigint);", base, "@Entity class A extends Base { }"));
        String animal = "@Entity @Inheritance(strategy = InheritanceType.%s) class Animal { @Id Long id; }", dog = "@Entity class Dog extends Animal { @Column(nullable = false) String breed; }";
        assertEquals(List.of(), rules("create table animal (id bigint, dtype varchar(31), breed varchar(255));", animal.formatted("SINGLE_TABLE"), dog));
        assertEquals(List.of(), rules("create table animal (id bigint); create table dog (id bigint, breed varchar(255) not null);", animal.formatted("JOINED"), dog));
    }

    @Test void convertersAndGetters() throws IOException {
        assertEquals(List.of(), rules("create table t (id bigint, x varchar(9));", "class Yes implements AttributeConverter<Boolean, String> { }", entity("@Convert(converter = Yes.class) Boolean x;")));
        assertEquals(List.of(), rules("create table t (id bigint, label varchar(9));", "@Entity class T { private Long key; private String other; @Id @Column(name = \"id\") public Long getKey() { return key; } public String getLabel() { return other; } }"));
    }

    @Test void conditionalMigrationsAreNotCertain() throws IOException {
        Finding f = compare("create table t (id bigint, x int); do $$ begin if exists (select 1) then alter table t alter column x type uuid; end if; end $$;", entity("Integer x;")).findings.get(0);
        assertEquals(Finding.Severity.LOW, f.severity());
    }

    @Test void commandLine() throws IOException {
        Path html = dir.resolve("r.html");
        assertEquals(1, run("examples"));
        assertEquals(0, run("examples", "--format", "html", "--output", html.toString(), "--fail-on", "never"));
        String page = Files.readString(html);
        assertFalse(page.contains("{{data}}"));
        assertTrue(page.contains("\"name\":\"order_line\""));
        assertEquals(2, run("src/main/java"));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Main.run(new String[]{"examples", "--format", "sql"}, new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(OutputStream.nullOutputStream()));
        assertTrue(out.toString(StandardCharsets.UTF_8).startsWith("--liquibase formatted sql"));
    }

    private static int run(String... args) { PrintStream none = new PrintStream(OutputStream.nullOutputStream()); return Main.run(args, none, none); }
}
