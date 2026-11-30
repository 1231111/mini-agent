package com.miniagent.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Audits and completes the durable outbox indexes and timestamp precision on
 * stores where V17–V19 were recorded successful despite DDL being only partly
 * applied. Every table and existing named index is checked before DDL starts.
 * Data is never deleted or rewritten; ambiguous or conflicting structure fails
 * the migration and must be resolved by an operator.
 */
public class V53__DurableOutboxSchemaAudit extends BaseJavaMigration {
    private static final List<Outbox> OUTBOXES = List.of(
            new Outbox("agent_procedure_definition_outbox", List.of(
                    new Column("tenant_id", "CHARACTER VARYING", 64, false),
                    new Column("procedure_id", "BIGINT", 0, false),
                    new Column("procedure_version", "INTEGER", 0, false),
                    new Column("status", "CHARACTER VARYING", 16, false),
                    new Column("next_attempt_at", "DATETIME", 6, false),
                    new Column("created_at", "DATETIME", 6, false),
                    new Column("updated_at", "DATETIME", 6, false)),
                    List.of(new Index("ux_apdo_version", true,
                                    List.of("tenant_id", "procedure_id", "procedure_version")),
                            new Index("idx_apdo_pending", false,
                                    List.of("status", "next_attempt_at")))),
            new Outbox("agent_project_authorization_outbox", List.of(
                    new Column("tenant_id", "CHARACTER VARYING", 64, false),
                    new Column("project_id", "CHARACTER VARYING", 128, false),
                    new Column("authorization_version", "BIGINT", 0, false),
                    new Column("status", "CHARACTER VARYING", 16, false),
                    new Column("next_attempt_at", "DATETIME", 6, false),
                    new Column("created_at", "DATETIME", 6, false),
                    new Column("updated_at", "DATETIME", 6, false)),
                    List.of(new Index("ux_apao_version", true,
                                    List.of("tenant_id", "project_id", "authorization_version")),
                            new Index("idx_apao_pending", false,
                                    List.of("status", "next_attempt_at")))),
            new Outbox("agent_failure_evidence_outbox", List.of(
                    new Column("tenant_id", "CHARACTER VARYING", 64, false),
                    new Column("user_id", "BIGINT", 0, false),
                    new Column("session_id", "CHARACTER VARYING", 100, false),
                    new Column("task_id", "BIGINT", 0, false),
                    new Column("node_id", "CHARACTER VARYING", 128, false),
                    new Column("procedure_id", "BIGINT", 0, false),
                    new Column("procedure_version", "INTEGER", 0, false),
                    new Column("status", "CHARACTER VARYING", 16, false),
                    new Column("next_attempt_at", "DATETIME", 6, false),
                    new Column("lease_until", "DATETIME", 6, true),
                    new Column("created_at", "DATETIME", 6, false),
                    new Column("updated_at", "DATETIME", 6, false)),
                    List.of(new Index("ux_afeo_source", true,
                                    List.of("tenant_id", "user_id", "session_id", "task_id", "node_id",
                                            "procedure_id", "procedure_version")),
                            new Index("idx_afeo_due", false,
                                    List.of("status", "next_attempt_at")))));

    @Override
    public String getDescription() {
        return "audit and repair durable outbox indexes and timestamp defaults";
    }

