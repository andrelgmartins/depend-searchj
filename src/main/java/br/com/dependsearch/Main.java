package br.com.dependsearch;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

public final class Main {
    private static final DateTimeFormatter RUN_ID =
            DateTimeFormatter.ofPattern("uuuu-MM-dd_HH'h'mm'm'ss's'_SSSSSS", Locale.ROOT);
    private static final String HEADER = """
            SET DEFINE OFF
            SET AUTOCOMMIT OFF
            SET SQLBLANKLINES ON
            WHENEVER SQLERROR EXIT FAILURE ROLLBACK
            """;
    private static final String USAGE =
            "Uso: java -jar depend-search-0.1.0.jar --config conexoes.json --root raiz-ou-lista.json [--output pasta] [--sdo|--no-sdo|--sdo-only] [--verify-target]\n"
                    + "--sdo habilita a exportação de geometrias (padrão); --no-sdo omite geometrias.\n"
                    + "--sdo-only gera scripts somente para tabelas com SDO_GEOMETRY.\n"
                    + "--verify-target verifica o destino e gera INSERTS_PARCIAL.";

    private enum SdoMode { INCLUDE, EXCLUDE, ONLY }

    private Main() {}

    public static void main(String[] args) {
        if (args.length == 1 && Set.of("--help", "-h").contains(args[0])) {
            System.out.println(USAGE);
            return;
        }
        try {
            var options = new LinkedHashMap<String, Path>();
            SdoMode sdoMode = null;
            boolean verifyTarget = false;
            for (int i = 0; i < args.length; i++) {
                String option = args[i];
                if (option.equals("--verify-target")) {
                    verifyTarget = true;
                    continue;
                }
                SdoMode mode = switch (option) {
                    case "--sdo" -> SdoMode.INCLUDE;
                    case "--no-sdo" -> SdoMode.EXCLUDE;
                    case "--sdo-only" -> SdoMode.ONLY;
                    default -> null;
                };
                if (mode != null) {
                    if (sdoMode != null && sdoMode != mode) {
                        throw new IllegalArgumentException("Use apenas uma das opções --sdo, --no-sdo e --sdo-only.");
                    }
                    sdoMode = mode;
                    continue;
                }
                if (!Set.of("--config", "--root", "--output").contains(option) || i + 1 >= args.length
                        || args[i + 1].startsWith("--") || options.putIfAbsent(option, Path.of(args[i + 1])) != null) {
                    throw new IllegalArgumentException(USAGE);
                }
                i++;
            }
            if (!options.keySet().containsAll(Set.of("--config", "--root"))) {
                throw new IllegalArgumentException(USAGE);
            }
            Config config = Config.read(options.get("--config"), options.get("--output"), verifyTarget);
            var transforms = sdoMode == SdoMode.EXCLUDE ? Map.<Search.Name, Transform>of()
                    : Transform.read(options.get("--config").toAbsolutePath().resolveSibling(Transform.FILENAME));
            List<Config.Root> roots = Config.readRoots(options.get("--root"), config.source().schema());
            var console = System.console();
            if (console == null) {
                throw new IllegalArgumentException("Execute em um terminal para informar a credencial sem eco.");
            }
            int status;
            try (var connection = new OracleSession(Oracle.connect(config, config.source(), console, "origem"),
                         "origem", config.heartbeatSeconds());
                 var target = config.target() == null ? null
                         : new OracleSession(Oracle.connect(config, config.target(), console, "destino"),
                                 "destino", config.heartbeatSeconds())) {
                status = runBatch(config, roots, connection, target, sdoMode == null ? SdoMode.INCLUDE : sdoMode,
                        transforms);
            }
            ConsoleBeep.batchCompleted();
            if (status != 0) {
                System.exit(status);
            }
        } catch (Exception error) {
            System.err.println("Erro: " + error.getMessage());
            System.exit(1);
        }
    }

