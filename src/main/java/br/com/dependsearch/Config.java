package br.com.dependsearch;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

record Config(Endpoint source, Endpoint target, Path output, int batchSize, String oracleAuthentication,
              String oracleMode, String oracleConfigDir, Set<String> expectedSchemas, int heartbeatSeconds) {
    static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Z][A-Z0-9_$#]{0,127}");

    record Endpoint(String user, String schema, String dsn) {}
    record Root(String schema, String table, Map<String, JsonNode> values) {}

    static Config read(Path path, Path output, boolean verifyTarget) throws IOException {
        JsonNode raw = JSON.readTree(path.toFile());
        if (raw == null || !raw.isObject()) {
            throw new IllegalArgumentException("Esperado um objeto JSON em " + path + ".");
        }
        Endpoint source = endpoint(raw, "source");
        Endpoint target = verifyTarget ? endpoint(raw, "target") : null;
        String auth = text(raw, "oracle_authentication", "password").toLowerCase(Locale.ROOT);
        if (!Set.of("password", "radius").contains(auth)) {
            throw new IllegalArgumentException("oracle_authentication deve ser password ou radius.");
        }
        String mode = text(raw, "oracle_mode", "thin").toLowerCase(Locale.ROOT);
        if (!Set.of("thin", "thick").contains(mode)) {
            throw new IllegalArgumentException("oracle_mode deve ser thin ou thick.");
        }
        JsonNode batch = raw.path("fetch_batch_size");
        if (!batch.isMissingNode() && (!batch.isIntegralNumber() || !batch.canConvertToInt()
                || batch.intValue() < 1)) {
            throw new IllegalArgumentException("fetch_batch_size deve ser um inteiro positivo.");
        }
        JsonNode heartbeat = raw.path("heartbeat_seconds");
        if (!heartbeat.isMissingNode() && (!heartbeat.isIntegralNumber() || !heartbeat.canConvertToInt()
                || heartbeat.intValue() < 0)) {
            throw new IllegalArgumentException("heartbeat_seconds deve ser um inteiro não negativo.");
        }
        Path base = path.toAbsolutePath().getParent();
        Path directory = output == null ? base.resolve(text(raw, "output_directory", "saida")) : output;
        String net = raw.path("oracle_config_dir").isMissingNode() || raw.path("oracle_config_dir").isNull()
                ? "" : base.resolve(text(raw, "oracle_config_dir", null)).normalize().toString();
        return new Config(source, target, directory, batch.asInt(500), auth, mode, net,
                expectedSchemas(raw.path("expected_schemas")), heartbeat.asInt(0));
    }

    private static Set<String> expectedSchemas(JsonNode value) {
        if (value.isMissingNode()) {
            return null;
        }
        if (!value.isArray()) {
            throw new IllegalArgumentException("expected_schemas deve ser uma lista de nomes de esquemas Oracle.");
        }
        var schemas = new HashSet<String>();
        for (JsonNode schema : value) {
            if (!schema.isTextual()) {
                throw new IllegalArgumentException("expected_schemas deve conter apenas nomes de esquemas Oracle.");
            }
            schemas.add(normalize(schema.asText()));
        }
        return Set.copyOf(schemas);
    }

    private static Endpoint endpoint(JsonNode raw, String profile) {
        JsonNode endpoint = raw.path(profile);
        if (!endpoint.isObject()) {
            throw new IllegalArgumentException("Informe o perfil " + profile + " no JSON de conexão.");
        }
        if (endpoint.has("password") || endpoint.has("senha")) {
            throw new IllegalArgumentException("Retire a senha do JSON. Ela será pedida no terminal.");
        }
        String user = text(endpoint, "user", null);
        return new Endpoint(user, normalize(text(endpoint, "schema", user)), dsn(endpoint));
    }

    static List<Root> readRoots(Path path, String defaultSchema) throws IOException {
        JsonNode input = JSON.readTree(path.toFile());
        if (input != null && input.isObject()) {
            return List.of(parseRoot(input, defaultSchema));
        }
        if (input == null || !input.isArray() || input.isEmpty()) {
            throw new IllegalArgumentException("Informe um objeto ou uma lista não vazia de raízes em " + path + ".");
        }
        var roots = new ArrayList<Root>(input.size());
        for (JsonNode request : input) {
            try {
                roots.add(parseRoot(request, defaultSchema));
            } catch (IllegalArgumentException error) {
                throw new IllegalArgumentException("Raiz " + (roots.size() + 1) + ": " + error.getMessage(), error);
            }
        }
        return roots;
    }

    private static Root parseRoot(JsonNode request, String defaultSchema) {
        if (!request.isObject()) {
            throw new IllegalArgumentException("Esperado um objeto JSON para a raiz.");
        }
        String schema = normalize(text(request, "schema", defaultSchema));
        String table = normalize(text(request, "table", null));
        JsonNode key = request.path("primaryKey");
        if (!key.isObject() || key.isEmpty()) {
            throw new IllegalArgumentException("primaryKey deve conter os pares coluna–valor da PK.");
        }
        var values = new LinkedHashMap<String, JsonNode>();
        key.properties().forEach(entry -> {
            String name = normalize(entry.getKey());
            JsonNode value = entry.getValue();
            if (!(value.isNumber() || value.isTextual() || value.isBoolean())
                    || values.putIfAbsent(name, value) != null) {
                throw new IllegalArgumentException("Valor ausente, inválido ou duplicado em primaryKey." + name);
            }
        });
        return new Root(schema, table, values);
    }

    private static String dsn(JsonNode source) {
        if (source.has("dsn")) {
            if (source.has("host") || source.has("port") || source.has("service_name")) {
                throw new IllegalArgumentException("Informe dsn ou host/port/service_name.");
            }
            return text(source, "dsn", null);
        }
        JsonNode port = source.path("port");
        if (!port.isMissingNode() && (!port.isIntegralNumber() || !port.canConvertToInt()
                || port.intValue() < 1 || port.intValue() > 65535)) {
            throw new IllegalArgumentException("port deve estar entre 1 e 65535.");
        }
        return "%s:%d/%s".formatted(text(source, "host", null), port.asInt(1521),
                text(source, "service_name", null));
    }

    private static String text(JsonNode parent, String name, String fallback) {
        JsonNode value = parent.path(name);
        if (value.isMissingNode() && fallback != null) {
            return fallback;
        }
        if (!value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException("Informe " + name + ".");
        }
        return value.asText().strip();
    }

    private static String normalize(String value) {
        return identifier(value.strip().toUpperCase(Locale.ROOT));
    }

    static String identifier(String value) {
        if (!IDENTIFIER.matcher(value).matches()) {
            throw new IllegalArgumentException("Identificador Oracle sem aspas inválido: " + value);
        }
        return value;
    }
}