    @Override
    public void migrate(Context context) throws Exception {
        Connection connection = context.getConnection();
        String quote = connection.getMetaData().getIdentifierQuoteString();
        if (quote == null || quote.isBlank()) {
            throw new IllegalStateException("V53 requires database identifier quoting for safe metadata-driven DDL");
        }

        // Preflight all three outboxes and all candidate unique keys before the
        // first ALTER/CREATE, avoiding predictable partial repair across tables.
        List<Audit> audits = new ArrayList<>();
        for (Outbox outbox : OUTBOXES) {
            String actualTable = findTable(connection, outbox.table());
            if (actualTable == null) {
                throw new IllegalStateException("V53_EXPECTED_OUTBOX_TABLE_MISSING: " + outbox.table());
            }
            Map<String, ColumnMetadata> columns = readColumns(connection, actualTable);
            for (Column expected : outbox.columns()) {
                validateColumn(connection, actualTable, expected, columns);
                ColumnMetadata actual = columns.get(normalize(expected.name()));
                if (expected.typeName().equals("DATETIME") && expected.nullable()
                        && actual.defaultValue() != null && !actual.defaultValue().isBlank()) {
                    throw new IllegalStateException("V53_NULLABLE_DATETIME_DEFAULT_MISMATCH: "
                            + outbox.table() + "." + expected.name());
                }
            }
            Map<String, IndexMetadata> indexes = readIndexes(connection, actualTable);
            for (Index expected : outbox.indexes()) {
                IndexMetadata named = indexes.get(normalize(expected.name()));
                if (named != null && !matches(named, expected)) {
                    throw new IllegalStateException("V53_NAMED_INDEX_DEFINITION_MISMATCH: "
                            + outbox.table() + "." + expected.name());
                }
                List<IndexMetadata> exact = indexes.values().stream()
                        .filter(index -> matches(index, expected)).toList();
                if (exact.size() > 1) {
                    throw new IllegalStateException("V53_DUPLICATE_EQUIVALENT_INDEXES: "
                            + outbox.table() + "." + expected.name());
                }
                if (expected.unique() && exact.isEmpty()) {
                    rejectDuplicateRows(connection, actualTable, expected, columns);
                }
                audits.add(new Audit(outbox, actualTable, expected, named, exact.isEmpty()));
            }
        }

        // ALTER ... SET DEFAULT changes only future inserts; all existing rows
        // and their timestamps remain untouched on H2 and MySQL.
        for (Outbox outbox : OUTBOXES) {
            String table = findTable(connection, outbox.table());
            for (Column column : outbox.columns().stream()
                    .filter(column -> column.typeName().equals("DATETIME") && !column.nullable()).toList()) {
                ColumnMetadata actual = readColumns(connection, table).get(normalize(column.name()));
                if (!hasFractionalCurrentTimestamp(actual.defaultValue())) {
                    boolean mysql = connection.getMetaData().getDatabaseProductName()
                            .toLowerCase(Locale.ROOT).contains("mysql");
                    execute(connection, "ALTER TABLE " + quote(quote, table) + " ALTER COLUMN "
                            + quote(quote, actual.name()) + " SET DEFAULT "
                            + (mysql ? "(CURRENT_TIMESTAMP(6))" : "CURRENT_TIMESTAMP(6)"));
                }
            }
        }

        for (Audit audit : audits) {
            if (!audit.missing()) continue;
            Index index = audit.expected();
            Map<String, ColumnMetadata> actualColumns = readColumns(connection, audit.table());
            String columns = String.join(", ", index.columns().stream().map(column -> {
                ColumnMetadata actual = actualColumns.get(normalize(column));
                if (actual == null) throw new IllegalStateException("V53_EXPECTED_COLUMN_MISSING: "
                        + audit.outbox().table() + "." + column);
                return quote(quote, actual.name());
            }).toList());
            execute(connection, "CREATE " + (index.unique() ? "UNIQUE " : "") + "INDEX "
                    + quote(quote, index.name()) + " ON " + quote(quote, audit.table()) + " (" + columns + ")");
            Map<String, IndexMetadata> after = readIndexes(connection, audit.table());
            IndexMetadata created = after.get(normalize(index.name()));
            if (created == null || !matches(created, index)) {
                throw new IllegalStateException("V53_CREATED_INDEX_VERIFICATION_FAILED: "
                        + audit.outbox().table() + "." + index.name());
            }
        }

        for (Outbox outbox : OUTBOXES) {
            String table = findTable(connection, outbox.table());
            Map<String, ColumnMetadata> columns = readColumns(connection, table);
            for (Column expected : outbox.columns()) {
                if (expected.typeName().equals("DATETIME") && !expected.nullable()) {
                    ColumnMetadata actual = columns.get(normalize(expected.name()));
                    if (!hasFractionalCurrentTimestamp(actual.defaultValue())) {
                        throw new IllegalStateException("V53_TIMESTAMP_DEFAULT_VERIFICATION_FAILED: "
                                + outbox.table() + "." + expected.name());
                    }
                }
            }
            Map<String, IndexMetadata> indexes = readIndexes(connection, table);
            for (Index expected : outbox.indexes()) {
                if (indexes.values().stream().noneMatch(index -> matches(index, expected))) {
                    throw new IllegalStateException("V53_INDEX_VERIFICATION_FAILED: "
                            + outbox.table() + "." + expected.name());
                }
            }
        }
    }