    private static int runBatch(Config config, List<Config.Root> roots, OracleSession connection, OracleSession target,
                                SdoMode sdoMode, Map<Search.Name, Transform> transforms) {
        int failures = 0;
        for (int i = 0; i < roots.size(); i++) {
            Config.Root root = roots.get(i);
            String prefix = roots.size() > 1
                    ? "[%d/%d] %s.%s ".formatted(i + 1, roots.size(), root.schema(), root.table()) : "";
            try {
                Path output = run(config, root, connection, target, sdoMode, transforms);
                System.out.println(prefix + "Saída: " + output.toAbsolutePath());
            } catch (Exception error) {
                failures++;
                System.err.println(prefix + "Erro: " + error.getMessage());
            }
            ConsoleBeep.rootCompleted();
        }
        if (roots.size() > 1) {
            System.out.printf("Raízes concluídas: %d/%d. Falhas: %d.%n", roots.size() - failures, roots.size(), failures);
        }
        return failures == 0 ? 0 : 1;
    }

    private static Path run(Config config, Config.Root request, OracleSession connection, OracleSession targetConnection,
                            SdoMode sdoMode, Map<Search.Name, Transform> transforms) throws Exception {
        var name = new Search.Name(request.schema(), request.table());
        boolean sdo = sdoMode != SdoMode.EXCLUDE;
        Files.createDirectories(config.output());
        LocalDateTime time = LocalDateTime.now();
        String stamp;
        Path destination;
        Path staging;
        while (true) {
            stamp = RUN_ID.format(time);
            String directory = stamp + "__" + name.sql();
            destination = config.output().resolve(directory);
            staging = config.output().resolve(directory + ".incompleto");
            try {
                Files.createDirectory(staging);
                if (!Files.exists(destination)) {
                    break;
                }
                Files.delete(staging);
            } catch (FileAlreadyExistsException collision) {
                // Outra execução já reservou este nome.
            }
            time = time.plusNanos(1_000);
        }
        Path logFile = file(staging, "LOG", stamp, "txt");
        Search.Log log = message -> Files.writeString(logFile,
                OffsetDateTime.now().withNano(0) + " " + message + "\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        try {
            log.line("INICIO");
            if (config.heartbeatSeconds() > 0) {
                log.line("HEARTBEAT intervalo_segundos=" + config.heartbeatSeconds());
            }
            Search.Totals totals;
            try (var sourceSnapshot = connection.snapshot();
                 var targetSnapshot = targetConnection == null ? null : targetConnection.snapshot()) {
                var target = targetConnection == null ? null : new Search(targetConnection, config.batchSize(), log, sdo);
                var search = new Search(connection, config.batchSize(), log, sdo);
                var root = search.table(name, true);
                if (root == null) {
                    throw new IllegalArgumentException("Tabela raiz sem PK visível: " + name.sql() + ".");
                }
                var rootRow = search.root(root, request.values());
                var rootKey = root.keyOf(rootRow);
                log.line("RAIZ " + name.sql() + " " + json(Search.keyValues(rootKey)));
                try (var csv = new Csv(file(staging, "DEPENDENCIAS", stamp, "csv"));
                     var sdoKeys = sdoMode == SdoMode.ONLY ? new Csv(file(staging, "CHAVES_SDO", stamp, "csv")) : null;
                     var sdoTables = sdo ? new Csv(file(staging, "TABELAS_SDO", stamp, "csv")) : null;
                     var sdoLoad = sdo ? script(file(staging, "INSERTS_SELECT_SDO", stamp, "sql")) : null;
                     var transformLoad = new TransformOutput(file(staging, Transform.PREFIX, stamp, "sql"), log);
                     var load = script(file(staging, "INSERTS", stamp, "sql"));
                     var delete = script(file(staging, "DELETES", stamp, "sql"));
                     var partial = target == null ? null : script(file(staging, "INSERTS_PARCIAL", stamp, "sql"));
                     var disable = script(file(staging, "DESABILITAR_FKS", stamp, "sql"));
                     var restore = script(file(staging, "RESTAURAR_FKS", stamp, "sql"));
                     var review = new UnexpectedSchemaReview(config.expectedSchemas(),
                             file(staging, "ESQUEMAS_NAO_PREVISTOS", stamp, "sql"), log)) {
                    csv.row("esquema", "tabela", "pk", "colunas_chave", "valores_chave", "fk",
                            "esquema_pai", "tabela_pai", "pk_pai", "colunas_chave_pai", "valores_chave_pai",
                            "profundidade", "sql_select", "sql_insert", "status_destino");
                    if (sdoKeys != null) {
                        sdoKeys.row("tabela", "colunas_chave", "valores_chave");
                    }
                    if (sdo) {
                        sdoTables.row("esquema_origem", "tabela", "esquema_destino");
                        sdoLoad.write("-- Troque cada {{ORIGEM.ESQUEMA}} pelo esquema em que as tabelas foram importadas.\n"
                                + "-- Execute no banco de destino como alternativa aos INSERTs das mesmas linhas.\n\n");
                    }
                    delete.write("-- Limpeza do lote completo por PK, inclusive chaves já ocupadas.\n\n");
                    if (partial != null) {
                        partial.write("-- Chaves ausentes na verificação. Revise colisões de PK no log antes da carga.\n\n");
                    }
                    var deletes = new LinkedHashMap<Search.Node, String>();
                    var parentsByChild = new HashMap<Search.Node, Set<Search.Node>>();
                    var statuses = new HashMap<Search.Node, String>();
                    var listedSdoTables = new HashSet<Search.Name>();
                    totals = search.traversal(root, rootKey, rootRow, (parent, parentKey, child, childKey, row, fk,
                                                               depth, first) -> {
                        boolean rootEntry = parent == null;
                        boolean closesOnRoot = !rootEntry && child.name().equals(name) && childKey.equals(rootKey);
                        String childColumns = json(Search.columnNames(child));
                        String childValues = json(Search.keyValues(childKey));
                        var node = new Search.Node(child.name(), childKey);
                        if (!rootEntry) {
                            var parentNode = new Search.Node(parent.name(), parentKey);
                            if (!parentNode.equals(node)) {
                                parentsByChild.computeIfAbsent(node, ignored -> new LinkedHashSet<>()).add(parentNode);
                            }
                        }
                        var targetName = destinationName(config, child.name());
                        boolean spatial = sdo && child.hasGeometry();
                        if (spatial && listedSdoTables.add(child.name())) {
                            sdoTables.row(child.name().schema(), child.name().table(), targetName.schema());
                        }
                        String insert = "";
                        if (!closesOnRoot && (sdoMode != SdoMode.ONLY || child.hasGeometry())) {
                            try {
                                insert = insert(targetName, child, row, sdo);
                            } catch (InsertUnavailable error) {
                                if (first) {
                                    log.line("INSERT_PENDENTE " + child.name().sql() + " pk=" + childValues
                                            + " motivo=" + error.getMessage());
                                }
                            }
                        }
                        boolean exportable = first && !insert.isEmpty();
                        if (exportable) {
                            load.write(insert + "\n\n");
                            if (sdoKeys != null) {
                                sdoKeys.row(targetName.sql(), childColumns, childValues);
                            }
                            review.record("INSERTS", targetName, insert);
                            String keyPredicate = Search.sqlKeyPredicate(child, childKey);
                            if (spatial) {
                                String command = sdoInsertSelect(child, targetName, keyPredicate);
                                sdoLoad.write(command + "\n\n");
                                review.record("INSERTS_SELECT_SDO", targetName, command);
                            }
                            Transform mapping = transforms.get(child.name());
                            if (mapping != null) {
                                transformLoad.write(mapping, child, keyPredicate, childValues);
                            }
                            deletes.put(node, "DELETE FROM " + targetName.sql() + " WHERE " + keyPredicate + ";");
                            if (target != null) {
                                if (target.keyExists(child, targetName, childKey)) {
                                    statuses.put(node, "PK_EXISTENTE");
                                    log.line("PK_EXISTENTE " + targetName.sql() + " pk=" + childValues);
                                } else {
                                    statuses.put(node, "AUSENTE");
                                    partial.write(insert + "\n\n");
                                    review.record("INSERTS_PARCIAL", targetName, insert);
                                }
                            }
                        }
                        csv.row(child.name().schema(), child.name().table(), child.pk(),
                                childColumns, childValues, fk,
                                rootEntry ? null : parent.name().schema(), rootEntry ? null : parent.name().table(),
                                rootEntry ? null : parent.pk(), rootEntry ? null : json(Search.columnNames(parent)),
                                rootEntry ? null : json(Search.keyValues(parentKey)),
                                depth, Search.selectSql(child, childKey), insert, statuses.get(node));
                        return exportable;
                    });
                    UnaryOperator<Search.Name> mapDestination = table -> destinationName(config, table);
                    writeDeletes(delete, deletes, parentsByChild, log, mapDestination, review);
                    search.ddl(disable, restore, mapDestination, review);
                    if (sdoMode == SdoMode.ONLY) {
                        log.line("SDO_ONLY registros_exportados=" + deletes.size());
                    }
                }
            }
            log.line("FIM registros=%d vinculos=%d profundidade_maxima=%d"
                    .formatted(totals.records(), totals.links(), totals.depth()));
            return Files.move(staging, destination);
        } catch (Exception error) {
            try {
                log.line("ERRO " + error.getMessage());
            } catch (IOException logError) {
                error.addSuppressed(logError);
            }
            System.err.println("Execução incompleta: " + staging.toAbsolutePath());
            throw error;
        }
    }

