package br.com.dependsearch;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.TreeSet;

record Transform(Search.Name destination, Map<String, String> columns) {
    static final String FILENAME = "mapeamento_transform.json";
    static final String PREFIX = "INSERT_SELECT_TRANSFORM";
    static final String HEADER = """
            -- Troque cada {{ORIGEM.ESQUEMA}} pelo esquema em que as tabelas foram importadas.
            -- Execute no banco de destino.

            """;

    static Map<Search.Name, Transform> read(Path path) throws IOException {
        if (Files.notExists(path)) {
            return Map.of();
        }
        JsonNode rows = Config.JSON.readTree(path.toFile());
        if (rows == null || !rows.isArray()) {
            throw new IllegalArgumentException("Esperada uma lista JSON em " + path + ".");
        }
        var transforms = new HashMap<Search.Name, Transform>();
        for (int i = 0; i < rows.size(); i++) {
            JsonNode row = rows.get(i);
            try {
                if (!row.isObject()) {
                    throw new IllegalArgumentException("Esperado um objeto JSON.");
                }
                var source = tableName(row, "tab_source");
                var destination = tableName(row, "tab_destination");
                String column = Config.normalize(Config.text(row, "col_source", null));
                String renamed = Config.normalize(Config.text(row, "col_destination", null));
                var mapping = transforms.computeIfAbsent(source, key -> new Transform(destination, new HashMap<>()));
                if (!mapping.destination.equals(destination)) {
                    throw new IllegalArgumentException("Uma tabela de origem deve ter um único destino.");
                }
                if (mapping.columns.containsKey(column) || mapping.columns.containsValue(renamed)) {
                    throw new IllegalArgumentException("Coluna de origem ou destino duplicada no mapeamento.");
                }
                mapping.columns.put(column, renamed);
            } catch (IllegalArgumentException error) {
                throw new IllegalArgumentException(path + ", item " + (i + 1) + ": " + error.getMessage(), error);
            }
        }
        return transforms;
    }

    private static Search.Name tableName(JsonNode row, String field) {
        String[] parts = Config.text(row, field, null).split("\\.", -1);
        if (parts.length != 2) {
            throw new IllegalArgumentException("Informe " + field + " como ESQUEMA.TABELA.");
        }
        return new Search.Name(Config.normalize(parts[0]), Config.normalize(parts[1]));
    }

    String insertSelect(Search.Table source, String keyPredicate) {
        var destinationColumns = new ArrayList<String>();
        var expressions = new ArrayList<String>();
        var invalid = new TreeSet<>(columns.keySet());
        for (var column : source.fields()) {
            if (column.virtual() || !Oracle.supportsType(column.type(), true)) {
                continue;
            }
            String name = column.name();
            String field = "src." + name;
            if (Oracle.GEOMETRY_TYPE.equals(column.type())) {
                invalid.remove(name);
                field = "MDSYS.SDO_CS.TRANSFORM(" + field + ", 1000306)";
            }
            destinationColumns.add(columns.getOrDefault(name, name));
            expressions.add(field);
        }
        if (!invalid.isEmpty()) {
            throw new IllegalArgumentException("Colunas mapeadas sem tipo MDSYS.SDO_GEOMETRY: "
                    + String.join(", ", invalid) + ".");
        }
        if (new HashSet<>(destinationColumns).size() != destinationColumns.size()) {
            throw new IllegalArgumentException("O mapeamento produz colunas de destino duplicadas.");
        }

        return "INSERT INTO " + destination.sql() + " (\n    " + String.join(",\n    ", destinationColumns) + "\n)\n"
                + "SELECT\n    " + String.join(",\n    ", expressions) + "\n"
                + "FROM {{ORIGEM." + source.name().schema() + "}}." + source.name().table() + " src\n"
                + "WHERE " + keyPredicate + ";";
    }
}