    private static String findTable(Connection connection, String expected) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        String catalog = connection.getCatalog(), schema = connection.getSchema();
        try (ResultSet tables = metadata.getTables(catalog, schema, "%", new String[]{"TABLE"})) {
            while (tables.next()) {
                String name = tables.getString("TABLE_NAME"), tableSchema = tables.getString("TABLE_SCHEM");
                if (tableSchema != null && (tableSchema.equalsIgnoreCase("information_schema")
                        || tableSchema.equalsIgnoreCase("mysql") || tableSchema.equalsIgnoreCase("performance_schema")
                        || tableSchema.equalsIgnoreCase("sys"))) continue;
                if (expected.equalsIgnoreCase(name)) return name;
            }
        }
        return null;
    }

    private static Map<String, ColumnMetadata> readColumns(Connection connection, String table) throws SQLException {
        Map<String, ColumnMetadata> result = new LinkedHashMap<>();
        DatabaseMetaData metadata = connection.getMetaData();
        String product = metadata.getDatabaseProductName();
        boolean mysql = product != null && product.toLowerCase(Locale.ROOT).contains("mysql");
        Map<String, DateTimeMetadata> mysqlDateTimes = mysql ? readMySqlDateTimes(connection, table) : Map.of();
        try (ResultSet columns = metadata.getColumns(connection.getCatalog(), connection.getSchema(), table, "%")) {
            while (columns.next()) {
                String actualTable = columns.getString("TABLE_NAME");
                if (!table.equalsIgnoreCase(actualTable)) continue;
                String name = columns.getString("COLUMN_NAME");
                String type = normalizeType(columns.getString("TYPE_NAME"));
                int scale = columns.getInt("DECIMAL_DIGITS");
                boolean missingScale = columns.wasNull();
                if (mysql && (type.equals("DATETIME") || type.equals("TIMESTAMP"))) {
                    DateTimeMetadata catalog = mysqlDateTimes.remove(normalize(name));
                    if (catalog == null || !catalog.type().equals(type)) {
                        throw new SQLException("V53_DATETIME_METADATA_MISMATCH: " + table + "." + name);
                    }
                    scale = catalog.precision();
                } else if (!mysql && (type.equals("DATETIME") || type.equals("TIMESTAMP")) && missingScale) {
                    throw new SQLException("V53_DATETIME_PRECISION_UNAVAILABLE: " + table + "." + name);
                }
                int nullable = columns.getInt("NULLABLE");
                if (columns.wasNull() || (nullable != DatabaseMetaData.columnNoNulls
                        && nullable != DatabaseMetaData.columnNullable)) {
                    throw new SQLException("V53_NULLABILITY_UNAVAILABLE: " + table + "." + name);
                }
                ColumnMetadata prior = result.put(normalize(name), new ColumnMetadata(name,
                        type, columns.getInt("COLUMN_SIZE"), scale, nullable == DatabaseMetaData.columnNullable,
                        columns.getString("COLUMN_DEF")));
                if (prior != null) throw new SQLException("Ambiguous duplicate column metadata for " + table + "." + name);
            }
        }
        if (!mysqlDateTimes.isEmpty()) throw new SQLException("V53_DATETIME_METADATA_MISMATCH: " + table);
        return result;
    }

    /** Connector/J can report NULL DECIMAL_DIGITS for DATETIME; use the server catalog. */
    private static Map<String, DateTimeMetadata> readMySqlDateTimes(Connection connection, String table)
            throws SQLException {
        String catalog = connection.getCatalog();
        if (catalog == null || catalog.isBlank()) throw new SQLException("V53_MYSQL_CATALOG_UNAVAILABLE");
        Map<String, DateTimeMetadata> result = new LinkedHashMap<>();
        try (var statement = connection.prepareStatement("SELECT column_name, data_type, datetime_precision"
                + " FROM information_schema.columns WHERE table_schema = ? AND table_name = ?"
                + " AND data_type IN ('datetime', 'timestamp')")) {
            statement.setString(1, catalog);
            statement.setString(2, table);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String name = rows.getString("column_name");
                    String type = normalizeType(rows.getString("data_type"));
                    int precision = rows.getInt("datetime_precision");
                    if (name == null || name.isBlank() || rows.wasNull() || precision < 0 || precision > 6
                            || result.put(normalize(name), new DateTimeMetadata(type, precision)) != null) {
                        throw new SQLException("V53_DATETIME_PRECISION_UNAVAILABLE: " + table + "." + name);
                    }
                }
            }
        }
        return result;
    }

    private static Map<String, IndexMetadata> readIndexes(Connection connection, String table) throws SQLException {
        Map<String, MutableIndex> mutable = new LinkedHashMap<>();
        Map<String, IndexProperties> properties = readIndexProperties(connection, table);
        DatabaseMetaData metadata = connection.getMetaData();
        try (ResultSet rows = metadata.getIndexInfo(connection.getCatalog(), connection.getSchema(), table,
                false, false)) {
            while (rows.next()) {
                String actualTable = rows.getString("TABLE_NAME"), name = rows.getString("INDEX_NAME");
                if (!table.equalsIgnoreCase(actualTable) || name == null) continue;
                boolean unique = !rowsBoolean(rows, "NON_UNIQUE");
                MutableIndex index = mutable.computeIfAbsent(normalize(name), ignored -> new MutableIndex(name, unique));
                if (index.unique != unique) throw new SQLException("Inconsistent uniqueness metadata for " + table + "." + name);
                short type = rows.getShort("TYPE");
                if (type == DatabaseMetaData.tableIndexHashed) index.unsupportedPhysicalStructure = true;
                String column = rows.getString("COLUMN_NAME");
                short position = rows.getShort("ORDINAL_POSITION");
                if (rows.wasNull() || position < 1 || !index.seenPositions.add((int) position)) {
                    throw new SQLException("Invalid JDBC index position for " + table + "." + name);
                }
                IndexProperties property = properties.get(normalize(name));
                if (property == null && connection.getMetaData().getDatabaseProductName()
                        .toLowerCase(Locale.ROOT).contains("h2")) {
                    property = new IndexProperties(java.util.Set.of(), "BTREE", true, null);
                }
                if (property == null) throw new SQLException("Missing physical index metadata for " + table + "." + name);
                if (property.parts() != null) {
                    String catalogColumn = property.parts().get((int) position);
                    if (catalogColumn == null || (!catalogColumn.isEmpty()
                            && (column == null || !catalogColumn.equals(normalize(column))))) {
                        throw new SQLException("V53_INDEX_METADATA_MISMATCH: " + table + "." + name);
                    }
                    if (catalogColumn.isEmpty()) index.unsupportedPhysicalStructure = true;
                }
                if (column == null) {
                    index.unsupportedPhysicalStructure = true;
                    continue;
                }
                String direction = rows.getString("ASC_OR_DESC");
                String filter = rows.getString("FILTER_CONDITION");
                boolean prefix = property.prefixPositions().contains((int) position);
                index.unsupportedPhysicalStructure |= prefix || !property.visible() || !property.type().equals("BTREE");
                index.columns.add(new IndexColumn(position, normalize(column),
                        normalizeDirection(direction), filter == null || filter.isBlank() ? null : filter, prefix));
            }
        }
        Map<String, IndexMetadata> result = new LinkedHashMap<>();
        for (MutableIndex index : mutable.values()) {
            IndexProperties property = properties.get(normalize(index.name));
            if (property != null && !property.parts().keySet().equals(index.seenPositions)) {
                throw new SQLException("V53_INDEX_METADATA_MISMATCH: " + table + "." + index.name);
            }
            index.columns.sort(Comparator.comparingInt(IndexColumn::position));
            for (int i = 0; i < index.columns.size(); i++) {
                if (index.columns.get(i).position() != i + 1) {
                    throw new IllegalStateException("V53_NONCONTIGUOUS_INDEX_METADATA: " + table + "." + index.name);
                }
            }
            result.put(normalize(index.name), new IndexMetadata(index.name, index.unique,
                    index.columns.stream().map(IndexColumn::name).toList(), index.columns.stream().anyMatch(column ->
                    !column.direction().equals("A") || column.filter() != null || column.prefix())
                    || index.unsupportedPhysicalStructure));
        }
        if (!properties.isEmpty() && !properties.keySet().equals(mutable.keySet())) {
            throw new SQLException("V53_INDEX_METADATA_MISMATCH: " + table);
        }
        return result;
    }

    /** JDBC omits index type, visibility and prefix length; inspect MySQL's catalog explicitly. */
    private static Map<String, IndexProperties> readIndexProperties(Connection connection, String table)
            throws SQLException {
        String product = connection.getMetaData().getDatabaseProductName();
        if (product != null && product.toLowerCase(Locale.ROOT).contains("h2")) return Map.of();
        if (product == null || !product.toLowerCase(Locale.ROOT).contains("mysql")) {
            throw new SQLException("V53 supports H2 and MySQL index metadata only; refusing unverified index shape");
        }
        Map<String, MutableIndexProperties> mutable = new LinkedHashMap<>();
        try (var statement = connection.prepareStatement("SELECT index_name, seq_in_index, sub_part, index_type, is_visible, column_name, expression"
                + " FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = ?")) {
            statement.setString(1, table);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String name = rows.getString("index_name");
                    String type = rowsString(rows, "index_type");
                    boolean visible = "YES".equalsIgnoreCase(rowsString(rows, "is_visible"));
                    MutableIndexProperties property = mutable.computeIfAbsent(normalize(name), ignored ->
                            new MutableIndexProperties(type, visible));
                    if (!property.type.equalsIgnoreCase(type) || property.visible != visible) {
                        throw new SQLException("Inconsistent physical index properties for " + table + "." + name);
                    }
                    int position = rows.getInt("seq_in_index");
                    if (rows.wasNull() || position < 1) throw new SQLException("Invalid catalog index position for " + table + "." + name);
                    String column = rows.getString("column_name"), expression = rows.getString("expression");
                    if ((column == null || column.isBlank()) == (expression == null || expression.isBlank())
                            || property.parts.putIfAbsent(position, column == null ? "" : normalize(column)) != null) {
                        throw new SQLException("Invalid catalog index part for " + table + "." + name);
                    }
                    rows.getInt("sub_part");
                    if (!rows.wasNull()) property.prefixPositions.add(position);
                }
            }
        }
        Map<String, IndexProperties> result = new LinkedHashMap<>();
        mutable.forEach((name, property) -> result.put(name,
                new IndexProperties(java.util.Set.copyOf(property.prefixPositions),
                        property.type.toUpperCase(Locale.ROOT), property.visible, Map.copyOf(property.parts))));
        return result;
    }

    private static String rowsString(ResultSet rows, String column) throws SQLException {
        String value = rows.getString(column);
        if (value == null || value.isBlank()) throw new SQLException("Missing " + column + " index metadata");
        return value;
    }

    private static String normalizeDirection(String direction) {
        if (direction == null || direction.isBlank()) return "A";
        return switch (direction.toUpperCase(Locale.ROOT)) {
            case "A", "ASC" -> "A";
            case "D", "DESC" -> "D";
            default -> "?";
        };
    }

    private static boolean rowsBoolean(ResultSet rows, String column) throws SQLException {
        Object value = rows.getObject(column);
        if (value instanceof Boolean bool) return bool;
        if (value instanceof Number number) return number.intValue() != 0;
        throw new SQLException("Missing/invalid " + column + " index metadata");
    }

    private static void validateColumn(Connection connection, String table, Column expected,
                                       Map<String, ColumnMetadata> actualColumns) throws SQLException {
        ColumnMetadata actual = actualColumns.get(normalize(expected.name()));
        if (actual == null) throw new IllegalStateException("V53_EXPECTED_COLUMN_MISSING: " + table + "." + expected.name());
        // H2 JDBC TYPE_NAME includes enum literals (e.g. ENUM('DONE', ...)),
        // while INFORMATION_SCHEMA.COLUMNS.DATA_TYPE is just ENUM. Identify
        // the type using that catalog and verify the exact declared value set.
        boolean expectedStatusEnum = expected.name().equals("status")
                && isExactH2OutboxStatusEnum(connection, table, actual.name());
        boolean mysql = connection.getMetaData().getDatabaseProductName().toLowerCase(Locale.ROOT).contains("mysql");
        if ((!expectedStatusEnum && (!typeMatches(expected, actual)
                || (mysql && expected.typeName().equals("DATETIME") && !actual.typeName().equals("DATETIME"))))
                || actual.nullable() != expected.nullable()) {
            throw new IllegalStateException("V53_COLUMN_DEFINITION_MISMATCH: " + table + "." + expected.name());
        }
        if (expected.typeName().equals("DATETIME") && actual.scale() != expected.scale()) {
            throw new IllegalStateException("V53_DATETIME_PRECISION_MISMATCH: " + table + "." + expected.name());
        }
    }

    /**
     * Hibernate 6 creates a native H2 ENUM for @Enumerated(STRING) on fresh
     * desktop stores; verify the actual declared literals instead of treating
     * arbitrary ENUM columns as equivalent to the outbox status contract.
     */
    private static boolean isExactH2OutboxStatusEnum(Connection connection, String table, String column)
            throws SQLException {
        if (!"H2".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName())) return false;
        List<String> values = new ArrayList<>();
        String sql = "SELECT e.VALUE_NAME FROM INFORMATION_SCHEMA.COLUMNS c"
                + " JOIN INFORMATION_SCHEMA.ENUM_VALUES e ON e.OBJECT_CATALOG=c.TABLE_CATALOG"
                + " AND e.OBJECT_SCHEMA=c.TABLE_SCHEMA AND e.OBJECT_NAME=c.TABLE_NAME"
                + " AND e.ENUM_IDENTIFIER=c.DTD_IDENTIFIER AND e.OBJECT_TYPE='TABLE'"
                + " WHERE c.TABLE_CATALOG=? AND c.TABLE_SCHEMA=? AND c.TABLE_NAME=? AND c.COLUMN_NAME=?"
                + " AND c.DATA_TYPE='ENUM'"
                + " ORDER BY e.VALUE_ORDINAL";
        try (var statement = connection.prepareStatement(sql)) {
            statement.setString(1, connection.getCatalog());
            statement.setString(2, connection.getSchema());
            statement.setString(3, table);
            statement.setString(4, column);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) values.add(rows.getString(1));
            }
        }
        return values.size() == 4 && new java.util.HashSet<>(values)
                .equals(java.util.Set.of("DONE", "FAILED", "PENDING", "PROCESSING"));
    }

    private static boolean typeMatches(Column expected, ColumnMetadata actual) {
        if (expected.typeName().equals("BIGINT")) return actual.typeName().equals("BIGINT");
        if (expected.typeName().equals("INTEGER")) return actual.typeName().equals("INTEGER")
                || actual.typeName().equals("INT");
        if (expected.typeName().equals("DATETIME")) return actual.typeName().equals("DATETIME")
                || actual.typeName().equals("TIMESTAMP");
        if (expected.typeName().equals("CHARACTER VARYING")) return (actual.typeName().equals("VARCHAR")
                || actual.typeName().equals("CHARACTER VARYING")) && actual.size() == expected.size();
        return false;
    }

    private static void rejectDuplicateRows(Connection connection, String table, Index expected,
                                            Map<String, ColumnMetadata> actualColumns) throws SQLException {
        String quote = connection.getMetaData().getIdentifierQuoteString();
        if (quote == null || quote.isBlank()) throw new SQLException("Database identifier quoting unavailable");
        String columns = String.join(", ", expected.columns().stream().map(column -> {
            ColumnMetadata actual = actualColumns.get(normalize(column));
            if (actual == null) throw new IllegalStateException("V53_EXPECTED_COLUMN_MISSING: " + table + "." + column);
            return quote(quote, actual.name());
        }).toList());
        String sql = "SELECT 1 FROM " + quote(quote, table) + " GROUP BY " + columns
                + " HAVING COUNT(*) > 1 LIMIT 1";
        try (Statement statement = connection.createStatement(); ResultSet duplicate = statement.executeQuery(sql)) {
            if (duplicate.next()) {
                throw new IllegalStateException("V53_DUPLICATE_ROWS_BLOCK_UNIQUE_INDEX: "
                        + table + "." + expected.name() + "; data is preserved for operator reconciliation");
            }
        }
    }

    private static boolean matches(IndexMetadata actual, Index expected) {
        return actual.unique() == expected.unique() && actual.columns().equals(expected.columns().stream()
                .map(V53__DurableOutboxSchemaAudit::normalize).toList()) && !actual.filteredOrDescending();
    }

    private static boolean hasFractionalCurrentTimestamp(String defaultValue) {
        if (defaultValue == null) return false;
        String normalized = defaultValue.toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
        while (normalized.startsWith("(") && normalized.endsWith(")")) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        // MySQL normalizes an expression default CURRENT_TIMESTAMP(6) to NOW(6).
        return normalized.equals("current_timestamp(6)") || normalized.equals("now(6)");
    }

    private static String normalizeType(String type) {
        return Objects.requireNonNullElse(type, "").toUpperCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
    }

    private static String normalize(String value) {
        return Objects.requireNonNullElse(value, "").toLowerCase(Locale.ROOT);
    }

    private static String quote(String delimiter, String identifier) {
        return delimiter + identifier.replace(delimiter, delimiter + delimiter) + delimiter;
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) { statement.execute(sql); }
    }

    private record Column(String name, String typeName, int size, boolean nullable) {
        private int scale() { return typeName.equals("DATETIME") ? 6 : 0; }
    }
    private record ColumnMetadata(String name, String typeName, int size, int scale,
                                  boolean nullable, String defaultValue) { }
    private record DateTimeMetadata(String type, int precision) { }
    private record Index(String name, boolean unique, List<String> columns) { }
    private record IndexColumn(int position, String name, String direction, String filter, boolean prefix) { }
    private record IndexProperties(java.util.Set<Integer> prefixPositions, String type, boolean visible,
                                   Map<Integer, String> parts) { }
    private record IndexMetadata(String name, boolean unique, List<String> columns,
                                 boolean filteredOrDescending) { }
    private record Outbox(String table, List<Column> columns, List<Index> indexes) { }
    private record Audit(Outbox outbox, String table, Index expected, IndexMetadata named, boolean missing) { }

    private static final class MutableIndex {
        private final String name;
        private final boolean unique;
        private final List<IndexColumn> columns = new ArrayList<>();
        private final java.util.Set<Integer> seenPositions = new java.util.HashSet<>();
        private boolean unsupportedPhysicalStructure;
        private MutableIndex(String name, boolean unique) { this.name = name; this.unique = unique; }
    }

    private static final class MutableIndexProperties {
        private final String type;
        private final boolean visible;
        private final java.util.Set<Integer> prefixPositions = new java.util.HashSet<>();
        private final Map<Integer, String> parts = new LinkedHashMap<>();
        private MutableIndexProperties(String type, boolean visible) { this.type = type; this.visible = visible; }
    }
}