    private static Search.Name destinationName(Config config, Search.Name name) {
        if (config.target() != null && name.schema().equals(config.source().schema())) {
            return new Search.Name(config.target().schema(), name.table());
        }
        return name;
    }

    private static void writeDeletes(BufferedWriter script, LinkedHashMap<Search.Node, String> commands,
                                     Map<Search.Node, Set<Search.Node>> parentsByChild, Search.Log log,
                                     UnaryOperator<Search.Name> destination, Search.ScriptReview review)
            throws IOException {
        var remainingChildren = new HashMap<Search.Node, Integer>();
        commands.keySet().forEach(node -> remainingChildren.put(node, 0));
        parentsByChild.forEach((child, parents) -> {
            if (commands.containsKey(child)) {
                parents.forEach(parent -> remainingChildren.computeIfPresent(parent, (node, count) -> count + 1));
            }
        });
        var ready = new ArrayDeque<Search.Node>();
        var reversed = commands.reversed();
        reversed.keySet().stream().filter(node -> remainingChildren.get(node) == 0).forEach(ready::add);
        while (!ready.isEmpty()) {
            var child = ready.remove();
            String sql = commands.get(child);
            script.write(sql + "\n");
            review.record("DELETES", destination.apply(child.table()), sql);
            for (var parent : parentsByChild.getOrDefault(child, Set.of())) {
                Integer count = remainingChildren.computeIfPresent(parent, (node, current) -> current - 1);
                if (count != null && count == 0) {
                    ready.add(parent);
                }
            }
        }
        var blocked = reversed.keySet().stream().filter(node -> remainingChildren.get(node) > 0).toList();
        if (!blocked.isEmpty()) {
            log.line("DELETE_ORDEM_CICLICA registros=" + blocked.size());
            script.write("\n-- Ciclo de FKs na origem: revise as restrições antes de executar os DELETEs abaixo.\n");
            for (var node : blocked) {
                String sql = commands.get(node);
                script.write(sql + "\n");
                review.record("DELETES", destination.apply(node.table()), sql);
            }
        }
    }

