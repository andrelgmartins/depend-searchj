package br.com.dependsearch;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.Writer;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

final class Search {
    private static final Set<String> UNSUPPORTED_KEYS = Set.of("CLOB", "BINARY_FLOAT", "BINARY_DOUBLE", Oracle.GEOMETRY_TYPE);
    private static final String PK_QUERY = """
            SELECT c.constraint_name, k.column_name
              FROM all_constraints c
              JOIN all_cons_columns k
                ON k.owner = c.owner AND k.constraint_name = c.constraint_name
             WHERE c.owner = ? AND c.table_name = ? AND c.constraint_type = 'P'
             ORDER BY k.position
            """;
    private static final String INCOMING_QUERY = """
            SELECT f.owner, f.table_name, f.constraint_name, fk.column_name, pk.column_name
              FROM all_constraints p
              JOIN all_constraints f ON f.r_owner = p.owner AND f.r_constraint_name = p.constraint_name
              JOIN all_cons_columns fk ON fk.owner = f.owner AND fk.constraint_name = f.constraint_name
              JOIN all_cons_columns pk ON pk.owner = p.owner AND pk.constraint_name = p.constraint_name
               AND fk.position = pk.position
             WHERE p.owner = ? AND p.constraint_name = ? AND f.constraint_type = 'R'
             ORDER BY f.owner, f.table_name, f.constraint_name, fk.position
            """;
    private static final String OUTGOING_QUERY = """
            SELECT constraint_name, validated
              FROM all_constraints
             WHERE owner = ? AND table_name = ? AND constraint_type = 'R' AND status = 'ENABLED'
             ORDER BY constraint_name
            """;

    record Name(String schema, String table) {
        String sql() {
            return schema + "." + table;
        }
    }

    record Table(Name name, String pk, List<Oracle.Column> keys, List<Oracle.Column> fields,
                 List<Integer> positions, boolean hasGeometry, String reportProjection) {
        List<Object> keyOf(Object[] row) {
            var key = new ArrayList<Object>(positions.size());
            for (int index : positions) {
                Object value = row[index];
                if (value == null) {
                    throw new IllegalArgumentException("PK com valor nulo em " + name.sql() + ".");
                }
                key.add(value instanceof BigDecimal number ? number.stripTrailingZeros() : value);
            }
            return key;
        }
    }

    private record ForeignKey(Name child, String name) {}
    record Node(Name table, List<Object> key) {}
    private record Pending(Table table, List<Object> key, int depth) {}
    record Totals(long records, long links, int depth) {}

    @FunctionalInterface
    interface Log {
        void line(String message) throws IOException;
    }

    @FunctionalInterface
    interface ScriptReview {
        void record(String kind, Name table, String sql) throws IOException;
    }

    @FunctionalInterface
    interface Export {
        boolean row(Table parent, List<Object> parentKey, Table child, List<Object> childKey,
                    Object[] row, String fk, int depth, boolean first) throws IOException, SQLException;
    }

    private final OracleSession session;
    private final int batchSize;
    private final Log log;
    private final boolean sdo;
    private final Map<Name, Table> tables = new HashMap<>();
    private final Map<Name, Map<ForeignKey, List<String>>> incoming = new HashMap<>();
    private final Set<Name> loaded = new HashSet<>();

    Search(OracleSession session, int batchSize, Log log, boolean sdo) {
        this.session = session;
        this.batchSize = batchSize;
        this.log = log;
        this.sdo = sdo;
    }

