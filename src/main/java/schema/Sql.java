package schema;

import java.util.*;
import java.util.regex.*;

/** Just enough SQL reading: split into statements, drop comments and tell words from strings. */
final class Sql {
    record Statement(String text, int line) {}

    private Sql() {}

    static List<Statement> split(String sql, int firstLine) {
        List<Statement> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int line = firstLine, start = -1;
        for (int i = 0; i < sql.length(); ) {
            char c = sql.charAt(i);
            int end = i + 1;
            boolean comment = false;
            if (sql.startsWith("--", i)) { end = until(sql, "\n", i, false); comment = true; }
            else if (sql.startsWith("/*", i)) { end = until(sql, "*/", i + 2, true); comment = true; }
            else if (c == '\'' || c == '"') end = until(sql, String.valueOf(c), i + 1, true);
            else if (c == '$') {
                int close = sql.indexOf('$', i + 1);
                if (close > 0 && sql.substring(i + 1, close).matches("\\w*")) { String tag = sql.substring(i, close + 1); end = until(sql, tag, close + 1, true); }
            }
            String piece = sql.substring(i, end);
            if (c == ';' ) { add(out, cur, start); start = -1; }
            else if (comment) cur.append(' ');
            else { if (start < 0 && !piece.isBlank()) start = line; cur.append(piece); }
            line += (int) piece.chars().filter(x -> x == '\n').count();
            i = end;
        }
        add(out, cur, start);
        return out;
    }

    private static final Pattern DO = Pattern.compile("(?is)^do\\s+(?:language\\s+'?\\w+'?\\s+)?(\\$\\w*\\$)(.*?)\\1.*$");
    /** What may stand before a statement in PL/pgSQL. */
    private static final Pattern CONTROL = Pattern.compile("(?is)^(?:<<\\w+>>|begin\\b|else\\b(?!\\s*if)|loop\\b|exception\\b(?=\\s+when\\b)|when\\b.*?\\bthen\\b|(?:if|elsif|elseif)\\b.*?\\bthen\\b|(?:for|foreach|while)\\b.*?\\bloop\\b)\\s*");
    private static final Pattern EXECUTE = Pattern.compile("(?is)^execute\\s+(?:'((?:[^']|'')*)'|(\\$\\w*\\$)(.*?)\\2)\\s*$");

    /** The statements run by a DO block, or nothing for another statement. */
    static List<Statement> block(Statement st) {
        Matcher m = DO.matcher(st.text());
        if (!m.matches()) return List.of();
        List<Statement> out = new ArrayList<>();
        boolean declaring = false;
        for (Statement s : split(m.group(2), st.line() + lines(st.text().substring(0, m.start(2))))) {
            String text = s.text();
            int line = s.line();
            if (text.matches("(?is)declare\\b.*")) declaring = true;
            if (declaring) {
                // Declarations end with the first BEGIN.
                if (!text.matches("(?is)begin\\b.*")) continue;
                declaring = false;
            }
            for (Matcher c = CONTROL.matcher(text); c.find(); c = CONTROL.matcher(text)) { line += lines(c.group()); text = text.substring(c.end()); }
            Matcher e = EXECUTE.matcher(text);
            if (e.matches()) { line += lines(text.substring(0, Math.max(e.start(1), e.start(3)))); out.addAll(split(e.group(1) != null ? e.group(1).replace("''", "'") : e.group(3), line)); }
            else if (!text.isBlank()) out.add(new Statement(text, line));
        }
        return out;
    }

    private static int lines(String s) { return (int) s.chars().filter(x -> x == '\n').count(); }

    private static int until(String s, String end, int from, boolean include) {
        int i = s.indexOf(end, from);
        return i < 0 ? s.length() : include ? i + end.length() : i;
    }

    private static void add(List<Statement> out, StringBuilder cur, int line) {
        String s = cur.toString().strip();
        if (!s.isEmpty() && !s.equals("/")) out.add(new Statement(s, line));
        cur.setLength(0);
    }

    /** Lower case, single spaces, string contents removed: safe to search with regular expressions. */
    static String normal(String sql) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (c == '\'') { i = until(sql, "'", i + 1, true) - 1; out.append("''"); }
            else if (c != '"') out.append(Character.isWhitespace(c) ? ' ' : Character.toLowerCase(c));
        }
        return out.toString().replaceAll(" +", " ").replaceAll(" ?([(),]) ?", "$1").replace("(", " (").replace(")", ") ").replaceAll(" +", " ").strip();
    }

    /** Splits on commas that are not inside parentheses. */
    static List<String> list(String s) {
        List<String> out = new ArrayList<>();
        int depth = 0, from = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') depth--;
            else if (c == ',' && depth == 0) { out.add(s.substring(from, i).strip()); from = i + 1; }
        }
        out.add(s.substring(from).strip());
        return out;
    }
}