    private static final class UnexpectedSchemaReview implements Search.ScriptReview, AutoCloseable {
        private record Entry(String kind, Search.Name table) {}

        private final Set<String> expected;
        private final Path path;
        private final Search.Log log;
        private final Set<Entry> reported = new HashSet<>();
        private BufferedWriter output;

        UnexpectedSchemaReview(Set<String> expected, Path path, Search.Log log) {
            this.expected = expected;
            this.path = path;
            this.log = log;
        }

        @Override
        public void record(String kind, Search.Name table, String sql) throws IOException {
            if (expected == null || expected.contains(table.schema())) {
                return;
            }
            if (reported.add(new Entry(kind, table))) {
                log.line("ESQUEMA_NAO_PREVISTO " + table.sql() + " script=" + kind);
            }
            if (output == null) {
                output = Files.newBufferedWriter(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                output.write("-- Cópia para revisão. Cada bloco identifica seu arquivo de origem.\n\n");
            }
            output.write("-- " + kind + " | " + table.sql() + "\n");
            for (var lines = sql.lines().iterator(); lines.hasNext();) {
                output.write("-- " + lines.next() + "\n");
            }
            output.write("\n");
        }

        @Override
        public void close() throws IOException {
            if (output != null) {
                output.close();
            }
        }
    }