    Table table(Name name, boolean root) throws SQLException, IOException {
        if (tables.containsKey(name)) {
            return tables.get(name);
        }
        Config.identifier(name.schema());
        Config.identifier(name.table());
        String pk = null;
        var names = new ArrayList<String>();
        try (var activity = session.use();
             var statement = metadata(activity.connection(), PK_QUERY, name.schema(), name.table());
             var rows = statement.executeQuery()) {
            while (rows.next()) {
                pk = rows.getString(1);
                names.add(rows.getString(2));
            }
        }
        if (pk == null) {
            log.line("SEM_PK " + name.sql());
            tables.put(name, null);
            return null;
        }
        Map<String, Oracle.Column> metadata;
        try (var activity = session.use()) {
            metadata = Oracle.columns(activity.connection(), name.schema(), name.table());
        }
        var keys = new ArrayList<Oracle.Column>();
        for (String column : names) {
            Oracle.Column key = metadata.get(column);
            if (key == null) {
                throw new IllegalArgumentException("Metadados incompletos para a PK de " + name.sql() + ".");
            }
            if (UNSUPPORTED_KEYS.contains(key.type()) || !Oracle.SUPPORTED_TYPES.contains(key.type())) {
                String detail = name.sql() + "." + column + " tipo=" + key.type();
                if (root) {
                    throw new IllegalArgumentException("Coluna sem suporte na PK da raiz: " + detail);
                }
                log.line("PK_SEM_SUPORTE " + detail);
                tables.put(name, null);
                return null;
            }
            keys.add(key);
        }
        var fields = new ArrayList<Oracle.Column>();
        for (Oracle.Column column : metadata.values()) {
            if (column.virtual() && !names.contains(column.name())) {
                continue;
            }
            Config.identifier(column.name());
            if (!sdo && Oracle.GEOMETRY_TYPE.equals(column.type())) {
                log.line("COLUNA_SDO_IGNORADA " + name.sql() + "." + column.name());
            } else if (!Oracle.SUPPORTED_TYPES.contains(column.type())) {
                log.line("COLUNA_SEM_SUPORTE " + name.sql() + "." + column.name() + " tipo=" + column.type());
            }
            fields.add(column);
        }
        boolean hasGeometry = metadata.values().stream().anyMatch(column -> Oracle.GEOMETRY_TYPE.equals(column.type()));
        var result = new Table(name, pk, keys, fields, keys.stream().map(fields::indexOf).toList(),
                hasGeometry, hasGeometry ? reportProjection(metadata, keys) : "*");
        tables.put(name, result);
        return result;
    }

    private String reportProjection(Map<String, Oracle.Column> metadata, List<Oracle.Column> keys) {
        String selected = metadata.values().stream()
                .filter(column -> sdo || !Oracle.GEOMETRY_TYPE.equals(column.type()))
                .filter(column -> column.columnId() != null || Oracle.GEOMETRY_TYPE.equals(column.type()))
                .sorted(Comparator.comparing(Oracle.Column::columnId, Comparator.nullsLast(Comparator.naturalOrder())))
                .map(column -> {
                    String name = Config.identifier(column.name());
                    return Oracle.GEOMETRY_TYPE.equals(column.type())
                            ? Oracle.geometryJson("p." + name) + " AS " + name : "p." + name;
                }).collect(Collectors.joining(", "));
        return selected.isEmpty() ? keys.stream().map(column -> "p." + column.name())
                .collect(Collectors.joining(", ")) : selected;
    }

    private Map<ForeignKey, List<String>> references(Table parent) throws SQLException {
        Map<ForeignKey, List<String>> result = incoming.get(parent.name());
        if (result != null) {
            return result;
        }
        result = new LinkedHashMap<>();
        try (var activity = session.use();
             var statement = metadata(activity.connection(), INCOMING_QUERY, parent.name().schema(), parent.pk());
             var rows = statement.executeQuery()) {
            while (rows.next()) {
                var fk = new ForeignKey(new Name(rows.getString(1), rows.getString(2)), rows.getString(3));
                String left = Config.identifier(rows.getString(4));
                String right = Config.identifier(rows.getString(5));
                result.computeIfAbsent(fk, ignored -> new ArrayList<>()).add("c." + left + " = p." + right);
            }
        }
        incoming.put(parent.name(), result);
        return result;
    }

    Object[] root(Table table, Map<String, JsonNode> supplied) throws SQLException, IOException {
        if (!new HashSet<>(columnNames(table)).equals(supplied.keySet())) {
            throw new IllegalArgumentException("primaryKey deve corresponder à PK " + table.pk()
                    + " de " + table.name().sql() + ".");
        }
        List<Object> arguments = table.keys().stream()
                .map(column -> rootValue(column, supplied.get(column.name()))).toList();
        String selected = projection(table, "p");
        String sql = "SELECT " + selected + " FROM " + table.name().sql() + " p WHERE " + predicate(table);
        try (var activity = session.use();
             var statement = keyed(activity.connection(), sql, table.keys(), arguments);
             var rows = statement.executeQuery()) {
            if (!rows.next()) {
                throw new IllegalArgumentException("Registro raiz não encontrado em " + table.name().sql() + ".");
            }
            Object[] result = readRow(table, rows);
            if (rows.next()) {
                throw new IllegalArgumentException("PK duplicada na raiz em " + table.name().sql() + ".");
            }
            return result;
        }
    }

