package br.com.dependsearch;

import java.io.StringWriter;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

final class SqlScript {
    record Field(Oracle.Column column, Object value) {}
    private record Assignment(String name, String expression) {}
    private record Lob(String variable, String text) {}

    private static final String CONTINUATION = " ||\n      ";
    private static final Pattern ISO_DATE_TIME = Pattern.compile(
            "([0-9]{4}-[0-9]{2}-[0-9]{2})(?:[ T]([0-9]{2}:[0-9]{2}:[0-9]{2})(?:\\.([0-9]{1,9}))?)?");
    private static final Pattern DECIMAL = Pattern.compile(
            "[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[Ee][+-]?[0-9]+)?");
    private SqlScript() {}

    static String insert(String table, List<Field> values) throws IOException {
        var output = new StringWriter();
        var assignments = new ArrayList<Assignment>();
        var lobs = new ArrayList<Lob>();
        for (Field field : values) {
            assignments.add(new Assignment(field.column().name(), sqlValue(field, lobs)));
        }
        boolean block = !lobs.isEmpty();
        if (block) {
            output.write("DECLARE\n");
            for (Lob lob : lobs) {
                output.write("  " + lob.variable() + " CLOB;\n");
            }
            output.write("BEGIN\n");
        }
        for (Lob lob : lobs) {
            output.write("  DBMS_LOB.CREATETEMPORARY(" + lob.variable() + ", TRUE, DBMS_LOB.CALL);\n");
            textParts(lob.text(), part ->
                    output.write("  DBMS_LOB.APPEND(" + lob.variable() + ", TO_CLOB(" + part + "));\n"));
        }

        String indent = block ? "  " : "";
        var names = assignments.stream().map(Assignment::name).toList();
        var expressions = assignments.stream().map(Assignment::expression).toList();
        output.write(indent + "INSERT INTO " + table + " (\n    " + String.join(",\n    ", names)
                + "\n  ) VALUES (\n    " + String.join(",\n    ", expressions) + "\n  );\n");

        for (Lob lob : lobs) {
            output.write("  DBMS_LOB.FREETEMPORARY(" + lob.variable() + ");\n");
        }
        if (block) {
            output.write("END;\n/\n");
        }
        return output.toString().stripTrailing();
    }

    private static String sqlValue(Field field, List<Lob> lobs) throws IOException {
        String type = field.column().type();
        boolean geometry = Oracle.GEOMETRY_TYPE.equals(type);
        if (geometry && field.value() == null) {
            return "CAST(NULL AS MDSYS.SDO_GEOMETRY)";
        }
        if (field.value() instanceof String text && (geometry || (type.equals("CLOB") && !text.isEmpty()))) {
            String variable = "v_clob_" + (lobs.size() + 1);
            lobs.add(new Lob(variable, text));
            return geometry ? "MDSYS.SDO_UTIL.FROM_JSON(" + variable + ")" : variable;
        }
        return expression(field);
    }

    static Object filterValue(Oracle.Column column, String operator, String value) {
        String type = column.type();
        String trimmed = value.strip();
        try {
            if (Set.of("CLOB", "BOOLEAN", "RAW").contains(type) && !operator.equals("=")) {
                throw new IllegalArgumentException("Esse tipo aceita somente igualdade.");
            }
            return switch (type) {
                case "CHAR", "VARCHAR2", "NCHAR", "NVARCHAR2", "CLOB" -> value;
                case "NUMBER", "FLOAT", "BINARY_FLOAT", "BINARY_DOUBLE" -> numericFilter(type, trimmed);
                case "DATE", "TIMESTAMP" -> temporalFilter(type, trimmed);
                case "BOOLEAN" -> switch (trimmed.toUpperCase(Locale.ROOT)) {
                    case "TRUE" -> true;
                    case "FALSE" -> false;
                    default -> throw new IllegalArgumentException("Use TRUE ou FALSE.");
                };
                case "RAW" -> {
                    if (!trimmed.matches("(?:[0-9A-Fa-f]{2})+")) {
                        throw new IllegalArgumentException("Use pares de dígitos hexadecimais.");
                    }
                    yield trimmed;
                }
                default -> throw new IllegalArgumentException("Literal inválido.");
            };
        } catch (IllegalArgumentException | java.time.DateTimeException error) {
            throw new IllegalArgumentException("Critério " + column.name() + " " + operator
                    + " (" + type + "): " + error.getMessage(), error);
        }
    }

    private static Number numericFilter(String type, String value) {
        if (!DECIMAL.matcher(value).matches()) {
            throw new IllegalArgumentException("Use um número com ponto decimal.");
        }
        BigDecimal number = new BigDecimal(value);
        if (type.equals("BINARY_FLOAT") || type.equals("BINARY_DOUBLE")) {
            double converted = number.doubleValue();
            double limit = type.equals("BINARY_FLOAT") ? Float.MAX_VALUE : Double.MAX_VALUE;
            if (!Double.isFinite(converted) || Math.abs(converted) > limit
                    || converted == 0 && number.signum() != 0) {
                throw new IllegalArgumentException("Número fora da faixa do tipo.");
            }
            return converted;
        }
        long exponent = (long) number.precision() - number.scale() - 1;
        if (number.signum() == 0) {
            return BigDecimal.ZERO;
        }
        if (exponent < -130 || exponent > 125) {
            throw new IllegalArgumentException("Número fora da faixa do tipo.");
        }
        return number;
    }