    private static final class TransformOutput implements AutoCloseable {
        private final Path path;
        private final Search.Log log;
        private final Set<Search.Name> invalid = new HashSet<>();
        private BufferedWriter output;

        TransformOutput(Path path, Search.Log log) {
            this.path = path;
            this.log = log;
        }

        void write(Transform mapping, Search.Table table, String keyPredicate, String keyValues) throws IOException {
            if (invalid.contains(table.name())) {
                return;
            }
            String command;
            try {
                command = mapping.insertSelect(table, keyPredicate, keyValues);
            } catch (IllegalArgumentException error) {
                log.line("ERRO MAPEAMENTO_TRANSFORM " + table.name().sql() + " motivo=" + error.getMessage());
                invalid.add(table.name());
                return;
            }
            if (output == null) {
                output = script(path);
                output.write(Transform.HEADER);
            }
            output.write(command + "\n\n");
        }

        @Override
        public void close() throws IOException {
            if (output != null) {
                output.close();
            }
        }
    }

    private static final class InsertUnavailable extends Exception {
        InsertUnavailable(String message) {
            super(message);
        }
    }

    private static String sdoInsertSelect(Search.Table source, Search.Name destination, String keyPredicate) {
        String columns = String.join(",\n    ", source.fields().stream()
                .filter(column -> !column.virtual() && Oracle.supportsType(column.type(), true))
                .map(Oracle.Column::name).toList());
        return "INSERT INTO " + destination.sql() + " (\n    " + columns + "\n)\n"
                + "SELECT\n    " + columns + "\n"
                + "FROM {{ORIGEM." + source.name().schema() + "}}." + source.name().table() + "\n"
                + "WHERE " + keyPredicate + ";";
    }

    private static String insert(Search.Name destination, Search.Table child, Object[] row, boolean sdo)
            throws IOException, InsertUnavailable {
        var fields = new ArrayList<SqlScript.Field>();
        for (int i = 0; i < row.length; i++) {
            var column = child.fields().get(i);
            if (column.virtual()) {
                continue;
            }
            String field = child.name().sql() + "." + column.name();
            if (column.generatedAlways()) {
                throw new InsertUnavailable("Não é possível preservar " + field + " com IDENTITY GENERATED ALWAYS.");
            }
            if (!Oracle.supportsType(column.type(), sdo)) {
                if (!column.nullable() && column.defaultLength() == null && column.identity() == null) {
                    throw new InsertUnavailable("Coluna obrigatória sem valor padrão: " + field
                            + " (" + column.type() + ").");
                }
                continue;
            }
            if (row[i] == null && column.defaultOnNull()) {
                throw new InsertUnavailable("INSERT não preservaria NULL em " + field + " com DEFAULT ON NULL.");
            }
            fields.add(new SqlScript.Field(column, row[i]));
        }
        if (fields.isEmpty()) {
            throw new InsertUnavailable("Nenhuma coluna disponível para o INSERT.");
        }
        return SqlScript.insert(destination.sql(), fields);
    }

    private static Path file(Path directory, String prefix, String stamp, String extension) {
        return directory.resolve(prefix + "__" + stamp + "." + extension);
    }

    private static BufferedWriter script(Path path) throws IOException {
        var writer = Files.newBufferedWriter(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        try {
            writer.write(HEADER);
            for (String setting : Oracle.SESSION_SETTINGS) {
                writer.write(setting + ";\n");
            }
            writer.write("\n");
            return writer;
        } catch (IOException error) {
            writer.close();
            throw error;
        }
    }

    private static String json(List<String> values) throws IOException {
        return Config.JSON.writeValueAsString(values);
    }
}