    Totals traversal(Table root, List<Object> rootKey, Object[] rootRow, Export export)
            throws SQLException, IOException {
        var visited = new HashSet<Node>();
        var pending = new ArrayDeque<Pending>();
        visited.add(new Node(root.name(), rootKey));
        pending.add(new Pending(root, rootKey, 0));
        if (export.row(null, null, root, rootKey, rootRow, null, 0, true)) {
            loaded.add(root.name());
        }
        long links = 0;
        int maxDepth = 0;
        while (!pending.isEmpty()) {
            Pending current = pending.remove();
            Table parent = current.table();
            int depth = current.depth() + 1;
            for (var entry : references(parent).entrySet()) {
                ForeignKey fk = entry.getKey();
                Table child = table(fk.child(), false);
                if (child == null) {
                    continue;
                }
                String selected = projection(child, "c");
                String order = child.keys().stream().map(column -> "c." + column.name())
                        .collect(Collectors.joining(", "));
                String sql = "SELECT " + selected + " FROM " + parent.name().sql() + " p JOIN "
                        + child.name().sql() + " c ON " + String.join(" AND ", entry.getValue())
                        + " WHERE " + predicate(parent) + " ORDER BY " + order;
                var matched = new HashSet<List<Object>>();
                try (var query = queryChildren(sql, parent.keys(), current.key())) {
                    while (true) {
                        Object[] values;
                        try (var ignored = session.fetch()) {
                            if (!query.rows().next()) {
                                break;
                            }
                            values = readRow(child, query.rows());
                        }
                        List<Object> childKey = child.keyOf(values);
                        if (!matched.add(childKey)) {
                            throw new IllegalArgumentException("PK duplicada em " + child.name().sql()
                                    + " ao seguir " + fk.name() + ".");
                        }
                        boolean first = visited.add(new Node(child.name(), childKey));
                        if (first) {
                            pending.add(new Pending(child, childKey, depth));
                        }
                        if (export.row(parent, current.key(), child, childKey, values, fk.name(), depth, first)) {
                            loaded.add(child.name());
                        }
                        links++;
                        maxDepth = Math.max(maxDepth, depth);
                    }
                }
            }
        }
        return new Totals(visited.size(), links, maxDepth);
    }

    private record ChildQuery(OracleSession session, PreparedStatement statement, ResultSet rows)
            implements AutoCloseable {
        @Override
        public void close() throws SQLException {
            try (var ignored = session.cleanup(); statement; rows) {
                // Close the result set and statement while holding the session lock.
            }
        }
    }

    private ChildQuery queryChildren(String sql, List<Oracle.Column> columns, List<Object> key)
            throws SQLException {
        try (var activity = session.use()) {
            var statement = keyed(activity.connection(), sql, columns, key);
            try {
                return new ChildQuery(session, statement, statement.executeQuery());
            } catch (SQLException | RuntimeException error) {
                try {
                    statement.close();
                } catch (SQLException cleanupError) {
                    error.addSuppressed(cleanupError);
                }
                throw error;
            }
        }
    }

    private String projection(Table table, String alias) {
        return table.fields().stream().map(column -> Oracle.selectExpression(column, alias, sdo))
                .collect(Collectors.joining(", "));
    }

    private Object[] readRow(Table table, ResultSet rows) throws SQLException, IOException {
        var values = new Object[table.fields().size()];
        for (int i = 0; i < values.length; i++) {
            String type = table.fields().get(i).type();
            if (Oracle.supportsType(type, sdo)) {
                values[i] = Oracle.readValue(rows, i + 1, type);
            }
        }
        return values;
    }

    void ddl(Writer disable, Writer restore, java.util.function.UnaryOperator<Name> destinationName,
             ScriptReview review)
            throws SQLException, IOException {
        var targets = loaded.stream().sorted(java.util.Comparator.comparing(Name::schema)
                .thenComparing(Name::table)).toList();
        for (Name name : targets) {
            try (var activity = session.use();
                 var statement = metadata(activity.connection(), OUTGOING_QUERY, name.schema(), name.table());
                 var rows = statement.executeQuery()) {
                while (rows.next()) {
                    Name table = destinationName.apply(name);
                    String prefix = "ALTER TABLE " + table.sql();
                    String fk = Config.identifier(rows.getString(1));
                    String mode = "VALIDATED".equals(rows.getString(2)) ? "VALIDATE" : "NOVALIDATE";
                    String disableSql = prefix + " DISABLE CONSTRAINT " + fk + ";";
                    String restoreSql = prefix + " ENABLE " + mode + " CONSTRAINT " + fk + ";";
                    disable.write(disableSql + "\n");
                    restore.write(restoreSql + "\n");
                    review.record("DESABILITAR_FKS", table, disableSql);
                    review.record("RESTAURAR_FKS", table, restoreSql);
                }
            }
        }
    }

