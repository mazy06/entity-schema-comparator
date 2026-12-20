package schema;

import java.util.*;
import java.util.regex.*;

/**
 * A column type, reduced to what matters for a comparison.
 * @param size bytes of a number, length of a string, precision of a decimal; -1 when not limited or unknown
 */
record Type(Family family, int size, int scale, boolean zone, String text) {
    enum Family { BOOLEAN, INTEGER, DECIMAL, FLOAT, STRING, UUID, DATE, TIME, TIMESTAMP, JSON, BINARY, ARRAY, INTERVAL, OTHER, UNKNOWN }

    static final Type UNKNOWN = of(Family.UNKNOWN, -1, "?");

    static Type of(Family f, int size, String text) { return new Type(f, size, -1, false, text); }

    private static final Pattern SQL = Pattern.compile("^([a-z_][\\w. ]*?) ?(?:\\((\\d+|max)(?: ?(?:char|byte))?(?:,(-?\\d+))? ?\\))?( with(?:out)? time zone)?( ?\\[\\d*])*(?: unsigned)?$");

    /** Reads an SQL or Liquibase type, such as "varchar (50)" or "timestamp with time zone". */
    static Type sql(String raw) {
        String t = raw.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").replace("java.sql.types.", "").replaceAll("\\{autoincrement:\\w+}", "").strip();
        if (t.endsWith("]") || t.startsWith("_") || t.endsWith(" array")) return of(Family.ARRAY, -1, t);
        Matcher m = SQL.matcher(t);
        if (!m.matches()) return of(Family.OTHER, -1, t);
        String name = m.group(1).strip(), text = t.replace(" (", "(");
        int a = m.group(2) == null || m.group(2).equals("max") ? -1 : Integer.parseInt(m.group(2)), b = m.group(3) == null ? -1 : Integer.parseInt(m.group(3));
        return switch (name) {
            case "bool", "boolean", "bit" -> of(Family.BOOLEAN, -1, text);
            case "tinyint" -> a == 1 ? of(Family.BOOLEAN, -1, text) : of(Family.INTEGER, 2, text);
            case "smallint", "int2", "smallserial", "serial2" -> of(Family.INTEGER, 2, text);
            case "int", "integer", "int4", "serial", "serial4", "mediumint" -> of(Family.INTEGER, 4, text);
            case "bigint", "int8", "bigserial", "serial8" -> of(Family.INTEGER, 8, text);
            case "decimal", "numeric", "number", "dec" -> new Type(Family.DECIMAL, a, a < 0 ? -1 : Math.max(b, 0), false, text);
            case "currency", "money" -> of(Family.DECIMAL, -1, text);
            case "real", "float4" -> of(Family.FLOAT, 4, text);
            case "double", "double precision", "float8", "float" -> of(Family.FLOAT, 8, text);
            case "varchar", "character varying", "char", "character", "nvarchar", "nchar", "varchar2", "nvarchar2", "bpchar" -> of(Family.STRING, a < 0 && name.matches("n?char|character") ? 1 : a, text);
            case "text", "clob", "nclob", "longtext", "mediumtext", "tinytext", "citext", "ntext", "longvarchar", "longnvarchar" -> of(Family.STRING, -1, text);
            case "uuid", "uniqueidentifier" -> of(Family.UUID, -1, text);
            case "date" -> of(Family.DATE, -1, text);
            case "time", "timetz", "time without time zone", "time with time zone" -> of(Family.TIME, -1, text);
            case "timestamp", "datetime", "datetime2", "smalldatetime", "timestamp without time zone", "timestamptz", "timestamp with time zone", "timestamp with timezone", "timestamp_with_timezone", "datetimeoffset" ->
                new Type(Family.TIMESTAMP, -1, -1, name.matches(".*(tz|with time ?zone|_with_timezone|offset)") || " with time zone".equals(m.group(4)), text);
            case "json", "jsonb" -> of(Family.JSON, -1, text);
            case "bytea", "blob", "longblob", "mediumblob", "binary", "varbinary", "oid", "image", "longvarbinary" -> of(Family.BINARY, -1, text);
            case "interval" -> of(Family.INTERVAL, -1, text);
            default -> of(Family.OTHER, -1, text);
        };
    }

    boolean unlimited() { return family == Family.STRING && size < 0; }

    /** Would Hibernate read and write this column without a conversion error? */
    boolean fits(Type column) {
        if (family == Family.UNKNOWN || column.family == Family.UNKNOWN || family == column.family) return true;
        // A type created in the database, such as an enum or a domain: only its author knows.
        if (column.family == Family.OTHER || family == Family.OTHER) return true;
        if (family == Family.STRING && text.startsWith("@Lob")) return column.family == Family.BINARY;
        return Set.of(family, column.family).equals(Set.of(Family.DECIMAL, Family.FLOAT));
    }
}
