package schema;

import com.github.javaparser.*;
import com.github.javaparser.ast.*;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.comments.Comment;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import schema.Type.Family;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import java.util.stream.*;

/** Reads the JPA annotations and gives the tables and columns that Hibernate will ask for. */
final class Entities {
    record Source(String file, CompilationUnit unit, List<Comment> comments) {}

    /**
     * A column as the code sees it.
     * @param required null cannot be stored, according to the annotations; @param primitive a Java type without null
     * @param length declared in the annotation, not the 255 by default; @param values constants of a text enum
     */
    record Field(String table, String column, String name, String javaType, Type type, boolean required, boolean primitive, boolean length, boolean id, Set<String> values, ClassOrInterfaceDeclaration owner, Source source, Node node) {
        int line() { return node instanceof FieldDeclaration f ? f.getVariable(0).getBegin().map(b -> b.line).orElse(1) : node instanceof MethodDeclaration m ? m.getName().getBegin().map(b -> b.line).orElse(1) : node.getBegin().map(b -> b.line).orElse(1); }
    }

    /** @param link a join or collection table, without an entity of its own */
    record Mapping(String table, String entity, Source source, Node node, boolean link, boolean readOnly, List<Field> fields) {}

    private record Member(String name, com.github.javaparser.ast.type.Type type, NodeWithAnnotations<?> at, Node node) {
        AnnotationExpr a(String n) { return annotation(at, n); }
        boolean has(String... names) { return Arrays.stream(names).anyMatch(n -> a(n) != null); }
    }

    final Path base;
    final List<Source> sources = new ArrayList<>();
    final List<Mapping> mappings = new ArrayList<>();
    final List<String> warnings = new ArrayList<>();
    /** Spring Boot writes orderLine as order_line; plain JPA keeps the name. */
    boolean underscores = true;
    /** hibernate.jdbc.time_zone is set: instants are stored in one known zone. */
    boolean zoned;

    private final Map<String, ClassOrInterfaceDeclaration> types = new HashMap<>();
    private final Map<String, List<EnumDeclaration>> enums = new HashMap<>();
    private final Map<String, Source> home = new HashMap<>();
    private final Map<String, Expression> constants = new HashMap<>();
    /** Converters used without @Convert: Java type to column type. */
    private final Map<String, com.github.javaparser.ast.type.Type> automatic = new HashMap<>();

    Entities(Path root, String naming) throws IOException {
        base = root.toRealPath();
        List<Path> all;
        try (Stream<Path> walk = Files.walk(base)) { all = walk.filter(p -> !skip(base.relativize(p)) && Files.isRegularFile(p)).sorted().toList(); }
        for (Object o : all.stream().filter(p -> p.toString().endsWith(".java")).toList().parallelStream().map(this::parse).toList()) if (o instanceof Source s) sources.add(s); else warnings.add((String) o);
        for (Path p : all) {
            if (!p.getFileName().toString().matches("application[\\w-]*\\.(properties|ya?ml)|persistence\\.xml")) continue;
            String settings = new String(Files.readAllBytes(p), java.nio.charset.StandardCharsets.UTF_8);
            if (settings.contains("PhysicalNamingStrategyStandardImpl")) underscores = false;
            if (settings.contains("jdbc.time_zone") || settings.matches("(?s).*\\btime_zone:.*")) zoned = true;
        }
        if (naming != null) underscores = naming.equals("spring");
        for (Source s : sources) {
            s.unit.findAll(ClassOrInterfaceDeclaration.class).forEach(c -> { if (types.putIfAbsent(c.getNameAsString(), c) == null) home.put(c.getNameAsString(), s); });
            s.unit.findAll(EnumDeclaration.class).forEach(e -> enums.computeIfAbsent(e.getNameAsString(), k -> new ArrayList<>()).add(e));
            s.unit.findAll(FieldDeclaration.class).stream().filter(FieldDeclaration::isStatic).forEach(f -> f.getVariables().forEach(v -> v.getInitializer().ifPresent(i -> { constants.put(f.findAncestor(TypeDeclaration.class).map(t -> ((TypeDeclaration<?>) t).getNameAsString() + ".").orElse("") + v.getNameAsString(), i); constants.putIfAbsent(v.getNameAsString(), i); })));
        }
        for (ClassOrInterfaceDeclaration c : types.values()) { AnnotationExpr a = annotation(c, "Converter"); if (a != null && "true".equals(String.valueOf(member(a, "autoApply")))) for (ClassOrInterfaceType t : c.getImplementedTypes()) if (t.getNameAsString().equals("AttributeConverter") && t.getTypeArguments().isPresent()) automatic.put(t.getTypeArguments().get().get(0).asString(), t.getTypeArguments().get().get(1)); }
        for (Source s : sources) for (ClassOrInterfaceDeclaration c : s.unit.findAll(ClassOrInterfaceDeclaration.class)) if (annotation(c, "Entity") != null) entity(s, c);
    }