    static List<String> columnNames(Table table) {
        return table.keys().stream().map(Oracle.Column::name).toList();
    }

    static List<String> keyValues(List<Object> values) {
        return values.stream().map(value -> value instanceof BigDecimal number
                ? number.toPlainString() : value.toString()).toList();
    }

    static String selectSql(Table table, List<Object> key) throws IOException {
        String from = table.name().sql() + (table.reportProjection().equals("*") ? "" : " p");
        return "SELECT " + table.reportProjection() + " FROM " + from + " WHERE " + sqlKeyPredicate(table, key) + ";";
    }

    static String sqlKeyPredicate(Table table, List<Object> key) throws IOException {
        var predicates = new ArrayList<String>();
        for (int i = 0; i < key.size(); i++) {
            Oracle.Column column = table.keys().get(i);
            String value = SqlScript.expression(new SqlScript.Field(column, key.get(i)));
            predicates.add(column.name() + " = (" + value + ")");
        }
        return String.join(" AND ", predicates);
    }

    boolean keyExists(Table source, Name targetName, List<Object> key) throws SQLException, IOException {
        Table target = table(targetName, true);
        if (target == null || !keySignature(source).equals(keySignature(target))) {
            throw new IllegalArgumentException("PK incompatível no destino: " + targetName.sql() + ".");
        }
        String sql = "SELECT 1 FROM " + targetName.sql() + " p WHERE " + predicate(source) + " AND ROWNUM = 1";
        try (var activity = session.use();
             var statement = keyed(activity.connection(), sql, source.keys(), key);
             var rows = statement.executeQuery()) {
            return rows.next();
        }
    }

    private static Map<String, String> keySignature(Table table) {
        return table.keys().stream().collect(Collectors.toMap(Oracle.Column::name, Oracle.Column::type));
    }

    private static Object rootValue(Oracle.Column column, JsonNode value) {
        boolean valid = switch (column.type()) {
            case "NUMBER", "FLOAT" -> value.isNumber() || value.isTextual();
            case "BOOLEAN" -> value.isBoolean();
            default -> value.isTextual() && !value.asText().isEmpty();
        };
        if (!valid) {
            throw new IllegalArgumentException("Valor incompatível com " + column.name() + " (" + column.type() + ").");
        }
        String text = value.asText();
        if (Set.of("CHAR", "NCHAR").contains(column.type())
                && text.codePointCount(0, text.length()) > column.charLength()) {
            throw new IllegalArgumentException("Valor da chave excede o comprimento de " + column.name() + ".");
        }
        return SqlScript.filterValue(column, "=", text);
    }

    private static String predicate(Table table) {
        return table.keys().stream().map(column -> "p." + column.name() + " = " + bindExpression(column))
                .collect(Collectors.joining(" AND "));
    }

    private static String bindExpression(Oracle.Column column) {
        return switch (column.type()) {
            case "DATE" -> "TO_DATE(?, '" + Oracle.DATE_FORMAT + "')";
            case "TIMESTAMP" -> "TO_TIMESTAMP(?, '" + Oracle.TIMESTAMP_FORMAT + "')";
            case "CHAR" -> "CAST(? AS CHAR(" + column.charLength() + " CHAR))";
            case "NCHAR" -> "CAST(? AS NCHAR(" + column.charLength() + "))";
            default -> "?";
        };
    }

    private PreparedStatement metadata(Connection connection, String sql, String first, String second)
            throws SQLException {
        var statement = connection.prepareStatement(sql);
        try {
            statement.setString(1, first);
            statement.setString(2, second);
            return statement;
        } catch (SQLException | RuntimeException error) {
            statement.close();
            throw error;
        }
    }

    private PreparedStatement keyed(Connection connection, String sql, List<Oracle.Column> columns, List<Object> values)
            throws SQLException {
        var statement = connection.prepareStatement(sql);
        try {
            statement.setFetchSize(batchSize);
            for (int i = 0; i < columns.size(); i++) {
                Object value = values.get(i);
                switch (columns.get(i).type()) {
                    case "NCHAR", "NVARCHAR2" -> statement.setNString(i + 1, (String) value);
                    case "RAW" -> statement.setBytes(i + 1, HexFormat.of().parseHex((String) value));
                    default -> statement.setObject(i + 1, value);
                }
            }
            return statement;
        } catch (SQLException | RuntimeException error) {
            statement.close();
            throw error;
        }
    }
}
