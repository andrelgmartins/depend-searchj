package br.com.dependsearch;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;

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
            "Uso: java -jar depend-search-0.1.0.jar --config conexoes.json --root raiz-ou-lista.json [--output pasta] [--sdo|--no-sdo]\n"
                    + "--sdo habilita a exportação de geometrias (padrão); --no-sdo omite geometrias.";

    private Main() {}

    public static void main(String[] args) {
        if (args.length == 1 && Set.of("--help", "-h").contains(args[0])) {
            System.out.println(USAGE);
            return;
        }
        try {
            var options = new LinkedHashMap<String, Path>();
            Boolean sdo = null;
            for (int i = 0; i < args.length; i++) {
                String option = args[i];
                if (option.equals("--sdo") || option.equals("--no-sdo")) {
                    boolean enabled = option.equals("--sdo");
                    if (sdo != null && sdo != enabled) {
                        throw new IllegalArgumentException("Use apenas uma das opções --sdo e --no-sdo.");
                    }
                    sdo = enabled;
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
            Config config = Config.read(options.get("--config"), options.get("--output"));
            List<Config.Root> roots = Config.readRoots(options.get("--root"), config.source().schema());
            var console = System.console();
            if (console == null) {
                throw new IllegalArgumentException("Execute em um terminal para informar a credencial sem eco.");
            }
            int status;
            try (var connection = Oracle.connect(config, config.source(), console, "origem")) {
                status = runBatch(config, roots, connection, sdo == null || sdo);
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

    private static int runBatch(Config config, List<Config.Root> roots, Connection connection, boolean sdo) {
        int failures = 0;
        for (int i = 0; i < roots.size(); i++) {
            Config.Root root = roots.get(i);
            String prefix = roots.size() > 1
                    ? "[%d/%d] %s.%s ".formatted(i + 1, roots.size(), root.schema(), root.table()) : "";
            try {
                System.out.println(prefix + "Saída: " + run(config, root, connection, sdo).toAbsolutePath());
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

    private static Path run(Config config, Config.Root request, Connection connection, boolean sdo) throws Exception {
        var name = new Search.Name(request.schema(), request.table());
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
            Search.Totals totals;
            try {
                Oracle.startSnapshot(connection);
                var search = new Search(connection, config.batchSize(), log, sdo);
                var root = search.table(name, true);
                if (root == null) {
                    throw new IllegalArgumentException("Tabela raiz sem PK visível: " + name.sql() + ".");
                }
                var rootRow = search.root(root, request.values());
                var rootKey = root.keyOf(rootRow);
                log.line("RAIZ " + name.sql() + " " + json(Search.keyValues(rootKey)));
                try (var csv = new Csv(file(staging, "DEPENDENCIAS", stamp, "csv"));
                     var load = script(file(staging, "INSERTS", stamp, "sql"));
                     var disable = script(file(staging, "DESABILITAR_FKS", stamp, "sql"));
                     var restore = script(file(staging, "RESTAURAR_FKS", stamp, "sql"))) {
                    csv.row("esquema", "tabela", "pk", "colunas_chave", "valores_chave", "fk",
                            "esquema_pai", "tabela_pai", "pk_pai", "colunas_chave_pai", "valores_chave_pai",
                            "profundidade", "sql_select", "sql_insert");
                    totals = search.traversal(root, rootKey, rootRow, (parent, parentKey, child, childKey, row, fk,
                                                               depth, first) -> {
                        boolean rootEntry = parent == null;
                        boolean closesOnRoot = !rootEntry && child.name().equals(name) && childKey.equals(rootKey);
                        String childValues = json(Search.keyValues(childKey));
                        String insert = "";
                        if (!closesOnRoot) {
                            try {
                                insert = insert(child, row, sdo);
                            } catch (InsertUnavailable error) {
                                if (first) {
                                    log.line("INSERT_PENDENTE " + child.name().sql() + " pk=" + childValues
                                            + " motivo=" + error.getMessage());
                                }
                            }
                        }
                        csv.row(child.name().schema(), child.name().table(), child.pk(),
                                json(Search.columnNames(child)), childValues, fk,
                                rootEntry ? null : parent.name().schema(), rootEntry ? null : parent.name().table(),
                                rootEntry ? null : parent.pk(), rootEntry ? null : json(Search.columnNames(parent)),
                                rootEntry ? null : json(Search.keyValues(parentKey)),
                                depth, Search.selectSql(child, childKey), insert);
                        if (first && !insert.isEmpty()) {
                            load.write(insert + "\n\n");
                            return true;
                        }
                        return false;
                    });
                    search.ddl(disable, restore);
                }
            } finally {
                connection.rollback();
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

    private static final class InsertUnavailable extends Exception {
        InsertUnavailable(String message) {
            super(message);
        }
    }

    private static String insert(Search.Table child, Object[] row, boolean sdo) throws IOException, InsertUnavailable {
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
        return SqlScript.insert(child.name().sql(), fields);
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