    private Object parse(Path f) {
        String name = base.relativize(f).toString().replace('\\', '/');
        try {
            ParseResult<CompilationUnit> r = new JavaParser(new ParserConfiguration().setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21).setAttributeComments(false)).parse(f);
            if (r.isSuccessful() && r.getResult().isPresent()) return new Source(name, r.getResult().get(), r.getCommentsCollection().map(c -> List.copyOf(c.getComments())).orElse(List.of()));
        } catch (IOException e) { return "Fichier illisible, ignoré : " + name + " (" + e.getMessage() + ")"; }
        return "Fichier illisible, ignoré : " + name;
    }

    private static boolean skip(Path rel) {
        for (Path p : rel) if (p.toString().matches("target|build|out|node_modules|\\.git|\\.gradle|test|generated.*")) return true;
        return false;
    }

    // ---- Annotations and names -------------------------------------------------------------

    static AnnotationExpr annotation(NodeWithAnnotations<?> n, String name) { return n.getAnnotations().stream().filter(a -> a.getName().getIdentifier().equals(name)).findFirst().orElse(null); }

    static Expression member(AnnotationExpr a, String key) {
        if (a instanceof SingleMemberAnnotationExpr s) return key.equals("value") ? s.getMemberValue() : null;
        if (a instanceof NormalAnnotationExpr n) return n.getPairs().stream().filter(p -> p.getNameAsString().equals(key)).map(MemberValuePair::getValue).findFirst().orElse(null);
        return null;
    }

    private static List<AnnotationExpr> nested(Expression e) { return e == null ? List.of() : e instanceof ArrayInitializerExpr a ? a.getValues().stream().filter(AnnotationExpr.class::isInstance).map(AnnotationExpr.class::cast).toList() : e instanceof AnnotationExpr x ? List.of(x) : List.of(); }

    /** Several enums are often called Status: the one declared in the class, then in the file, then imported, then in the package. */
    private EnumDeclaration constantsOf(String type, Node from) {
        List<EnumDeclaration> all = enums.getOrDefault(type.replaceFirst("^.*\\.", ""), List.of());
        if (all.size() < 2) return all.isEmpty() ? null : all.get(0);
        CompilationUnit unit = from.findCompilationUnit().orElse(null);
        String own = from.findAncestor(ClassOrInterfaceDeclaration.class).flatMap(c -> c.getFullyQualifiedName()).orElse("") + "." + type, pack = unit == null ? "" : unit.getPackageDeclaration().map(p -> p.getNameAsString() + ".").orElse("") + type;
        List<String> names = new ArrayList<>(List.of(own, type, pack));
        if (unit != null) for (ImportDeclaration i : unit.getImports()) names.add(i.isAsterisk() ? i.getNameAsString() + "." + type : i.getNameAsString().endsWith("." + type.replaceFirst("\\..*", "")) ? i.getNameAsString().replaceFirst("\\w+$", "") + type : "");
        for (String n : names) for (EnumDeclaration e : all) if (e.getFullyQualifiedName().orElse("").equals(n)) return e;
        return all.stream().filter(e -> e.findCompilationUnit().orElse(null) == unit).findFirst().orElse(null);
    }

    private String text(Expression e) { return text(e, 0); }

    private String text(Expression e, int depth) {
        if (e == null || depth > 9) return null;
        if (e instanceof StringLiteralExpr s) return s.asString();
        if (e instanceof IntegerLiteralExpr i) return i.getValue();
        if (e instanceof EnclosedExpr x) return text(x.getInner(), depth + 1);
        if (e instanceof BinaryExpr b) { String l = text(b.getLeft(), depth + 1), r = text(b.getRight(), depth + 1); return l == null || r == null ? null : l + r; }
        Expression c = constants.get(e.toString().replaceAll("^.*\\.(\\w+\\.\\w+)$", "$1"));
        return c == null ? null : text(c, depth + 1);
    }

    private String text(AnnotationExpr a, String key) { String t = a == null ? null : text(member(a, key)); return t == null || t.isBlank() ? null : t; }

    private int number(AnnotationExpr a, String key, int otherwise) { String t = text(a, key); return t != null && t.matches("\\d+") ? Integer.parseInt(t) : otherwise; }

    private static boolean no(AnnotationExpr a, String key) { return a != null && "false".equals(String.valueOf(member(a, key))); }

    /** The name Hibernate sends to the database. */
    String physical(String name) {
        String n = name.replaceAll("[`\"]", "").replaceFirst("^.*\\.(?=\\w+$)", "");
        return (underscores ? n.replace('.', '_').replaceAll("([a-z])([A-Z])(?=[a-z])|([a-z])([A-Z])", "$1$3_$2$4") : n).toLowerCase(Locale.ROOT);
    }

    // ---- Entities --------------------------------------------------------------------------

    private ClassOrInterfaceDeclaration parent(ClassOrInterfaceDeclaration c) { return c.getExtendedTypes().isEmpty() ? null : types.get(c.getExtendedTypes(0).getNameAsString()); }

    private ClassOrInterfaceDeclaration parentEntity(ClassOrInterfaceDeclaration c) { for (ClassOrInterfaceDeclaration p = parent(c); p != null; p = parent(p)) if (annotation(p, "Entity") != null) return p; return null; }

    private String strategy(ClassOrInterfaceDeclaration c) {
        for (ClassOrInterfaceDeclaration p = c; p != null; p = parent(p)) { AnnotationExpr a = annotation(p, "Inheritance"); if (a != null) return String.valueOf(member(a, "strategy")).replaceAll("^.*\\.", ""); }
        return "SINGLE_TABLE";
    }

    String table(ClassOrInterfaceDeclaration c) {
        ClassOrInterfaceDeclaration up = parentEntity(c);
        if (up != null && strategy(c).equals("SINGLE_TABLE")) return table(up);
        String n = text(annotation(c, "Table"), "name"), e = text(annotation(c, "Entity"), "name");
        return physical(n != null ? n : e != null ? e : c.getNameAsString());
    }

    private void entity(Source s, ClassOrInterfaceDeclaration c) {
        String table = table(c), strategy = strategy(c);
        ClassOrInterfaceDeclaration up = parentEntity(c);
        if (strategy.equals("TABLE_PER_CLASS") && c.isAbstract()) return;
        boolean view = annotation(c, "Subselect") != null;
        if (view) return;
        List<Field> fields = new ArrayList<>();
        Mapping m = new Mapping(table, c.getNameAsString(), s, c, false, annotation(c, "Immutable") != null, fields);
        mappings.add(m);
        Map<String, AnnotationExpr> overrides = overrides(c.getAnnotations(), "");
        for (ClassOrInterfaceDeclaration t = c; t != null; t = parent(t)) {
            boolean mapped = annotation(t, "MappedSuperclass") != null, entity = annotation(t, "Entity") != null;
            if (t != c && entity && !strategy.equals("TABLE_PER_CLASS")) {
                // Columns of the parent belong to its own mapping; a joined table only repeats the key.
                if (strategy.equals("JOINED")) for (Field k : key(t)) { String n = text(annotation(c, "PrimaryKeyJoinColumn"), "name"); fields.add(new Field(table, n != null ? physical(n) : k.column, k.name, k.javaType, k.type, true, false, false, true, Set.of(), c, s, c)); }
                break;
            }
            if (t == c || mapped || entity) members(t).forEach(x -> map(x, "", table, overrides, up != null && strategy.equals("SINGLE_TABLE"), c, fields, 0));
        }
        if (strategy.equals("SINGLE_TABLE") && up == null && (annotation(c, "DiscriminatorColumn") != null || types.values().stream().anyMatch(x -> annotation(x, "Entity") != null && parentEntity(x) == c) && annotation(c, "DiscriminatorFormula") == null)) {
            AnnotationExpr d = annotation(c, "DiscriminatorColumn");
            String n = text(d, "name"), kind = String.valueOf(d == null ? null : member(d, "discriminatorType"));
            fields.add(new Field(table, n == null ? "dtype" : physical(n), "(type)", "discriminant", kind.endsWith("INTEGER") ? Type.of(Family.INTEGER, 4, "integer") : Type.of(Family.STRING, number(d, "length", 31), "varchar(" + number(d, "length", 31) + ")"), false, false, false, false, Set.of(), c, s, c));
        }
    }

    private Source source(ClassOrInterfaceDeclaration c) { return home.getOrDefault(c.getNameAsString(), sources.get(0)); }

    /** Fields, or getters when @Id is on a getter. */
    private List<Member> members(ClassOrInterfaceDeclaration c) {
        boolean getters = false;
        for (ClassOrInterfaceDeclaration t = c; t != null; t = parent(t)) if (t.getMethods().stream().anyMatch(m -> annotation(m, "Id") != null || annotation(m, "EmbeddedId") != null)) getters = true;
        List<Member> out = new ArrayList<>();
        if (getters) { for (MethodDeclaration m : c.getMethods()) if (m.getNameAsString().matches("(get|is)[A-Z].*") && m.getParameters().isEmpty() && !m.isStatic()) { String n = m.getNameAsString().replaceFirst("^(get|is)", ""); out.add(new Member(Character.toLowerCase(n.charAt(0)) + n.substring(1), m.getType(), m, m)); } }
        else for (FieldDeclaration f : c.getFields()) if (!f.isStatic() && !f.isTransient()) for (VariableDeclarator v : f.getVariables()) out.add(new Member(v.getNameAsString(), v.getType(), f, f));
        return out.stream().filter(m -> !m.has("Transient", "Formula", "Any")).toList();
    }

    private List<Field> key(ClassOrInterfaceDeclaration c) {
        List<Field> out = new ArrayList<>();
        for (ClassOrInterfaceDeclaration t = c; t != null; t = parent(t)) for (Member m : members(t)) if (m.has("Id", "EmbeddedId")) map(m, "", table(c), overrides(c.getAnnotations(), ""), false, c, out, 4);
        return out;
    }

    private static Map<String, AnnotationExpr> overrides(List<AnnotationExpr> all, String prefix) {
        Map<String, AnnotationExpr> out = new HashMap<>();
        for (AnnotationExpr a : all) {
            List<AnnotationExpr> each = a.getName().getIdentifier().matches("(Attribute|Association)Overrides") ? nested(member(a, "value")) : a.getName().getIdentifier().matches("(Attribute|Association)Override") ? List.of(a) : List.of();
            for (AnnotationExpr o : each) { Expression n = member(o, "name"), k = member(o, "column") != null ? member(o, "column") : member(o, "joinColumns"); if (n instanceof StringLiteralExpr s) nested(k).stream().findFirst().ifPresent(x -> out.put(prefix + s.asString(), x)); }
        }
        return out;
    }

    private void map(Member m, String path, String table, Map<String, AnnotationExpr> overrides, boolean shared, ClassOrInterfaceDeclaration owner, List<Field> out, int depth) {
        String type = m.type.asString().replaceAll("<.*>", ""), full = path + m.name;
        Source at = m.node.findCompilationUnit().flatMap(u -> sources.stream().filter(s -> s.unit == u).findFirst()).orElse(source(owner));
        if (depth > 6) return;
        if (m.has("OneToMany", "ManyToMany", "ElementCollection")) { if (depth < 4) collection(m, table, owner, at); return; }
        ClassOrInterfaceDeclaration target = types.get(type);
        if (m.has("ManyToOne", "OneToOne")) {
            AnnotationExpr r = m.a("ManyToOne") != null ? m.a("ManyToOne") : m.a("OneToOne");
            if (member(r, "mappedBy") != null || m.has("JoinTable", "JoinColumnsOrFormulas", "PrimaryKeyJoinColumn", "JoinFormula")) return;
            Expression te = member(r, "targetEntity");
            if (te != null) target = types.get(te.toString().replaceAll("\\.class$|^.*\\.(?=\\w+\\.class)", ""));
            if (target == null) return;
            List<AnnotationExpr> joins = overrides.containsKey(full) ? List.of(overrides.get(full)) : m.a("JoinColumns") != null ? nested(member(m.a("JoinColumns"), "value")) : m.a("JoinColumn") != null ? List.of(m.a("JoinColumn")) : List.of();
            List<Field> keys = key(target);
            for (int i = 0; i < Math.max(1, joins.size()); i++) {
                AnnotationExpr j = i < joins.size() ? joins.get(i) : null;
                String n = text(j, "name"), ref = text(j, "referencedColumnName");
                if (j != null && member(j, "name") != null && n == null) { warnings.add("Nom de colonne inconnu : " + owner.getNameAsString() + "." + full); continue; }
                Field k = ref != null && keys.stream().anyMatch(x -> x.column.equals(physical(ref))) ? keys.stream().filter(x -> x.column.equals(physical(ref))).findFirst().get() : ref == null && keys.size() == 1 ? keys.get(0) : null;
                if (k == null && n == null) continue;
                String def = text(j, "columnDefinition");
                boolean id = m.has("Id", "MapsId");
                out.add(new Field(table, n != null ? physical(n) : physical(m.name + "_" + k.column), full, type, def != null ? Type.sql(Sql.normal(def)) : k == null ? Type.UNKNOWN : k.type, !shared && (id || no(j, "nullable") || no(r, "optional") || m.has("NotNull")), false, false, id, Set.of(), owner, at, m.node));
            }
            return;
        }
        if (target != null && (m.has("Embedded", "EmbeddedId") || annotation(target, "Embeddable") != null)) {
            Map<String, AnnotationExpr> inner = new HashMap<>(overrides(m.at.getAnnotations(), full + "."));
            inner.putAll(overrides);
            boolean id = m.has("EmbeddedId");
            List<Field> parts = new ArrayList<>();
            for (ClassOrInterfaceDeclaration t = target; t != null; t = parent(t)) members(t).forEach(x -> map(x, full + ".", table, inner, shared, owner, parts, depth + 1));
            for (Field f : parts) out.add(id ? new Field(f.table, f.column, f.name, f.javaType, f.type, true, false, f.length, true, f.values, f.owner, f.source, f.node) : f);
            return;
        }
        AnnotationExpr col = overrides.getOrDefault(full, m.a("Column"));
        String n = text(col, "name"), other = text(col, "table"), def = text(col, "columnDefinition");
        if (col != null && member(col, "name") != null && n == null) { warnings.add("Nom de colonne inconnu : " + owner.getNameAsString() + "." + full); return; }
        boolean primitive = m.type.isPrimitiveType(), id = m.has("Id");
        Type t = type(m, col, def);
        EnumDeclaration e = constantsOf(type, m.node);
        Set<String> values = e != null && t.family() == Family.STRING && m.a("Convert") == null && !automatic.containsKey(type) ? e.getEntries().stream().map(x -> x.getNameAsString()).collect(Collectors.toCollection(LinkedHashSet::new)) : Set.of();
        out.add(new Field(other != null ? physical(other) : table, physical(n != null ? n : m.name), full, m.type.asString(), t, !shared && (id || no(col, "nullable") || m.has("NotNull", "NotBlank", "NotEmpty")), primitive && !id, col != null && member(col, "length") != null, id, values, owner, at, m.node));
    }

    /** Tables that hold only a link or a list of values. */
    private void collection(Member m, String table, ClassOrInterfaceDeclaration owner, Source at) {
        AnnotationExpr many = m.a("OneToMany") != null ? m.a("OneToMany") : m.a("ManyToMany");
        if (many != null && member(many, "mappedBy") != null) return;
        ClassOrInterfaceDeclaration target = m.type.findAll(ClassOrInterfaceType.class).stream().map(t -> types.get(t.getNameAsString())).filter(Objects::nonNull).reduce((a, b) -> b).orElse(null);
        List<Field> own = key(owner), fields = new ArrayList<>();
        String link;
        if (m.has("ElementCollection")) {
            AnnotationExpr t = m.a("CollectionTable");
            link = text(t, "name") != null ? physical(text(t, "name")) : physical(owner.getNameAsString() + "_" + m.name);
            joins(t, "joinColumns", own, physical(owner.getNameAsString()) + "_", link, m, owner, at, fields);
            com.github.javaparser.ast.type.Type last = m.type.isClassOrInterfaceType() ? m.type.asClassOrInterfaceType().getTypeArguments().map(a -> a.get(a.size() - 1)).orElse(null) : null;
            if (last == null) return;
            if (target != null && annotation(target, "Embeddable") != null) for (Member x : members(target)) map(x, m.name + ".", link, overrides(m.at.getAnnotations(), m.name + "."), false, owner, fields, 5);
            else map(new Member(m.name, last, values(m), m.node), "", link, Map.of(), false, owner, fields, 5);
        } else if (many == m.a("OneToMany") && m.a("JoinColumn") != null) {
            if (target == null || text(m.a("JoinColumn"), "name") == null || own.size() != 1) return;
            link = table(target);
            fields.add(new Field(link, physical(text(m.a("JoinColumn"), "name")), m.name, owner.getNameAsString(), own.get(0).type, false, false, false, false, Set.of(), owner, at, m.node));
        } else {
            if (target == null) return;
            AnnotationExpr t = m.a("JoinTable");
            link = text(t, "name") != null ? physical(text(t, "name")) : table + "_" + table(target);
            joins(t, "joinColumns", own, physical(owner.getNameAsString()) + "_", link, m, owner, at, fields);
            joins(t, "inverseJoinColumns", key(target), physical(m.name) + "_", link, m, owner, at, fields);
        }
        mappings.add(new Mapping(link, owner.getNameAsString() + "." + m.name, at, m.node, true, false, fields));
    }

    /** The annotations of a collection, without the one that makes it a collection. */
    private static NodeWithAnnotations<?> values(Member m) {
        FieldDeclaration f = new FieldDeclaration();
        m.at.getAnnotations().stream().filter(a -> !a.getName().getIdentifier().matches("ElementCollection|CollectionTable")).forEach(a -> f.addAnnotation(a.clone()));
        return f;
    }

    private void joins(AnnotationExpr table, String key, List<Field> keys, String prefix, String link, Member m, ClassOrInterfaceDeclaration owner, Source at, List<Field> out) {
        List<AnnotationExpr> given = table == null ? List.of() : nested(member(table, key));
        for (int i = 0; i < Math.max(given.size(), given.isEmpty() ? keys.size() : 0); i++) {
            String n = i < given.size() ? text(given.get(i), "name") : null;
            Field k = keys.size() > i ? keys.get(i) : null;
            if (n == null && k == null) continue;
            out.add(new Field(link, n != null ? physical(n) : physical(prefix + k.column), m.name, "clé", k == null ? Type.UNKNOWN : k.type, true, false, false, true, Set.of(), owner, at, m.node));
        }
    }

    // ---- Types -----------------------------------------------------------------------------

    private Type type(Member m, AnnotationExpr col, String definition) {
        if (definition != null) { Matcher d = Pattern.compile("^(.*?)(?= (?:not null|null|default|unique|check|primary key|generated|collate)\\b|$)").matcher(Sql.normal(definition)); if (d.find()) return Type.sql(d.group(1)); }
        int length = number(col, "length", 255), precision = number(col, "precision", 0), scale = number(col, "scale", 0);
        Type text = length > 32600 ? Type.of(Family.STRING, -1, "text") : Type.of(Family.STRING, length, "varchar(" + length + ")");
        AnnotationExpr code = m.a("JdbcTypeCode");
        if (code != null) return switch (String.valueOf(member(code, "value")).replaceAll("^.*\\.", "")) {
            case "JSON" -> Type.of(Family.JSON, -1, "jsonb");
            case "VARCHAR", "CHAR", "NVARCHAR" -> text;
            case "LONGVARCHAR", "LONG32VARCHAR", "CLOB" -> Type.of(Family.STRING, -1, "text");
            case "UUID" -> Type.of(Family.UUID, -1, "uuid");
            case "ARRAY" -> Type.of(Family.ARRAY, -1, "array");
            case "TINYINT", "SMALLINT" -> Type.of(Family.INTEGER, 2, "smallint");
            case "INTEGER" -> Type.of(Family.INTEGER, 4, "integer");
            case "BIGINT" -> Type.of(Family.INTEGER, 8, "bigint");
            default -> Type.UNKNOWN;
        };
        if (m.has("Type", "JdbcType", "JavaType", "CompositeType", "TimeZoneStorage")) return Type.UNKNOWN;
        String java = m.type.asString();
        AnnotationExpr convert = m.a("Convert");
        if (convert != null && !"true".equals(String.valueOf(member(convert, "disableConversion")))) {
            Expression by = member(convert, "converter") != null ? member(convert, "converter") : member(convert, "value");
            ClassOrInterfaceDeclaration c = by == null ? null : types.get(by.toString().replaceAll("\\.class$", "").replaceAll("^.*\\.", ""));
            java = null;
            for (; c != null && java == null; c = parent(c)) for (ClassOrInterfaceType t : c.getImplementedTypes()) if (t.getNameAsString().equals("AttributeConverter") && t.getTypeArguments().isPresent()) java = t.getTypeArguments().get().get(1).asString();
            if (java == null) return Type.UNKNOWN;
        } else if (automatic.containsKey(java)) java = automatic.get(java).asString();
        else if (constantsOf(java, m.node) != null) return m.a("Enumerated") != null && m.a("Enumerated").toString().contains("STRING") ? text : Type.of(Family.INTEGER, 2, "smallint");
        if (m.has("Lob")) return java.equals("String") ? Type.of(Family.STRING, -1, "@Lob") : Type.of(Family.BINARY, -1, "@Lob");
        if (m.a("Temporal") != null) { String t = m.a("Temporal").toString(); return t.contains("TIMESTAMP") ? Type.of(Family.TIMESTAMP, -1, "timestamp") : t.contains("DATE") ? Type.of(Family.DATE, -1, "date") : Type.of(Family.TIME, -1, "time"); }
        return switch (java.replaceFirst("^.*\\.(?=\\w)", "")) {
            case "String" -> text;
            case "char", "Character" -> Type.of(Family.STRING, 1, "char(1)");
            case "long", "Long" -> Type.of(Family.INTEGER, 8, "bigint");
            case "int", "Integer", "Year" -> Type.of(Family.INTEGER, 4, "integer");
            case "short", "Short", "byte", "Byte" -> Type.of(Family.INTEGER, 2, "smallint");
            case "BigDecimal" -> precision == 0 ? new Type(Family.DECIMAL, -1, -1, false, "numeric") : new Type(Family.DECIMAL, precision, scale, false, "numeric(" + precision + "," + scale + ")");
            case "BigInteger" -> Type.of(Family.DECIMAL, -1, "numeric");
            case "double", "Double" -> Type.of(Family.FLOAT, 8, "double precision");
            case "float", "Float" -> Type.of(Family.FLOAT, 4, "real");
            case "boolean", "Boolean", "AtomicBoolean" -> Type.of(Family.BOOLEAN, -1, "boolean");
            case "UUID" -> Type.of(Family.UUID, -1, "uuid");
            case "LocalDate" -> Type.of(Family.DATE, -1, "date");
            case "LocalTime" -> Type.of(Family.TIME, -1, "time");
            case "LocalDateTime", "Timestamp", "Date", "Calendar" -> Type.of(Family.TIMESTAMP, -1, "timestamp");
            case "Instant", "OffsetDateTime", "ZonedDateTime" -> new Type(Family.TIMESTAMP, -1, -1, true, "timestamp with time zone");
            case "byte[]", "Byte[]" -> Type.of(Family.BINARY, -1, "bytea");
            case "String[]", "Long[]", "Integer[]", "long[]", "int[]", "UUID[]" -> Type.of(Family.ARRAY, -1, "array");
            default -> Type.UNKNOWN;
        };
    }
}