    private static String temporalFilter(String type, String value) {
        var match = ISO_DATE_TIME.matcher(value);
        if (!match.matches() || type.equals("DATE") && match.group(3) != null
                || match.group(1).startsWith("0000")) {
            throw new IllegalArgumentException("Use uma data ISO sem fuso e sem fração para DATE.");
        }
        String time = match.group(2) == null ? "00:00:00" : match.group(2);
        LocalDateTime.parse(match.group(1) + "T" + time);
        String timestamp = match.group(1) + " " + time;
        if (type.equals("TIMESTAMP")) {
            String fraction = match.group(3) == null ? "" : match.group(3);
            return timestamp + "." + (fraction + "000000000").substring(0, 9);
        }
        return timestamp;
    }

    private static String literal(String text) {
        return "'" + text.replace("'", "''") + "'";
    }

    @FunctionalInterface
    private interface TextPartConsumer {
        void accept(String value) throws IOException;
    }

    // Mantém cada literal abaixo dos limites do cliente e retira controles da linha física.
    private static void textParts(String text, TextPartConsumer consumer) throws IOException {
        var literalText = new StringBuilder();
        int bytes = 0;
        for (int offset = 0; offset < text.length();) {
            int codePoint = text.codePointAt(offset);
            offset += Character.charCount(codePoint);
            boolean control = codePoint < 32 || codePoint == 127;
            int width = escapedUtf8Length(codePoint);
            if (control || bytes + width > 1000) {
                if (!literalText.isEmpty()) {
                    consumer.accept(literal(literalText.toString()));
                    literalText.setLength(0);
                    bytes = 0;
                }
            }
            if (control) {
                consumer.accept("CHR(" + codePoint + ")");
            } else {
                literalText.appendCodePoint(codePoint);
                bytes += width;
            }
        }
        if (!literalText.isEmpty()) {
            consumer.accept(literal(literalText.toString()));
        }
    }

    private static int escapedUtf8Length(int codePoint) {
        if (codePoint == '\'') {
            return 2;
        }
        if (codePoint <= 0x7F) {
            return 1;
        }
        if (codePoint <= 0x7FF) {
            return 2;
        }
        return codePoint <= 0xFFFF ? 3 : 4;
    }

    private static String characterText(String value) throws IOException {
        var parts = new ArrayList<String>();
        textParts(value, parts::add);
        return parts.isEmpty() ? "NULL" : String.join(CONTINUATION, parts);
    }

    private static String nationalText(String value) {
        var parts = new ArrayList<String>();
        int codePoints = value.codePointCount(0, value.length());
        for (int offset = 0; offset < value.length();) {
            int length = Math.min(100, codePoints);
            int end = value.offsetByCodePoints(offset, length);
            var escaped = new StringBuilder("UNISTR('");
            for (int i = offset; i < end; i++) {
                escaped.append(String.format(Locale.ROOT, "\\%04X", (int) value.charAt(i)));
            }
            parts.add(escaped.append("')").toString());
            offset = end;
            codePoints -= length;
        }
        return parts.isEmpty() ? "NULL" : String.join(CONTINUATION, parts);
    }

    private static String raw(String hex) {
        var parts = new ArrayList<String>();
        for (int offset = 0; offset < hex.length(); offset += 1000) {
            String piece = hex.substring(offset, Math.min(hex.length(), offset + 1000));
            parts.add("HEXTORAW('" + piece + "')");
        }
        while (parts.size() > 1) {
            var grouped = new ArrayList<String>();
            for (int offset = 0; offset < parts.size(); offset += 8) {
                var group = parts.subList(offset, Math.min(parts.size(), offset + 8));
                grouped.add(group.size() == 1 ? group.getFirst()
                        : "UTL_RAW.CONCAT(\n      " + String.join(",\n      ", group) + ")");
            }
            parts = grouped;
        }
        return parts.isEmpty() ? "NULL" : parts.getFirst();
    }

    private static String binaryFloat(String type, Number value) {
        double number = value.doubleValue();
        if (Double.isNaN(number)) {
            return type + "_NAN";
        }
        if (Double.isInfinite(number)) {
            return (number < 0 ? "-" : "") + type + "_INFINITY";
        }
        return value + (type.equals("BINARY_FLOAT") ? "f" : "d");
    }

    static String expression(Field field) throws IOException {
        Object value = field.value();
        if (value == null) {
            return "NULL";
        }
        String type = field.column().type();
        return switch (type) {
            case "CHAR", "VARCHAR2" -> characterText((String) value);
            case "NCHAR", "NVARCHAR2" -> nationalText((String) value);
            case "NUMBER", "FLOAT" -> ((BigDecimal) value).toPlainString();
            case "BINARY_FLOAT", "BINARY_DOUBLE" -> binaryFloat(type, (Number) value);
            case "DATE" -> "TO_DATE(" + literal((String) value) + ", '" + Oracle.DATE_FORMAT + "')";
            case "TIMESTAMP" -> "TO_TIMESTAMP(" + literal((String) value) + ", '" + Oracle.TIMESTAMP_FORMAT + "')";
            case "RAW" -> raw((String) value);
            case "BOOLEAN" -> Boolean.TRUE.equals(value) ? "TRUE" : "FALSE";
            case "CLOB" -> "EMPTY_CLOB()"; // CLOB com conteúdo é escrito em um bloco PL/SQL.
            default -> throw new IllegalArgumentException("Sem expressão SQL para " + field.column().name());
        };
    }
}
