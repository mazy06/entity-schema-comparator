package schema;

import java.util.List;

/**
 * One difference between an entity and the migrations.
 * @param entity what the code says; @param column what the migrations say; @param place where they say it; @param sql the migration to write, or empty
 */
public record Finding(String rule, Severity severity, String title, String file, int line, String where, String why, String fix, String code, Side entity, Side column, String place, String sql) {
    public enum Severity {
        HIGH("Élevé"), MEDIUM("Moyen"), LOW("Faible");

        public final String label;
        Severity(String label) { this.label = label; }
    }

    /** One of the two sides of the picture. */
    public record Side(String label, String note) {}
}
